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
}

impl EngineOptions {
    pub fn production(listen_port: Option<u16>, allow_lan: bool) -> Self {
        EngineOptions { dht: true, listen_port, trackers: true, policy: crate::policy::Policy::production(allow_lan) }
    }
}

pub struct Engine {
    rt: Option<tokio::runtime::Runtime>,
    session: Arc<Session>,
    root: Arc<Dir>,
    limit: parking_lot::Mutex<Option<u32>>,
    groups: parking_lot::Mutex<std::collections::HashMap<usize, Group>>,
}

/// What Fidelis knows about one added torrent: its group, selection and validated file paths.
#[derive(Clone)]
pub struct Group { pub group: String, pub selected: Option<Vec<usize>>, pub paths: Vec<Vec<String>>, pub lengths: Vec<u64> }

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
        let root = Arc::new(Dir::open_ambient_dir(payload_root, cap_std::ambient_authority()).context("opening the payload root")?);
        let rt = tokio::runtime::Builder::new_multi_thread().enable_all().worker_threads(2).thread_name("fidelis-torrent").build()?;
        let listen = librqbit::ListenerOptions {
            mode: librqbit::ListenerMode::TcpOnly,
            listen_addr: SocketAddr::from(([127, 0, 0, 1], opts.listen_port.unwrap_or(0))),
            enable_upnp_port_forwarding: false,
            ..Default::default()
        };
        let session = rt.block_on(Session::new_with_opts(payload_root.to_path_buf(), SessionOptions {
            dht: if opts.dht { Some(Default::default()) } else { None },
            persistence: None,
            listen: Some(listen),
            fastresume: false,
            ipv4_only: true,
            disable_trackers: !opts.trackers,
            // Local peer discovery (multicast) only with "Allow LAN peers".
            disable_local_service_discovery: !opts.policy.allow_lan,
            ..Default::default()
        }))?;
        Ok(Self { rt: Some(rt), session, root, limit: parking_lot::Mutex::new(None), groups: Default::default() })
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
        if group.is_empty() || !group.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') { bail!("FT_E_INVALID_ARG: bad group id"); }
        let factory = FidelisStorageFactory::new(self.root.clone(), format!("g-{group}"), selected.clone(), mode);
        let opts = AddTorrentOptions {
            storage_factory: Some(factory.boxed()),
            only_files: selected,
            initial_peers: if peers.is_empty() { None } else { Some(peers) },
            disable_trackers: !TRACKERS.load(std::sync::atomic::Ordering::Relaxed),
            overwrite: true,
            ratelimits: librqbit::limits::LimitsConfig { download_bps: self.limit.lock().and_then(std::num::NonZeroU32::new), upload_bps: None },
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
            self.groups.lock().insert(id, Group { group: group.to_string(), selected: h.only_files(), paths, lengths: s.files.iter().map(|f| f.length).collect() });
        }
        Ok(id)
    }

    fn group(&self, id: usize) -> anyhow::Result<Group> { self.groups.lock().get(&id).cloned().context("FT_E_NOT_FOUND") }

    /// The torrent's files as Fidelis validated them, with the current selection.
    pub fn metadata_json(&self, id: usize) -> anyhow::Result<String> {
        let g = self.group(id)?;
        let files: Vec<_> = g.paths.iter().enumerate().map(|(i, p)| serde_json::json!({
            "index": i, "path": p.join("/"), "length": g.lengths[i],
            "selected": g.selected.as_ref().map(|s| s.contains(&i)).unwrap_or(true),
        })).collect();
        Ok(serde_json::json!({ "group": g.group, "files": files }).to_string())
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
            serde_json::json!({ "group": g.group, "torrent_id": id, "dir_name": format!("g-{}", g.group),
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
        Ok(serde_json::to_string(&h.stats())?)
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

    /// Blocks while it stops every torrent and joins the runtime. Never call on a UI thread.
    pub fn shutdown(&mut self) {
        if let Some(rt) = self.rt.take() {
            rt.block_on(self.session.stop());
            rt.shutdown_timeout(Duration::from_secs(10));
        }
    }
}

impl Drop for Engine { fn drop(&mut self) { self.shutdown(); } }
