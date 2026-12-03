//! Fixed pool of aligned PCM buffers with explicit ownership, plus two lock-free SPSC queues.
//!
//! Ownership cycle of a slot (enforced with atomics, never by convention alone):
//!
//! ```text
//!   FREE --acquire (producer)--> PRODUCER --submit--> QUEUED --render pops--> RENDERING
//!     ^                                                                          |
//!     +------------------------ render returns via free queue -------------------+
//! ```
//!
//! * The producer (Kotlin decoder thread, through JNA) can only write into a slot it acquired.
//! * A slot goes back to FREE only after the render thread is completely done with it, so the
//!   producer can never overwrite a buffer Rust has not returned.
//! * Each queue has exactly one writer thread: `free_q` is written only by the render thread,
//!   `filled_q` only by the producer thread.
//! * Every submitted buffer carries the generation it was decoded for. Seek/stop/track change
//!   bumps the engine generation, and the render thread drops anything older.

use std::alloc::{alloc_zeroed, dealloc, Layout};
use std::sync::atomic::{AtomicU32, AtomicU64, AtomicUsize, Ordering};

pub const ALIGN: usize = 64;

pub const STATE_FREE: u32 = 0;
pub const STATE_PRODUCER: u32 = 1;
pub const STATE_QUEUED: u32 = 2;
pub const STATE_RENDERING: u32 = 3;

/// Generation tag of a buffer the producer gave back unplayed. Real generations start at 1.
pub const DISCARD_GENERATION: u64 = u64::MAX;

/// Single-producer single-consumer queue of slot indices.
pub struct SpscQueue {
    buf: Box<[AtomicU32]>,
    head: AtomicUsize, // next pop
    tail: AtomicUsize, // next push
}

impl SpscQueue {
    pub fn with_capacity(cap: usize) -> Self {
        let buf = (0..cap + 1).map(|_| AtomicU32::new(0)).collect::<Vec<_>>().into_boxed_slice();
        Self { buf, head: AtomicUsize::new(0), tail: AtomicUsize::new(0) }
    }

    pub fn push(&self, v: u32) -> bool {
        let tail = self.tail.load(Ordering::Relaxed);
        let next = (tail + 1) % self.buf.len();
        if next == self.head.load(Ordering::Acquire) {
            return false; // full
        }
        self.buf[tail].store(v, Ordering::Relaxed);
        self.tail.store(next, Ordering::Release);
        true
    }

    pub fn pop(&self) -> Option<u32> {
        let head = self.head.load(Ordering::Relaxed);
        if head == self.tail.load(Ordering::Acquire) {
            return None;
        }
        let v = self.buf[head].load(Ordering::Relaxed);
        self.head.store((head + 1) % self.buf.len(), Ordering::Release);
        Some(v)
    }

