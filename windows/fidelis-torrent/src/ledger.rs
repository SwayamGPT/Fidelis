//! The memory ledger (plan step 7, "memory accounting at run time").
//!
//! An **admission-control budget over a ledger**, not a process-memory ceiling:
//! - **charged exactly** while held: metadata (the info dictionary) and the piece-hash table;
//! - **estimated** (librqbit allocates these, not Fidelis): per live peer (buffers and state) and
//!   the in-flight piece buffers of a torrent that is downloading or serving peers.
//!
//! The total is recomputed from the live state every time it is read (no running counters), so it
//! cannot drift: a removed torrent charges nothing, a paused one keeps only metadata and hashes.

pub const BUDGET: u64 = 256 * 1024 * 1024;
/// Per live peer: read buffer, outstanding chunk requests, per-peer state (calibrated in the soak test).
pub const PER_PEER: u64 = 256 * 1024;
/// Piece buffers a downloading torrent may hold at once.
pub const IN_FLIGHT_PIECES: u64 = 16;
/// librqbit's per-torrent state (piece tracking, bitfields, tasks), calibrated in the soak test.
pub const PER_TORRENT: u64 = 1024 * 1024;
/// The session itself (runtime, listener, DHT tables), calibrated in the soak test; charged while it exists.
pub const SESSION_BASE: u64 = 10 * 1024 * 1024;
pub const PEER_LIMIT: usize = 40; // × MAX_ACTIVE = 200 peers in total
pub const MAX_ACTIVE: usize = 5;

#[derive(Debug, Clone, Copy, Default, serde::Serialize)]
pub struct Charge { pub metadata: u64, pub hashes: u64, pub state: u64, pub peers: u64, pub cache: u64 }
impl Charge {
    pub fn total(&self) -> u64 { self.metadata + self.hashes + self.state + self.peers + self.cache }
    pub fn add(self, o: Charge) -> Charge { Charge { metadata: self.metadata + o.metadata, hashes: self.hashes + o.hashes, state: self.state + o.state, peers: self.peers + o.peers, cache: self.cache + o.cache } }
}

/// The fixed part of a torrent, charged while it is loaded (metadata and hashes exactly; state estimated).
pub fn fixed(info_len: u64, pieces: u64) -> Charge { Charge { metadata: info_len, hashes: pieces * 20, state: PER_TORRENT, ..Default::default() } }

/// The worst case one torrent may reach (admission): fixed + every peer slot + in-flight pieces.
pub fn worst_case(info_len: u64, pieces: u64, piece_len: u64) -> u64 {
    fixed(info_len, pieces).total() + PEER_LIMIT as u64 * PER_PEER + pieces.min(IN_FLIGHT_PIECES) * piece_len
}

/// The current charge of one loaded torrent.
pub fn current(info_len: u64, pieces: u64, piece_len: u64, live_peers: u64, active: bool) -> Charge {
    let mut c = fixed(info_len, pieces);
    if active {
        c.peers = live_peers * PER_PEER;
        if live_peers > 0 { c.cache = pieces.min(IN_FLIGHT_PIECES) * piece_len; }
    }
    c
}
