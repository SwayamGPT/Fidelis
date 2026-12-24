//! Streaming reads over librqbit's `FileStream` (streaming spec §6 BitTorrent, C8).
//!
//! - **Stream ids** are generation-tagged (`slot | gen << 32`): a stale id after reuse is refused.
//! - **Reads** carry a caller-chosen `read_id`. `cancel_read` cancels one read and `cancel_reads` all of a
//!   stream's reads; a cancelled read returns at once and copies nothing.
//! - **close** cancels every pending read, waits for them to return (bounded), then frees the stream:
//!   never a use-after-free, never a wait as long as a read's own deadline.
//! - **Groups** (one per torrent) count their open streams. `remove` moves a group to *Removing*: new opens
//!   and reads are refused with `Removed`, pending reads are woken, seeding stops; the payload is deleted
//!   only once the count reaches 0 (`Removed`).
//! - Only pieces that are present **and hash-verified** are readable: librqbit marks a piece "have" only
//!   after its hash check (Missing → Requested → Receiving → Verifying → Committed).

use parking_lot::{Condvar, Mutex};
use std::collections::HashMap;
use std::io::SeekFrom;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio::sync::Notify;

#[derive(Debug, PartialEq, Eq)]
pub enum ReadOutcome { Bytes(usize), Eof, Cancelled, Timeout, Removed }

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum GroupState { Active, Removing, Removed }

struct Slot {
    torrent: usize,
    file: usize,
    fs: Arc<tokio::sync::Mutex<librqbit::FileStream>>,
    reads: HashMap<u64, Arc<Notify>>,
    pending: usize,
    closing: bool,
}

struct GroupRef { state: GroupState, refs: usize, delete_payload: bool }

#[derive(Default)]
struct Inner {
    slots: Vec<Option<Slot>>,
    gens: Vec<u32>,
    groups: HashMap<usize, GroupRef>,
}

#[derive(Default)]
pub struct Streams { inner: Mutex<Inner>, done: Condvar }

impl Streams {
    fn decode(sid: u64) -> (usize, u32) { ((sid & 0xFFFF_FFFF) as usize, (sid >> 32) as u32) }

    /// Registers an open stream of [torrent]; refused while the group is being removed.
    pub fn insert(&self, torrent: usize, file: usize, fs: librqbit::FileStream) -> anyhow::Result<u64> {
        let mut g = self.inner.lock();
        let gr = g.groups.entry(torrent).or_insert(GroupRef { state: GroupState::Active, refs: 0, delete_payload: false });
        if gr.state != GroupState::Active { anyhow::bail!("FT_E_REMOVED: the torrent is being removed"); }
        gr.refs += 1;
        let slot = Slot { torrent, file, fs: Arc::new(tokio::sync::Mutex::new(fs)), reads: HashMap::new(), pending: 0, closing: false };
        let idx = match g.slots.iter().position(|s| s.is_none()) {
            Some(i) => { g.slots[i] = Some(slot); i }
            None => { g.slots.push(Some(slot)); g.gens.push(0); g.slots.len() - 1 }
        };
        Ok(idx as u64 | (g.gens[idx] as u64) << 32)
    }

    /// (torrent, file) of a live stream id (a stale or closed id is refused).
    pub fn target_of(&self, sid: u64) -> Option<(usize, usize)> {
        let (i, generation) = Self::decode(sid);
        let g = self.inner.lock();
        if g.gens.get(i).copied() != Some(generation) { return None; }
        g.slots.get(i).and_then(|s| s.as_ref()).map(|s| (s.torrent, s.file))
    }

    /// Reads up to `buf.len()` bytes at [offset], waiting at most [timeout] for pieces to arrive.
    pub fn read(&self, rt: &tokio::runtime::Runtime, sid: u64, read_id: u64, offset: u64, buf: &mut [u8], timeout: Duration) -> anyhow::Result<ReadOutcome> {
        let (i, generation) = Self::decode(sid);
        let (fs, cancel) = {
            let mut g = self.inner.lock();
            if g.gens.get(i).copied() != Some(generation) { anyhow::bail!("FT_E_NOT_FOUND: no stream {sid}"); }
            let torrent = match g.slots.get(i).and_then(|s| s.as_ref()) { Some(s) => s.torrent, None => anyhow::bail!("FT_E_NOT_FOUND: no stream {sid}") };
            if g.groups.get(&torrent).map(|r| r.state) != Some(GroupState::Active) { return Ok(ReadOutcome::Removed); }
            let s = g.slots[i].as_mut().unwrap();
            if s.closing { return Ok(ReadOutcome::Cancelled); }
            let n = Arc::new(Notify::new());
            s.reads.insert(read_id, n.clone());
            s.pending += 1;
            (s.fs.clone(), n)
        };
        let len = buf.len();
        // The read runs on the engine's runtime (librqbit's stream needs its worker threads).
        let task = rt.spawn(async move {
            tokio::select! {
                biased;
                _ = cancel.notified() => (ReadOutcome::Cancelled, Vec::new()),
                r = tokio::time::timeout(timeout, async {
                    let mut f = fs.lock().await;
                    f.seek(SeekFrom::Start(offset)).await?;
                    let mut v = vec![0u8; len];
                    let n = f.read(&mut v).await?;
                    v.truncate(n);
                    Ok::<_, std::io::Error>(v)
                }) => match r {
                    Err(_) => (ReadOutcome::Timeout, Vec::new()),
                    Ok(Ok(v)) if v.is_empty() => (ReadOutcome::Eof, v),
                    Ok(Ok(v)) => (ReadOutcome::Bytes(v.len()), v),
                    Ok(Err(_)) => (ReadOutcome::Cancelled, Vec::new()),
                },
            }
        });
        let res = rt.block_on(task);
        let (mut outcome, data) = res.unwrap_or((ReadOutcome::Cancelled, Vec::new()));
        {
            let mut g = self.inner.lock();
            if let Some(Some(s)) = g.slots.get_mut(i) {
                s.reads.remove(&read_id);
                s.pending = s.pending.saturating_sub(1);
                if s.closing && outcome != ReadOutcome::Eof { outcome = ReadOutcome::Cancelled; }
            }
            let torrent = g.slots.get(i).and_then(|s| s.as_ref()).map(|s| s.torrent);
            if torrent.and_then(|t| g.groups.get(&t)).map(|r| r.state) == Some(GroupState::Removing) { outcome = ReadOutcome::Removed; }
            // Bytes are copied only while the stream is open and its group active (whoever wins the lock).
            if let ReadOutcome::Bytes(n) = outcome { buf[..n].copy_from_slice(&data[..n]); }
            self.done.notify_all();
        }
        Ok(outcome)
    }

