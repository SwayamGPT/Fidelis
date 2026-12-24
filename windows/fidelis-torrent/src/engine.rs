//! One librqbit session per process, owned by Fidelis. Torrents are added with Fidelis' storage and
//! a per-torrent group directory; metadata is checked against Fidelis' budget before librqbit parses it.

use crate::bencode::{check_info, check_torrent, Budget};
use crate::paths;
use crate::storage::{FidelisStorageFactory, Mode};
use anyhow::{bail, Context};
use cap_std::fs::Dir;
use librqbit::{AddTorrent, AddTorrentOptions, AddTorrentResponse, Session, SessionOptions};
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

pub struct EngineOptions {
    pub dht: bool,
    pub listen_port: Option<u16>,
    /// Trackers on (production) or off (isolated tests).
    pub trackers: bool,
    pub policy: crate::policy::Policy,
    /**
     * Where the DHT keeps its routing table (`dht.json`). Always an explicit path: librqbit's
     * default asks the OS for a desktop "project directory", which Android does not have (the
     * session then failed to start). None: the DHT keeps nothing between runs.
     */
    pub state_dir: Option<std::path::PathBuf>,
}

/// Stream groups (C8) are the groups whose name starts with this; only they are in `stream-groups.json`
/// and only they are cleaned at start. Library groups are never touched by it.
pub const STREAM_GROUP_PREFIX: &str = "s-";

/// The DHT's settings: its state file is always an explicit path in Fidelis' state folder (or none),
/// never librqbit's default, which asks the OS for a desktop "project directory" (absent on Android).
pub fn dht_config(state_dir: Option<&std::path::Path>) -> librqbit::DhtSessionConfig {
    librqbit::DhtSessionConfig {
        persistence: state_dir.map(|d| librqbit::dht::DhtPersistenceConfig { config_filename: Some(d.join("dht.json")), ..Default::default() }),
        ..Default::default()
    }
}

impl EngineOptions {
    pub fn production(listen_port: Option<u16>, allow_lan: bool) -> Self {
        EngineOptions { dht: true, listen_port, trackers: true, policy: crate::policy::Policy::production(allow_lan), state_dir: None }
    }
}

pub struct Engine {
    rt: Option<tokio::runtime::Runtime>,
    session: Arc<Session>,
    root: Arc<Dir>,
    limit: parking_lot::Mutex<Option<u32>>,
    root_path: std::path::PathBuf,
    groups: parking_lot::Mutex<std::collections::HashMap<usize, Group>>,
    streams: crate::stream::Streams,
}

/// What Fidelis knows about one added torrent: its group, selection and validated file paths.
#[derive(Clone)]
pub struct Group {
    pub group: String, pub selected: Option<Vec<usize>>, pub paths: Vec<Vec<String>>, pub lengths: Vec<u64>,
    pub info_len: u64, pub pieces: u64, pub piece_len: u64,
    /// Waiting for an active slot or memory (added paused; started by the scheduler).
    pub queued: bool,
}

/// The validator librqbit calls (FIDELIS PATCH) with raw, hash-verified peer metadata before decoding it.
fn validate_peer_metadata(raw: &[u8]) -> anyhow::Result<()> {
    let s = check_info(raw, Budget::default()).map_err(|e| anyhow::anyhow!("FT_E_BAD_TORRENT: {e}"))?;
    paths::validate(&s.files).map_err(|e| anyhow::anyhow!("FT_E_UNSAFE_PATH: {e}"))?;
    METADATA_CHECKS.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    Ok(())
}

static TRACKERS: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(true);
fn self_trackers(on: bool) { TRACKERS.store(on, std::sync::atomic::Ordering::Relaxed); }

/// How many peer metadata blobs passed through Fidelis' validator (observable by tests).
pub static METADATA_CHECKS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

