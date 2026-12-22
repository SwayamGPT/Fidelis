//! Platform-independent render logic: turns queued PCM buffers into exactly the number of frames
//! the device asks for. Runs on the real-time thread: no allocation, no locks, no blocking.

use crate::pool::{Pool, DISCARD_GENERATION};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::Arc;

/// Counters shared with the control side (read by `fa_get_status`).
#[derive(Default)]
pub struct Stats {
    pub frames_rendered: AtomicU64,
    pub silent_frames: AtomicU64,
    /// Periods in which the device needed data the producer had not delivered, while playing.
    pub underrun_events: AtomicU64,
    pub underrun_frames: AtomicU64,
    pub stale_buffers_dropped: AtomicU64,
    pub discarded_buffers: AtomicU64,
    pub buffers_played: AtomicU64,
    pub periods: AtomicU64,
    /// Frames of real audio delivered to the device (silence excluded), all generations.
    pub audio_frames: AtomicU64,
    /// Frames of real audio delivered for [`Stats::audio_generation`] only: exact playback position.
    pub generation_audio_frames: AtomicU64,
    pub audio_generation: AtomicU64,
}

/// Control state written by the producer/control thread and read by the render thread.
pub struct Control {
    /// Bumped on seek, stop and track change. Buffers from older generations are never played.
    pub generation: AtomicU64,
    /// Producer has delivered the last buffer of `eos_generation`: trailing silence is not an underrun.
    pub eos_generation: AtomicU64,
    pub stop: AtomicBool,
    pub state: AtomicU32,
    pub device_invalidated: AtomicBool,
    pub exclusive: AtomicBool,
    pub last_error: AtomicU64,
    /// Paused: the device gets silence, queued audio stays queued, nothing counts as an underrun.
    pub paused: AtomicBool,
    /// Device notifications seen while open (our device removed or disabled, the default changed).
    pub device_events: AtomicU64,
    /// Device position from the audio clock (IAudioClock), in frames of the stream's rate.
    pub clock_frames: AtomicU64,
    /// Test hook for the null backend: report one device event.
    pub simulate_event: AtomicBool,
}

impl Default for Control {
    fn default() -> Self {
        Self {
            generation: AtomicU64::new(1),
            eos_generation: AtomicU64::new(0),
            stop: AtomicBool::new(false),
            state: AtomicU32::new(0),
            device_invalidated: AtomicBool::new(false),
            exclusive: AtomicBool::new(false),
            last_error: AtomicU64::new(0),
            paused: AtomicBool::new(false),
            device_events: AtomicU64::new(0),
            clock_frames: AtomicU64::new(0),
            simulate_event: AtomicBool::new(false),
        }
    }
}

pub struct RenderCore {
    pool: Arc<Pool>,
    stats: Arc<Stats>,
    control: Arc<Control>,
    bytes_per_frame: usize,
    /// Buffer currently being played: (slot id, byte offset, generation).
    current: Option<(u32, usize, u64)>,
    /// Real audio of the current generation has started, so a gap now is a genuine underrun.
    primed_generation: u64,
    /// Inside a starvation episode: further silent periods extend it, they are not new events.
    starving: bool,
}

impl RenderCore {
    pub fn new(pool: Arc<Pool>, stats: Arc<Stats>, control: Arc<Control>, bytes_per_frame: usize) -> Self {
        Self { pool, stats, control, bytes_per_frame, current: None, primed_generation: 0, starving: false }
    }