    pub fn len(&self) -> usize {
        let h = self.head.load(Ordering::Acquire);
        let t = self.tail.load(Ordering::Acquire);
        (t + self.buf.len() - h) % self.buf.len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

pub struct Slot {
    data: *mut u8,
    pub capacity: usize,
    pub state: AtomicU32,
    pub generation: AtomicU64,
    pub frame_count: AtomicU32,
}

// The raw pointer is only dereferenced by the current owner, as tracked by `state`.
unsafe impl Send for Slot {}
unsafe impl Sync for Slot {}

impl Slot {
    /// # Safety
    /// Caller must own the slot (state PRODUCER for writing, RENDERING for reading).
    pub unsafe fn bytes(&self) -> &[u8] {
        std::slice::from_raw_parts(self.data, self.capacity)
    }

    pub fn data_ptr(&self) -> *mut u8 {
        self.data
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum SubmitError {
    BadId,
    NotOwnedByProducer,
    TooLarge,
    Empty,
}

pub struct Pool {
    slots: Box<[Slot]>,
    layout: Layout,
    /// render -> producer: slots ready to be filled.
    pub free_q: SpscQueue,
    /// producer -> render: filled slots in play order.
    pub filled_q: SpscQueue,
}

unsafe impl Send for Pool {}
unsafe impl Sync for Pool {}

impl Pool {
    pub fn new(count: usize, capacity: usize) -> Self {
        assert!(count > 0 && capacity > 0);
        let capacity = capacity.div_ceil(ALIGN) * ALIGN;
        let layout = Layout::from_size_align(capacity, ALIGN).expect("layout");
        let slots = (0..count)
            .map(|_| {
                // SAFETY: non-zero size, valid alignment.
                let data = unsafe { alloc_zeroed(layout) };
                assert!(!data.is_null(), "allocation failed");
                Slot {
                    data,
                    capacity,
                    state: AtomicU32::new(STATE_FREE),
                    generation: AtomicU64::new(0),
                    frame_count: AtomicU32::new(0),
                }
            })
            .collect::<Vec<_>>()
            .into_boxed_slice();
        let pool = Self { slots, layout, free_q: SpscQueue::with_capacity(count), filled_q: SpscQueue::with_capacity(count) };
        for i in 0..count as u32 {
            pool.free_q.push(i);
        }
        pool
    }

    pub fn len(&self) -> usize {
        self.slots.len()
    }

    pub fn is_empty(&self) -> bool {
        self.slots.is_empty()
    }

    pub fn slot(&self, id: u32) -> Option<&Slot> {
        self.slots.get(id as usize)
    }

    /// Producer side. `None` = every buffer is in flight: that is backpressure, try again later.
    pub fn acquire(&self) -> Option<u32> {
        let id = self.free_q.pop()?;
        let prev = self.slots[id as usize].state.swap(STATE_PRODUCER, Ordering::AcqRel);
        debug_assert_eq!(prev, STATE_FREE);
        Some(id)
    }

    /// Producer side: hand a filled buffer to the render thread.
    pub fn submit(&self, id: u32, generation: u64, frames: u32, bytes_per_frame: usize) -> Result<(), SubmitError> {
        let slot = self.slots.get(id as usize).ok_or(SubmitError::BadId)?;
        if frames == 0 {
            return Err(SubmitError::Empty);
        }
        if frames as usize * bytes_per_frame > slot.capacity {
            return Err(SubmitError::TooLarge);
        }
        if slot.state.load(Ordering::Acquire) != STATE_PRODUCER {
            return Err(SubmitError::NotOwnedByProducer);
        }
        slot.generation.store(generation, Ordering::Relaxed);
        slot.frame_count.store(frames, Ordering::Relaxed);
        slot.state.store(STATE_QUEUED, Ordering::Release);
        let ok = self.filled_q.push(id);
        debug_assert!(ok, "filled queue sized for every slot");
        Ok(())
    }

    /// Producer side: give back an acquired buffer without playing it (e.g. it became stale
    /// after a seek). To keep every queue single-producer, the buffer travels through the filled
    /// queue tagged [`DISCARD_GENERATION`]; the render thread recycles it without playing it.
    pub fn release_unplayed(&self, id: u32) -> Result<(), SubmitError> {
        let slot = self.slots.get(id as usize).ok_or(SubmitError::BadId)?;
        if slot.state.load(Ordering::Acquire) != STATE_PRODUCER {
            return Err(SubmitError::NotOwnedByProducer);
        }
        slot.generation.store(DISCARD_GENERATION, Ordering::Relaxed);
        slot.frame_count.store(0, Ordering::Relaxed);
        slot.state.store(STATE_QUEUED, Ordering::Release);
        let ok = self.filled_q.push(id);
        debug_assert!(ok);
        Ok(())
    }

    /// Render side: next queued buffer, now owned by the render thread.
    pub fn take_filled(&self) -> Option<u32> {
        let id = self.filled_q.pop()?;
        let prev = self.slots[id as usize].state.swap(STATE_RENDERING, Ordering::AcqRel);
        debug_assert_eq!(prev, STATE_QUEUED);
        Some(id)
    }

    /// Render side: done reading, return to the producer.
    pub fn recycle(&self, id: u32) {
        self.slots[id as usize].state.store(STATE_FREE, Ordering::Release);
        let ok = self.free_q.push(id);
        debug_assert!(ok);
    }

    /// Number of buffers currently owned by each party (free, producer, queued, rendering).
    pub fn census(&self) -> [u32; 4] {
        let mut c = [0u32; 4];
        for s in self.slots.iter() {
            let st = s.state.load(Ordering::Acquire) as usize;
            if st < 4 {
                c[st] += 1;
            }
        }
        c
    }

    /// Only when neither the producer nor the render thread is active (between close and open).
    pub fn reset(&self) {
        while self.free_q.pop().is_some() {}
        while self.filled_q.pop().is_some() {}
        for (i, s) in self.slots.iter().enumerate() {
            s.state.store(STATE_FREE, Ordering::Release);
            s.frame_count.store(0, Ordering::Relaxed);
            self.free_q.push(i as u32);
        }
    }
}

impl Drop for Pool {
    fn drop(&mut self) {
        for s in self.slots.iter() {
            // SAFETY: allocated in `new` with the same layout.
            unsafe { dealloc(s.data, self.layout) };
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queue_fifo_and_capacity() {
        let q = SpscQueue::with_capacity(3);
        assert!(q.push(1) && q.push(2) && q.push(3));
        assert!(!q.push(4), "full");
        assert_eq!(q.pop(), Some(1));
        assert!(q.push(4));
        assert_eq!((q.pop(), q.pop(), q.pop(), q.pop()), (Some(2), Some(3), Some(4), None));
    }

    #[test]
    fn buffers_are_aligned() {
        let p = Pool::new(4, 1000);
        for i in 0..4 {
            assert_eq!(p.slot(i).unwrap().data_ptr() as usize % ALIGN, 0);
            assert!(p.slot(i).unwrap().capacity >= 1000);
        }
    }

    #[test]
    fn ownership_cycle_and_backpressure() {
        let p = Pool::new(2, 64);
        let a = p.acquire().unwrap();
        let b = p.acquire().unwrap();
        assert_eq!(p.acquire(), None, "backpressure when every buffer is out");
        p.submit(a, 1, 8, 4).unwrap();
        assert_eq!(p.submit(a, 1, 8, 4), Err(SubmitError::NotOwnedByProducer), "no double submit");
        assert_eq!(p.census(), [0, 1, 1, 0]);
        let r = p.take_filled().unwrap();
        assert_eq!(r, a);
        assert_eq!(p.release_unplayed(a), Err(SubmitError::NotOwnedByProducer), "producer can't touch a rendering buffer");
        p.recycle(r);
        assert_eq!(p.acquire(), Some(a));
        p.release_unplayed(b).unwrap();
        assert_eq!(p.census(), [0, 1, 1, 0], "discarded buffer waits for the render thread");
        let d = p.take_filled().unwrap();
        assert_eq!(p.slot(d).unwrap().generation.load(Ordering::Relaxed), DISCARD_GENERATION);
        p.recycle(d);
        assert_eq!(p.census(), [1, 1, 0, 0]);
    }

    #[test]
    fn submit_validation() {
        let p = Pool::new(1, 64);
        let a = p.acquire().unwrap();
        assert_eq!(p.submit(a, 0, 100, 4), Err(SubmitError::TooLarge));
        assert_eq!(p.submit(a, 0, 0, 4), Err(SubmitError::Empty));
        assert_eq!(p.submit(9, 0, 1, 4), Err(SubmitError::BadId));
    }
}