impl Engine {
    pub fn new(payload_root: &Path, opts: EngineOptions) -> anyhow::Result<Self> {
        librqbit::MAX_METADATA_SIZE.store(Budget::default().info_bytes as u32, std::sync::atomic::Ordering::Relaxed);
        let _ = librqbit::METADATA_VALIDATOR.set(validate_peer_metadata);
        crate::policy::install(opts.policy);
        self_trackers(opts.trackers);
        std::fs::create_dir_all(payload_root)?;
        // Owner-only (0700; on Windows a protected DACL for the user, SYSTEM and Administrators).
        crate::acl::protect_dir(payload_root).context("protecting the payload root")?;
        let root = Arc::new(Dir::open_ambient_dir(payload_root, cap_std::ambient_authority()).context("opening the payload root")?);
        let rt = tokio::runtime::Builder::new_multi_thread().enable_all().worker_threads(2).thread_name("fidelis-torrent").build()?;
        let listen = librqbit::ListenerOptions {
            mode: librqbit::ListenerMode::TcpOnly,
            // Tests listen on loopback only; production accepts peers on every IPv4 interface
            // (each incoming connection still passes the address policy before its handshake).
            listen_addr: SocketAddr::from((if opts.policy.loopback_only() { [127, 0, 0, 1] } else { [0, 0, 0, 0] }, opts.listen_port.unwrap_or(0))),
            enable_upnp_port_forwarding: false,
            ..Default::default()
        };
        let session = rt.block_on(Session::new_with_opts(payload_root.to_path_buf(), SessionOptions {
            dht: if opts.dht { Some(dht_config(opts.state_dir.as_deref())) } else { None },
            persistence: None,
            listen: Some(listen),
            fastresume: false,
            ipv4_only: true,
            disable_trackers: !opts.trackers,
            // Local peer discovery (multicast) only with "Allow LAN peers".
            disable_local_service_discovery: !opts.policy.allow_lan,
            peer_limit: Some(crate::ledger::PEER_LIMIT),
            connect: Some(librqbit::ConnectionOptions {
                peer_opts: Some(librqbit::PeerConnectionOptions { connect_timeout: Some(Duration::from_secs(15)), ..Default::default() }),
                ..Default::default()
            }),
            ..Default::default()
        }))?;
        let e = Self { rt: Some(rt), session, root, limit: parking_lot::Mutex::new(None), root_path: payload_root.to_path_buf(), groups: Default::default(),
            streams: Default::default() };
        e.clean_by_manifest();
        Ok(e)
    }

    pub fn listen_addr(&self) -> Option<SocketAddr> { self.session.listen_addr() }
    pub fn root(&self) -> &Arc<Dir> { &self.root }

    fn rt(&self) -> &tokio::runtime::Runtime { self.rt.as_ref().expect("shut down") }

    /// Adds a `.torrent` for group [group]: Fidelis' budget check runs on the raw bytes first.
    pub fn add_torrent(&self, group: &str, bytes: &[u8], selected: Option<Vec<usize>>, mode: Mode, peers: Vec<SocketAddr>) -> anyhow::Result<usize> {
        self.add_torrent_limited(group, bytes, selected, mode, peers, None)
    }

    /// As [add_torrent], with a download rate limit in bytes per second.
    pub fn add_torrent_limited(&self, group: &str, bytes: &[u8], selected: Option<Vec<usize>>, mode: Mode, peers: Vec<SocketAddr>, download_bps: Option<u32>) -> anyhow::Result<usize> {
        let s = check_torrent(bytes, Budget::default()).map_err(|e| anyhow::anyhow!("FT_E_BAD_TORRENT: {e}"))?;
        paths::validate(&s.files).map_err(|e| anyhow::anyhow!("FT_E_UNSAFE_PATH: {e}"))?;
        *self.limit.lock() = download_bps;
        self.add(group, AddTorrent::TorrentFileBytes(bytes.to_vec().into()), selected, mode, peers)
    }

    /// Adds a magnet: the metadata arrives from peers and passes the patched validator before decoding.
    pub fn add_magnet(&self, group: &str, magnet: &str, selected: Option<Vec<usize>>, peers: Vec<SocketAddr>) -> anyhow::Result<usize> {
        self.add(group, AddTorrent::Url(magnet.to_string().into()), selected, Mode::New, peers)
    }