    /// Cancels one read (`read_id`); a read not started or already over is unaffected.
    pub fn cancel_read(&self, sid: u64, read_id: u64) -> anyhow::Result<()> {
        let (i, generation) = Self::decode(sid);
        let g = self.inner.lock();
        if g.gens.get(i).copied() != Some(generation) { anyhow::bail!("FT_E_NOT_FOUND: no stream {sid}"); }
        if let Some(Some(s)) = g.slots.get(i) { if let Some(n) = s.reads.get(&read_id) { n.notify_one(); } }
        Ok(())
    }

    /// Cancels every pending read of a stream.
    pub fn cancel_reads(&self, sid: u64) -> anyhow::Result<()> {
        let (i, generation) = Self::decode(sid);
        let g = self.inner.lock();
        if g.gens.get(i).copied() != Some(generation) { anyhow::bail!("FT_E_NOT_FOUND: no stream {sid}"); }
        if let Some(Some(s)) = g.slots.get(i) { for n in s.reads.values() { n.notify_one(); } }
        Ok(())
    }

    /// Closes a stream: cancels its reads first, waits (bounded) for them to return, then frees it.
    /// Returns the torrent whose group became free of streams while it is being removed (to delete).
    pub fn close(&self, sid: u64, join: Duration) -> anyhow::Result<Option<usize>> {
        let (i, generation) = Self::decode(sid);
        let mut g = self.inner.lock();
        if g.gens.get(i).copied() != Some(generation) { anyhow::bail!("FT_E_NOT_FOUND: no stream {sid}"); }
        if let Some(Some(s)) = g.slots.get_mut(i) { s.closing = true; for n in s.reads.values() { n.notify_one(); } }
        let end = Instant::now() + join;
        while g.slots.get(i).and_then(|s| s.as_ref()).map(|s| s.pending > 0).unwrap_or(false) {
            if self.done.wait_until(&mut g, end).timed_out() { break; }
        }
        let slot = g.slots[i].take();
        g.gens[i] = g.gens[i].wrapping_add(1);
        let torrent = slot.map(|s| s.torrent);
        drop(g); // the FileStream (librqbit's stream registration) is dropped outside the lock
        let mut g = self.inner.lock();
        Ok(torrent.and_then(|t| {
            let gr = g.groups.get_mut(&t)?;
            gr.refs = gr.refs.saturating_sub(1);
            (gr.refs == 0 && gr.state == GroupState::Removing).then_some(t)
        }))
    }

    /// Starts removing [torrent]: refuses new opens and reads, wakes pending reads. Returns true when no
    /// stream holds it any more (the caller deletes it now); otherwise the last close returns it.
    pub fn begin_remove(&self, torrent: usize, delete_payload: bool) -> bool {
        let mut g = self.inner.lock();
        let gr = g.groups.entry(torrent).or_insert(GroupRef { state: GroupState::Active, refs: 0, delete_payload });
        gr.state = GroupState::Removing;
        gr.delete_payload |= delete_payload;
        let free = gr.refs == 0;
        for s in g.slots.iter().flatten().filter(|s| s.torrent == torrent) { for n in s.reads.values() { n.notify_one(); } }
        free
    }

    pub fn delete_payload(&self, torrent: usize) -> bool { self.inner.lock().groups.get(&torrent).map(|g| g.delete_payload).unwrap_or(false) }

    pub fn finish_remove(&self, torrent: usize) { if let Some(g) = self.inner.lock().groups.get_mut(&torrent) { g.state = GroupState::Removed; } }

    pub fn group_state(&self, torrent: usize) -> GroupState { self.inner.lock().groups.get(&torrent).map(|g| g.state).unwrap_or(GroupState::Active) }

    pub fn open_streams(&self, torrent: usize) -> usize { self.inner.lock().groups.get(&torrent).map(|g| g.refs).unwrap_or(0) }
}