    /// Fill `dst` completely (its length must be a whole number of frames).
    pub fn render(&mut self, dst: &mut [u8]) {
        debug_assert_eq!(dst.len() % self.bytes_per_frame, 0);
        let generation = self.control.generation.load(Ordering::Acquire);
        let mut written = 0usize;

        // A seek/stop/track change since the last period: abandon the half-played buffer.
        if let Some((id, _, g)) = self.current {
            if g != generation {
                self.pool.recycle(id);
                self.stats.stale_buffers_dropped.fetch_add(1, Ordering::Relaxed);
                self.current = None;
            }
        }

        if self.control.paused.load(Ordering::Acquire) {
            dst.fill(0);
            let frames = (dst.len() / self.bytes_per_frame) as u64;
            self.stats.silent_frames.fetch_add(frames, Ordering::Relaxed);
            self.stats.frames_rendered.fetch_add(frames, Ordering::Relaxed);
            self.stats.periods.fetch_add(1, Ordering::Relaxed);
            self.starving = false;
            return;
        }

        while written < dst.len() {
            let (id, offset, g) = match self.current.take() {
                Some(c) => c,
                None => match self.next_playable(generation) {
                    Some(c) => c,
                    None => break,
                },
            };
            let slot = self.pool.slot(id).expect("valid id");
            let len = slot.frame_count.load(Ordering::Relaxed) as usize * self.bytes_per_frame;
            // SAFETY: the slot is in RENDERING state, owned by this thread.
            let src = unsafe { &slot.bytes()[offset..len] };
            let n = src.len().min(dst.len() - written);
            dst[written..written + n].copy_from_slice(&src[..n]);
            written += n;
            self.primed_generation = g;
            let frames = (n / self.bytes_per_frame) as u64;
            self.stats.audio_frames.fetch_add(frames, Ordering::Relaxed);
            if self.stats.audio_generation.load(Ordering::Relaxed) != g {
                // New generation: its position counter starts at zero (published before the generation id).
                self.stats.generation_audio_frames.store(0, Ordering::Relaxed);
                self.stats.audio_generation.store(g, Ordering::Release);
            }
            self.stats.generation_audio_frames.fetch_add(frames, Ordering::Release);
            if offset + n < len {
                self.current = Some((id, offset + n, g));
            } else {
                self.pool.recycle(id);
                self.stats.buffers_played.fetch_add(1, Ordering::Relaxed);
            }
        }

        let frames_total = (dst.len() / self.bytes_per_frame) as u64;
        let missing = (dst.len() - written) / self.bytes_per_frame;
        if missing > 0 {
            // Silence, never stale or partial data. Integer PCM silence is all zeros.
            dst[written..].fill(0);
            self.stats.silent_frames.fetch_add(missing as u64, Ordering::Relaxed);
            let playing = self.primed_generation == generation;
            let ended = self.control.eos_generation.load(Ordering::Acquire) == generation;
            if playing && !ended {
                if !self.starving {
                    self.stats.underrun_events.fetch_add(1, Ordering::Relaxed);
                }
                self.starving = true;
                self.stats.underrun_frames.fetch_add(missing as u64, Ordering::Relaxed);
            }
        } else {
            self.starving = false;
        }
        self.stats.frames_rendered.fetch_add(frames_total, Ordering::Relaxed);
        self.stats.periods.fetch_add(1, Ordering::Relaxed);
    }

    /// Pops queued buffers, recycling stale or discarded ones, until one of `generation` is found.
    fn next_playable(&mut self, generation: u64) -> Option<(u32, usize, u64)> {
        while let Some(id) = self.pool.take_filled() {
            let slot = self.pool.slot(id).expect("valid id");
            let g = slot.generation.load(Ordering::Relaxed);
            if g == DISCARD_GENERATION {
                self.pool.recycle(id);
                self.stats.discarded_buffers.fetch_add(1, Ordering::Relaxed);
            } else if g != generation {
                self.pool.recycle(id);
                self.stats.stale_buffers_dropped.fetch_add(1, Ordering::Relaxed);
            } else {
                return Some((id, 0, g));
            }
        }
        None
    }

    /// Return any buffer still held (on close).
    pub fn release_all(&mut self) {
        if let Some((id, _, _)) = self.current.take() {
            self.pool.recycle(id);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const BPF: usize = 4; // 16-bit stereo

    fn setup(slots: usize) -> (Arc<Pool>, Arc<Stats>, Arc<Control>, RenderCore) {
        let pool = Arc::new(Pool::new(slots, 64 * BPF));
        let stats = Arc::new(Stats::default());
        let control = Arc::new(Control::default());
        let core = RenderCore::new(pool.clone(), stats.clone(), control.clone(), BPF);
        (pool, stats, control, core)
    }

    fn submit(pool: &Pool, gen: u64, frames: u32, fill: u8) -> u32 {
        let id = pool.acquire().expect("free buffer");
        let slot = pool.slot(id).unwrap();
        unsafe { std::ptr::write_bytes(slot.data_ptr(), fill, frames as usize * BPF) };
        pool.submit(id, gen, frames, BPF).unwrap();
        id
    }

    #[test]
    fn plays_buffers_in_order_across_periods() {
        let (pool, stats, _c, mut core) = setup(4);
        submit(&pool, 1, 10, 0xAA);
        submit(&pool, 1, 10, 0xBB);
        let mut out = vec![0u8; 15 * BPF];
        core.render(&mut out);
        assert!(out[..10 * BPF].iter().all(|&b| b == 0xAA));
        assert!(out[10 * BPF..].iter().all(|&b| b == 0xBB));
        let mut out2 = vec![1u8; 5 * BPF];
        core.render(&mut out2);
        assert!(out2.iter().all(|&b| b == 0xBB), "remainder of the partial buffer");
        assert_eq!(stats.buffers_played.load(Ordering::Relaxed), 2);
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 0);
        assert_eq!(pool.census(), [4, 0, 0, 0], "everything returned");
    }

    #[test]
    fn startup_silence_is_not_an_underrun() {
        let (_p, stats, _c, mut core) = setup(2);
        let mut out = vec![7u8; 8 * BPF];
        core.render(&mut out);
        assert!(out.iter().all(|&b| b == 0));
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn starvation_is_detected_and_filled_with_silence() {
        let (pool, stats, _c, mut core) = setup(2);
        submit(&pool, 1, 4, 0x11);
        let mut out = vec![9u8; 8 * BPF];
        core.render(&mut out);
        assert!(out[..4 * BPF].iter().all(|&b| b == 0x11));
        assert!(out[4 * BPF..].iter().all(|&b| b == 0), "silence, never stale data");
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 1);
        assert_eq!(stats.underrun_frames.load(Ordering::Relaxed), 4);
        // Recovery: the producer catches up and playback continues.
        submit(&pool, 1, 8, 0x22);
        let mut out2 = vec![0u8; 8 * BPF];
        core.render(&mut out2);
        assert!(out2.iter().all(|&b| b == 0x22));
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 1);
    }