    fn add(&self, group: &str, add: AddTorrent<'static>, selected: Option<Vec<usize>>, mode: Mode, peers: Vec<SocketAddr>) -> anyhow::Result<usize> {
        // Admission: a .torrent's own worst case is known before adding; over the whole budget → refused.
        let mut queue = false;
        if let AddTorrent::TorrentFileBytes(b) = &add {
            let s = check_torrent(b, Budget::default()).map_err(|e| anyhow::anyhow!("FT_E_BAD_TORRENT: {e}"))?;
            let need = crate::ledger::worst_case(s.info_span.len() as u64, s.pieces, s.piece_length);
            if need > crate::ledger::BUDGET { bail!("FT_E_RESOURCE: this torrent needs more memory than Fidelis allows ({} MiB)", need >> 20); }
            let (active, total) = self.load();
            queue = active >= crate::ledger::MAX_ACTIVE || crate::ledger::SESSION_BASE + total + need > crate::ledger::BUDGET;
        }
        if group.is_empty() || !group.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') { bail!("FT_E_INVALID_ARG: bad group id"); }
        let factory = FidelisStorageFactory::new(self.root.clone(), format!("g-{group}"), selected.clone(), mode).with_root_path(self.root_path.clone());
        let opts = AddTorrentOptions {
            storage_factory: Some(factory.boxed()),
            only_files: selected,
            initial_peers: if peers.is_empty() { None } else { Some(peers) },
            disable_trackers: !TRACKERS.load(std::sync::atomic::Ordering::Relaxed),
            overwrite: true,
            ratelimits: librqbit::limits::LimitsConfig { download_bps: self.limit.lock().and_then(std::num::NonZeroU32::new), upload_bps: None },
            paused: queue,
            ..Default::default()
        };
        let resp = self.rt().block_on(async { tokio::time::timeout(Duration::from_secs(60), self.session.add_torrent(add, Some(opts))).await })
            .context("timed out adding the torrent")??;
        let id = match resp {
            AddTorrentResponse::Added(id, _) | AddTorrentResponse::AlreadyManaged(id, _) => id,
            AddTorrentResponse::ListOnly(_) => bail!("unexpected list-only response"),
        };
        // Record the group with the paths Fidelis validated (from the raw info bytes).
        let h = self.session.get(id.into()).context("torrent vanished")?;
        if let Some(m) = h.metadata.load_full() {
            let s = check_info(&m.info_bytes, Budget::default()).map_err(|e| anyhow::anyhow!("FT_E_BAD_TORRENT: {e}"))?;
            let paths = paths::validate(&s.files).map_err(|e| anyhow::anyhow!("FT_E_UNSAFE_PATH: {e}"))?;
            self.groups.lock().insert(id, Group { group: group.to_string(), selected: h.only_files(), paths, lengths: s.files.iter().map(|f| f.length).collect(),
                info_len: m.info_bytes.len() as u64, pieces: s.pieces, piece_len: s.piece_length, queued: queue });
            self.write_manifest();
            // A magnet's size is known only now: over the whole budget → paused with the reason.
            let need = crate::ledger::worst_case(m.info_bytes.len() as u64, s.pieces, s.piece_length);
            if need > crate::ledger::BUDGET {
                let _ = self.rt().block_on(self.session.pause(&h));
                self.groups.lock().get_mut(&id).map(|g| g.queued = false);
                bail!("FT_E_RESOURCE: this torrent needs more memory than Fidelis allows ({} MiB); it is paused", need >> 20);
            }
        }
        Ok(id)
    }

    /// (active torrents, current ledger total). Active = loaded and not paused.
    fn load(&self) -> (usize, u64) {
        let groups = self.groups.lock().clone();
        let mut active = 0; let mut total = 0;
        for (id, g) in groups {
            let Some(h) = self.session.get(id.into()) else { continue };
            let on = !h.is_paused();
            if on { active += 1; }
            total += self.charge_of(&h, &g, on).total();
        }
        (active, total)
    }

    fn charge_of(&self, h: &std::sync::Arc<librqbit::ManagedTorrent>, g: &Group, active: bool) -> crate::ledger::Charge {
        let peers = h.live().map(|l| l.stats_snapshot().peer_stats.live as u64).unwrap_or(0);
        crate::ledger::current(g.info_len, g.pieces, g.piece_len, peers, active)
    }

    /// The ledger, by category and in total (also in every status).
    pub fn memory(&self) -> crate::ledger::Charge {
        let groups = self.groups.lock().clone();
        groups.iter().filter_map(|(id, g)| self.session.get((*id).into()).map(|h| self.charge_of(&h, g, !h.is_paused())))
            .fold(crate::ledger::Charge::default(), |a, c| a.add(c))
    }

    /// Starts queued torrents, oldest first, while a slot and memory are free.
    pub fn schedule(&self) {
        let queued: Vec<usize> = { let mut v: Vec<_> = self.groups.lock().iter().filter(|(_, g)| g.queued).map(|(id, _)| *id).collect(); v.sort(); v };
        for id in queued {
            let (active, total) = self.load();
            let Some(g) = self.groups.lock().get(&id).cloned() else { continue };
            let need = crate::ledger::worst_case(g.info_len, g.pieces, g.piece_len);
            if active >= crate::ledger::MAX_ACTIVE || crate::ledger::SESSION_BASE + total + need > crate::ledger::BUDGET { break; }
            if let Some(h) = self.session.get(id.into()) { if self.rt().block_on(self.session.unpause(&h)).is_ok() { if let Some(x) = self.groups.lock().get_mut(&id) { x.queued = false; } } }
        }
    }

    fn group(&self, id: usize) -> anyhow::Result<Group> { self.groups.lock().get(&id).cloned().context("FT_E_NOT_FOUND") }

    /// The torrent's files as Fidelis validated them, with the current selection.
    pub fn metadata_json(&self, id: usize) -> anyhow::Result<String> {
        let g = self.group(id)?;
        let files: Vec<_> = g.paths.iter().enumerate().map(|(i, p)| serde_json::json!({
            "index": i, "path": p.join("/"), "length": g.lengths[i],
            "selected": g.selected.as_ref().map(|s| s.contains(&i)).unwrap_or(true),
        })).collect();
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        let m = h.metadata.load_full().context("no metadata yet")?;
        let torrent = if m.torrent_bytes.is_empty() { [b"d4:info".as_slice(), &m.info_bytes, b"e"].concat() } else { m.torrent_bytes.to_vec() };
        Ok(serde_json::json!({ "group": g.group, "info_hash": h.info_hash().as_string(), "name": h.name(),
            "torrent_b64": base64(&torrent), "files": files }).to_string())
    }

    /// Changes the selection: the torrent is re-added (resume) so newly selected files get their
    /// real path; bytes kept only in `parts/` are fetched again where needed.
    pub fn select_files(&self, id: usize, selected: Vec<usize>) -> anyhow::Result<usize> {
        let g = self.group(id)?;
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        let m = h.metadata.load_full().context("no metadata yet")?;
        let torrent = if m.torrent_bytes.is_empty() { [b"d4:info".as_slice(), &m.info_bytes, b"e"].concat() } else { m.torrent_bytes.to_vec() };
        self.rt().block_on(self.session.delete(id.into(), false))?;
        self.groups.lock().remove(&id);
        self.add_torrent(&g.group, &torrent, Some(selected), Mode::Resume, vec![])
    }

    /// Adds a known peer to a running torrent; the network policy still decides.
    pub fn add_peer(&self, id: usize, addr: SocketAddr) -> anyhow::Result<()> {
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        // A freshly added torrent checks its pieces first; wait (bounded) until it is live.
        let end = std::time::Instant::now() + Duration::from_secs(10);
        let live = loop {
            if let Some(l) = h.live() { break l; }
            if h.is_paused() || std::time::Instant::now() > end { bail!("the torrent is not running"); }
            std::thread::sleep(Duration::from_millis(50));
        };
        live.add_peer_if_not_seen(addr)?;
        Ok(())
    }