    #[test]
    fn one_starvation_episode_is_one_event() {
        let (pool, stats, _c, mut core) = setup(4);
        submit(&pool, 1, 8, 0x11);
        let mut out = vec![0u8; 8 * BPF];
        core.render(&mut out);
        for _ in 0..5 {
            core.render(&mut out); // five silent periods in a row
        }
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 1);
        assert_eq!(stats.underrun_frames.load(Ordering::Relaxed), 40);
        submit(&pool, 1, 8, 0x22);
        core.render(&mut out); // recovered
        core.render(&mut out); // starves again: a second episode
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 2);
    }

    #[test]
    fn end_of_stream_silence_is_not_an_underrun() {
        let (pool, stats, control, mut core) = setup(2);
        submit(&pool, 1, 4, 0x11);
        control.eos_generation.store(1, Ordering::Release);
        let mut out = vec![0u8; 8 * BPF];
        core.render(&mut out);
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn generation_bump_drops_stale_pcm_never_plays_it() {
        let (pool, stats, control, mut core) = setup(4);
        submit(&pool, 1, 20, 0xAA); // old track
        let mut out = vec![0u8; 5 * BPF];
        core.render(&mut out); // partially played
        submit(&pool, 1, 20, 0xAA); // still in queue, old generation
        control.generation.store(2, Ordering::Release); // seek
        submit(&pool, 2, 8, 0xCC); // new position
        let mut out2 = vec![0u8; 8 * BPF];
        core.render(&mut out2);
        assert!(out2.iter().all(|&b| b == 0xCC), "only new-generation audio");
        assert_eq!(stats.stale_buffers_dropped.load(Ordering::Relaxed), 2);
        assert_eq!(pool.census(), [4, 0, 0, 0]);
        // Gap right after a seek is not counted as an underrun until new audio started.
    }

    #[test]
    fn seek_gap_before_new_audio_is_not_an_underrun() {
        let (pool, stats, control, mut core) = setup(4);
        submit(&pool, 1, 4, 0xAA);
        let mut out = vec![0u8; 4 * BPF];
        core.render(&mut out);
        control.generation.store(2, Ordering::Release);
        core.render(&mut out); // nothing of gen 2 yet
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn pause_holds_the_queue_and_is_not_an_underrun() {
        let (pool, stats, control, mut core) = setup(4);
        submit(&pool, 1, 8, 0x44);
        let mut out = vec![0u8; 4 * BPF];
        core.render(&mut out); // half played
        control.paused.store(true, Ordering::Release);
        let mut paused = vec![9u8; 4 * BPF];
        for _ in 0..3 {
            core.render(&mut paused);
            assert!(paused.iter().all(|&b| b == 0), "silence while paused");
        }
        assert_eq!(stats.underrun_events.load(Ordering::Relaxed), 0);
        assert_eq!(stats.generation_audio_frames.load(Ordering::Relaxed), 4);
        control.paused.store(false, Ordering::Release);
        core.render(&mut out);
        assert!(out.iter().all(|&b| b == 0x44), "resumes exactly where it stopped");
        assert_eq!(stats.generation_audio_frames.load(Ordering::Relaxed), 8);
    }

    #[test]
    fn position_counter_follows_the_generation() {
        let (pool, stats, control, mut core) = setup(4);
        submit(&pool, 1, 6, 0x01);
        let mut out = vec![0u8; 6 * BPF];
        core.render(&mut out);
        assert_eq!((stats.audio_generation.load(Ordering::Relaxed), stats.generation_audio_frames.load(Ordering::Relaxed)), (1, 6));
        control.generation.store(2, Ordering::Release);
        submit(&pool, 2, 3, 0x02);
        core.render(&mut out); // 3 audio + 3 silence
        assert_eq!((stats.audio_generation.load(Ordering::Relaxed), stats.generation_audio_frames.load(Ordering::Relaxed)), (2, 3));
        assert_eq!(stats.audio_frames.load(Ordering::Relaxed), 9);
    }

    #[test]
    fn discarded_buffers_are_recycled_without_playing() {
        let (pool, stats, _c, mut core) = setup(2);
        let id = pool.acquire().unwrap();
        pool.release_unplayed(id).unwrap();
        submit(&pool, 1, 4, 0x33);
        let mut out = vec![0u8; 4 * BPF];
        core.render(&mut out);
        assert!(out.iter().all(|&b| b == 0x33));
        assert_eq!(stats.discarded_buffers.load(Ordering::Relaxed), 1);
        assert_eq!(pool.census(), [2, 0, 0, 0]);
    }
}