    pub fn pause(&self, id: usize) -> anyhow::Result<()> {
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        if !h.is_paused() { self.rt().block_on(self.session.pause(&h))?; }
        Ok(())
    }

    pub fn resume(&self, id: usize) -> anyhow::Result<()> {
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        if h.is_paused() { self.rt().block_on(self.session.unpause(&h))?; }
        Ok(())
    }

    /// Seeding off = paused once complete; on = running. (On Android, seeding only while Fidelis is open.)
    pub fn set_seeding(&self, id: usize, on: bool) -> anyhow::Result<()> { if on { self.resume(id) } else { self.pause(id) } }

    /// Session-wide limits in bytes per second (0 = unlimited).
    pub fn set_limits(&self, down_bps: u32, up_bps: u32) {
        self.session.ratelimits.set_download_bps(std::num::NonZeroU32::new(down_bps));
        self.session.ratelimits.set_upload_bps(std::num::NonZeroU32::new(up_bps));
    }

    pub fn list_groups_json(&self) -> String {
        let groups = self.groups.lock().clone();
        let list: Vec<_> = groups.iter().map(|(id, g)| {
            let h = self.session.get((*id).into());
            serde_json::json!({ "group": g.group, "torrent_id": id + 1 /* the ABI id */, "dir_name": format!("g-{}", g.group),
                "info_hash": h.as_ref().map(|h| h.info_hash().as_string()), "state": h.as_ref().map(|h| if h.is_paused() { "paused" } else { "live" }).unwrap_or("missing") })
        }).collect();
        serde_json::Value::Array(list).to_string()
    }

    /// A new, independent, read-only handle of a **completed** selected file, opened through the
    /// group's directory handle (no-follow, regular file, one link). The caller owns it.
    pub fn open_file(&self, id: usize, index: usize) -> anyhow::Result<std::fs::File> {
        let g = self.group(id)?;
        if index >= g.paths.len() { bail!("FT_E_INVALID_ARG: no file {index}"); }
        if !g.selected.as_ref().map(|s| s.contains(&index)).unwrap_or(true) { bail!("FT_E_NOT_COMPLETE: file {index} is not selected"); }
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        let done = h.stats().file_progress.get(index).copied().unwrap_or(0) == g.lengths[index];
        if !done { bail!("FT_E_NOT_COMPLETE: file {index} is not complete"); }
        crate::storage::open_existing_readonly(&self.root, &format!("g-{}", g.group), &g.paths[index])
    }

    pub fn wait_completed(&self, id: usize, timeout: Duration) -> anyhow::Result<()> {
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        self.rt().block_on(async { tokio::time::timeout(timeout, h.wait_until_completed()).await }).context("timed out")??;
        Ok(())
    }

    pub fn status_json(&self, id: usize) -> anyhow::Result<String> {
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        let st = h.stats();
        let v = serde_json::to_value(&st)?;
        let lengths = self.groups.lock().get(&id).map(|g| g.lengths.clone()).unwrap_or_default();
        // A stable subset for Fidelis (librqbit's own fields kept for diagnostics).
        Ok(serde_json::json!({
            "state": v.get("state").cloned().unwrap_or_default(),
            "paused": h.is_paused(),
            "finished": st.finished,
            "error": st.error,
            "progress_bytes": st.progress_bytes,
            "uploaded_bytes": st.uploaded_bytes,
            "total_bytes": st.total_bytes,
            "file_progress": st.file_progress,
            "file_lengths": lengths,
            "down_bps": st.live.as_ref().map(|l| (l.download_speed.mbps * 1_000_000.0 / 8.0) as u64),
            "up_bps": st.live.as_ref().map(|l| (l.upload_speed.mbps * 1_000_000.0 / 8.0) as u64),
            "peers": v.pointer("/live/snapshot/peer_stats/live").cloned(),
            "queued": self.groups.lock().get(&id).map(|g| g.queued).unwrap_or(false),
            "memory": self.memory(),
            "engine_memory": crate::ledger::SESSION_BASE + self.memory().total(),
        }).to_string())
    }

    /// Changes "Allow LAN peers". Turning it off drops every connection the new policy refuses
    /// (each torrent is paused and resumed; reconnections go through the policy again).
    pub fn set_lan(&self, on: bool) -> anyhow::Result<()> {
        crate::policy::set_lan(on);
        self.reapply_policy()
    }

    /// Drops and re-establishes every torrent's connections under the current policy.
    pub fn reapply_policy(&self) -> anyhow::Result<()> {
        let handles: Vec<_> = self.session.with_torrents(|it| it.map(|(_, h)| h.clone()).collect());
        for h in handles {
            if h.is_paused() { continue; }
            self.rt().block_on(self.session.pause(&h))?;
            self.rt().block_on(self.session.unpause(&h))?;
        }
        Ok(())
    }

    /// Removes a torrent; with [delete_payload] its private group directory is removed too
    /// (through the root handle; links inside are removed, never followed).
    pub fn remove(&self, id: usize, delete_payload: bool) -> anyhow::Result<()> {
        let g = self.groups.lock().remove(&id);
        self.rt().block_on(self.session.delete(id.into(), false))?;
        if delete_payload { if let Some(g) = g { let _ = self.root.remove_dir_all(format!("g-{}", g.group)); } }
        Ok(())
    }

    // ---- streaming (C8) ---------------------------------------------------------------------------

    /// Opens a stream of file [file] of torrent [id] (its pieces around the read position come first).
    pub fn stream_open(&self, id: usize, file: usize) -> anyhow::Result<u64> {
        if self.streams.group_state(id) != crate::stream::GroupState::Active { bail!("FT_E_REMOVED: the torrent is being removed"); }
        let h = self.session.get(id.into()).context("FT_E_NOT_FOUND")?;
        let fs = self.rt().block_on(async { tokio::time::timeout(Duration::from_secs(60), h.clone().stream(file)).await })
            .context("FT_E_RESOURCE: timed out opening the stream")??;
        self.streams.insert(id, file, fs)
    }

    pub fn stream_read(&self, sid: u64, read_id: u64, offset: u64, buf: &mut [u8], timeout: Duration) -> anyhow::Result<crate::stream::ReadOutcome> {
        self.streams.read(self.rt(), sid, read_id, offset, buf, timeout)
    }

    pub fn stream_cancel_read(&self, sid: u64, read_id: u64) -> anyhow::Result<()> { self.streams.cancel_read(sid, read_id) }
    pub fn stream_cancel_reads(&self, sid: u64) -> anyhow::Result<()> { self.streams.cancel_reads(sid) }

    /// Closes a stream (its reads are cancelled first); a group being removed is deleted with its last stream.
    pub fn stream_close(&self, sid: u64) -> anyhow::Result<()> {
        if let Some(t) = self.streams.close(sid, Duration::from_secs(5))? { self.finish_group_removal(t)?; }
        Ok(())
    }

    /// The stream's file status (see [file_status_json]).
    pub fn stream_status_json(&self, sid: u64) -> anyhow::Result<String> {
        let (t, file) = self.streams.target_of(sid).context("FT_E_NOT_FOUND: no such stream")?;
        self.file_status_json(t, file)
    }

    /// A file's verified byte ranges (hash-verified pieces only), its length, and the group state; no
    /// stream needed (opening one would steer piece priority).
    pub fn file_status_json(&self, t: usize, file: usize) -> anyhow::Result<String> {
        let h = self.session.get(t.into()).context("FT_E_NOT_FOUND")?;
        let ranges = h.file_have_ranges(file)?;
        let len = self.groups.lock().get(&t).and_then(|g| g.lengths.get(file).copied()).unwrap_or(0);
        let state = match self.streams.group_state(t) { crate::stream::GroupState::Active => "active", crate::stream::GroupState::Removing => "removing", crate::stream::GroupState::Removed => "removed" };
        Ok(serde_json::json!({ "file_len": len, "have": ranges.iter().map(|(a, b)| [a, b]).collect::<Vec<_>>(),
            "finished": ranges.len() == 1 && ranges[0] == (0, len), "state": state }).to_string())
    }

    /// Removes a stream group (C8): seeding stops now, new opens and reads are refused, pending reads are
    /// woken; the payload is deleted when the last stream closes (now, if none is open).
    pub fn group_remove(&self, id: usize, delete_payload: bool) -> anyhow::Result<()> {
        let _ = self.pause(id);
        let free = self.streams.begin_remove(id, delete_payload);
        self.write_manifest();
        if free { self.finish_group_removal(id)?; }
        Ok(())
    }

    pub fn group_state(&self, id: usize) -> crate::stream::GroupState { self.streams.group_state(id) }

    fn finish_group_removal(&self, id: usize) -> anyhow::Result<()> {
        let del = self.streams.delete_payload(id);
        if self.session.get(id.into()).is_some() { self.remove(id, del)?; }
        self.streams.finish_remove(id);
        self.write_manifest();
        Ok(())
    }

    /// `stream-groups.json`: every stream group and whether it is being removed (temp + rename).
    fn write_manifest(&self) {
        let groups = self.groups.lock().clone();
        let list: Vec<_> = groups.iter().filter(|(_, g)| g.group.starts_with(STREAM_GROUP_PREFIX)).map(|(id, g)| serde_json::json!({ "group": g.group,
            "removing": self.streams.group_state(*id) != crate::stream::GroupState::Active })).collect();
        let body = serde_json::json!({ "groups": list }).to_string();
        let tmp = self.root_path.join("stream-groups.json.tmp");
        if std::fs::write(&tmp, body.as_bytes()).is_ok() {
            if let Ok(f) = std::fs::File::open(&tmp) { let _ = f.sync_all(); }
            let _ = std::fs::rename(&tmp, self.root_path.join("stream-groups.json"));
        }
    }

    /// At start: delete stream-group directories not in the manifest, or that were being removed. Library
    /// groups (any other name) are never touched.
    fn clean_by_manifest(&self) {
        let keep: std::collections::HashSet<String> = std::fs::read(self.root_path.join("stream-groups.json")).ok()
            .and_then(|b| serde_json::from_slice::<serde_json::Value>(&b).ok())
            .and_then(|v| v.get("groups").and_then(|g| g.as_array()).cloned())
            .map(|a| a.iter().filter(|g| !g.get("removing").and_then(|r| r.as_bool()).unwrap_or(true))
                .filter_map(|g| g.get("group").and_then(|n| n.as_str()).map(|n| format!("g-{n}"))).collect())
            .unwrap_or_default();
        if let Ok(rd) = std::fs::read_dir(&self.root_path) {
            for e in rd.flatten() {
                let n = e.file_name().to_string_lossy().to_string();
                if n.starts_with(&format!("g-{STREAM_GROUP_PREFIX}")) && !keep.contains(&n) { let _ = self.root.remove_dir_all(&n); }
            }
        }
    }

    /// Blocks while it stops every torrent and joins the runtime. Never call on a UI thread.
    pub fn shutdown(&mut self) {
        if let Some(rt) = self.rt.take() {
            rt.block_on(self.session.stop());
            rt.shutdown_timeout(Duration::from_secs(10));
        }
    }
}

impl Drop for Engine { fn drop(&mut self) { self.shutdown(); } }

/// Standard base64 (RFC 4648, padded), for the metadata JSON.
pub fn base64(b: &[u8]) -> String {
    const A: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut o = String::with_capacity(b.len().div_ceil(3) * 4);
    for c in b.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        o.push(A[(n >> 18) as usize & 63] as char);
        o.push(A[(n >> 12) as usize & 63] as char);
        o.push(if c.len() > 1 { A[(n >> 6) as usize & 63] as char } else { '=' });
        o.push(if c.len() > 2 { A[n as usize & 63] as char } else { '=' });
    }
    o
}
