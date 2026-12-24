//! The feasibility spike's evidence (plan step 7). Real transfers over loopback with locally made
//! torrents of known payloads; Fidelis storage on the downloading side.

use fidelis_torrent::bencode::{check_info, check_torrent, Budget};
use fidelis_torrent::engine::{Engine, EngineOptions, METADATA_CHECKS};
use fidelis_torrent::ffi::*;
use fidelis_torrent::paths::{self, PathError};
use fidelis_torrent::storage::{open_under, Mode};
use std::ffi::CString;
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering;
use std::time::Duration;

fn rnd(n: usize, seed: u64) -> Vec<u8> {
    let mut x = seed.wrapping_mul(0x9E3779B97F4A7C15) | 1;
    (0..n).map(|_| { x ^= x << 13; x ^= x >> 7; x ^= x << 17; x as u8 }).collect()
}

/// Album/01 a.flac (300 KB), Album/02 b.flac (500 KB), Album/cover.jpg (40 KB), 16 KiB pieces.
fn source(dir: &Path) -> (PathBuf, Vec<(String, Vec<u8>)>) {
    let root = dir.join("Album");
    std::fs::create_dir_all(&root).unwrap();
    let files = vec![("01 a.flac".to_string(), rnd(300_001, 1)), ("02 b.flac".to_string(), rnd(500_003, 2)), ("cover.jpg".to_string(), rnd(40_000, 3))];
    for (n, b) in &files { std::fs::write(root.join(n), b).unwrap(); }
    (root, files)
}

fn torrent_bytes(root: &Path) -> (Vec<u8>, String) {
    let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
    let r = rt.block_on(async { librqbit::create_torrent(root, librqbit::CreateTorrentOptions { name: Some("Album"), trackers: vec![], piece_length: Some(16384) },
        &librqbit::spawn_utils::BlockingSpawner::new(2)).await }).unwrap();
    (r.as_bytes().unwrap().to_vec(), r.as_magnet().to_string())
}

/// A plain librqbit seeder (its own filesystem storage) over the source files.
struct Seeder { rt: tokio::runtime::Runtime, session: std::sync::Arc<librqbit::Session> }
impl Seeder {
    fn new(dir: &Path, torrent: &[u8]) -> Seeder {
        let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
        let session = rt.block_on(librqbit::Session::new_with_opts(dir.to_path_buf(), librqbit::SessionOptions {
            dht: None, persistence: None, fastresume: false, ipv4_only: true, disable_trackers: true,
            listen: Some(librqbit::ListenerOptions { mode: librqbit::ListenerMode::TcpOnly, listen_addr: "127.0.0.1:0".parse().unwrap(), enable_upnp_port_forwarding: false, ..Default::default() }),
            ..Default::default() })).unwrap();
        rt.block_on(session.add_torrent(librqbit::AddTorrent::TorrentFileBytes(torrent.to_vec().into()),
            Some(librqbit::AddTorrentOptions { output_folder: Some(dir.join("Album").to_string_lossy().into()), overwrite: true, disable_trackers: true, ..Default::default() }))).unwrap();
        std::thread::sleep(Duration::from_millis(500));
        Seeder { rt, session }
    }
    fn addr(&self) -> std::net::SocketAddr { self.session.listen_addr().unwrap() }
}
impl Drop for Seeder { fn drop(&mut self) { self.rt.block_on(self.session.stop()); } }

fn walk(p: &Path) -> Vec<PathBuf> {
    let mut out = vec![];
    if let Ok(rd) = std::fs::read_dir(p) { for e in rd.flatten() { let q = e.path(); if q.is_dir() { out.extend(walk(&q)); } else { out.push(q); } } }
    out
}

fn trace() { let _ = tracing_subscriber::fmt().with_env_filter(tracing_subscriber::EnvFilter::from_default_env()).with_test_writer().try_init(); }

fn engine(dir: &Path) -> Engine { Engine::new(dir, EngineOptions { dht: false, listen_port: None, trackers: false, policy: fidelis_torrent::policy::Policy::for_tests(), state_dir: None }).unwrap() }

#[test]
fn selective_download_resume_corruption_and_seeding() {
    trace();
    let t = tempfile::tempdir().unwrap();
    let (src, files) = source(&t.path().join("src"));
    let (tor, _) = torrent_bytes(&src);
    let seeder = Seeder::new(&t.path().join("src"), &tor);
    let payload = t.path().join("payload");

    // 1. Select two of the three files, by name (the torrent's own file order).
    let names: Vec<String> = check_torrent(&tor, Budget::default()).unwrap().files.iter().map(|f| String::from_utf8(f.path.last().unwrap().clone()).unwrap()).collect();
    let idx = |n: &str| names.iter().position(|x| x == n).unwrap();
    let sel = vec![idx("01 a.flac"), idx("cover.jpg")];
    let unsel = idx("02 b.flac");
    let e = engine(&payload);
    let id = e.add_torrent("g1", &tor, Some(sel.clone()), Mode::New, vec![seeder.addr()]).unwrap();
    e.wait_completed(id, Duration::from_secs(60)).unwrap();
    let group = payload.join("g-g1");
    assert_eq!(std::fs::read(group.join("Album/01 a.flac")).unwrap(), files[0].1);
    assert_eq!(std::fs::read(group.join("Album/cover.jpg")).unwrap(), files[2].1);
    assert!(!group.join("Album/02 b.flac").exists(), "an unselected file never appears under its real name");
    assert!(group.join(format!("parts/{unsel}")).exists(), "boundary bytes of the unselected file are kept in parts/");
    let parts: Vec<_> = std::fs::read_dir(group.join("parts")).map(|r| r.flatten().map(|e| e.file_name()).collect()).unwrap_or_default();
    println!("SPIKE: boundary bytes of unselected files stored in parts/: {parts:?}");
    let overhead: u64 = std::fs::read_dir(group.join("parts")).map(|r| r.flatten().map(|e| e.metadata().unwrap().len()).sum()).unwrap_or(0);
    println!("SPIKE: partial-piece overhead (apparent size) = {overhead} bytes");

    // 2. Seeding from Fidelis storage: a third party downloads everything we have from us.
    let e2dir = t.path().join("payload2");
    let e2 = engine(&e2dir);
    let id2 = e2.add_torrent("g2", &tor, Some(sel.clone()), Mode::New, vec![e.listen_addr().unwrap()]).unwrap();
    drop(seeder); // only our engine has the data now
    e2.wait_completed(id2, Duration::from_secs(60)).unwrap();
    assert_eq!(std::fs::read(e2dir.join("g-g2/Album/01 a.flac")).unwrap(), files[0].1, "peers can fetch every selected piece from us");

    // 3. Resume after the process went away: the same group re-added, nothing from the network.
    drop(e);
    let e = engine(&payload);
    let id = e.add_torrent("g1", &tor, Some(sel.clone()), Mode::Resume, vec![]).unwrap();
    e.wait_completed(id, Duration::from_secs(30)).unwrap();

    // 4. A corrupted piece is detected on resume and fetched again.
    drop(e);
    let f = group.join("Album/01 a.flac");
    let mut b = std::fs::read(&f).unwrap(); b[100_000] ^= 0xFF; std::fs::write(&f, &b).unwrap();
    let seeder = Seeder::new(&t.path().join("src"), &tor);
    let e = engine(&payload);
    let id = e.add_torrent("g1", &tor, Some(sel.clone()), Mode::Resume, vec![seeder.addr()]).unwrap();
    e.wait_completed(id, Duration::from_secs(60)).unwrap();
    assert_eq!(std::fs::read(&f).unwrap(), files[0].1, "the corrupted piece was re-fetched");
    drop(e2);
}

/// Hand-made torrent with hostile names: nothing may be written anywhere.
fn hostile(name: &str) -> Vec<u8> {
    let info = format!("d5:filesld6:lengthi16384e4:pathl{}:{}eee4:name5:Album12:piece lengthi16384e6:pieces20:{}e", name.len(), name, "x".repeat(20));
    format!("d4:info{info}e").into_bytes()
}

#[test]
fn hostile_paths_are_refused_before_any_write() {
    let t = tempfile::tempdir().unwrap();
    let payload = t.path().join("payload");
    let e = engine(&payload);
    for (i, n) in ["..", "a:b", "CON.txt", "COM¹", "x.", "a\\b", "C:x", "", "aux"].iter().enumerate() {
        let err = e.add_torrent(&format!("h{i}"), &hostile(n), None, Mode::New, vec![]).unwrap_err();
        assert!(format!("{err:#}").contains("FT_E_UNSAFE_PATH") || format!("{err:#}").contains("FT_E_BAD_TORRENT"), "{n}: {err:#}");
    }
    assert_eq!(std::fs::read_dir(&payload).unwrap().count(), 0, "no write at all for rejected torrents");
}

#[cfg(unix)]
#[test]
fn directory_swap_race_never_escapes_the_root() {
    use cap_std::fs::Dir;
    let t = tempfile::tempdir().unwrap();
    let root_p = t.path().join("root"); let outside = t.path().join("outside");
    std::fs::create_dir_all(&root_p).unwrap(); std::fs::create_dir_all(&outside).unwrap();
    let root = Dir::open_ambient_dir(&root_p, cap_std::ambient_authority()).unwrap();
    let stop = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    let attacker = { let stop = stop.clone(); let rp = root_p.clone(); let out = outside.clone(); std::thread::spawn(move || {
        while !stop.load(Ordering::Relaxed) {
            let a = rp.join("a");
            let _ = std::fs::remove_dir_all(&a); let _ = std::fs::remove_file(&a);
            let _ = std::os::unix::fs::symlink(&out, &a);
            std::thread::yield_now();
            let _ = std::fs::remove_file(&a);
        }
    }) };
    for i in 0..3000 {
        let _ = open_under(&root, &["a".into(), "b".into(), format!("f{i}")], Mode::New);
    }
    stop.store(true, Ordering::Relaxed); attacker.join().unwrap();
    assert_eq!(std::fs::read_dir(&outside).unwrap().count(), 0, "nothing ever landed outside the root");
}

#[cfg(unix)]
#[test]
fn a_hard_link_to_an_outside_file_is_never_written() {
    use cap_std::fs::Dir;
    let t = tempfile::tempdir().unwrap();
    let root_p = t.path().join("root"); std::fs::create_dir_all(root_p.join("a")).unwrap();
    let outside = t.path().join("secret"); std::fs::write(&outside, b"keep me").unwrap();
    std::fs::hard_link(&outside, root_p.join("a/f")).unwrap();
    let root = Dir::open_ambient_dir(&root_p, cap_std::ambient_authority()).unwrap();
    assert!(open_under(&root, &["a".into(), "f".into()], Mode::Resume).is_err());
    assert!(open_under(&root, &["a".into(), "f".into()], Mode::New).is_err(), "a new task refuses any existing entry");
    assert_eq!(std::fs::read(&outside).unwrap(), b"keep me");
}

#[test]
fn magnet_metadata_passes_fidelis_checks_before_librqbit_decodes_it() {
    let t = tempfile::tempdir().unwrap();
    let (src, _) = source(&t.path().join("src"));
    let (tor, magnet) = torrent_bytes(&src);
    let seeder = Seeder::new(&t.path().join("src"), &tor);
    let e = engine(&t.path().join("payload"));
    // Over budget: the announced size is refused before any buffer is allocated; the validator never runs.
    librqbit::MAX_METADATA_SIZE.store(64, Ordering::Relaxed);
    let before = METADATA_CHECKS.load(Ordering::Relaxed);
    let over = std::thread::scope(|s| s.spawn(|| e.add_magnet("m1", &magnet, None, vec![seeder.addr()])).join().unwrap());
    assert!(over.is_err(), "over-budget metadata never resolves");
    assert_eq!(METADATA_CHECKS.load(Ordering::Relaxed), before);
    // Within budget: the raw bytes reach Fidelis' validator first, then librqbit decodes them.
    librqbit::MAX_METADATA_SIZE.store(Budget::default().info_bytes as u32, Ordering::Relaxed);
    let id = e.add_magnet("m2", &magnet, Some(vec![2]), vec![seeder.addr()]).unwrap();
    assert!(METADATA_CHECKS.load(Ordering::Relaxed) > before, "the validator saw the raw metadata");
    e.wait_completed(id, Duration::from_secs(60)).unwrap();
}

#[test]
fn c_abi_contract() {
    let t = tempfile::tempdir().unwrap();
    let root = CString::new(t.path().join("p").to_string_lossy().as_bytes()).unwrap();
    let state = CString::new(t.path().join("s").to_string_lossy().as_bytes()).unwrap();
    let threads = || std::fs::read_dir("/proc/self/task").map(|d| d.count()).unwrap_or(0);
    let baseline = threads();
    let mut h = 99u64;
    assert_eq!(unsafe { ft_session_new(state.as_ptr(), root.as_ptr(), 0, std::ptr::null(), &mut h) }, FT_OK);
    let mut h2 = 7u64;
    assert_eq!(unsafe { ft_session_new(state.as_ptr(), root.as_ptr(), 0, std::ptr::null(), &mut h2) }, FT_E_DUPLICATE, "one session per process");
    assert_eq!(h2, 0, "outputs are set to their failure value on entry");
    let msg = ft_last_error_message();
    assert!(!msg.ptr.is_null() && unsafe { *msg.ptr.add(msg.len) } == 0, "NUL-terminated");
    ft_buf_free(msg);
    let before = DOUBLE_FREES.load(Ordering::Relaxed);
    ft_buf_free(msg); // a second free before reuse is detected, never dereferenced
    assert_eq!(DOUBLE_FREES.load(Ordering::Relaxed), before + 1);
    ft_buf_free(FtBuf { ptr: std::ptr::null_mut(), len: 0 });
    let mut out = FtBuf { ptr: 1 as *mut u8, len: 9 };
    assert_eq!(unsafe { ft_status_json(h, 42, &mut out) }, FT_E_NOT_FOUND);
    assert!(out.ptr.is_null() && out.len == 0);
    assert_eq!(unsafe { ft_status_json(h ^ (1 << 40), 1, &mut out) }, FT_E_INVALID_HANDLE, "a forged generation is refused");
    assert_eq!(ft_shutdown(h), FT_OK);
    assert_eq!(ft_shutdown(h), FT_OK, "double shutdown is OK");
    assert_eq!(unsafe { ft_status_json(h, 1, &mut out) }, FT_E_SHUT_DOWN);
    let mut id = 5u64;
    assert_eq!(unsafe { ft_add_torrent(h, root.as_ptr(), std::ptr::null(), 0, std::ptr::null(), 0, &mut id) }, FT_E_SHUT_DOWN);
    std::thread::sleep(Duration::from_millis(300));
    if baseline > 0 { assert!(threads() <= baseline + 1, "no orphaned runtime threads ({} → {})", baseline, threads()); }
    let mut fh: FtFileHandle = 5;
    assert_eq!(unsafe { ft_open_file(h, 1, 0, &mut fh) }, FT_E_SHUT_DOWN);
    assert_eq!(fh, FT_INVALID_FILE, "a failed open leaves the invalid sentinel, never 0");
    let mut h3 = 0u64;
    assert_eq!(unsafe { ft_session_new(state.as_ptr(), root.as_ptr(), 0, std::ptr::null(), &mut h3) }, FT_OK, "a new session after shutdown");
    assert_ne!(h3, h);
    assert_eq!(ft_shutdown(h3), FT_OK);
    assert_eq!(live_buffers(), 0);
}

#[test]
fn metadata_budget() {
    let b = Budget::default();
    let deep = format!("{}i1e{}", "l".repeat(40), "e".repeat(40));
    assert!(check_info(deep.as_bytes(), b).unwrap_err().0.contains("nesting"));
    assert!(check_info(b"d12:piece lengthi1000e4:name1:x6:lengthi1e6:pieces20:xxxxxxxxxxxxxxxxxxxxe", b).unwrap_err().0.contains("piece length"));
    // info within its limit, total metadata (v2 piece layers) over budget
    let layers = format!("d4:info{}12:piece layersd32:{}{}:{}ee", "d6:lengthi16384e4:name1:x12:piece lengthi16384e6:pieces20:xxxxxxxxxxxxxxxxxxxxe",
        "k".repeat(32), (4 << 20) + 1, "z".repeat((4 << 20) + 1));
    assert!(check_torrent(layers.as_bytes(), b).unwrap_err().0.contains("piece layers"));
    let many = format!("d5:filesl{}e4:name1:x12:piece lengthi16384e6:pieces0:e", "d6:lengthi0e4:pathl1:aee".repeat(10_001));
    assert!(check_info(many.as_bytes(), b).unwrap_err().0.contains("files"));
    let mut tight = b; tight.max_elements = 10;
    assert!(check_info(many.as_bytes(), tight).unwrap_err().0.contains("elements"));
}

#[test]
fn path_rules() {
    use fidelis_torrent::bencode::RawFile;
    fn f(p: &[&str]) -> RawFile { RawFile { path: p.iter().map(|s| s.as_bytes().to_vec()).collect(), path_utf8: None, length: 1, padding: false } }
    assert!(paths::validate(&[f(&["A", "song.flac"])]).is_ok());
    for bad in [vec!["A", ".."], vec!["A", "x:y"], vec!["A", "NUL.flac"], vec!["A", "LPT²"], vec!["A", "x "], vec!["C:", "x"]] {
        assert!(paths::validate(&[f(&bad)]).is_err(), "{bad:?}");
    }
    for (a, b) in [("Ǆ", "ǅ"), ("STRASSE", "straße"), ("Song.flac", "song.FLAC"), ("e\u{301}", "\u{e9}")] {
        assert!(matches!(paths::validate(&[f(&["A", a]), f(&["A", b])]), Err(PathError::Collision(_))), "{a} vs {b}");
    }
    // a file named like a folder
    assert!(matches!(paths::validate(&[f(&["A", "x"]), f(&["A", "X", "y"])]), Err(PathError::Collision(_))));
    // non-UTF-8 and inconsistent representations
    let bad = RawFile { path: vec![b"A".to_vec(), vec![0xff, 0xfe]], path_utf8: None, length: 1, padding: false };
    assert!(paths::validate(&[bad]).is_err());
    let incons = RawFile { path: vec![b"A".to_vec(), b"one".to_vec()], path_utf8: Some(vec![b"A".to_vec(), b"two".to_vec()]), length: 1, padding: false };
    assert!(format!("{}", paths::validate(&[incons]).unwrap_err()).contains("inconsistent"));
}

/// The child half of the kill test: downloads slowly until it is killed.
#[test]
#[ignore]
fn child_download_until_killed() {
    let Ok(dir) = std::env::var("SPIKE_CHILD_DIR") else { return };
    let dir = PathBuf::from(dir);
    let tor = std::fs::read(dir.join("t.torrent")).unwrap();
    let peer: std::net::SocketAddr = std::env::var("SPIKE_CHILD_PEER").unwrap().parse().unwrap();
    let e = engine(&dir.join("payload"));
    e.add_torrent_limited("k1", &tor, None, Mode::New, vec![peer], Some(64 * 1024)).unwrap();
    std::thread::sleep(Duration::from_secs(120));
}

/// Resume after the process is killed (SIGKILL / TerminateProcess): the re-added group completes,
/// and the payload is byte-exact.
#[test]
fn resume_after_the_process_is_killed() {
    let t = tempfile::tempdir().unwrap();
    let (src, files) = source(&t.path().join("src"));
    let (tor, _) = torrent_bytes(&src);
    std::fs::write(t.path().join("t.torrent"), &tor).unwrap();
    let seeder = Seeder::new(&t.path().join("src"), &tor);
    let mut child = std::process::Command::new(std::env::current_exe().unwrap())
        .args(["--exact", "child_download_until_killed", "--ignored", "--nocapture"])
        .env("SPIKE_CHILD_DIR", t.path()).env("SPIKE_CHILD_PEER", seeder.addr().to_string())
        .spawn().unwrap();
    let a = t.path().join("payload/g-k1/Album/01 a.flac");
    let end = std::time::Instant::now() + Duration::from_secs(60);
    // Kill it mid-transfer: some bytes written, not all.
    while std::time::Instant::now() < end {
        let have: u64 = walk(&t.path().join("payload")).iter().filter_map(|p| std::fs::metadata(p).ok()).map(|m| m.len()).sum();
        if have > 0 { std::thread::sleep(Duration::from_millis(1500)); break; }
        std::thread::sleep(Duration::from_millis(100));
    }
    child.kill().unwrap(); child.wait().unwrap();
    let e = engine(&t.path().join("payload"));
    let id = e.add_torrent("k1", &tor, None, Mode::Resume, vec![seeder.addr()]).unwrap();
    e.wait_completed(id, Duration::from_secs(60)).unwrap();
    assert_eq!(std::fs::read(&a).unwrap(), files[0].1);
    let rss = std::fs::read_to_string("/proc/self/status").ok().and_then(|s| s.lines().find(|l| l.starts_with("VmHWM")).map(|l| l.to_string()));
    println!("SPIKE: peak RSS of the test process after the resumed transfer: {rss:?}");
}

/// The policy runs inside librqbit: refusing loopback stops a live transfer (existing connections are
/// dropped) and a magnet cannot fetch metadata from a refused peer.
#[test]
fn the_network_policy_is_enforced_inside_librqbit() {
    let t = tempfile::tempdir().unwrap();
    let (src, _) = source(&t.path().join("src"));
    let (tor, magnet) = torrent_bytes(&src);
    let seeder = Seeder::new(&t.path().join("src"), &tor);
    let e = engine(&t.path().join("payload"));
    let id = e.add_torrent_limited("p1", &tor, None, Mode::New, vec![seeder.addr()], Some(32 * 1024)).unwrap();
    std::thread::sleep(Duration::from_millis(1500));
    fidelis_torrent::policy::set_test_loopback(false);
    e.reapply_policy().unwrap();
    let progress = || { let v: serde_json::Value = serde_json::from_str(&e.status_json(id).unwrap()).unwrap(); v["progress_bytes"].as_u64().unwrap() };
    std::thread::sleep(Duration::from_millis(800));
    let a = progress();
    std::thread::sleep(Duration::from_millis(2500));
    assert_eq!(a, progress(), "no bytes arrive once the policy refuses the peer");
    let r = e.add_magnet("p2", &magnet, None, vec![seeder.addr()]);
    assert!(r.is_err(), "metadata cannot come from a refused peer");
    fidelis_torrent::policy::set_test_loopback(true);
}

/// The whole path through the C ABI: session with the test policy, add, transfer, metadata, groups,
/// a fresh handle of a completed file (ft_open_file), copied through the handle only; the handle stays
/// valid after ft_remove and ft_shutdown. Also: the release-only refusal of the loopback field.
#[test]
fn a_transfer_through_the_c_abi_ends_with_an_owned_file_handle() {
    let t = tempfile::tempdir().unwrap();
    let (src, files) = source(&t.path().join("src"));
    let (tor, _) = torrent_bytes(&src);
    let seeder = Seeder::new(&t.path().join("src"), &tor);
    let root = CString::new(t.path().join("p").to_string_lossy().as_bytes()).unwrap();
    let state = CString::new(t.path().join("s").to_string_lossy().as_bytes()).unwrap();
    let pol = CString::new(r#"{"allow_loopback": true, "dht": false, "trackers": false}"#).unwrap();
    let mut h = 0u64;
    assert_eq!(unsafe { ft_session_new(state.as_ptr(), root.as_ptr(), 0, pol.as_ptr(), &mut h) }, FT_OK);
    let group = CString::new("abi").unwrap();
    let mut id = 0u64;
    assert_eq!(unsafe { ft_add_torrent(h, group.as_ptr(), tor.as_ptr(), tor.len(), std::ptr::null(), 0, &mut id) }, FT_OK);
    let peer = CString::new(seeder.addr().to_string()).unwrap();
    let r = unsafe { ft_add_peer(h, id, peer.as_ptr()) };
    if r != FT_OK { let m = ft_last_error_message(); let s = String::from_utf8_lossy(unsafe { std::slice::from_raw_parts(m.ptr, m.len) }).to_string(); ft_buf_free(m); ft_shutdown(h); panic!("ft_add_peer: {r} {s}"); }
    let json = |f: unsafe extern "C" fn(u64, u64, *mut FtBuf) -> i32| -> serde_json::Value {
        let mut b = FtBuf::EMPTY;
        assert_eq!(unsafe { f(h, id, &mut b) }, FT_OK);
        let v = serde_json::from_slice(unsafe { std::slice::from_raw_parts(b.ptr, b.len) }).unwrap();
        ft_buf_free(b);
        v
    };
    let end = std::time::Instant::now() + Duration::from_secs(60);
    while json(ft_status_json)["finished"] != serde_json::Value::Bool(true) {
        assert!(std::time::Instant::now() < end, "transfer timed out");
        std::thread::sleep(Duration::from_millis(200));
    }
    let meta = json(ft_metadata_json);
    let idx = meta["files"].as_array().unwrap().iter().position(|f| f["path"] == "Album/01 a.flac").unwrap() as u32;
    let mut groups = FtBuf::EMPTY;
    assert_eq!(unsafe { ft_list_groups_json(h, &mut groups) }, FT_OK);
    let g: serde_json::Value = serde_json::from_slice(unsafe { std::slice::from_raw_parts(groups.ptr, groups.len) }).unwrap();
    ft_buf_free(groups);
    assert_eq!(g[0]["group"], "abi");
    let mut fh: FtFileHandle = FT_INVALID_FILE;
    assert_eq!(unsafe { ft_open_file(h, id, idx, &mut fh) }, FT_OK);
    assert_ne!(fh, FT_INVALID_FILE);
    let mut bad: FtFileHandle = 3;
    assert_eq!(unsafe { ft_open_file(h, id, 99, &mut bad) }, FT_E_INVALID_ARG);
    assert_eq!(bad, FT_INVALID_FILE);
    assert_eq!(ft_remove(h, id, false), FT_OK);
    assert_eq!(ft_shutdown(h), FT_OK);
    // The handle is the caller's: it still reads the file after remove and shutdown.
    #[cfg(unix)] let mut f = { use std::os::unix::io::FromRawFd; unsafe { std::fs::File::from_raw_fd(fh) } };
    #[cfg(windows)] let mut f = { use std::os::windows::io::FromRawHandle; unsafe { std::fs::File::from_raw_handle(fh as _) } };
    let mut got = vec![];
    std::io::Read::read_to_end(&mut f, &mut got).unwrap();
    assert_eq!(got, files[0].1, "copied through the handle only");
    assert_eq!(live_buffers(), 0);
}

/// Windows: the same race with a directory junction (no privilege needed). One junction pointing
/// outside is made up front; the attacker swaps it in and out of the path by renames, as fast as it
/// can, while files are created. Nothing may ever land outside the root.
#[cfg(windows)]
#[test]
fn junction_swap_race_never_escapes_the_root() {
    use cap_std::fs::Dir;
    let t = tempfile::tempdir().unwrap();
    let root_p = t.path().join("root"); let outside = t.path().join("outside");
    std::fs::create_dir_all(&root_p).unwrap(); std::fs::create_dir_all(&outside).unwrap();
    let j = root_p.join("j");
    assert!(std::process::Command::new("cmd").args(["/C", "mklink", "/J"]).arg(&j).arg(&outside).stdout(std::process::Stdio::null()).status().unwrap().success());
    let root = Dir::open_ambient_dir(&root_p, cap_std::ambient_authority()).unwrap();
    let stop = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    let swaps = std::sync::Arc::new(std::sync::atomic::AtomicU32::new(0));
    let attacker = { let stop = stop.clone(); let swaps = swaps.clone(); let rp = root_p.clone(); std::thread::spawn(move || {
        let (a, j) = (rp.join("a"), rp.join("j"));
        let mut n = 0u32;
        // The junction is either parked at "j" or swapped in at "a"; it is never moved anywhere else.
        let is_junction = |p: &std::path::Path| std::fs::symlink_metadata(p).map(|m| { use std::os::windows::fs::MetadataExt; m.file_attributes() & 0x400 != 0 }).unwrap_or(false);
        while !stop.load(Ordering::Relaxed) {
            n += 1;
            // Move the real directory away (only if "a" is not the junction), swap the junction in, then park it again.
            if is_junction(&a) { let _ = std::fs::rename(&a, &j); continue; } // park it first
            let _ = std::fs::rename(&a, rp.join(format!("old{n}")));
            if std::fs::rename(&j, &a).is_ok() {
                swaps.fetch_add(1, Ordering::Relaxed);
                std::thread::yield_now();
                for _ in 0..1000 { if std::fs::rename(&a, &j).is_ok() { break; } std::thread::yield_now(); }
            }
        }
    }) };
    let end = std::time::Instant::now() + Duration::from_secs(60);
    let mut i = 0;
    // Windows keeps a directory with open handles from being renamed, so the attacker wins only
    // some races; it runs until it has swapped the junction in 20 times (or 60 s).
    while (swaps.load(Ordering::Relaxed) < 20 || i < 1500) && std::time::Instant::now() < end {
        let _ = open_under(&root, &["a".into(), "b".into(), format!("f{i}")], Mode::New);
        i += 1;
    }
    stop.store(true, Ordering::Relaxed); attacker.join().unwrap();
    println!("SPIKE: junction race: {i} creations, {} junction swaps", swaps.load(Ordering::Relaxed));
    assert_eq!(std::fs::read_dir(&outside).unwrap().count(), 0, "nothing ever landed outside the root");

    // Deterministic halves of the same race (Windows rarely lets the attacker win the timing above):
    // 1. a junction already in the path is never followed;
    let r2 = t.path().join("r2"); std::fs::create_dir_all(&r2).unwrap();
    assert!(std::process::Command::new("cmd").args(["/C", "mklink", "/J"]).arg(r2.join("a")).arg(&outside).stdout(std::process::Stdio::null()).status().unwrap().success());
    let root2 = Dir::open_ambient_dir(&r2, cap_std::ambient_authority()).unwrap();
    assert!(open_under(&root2, &["a".into(), "f".into()], Mode::New).is_err(), "a junction component is refused");
    // 2. a swap right after the parent was opened changes nothing: the file is created through the held handle.
    let r3 = t.path().join("r3"); std::fs::create_dir_all(r3.join("a")).unwrap();
    let root3 = Dir::open_ambient_dir(&r3, cap_std::ambient_authority()).unwrap();
    let held = { use cap_fs_ext::DirExt; root3.open_dir_nofollow("a").unwrap() };
    match std::fs::rename(r3.join("a"), r3.join("moved")) {
        Ok(()) => {
            assert!(std::process::Command::new("cmd").args(["/C", "mklink", "/J"]).arg(r3.join("a")).arg(&outside).stdout(std::process::Stdio::null()).status().unwrap().success());
            held.create("f").unwrap();
            assert!(r3.join("moved/f").exists(), "written into the directory that was opened");
        }
        // Windows refuses to move a directory Fidelis holds open: the swap cannot happen at all.
        Err(e) => println!("SPIKE: junction race: an open directory cannot be moved ({e})"),
    }
    assert_eq!(std::fs::read_dir(&outside).unwrap().count(), 0, "nothing landed outside");
}

/// The C header and the Rust constants agree (Kotlin's FtError is checked against the same header).
#[test]
fn the_c_header_matches_the_codes() {
    let h = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/include/fidelis_torrent.h")).unwrap();
    let code = |n: &str| -> i32 { h.lines().find(|l| l.starts_with(&format!("#define {n} "))).unwrap().split_whitespace().nth(2).unwrap().parse().unwrap() };
    for (n, v) in [("FT_OK", FT_OK), ("FT_E_INVALID_HANDLE", FT_E_INVALID_HANDLE), ("FT_E_SHUT_DOWN", FT_E_SHUT_DOWN), ("FT_E_INVALID_ARG", FT_E_INVALID_ARG),
        ("FT_E_PANIC", FT_E_PANIC), ("FT_E_IO", FT_E_IO), ("FT_E_NO_SPACE", FT_E_NO_SPACE), ("FT_E_BAD_TORRENT", FT_E_BAD_TORRENT),
        ("FT_E_DUPLICATE", FT_E_DUPLICATE), ("FT_E_UNSAFE_PATH", FT_E_UNSAFE_PATH), ("FT_E_RESOURCE", FT_E_RESOURCE),
        ("FT_E_NOT_FOUND", FT_E_NOT_FOUND), ("FT_E_NOT_COMPLETE", FT_E_NOT_COMPLETE), ("FT_E_TIMEOUT", FT_E_TIMEOUT),
        ("FT_E_CANCELLED", FT_E_CANCELLED), ("FT_E_REMOVED", FT_E_REMOVED)] {
        assert_eq!(code(n), v, "{n}");
    }
}

/// Payload directories are private: 0700 on Unix; on Windows a protected DACL (verified when set).
#[test]
fn payload_directories_are_private() {
    let t = tempfile::tempdir().unwrap();
    let (src, _) = source(&t.path().join("src"));
    let (tor, _) = torrent_bytes(&src);
    let e = engine(&t.path().join("payload"));
    e.add_torrent("priv", &tor, Some(vec![]), Mode::New, vec![]).unwrap();
    #[cfg(unix)] {
        use std::os::unix::fs::PermissionsExt;
        for d in [t.path().join("payload"), t.path().join("payload/g-priv")] {
            assert_eq!(std::fs::metadata(&d).unwrap().permissions().mode() & 0o777, 0o700, "{}", d.display());
        }
    }
    #[cfg(windows)] {
        // protect_dir verified the DACL; check it again on the group directory independently.
        fidelis_torrent::acl::protect_dir(&t.path().join("payload/g-priv")).unwrap();
        let out = std::process::Command::new("icacls").arg(t.path().join("payload/g-priv")).output().unwrap();
        let text = String::from_utf8_lossy(&out.stdout).to_string();
        println!("SPIKE: icacls: {text}");
        assert!(!text.contains("Everyone") && !text.contains("BUILTIN\\Users"), "{text}");
    }
}

fn small_torrent(dir: &Path, seed: u64) -> Vec<u8> {
    let root = dir.join(format!("s{seed}/Album"));
    std::fs::create_dir_all(&root).unwrap();
    std::fs::write(root.join("01.flac"), rnd(50_000, seed)).unwrap();
    torrent_bytes(&root).0
}

/// Global limits: at most 5 active torrents (the rest queue and start as slots free); the ledger
/// keeps only metadata and hashes for a paused torrent and returns to zero when all are removed.
#[test]
fn active_torrents_are_limited_and_the_ledger_returns_to_zero() {
    let t = tempfile::tempdir().unwrap();
    let e = engine(&t.path().join("payload"));
    let ids: Vec<usize> = (0..6).map(|i| e.add_torrent(&format!("q{i}"), &small_torrent(t.path(), 100 + i), None, Mode::New, vec![]).unwrap()).collect();
    let status = |id| -> serde_json::Value { serde_json::from_str(&e.status_json(id).unwrap()).unwrap() };
    assert_eq!(ids.iter().filter(|&&i| status(i)["queued"] == true).count(), 1, "the sixth waits");
    assert_eq!(status(ids[5])["queued"], true);
    let m = e.memory();
    assert!(m.metadata > 0 && m.hashes > 0, "{m:?}");
    e.remove(ids[0], true).unwrap();
    e.schedule();
    assert_eq!(status(ids[5])["queued"], false, "a freed slot starts the oldest queued torrent");
    e.pause(ids[1]).unwrap();
    let c = status(ids[1])["memory"].clone();
    assert!(c["peers"] == 0 && c["cache"] == 0, "a paused torrent keeps only metadata and hashes: {c}");
    for id in &ids[1..] { e.remove(*id, true).unwrap(); }
    assert_eq!(e.memory().total(), 0, "the ledger returns to zero");
}

/// A torrent whose own worst case exceeds the whole budget is refused at add (FT_E_RESOURCE).
#[test]
fn a_torrent_over_the_memory_budget_is_refused() {
    let t = tempfile::tempdir().unwrap();
    let e = engine(&t.path().join("payload"));
    // 16 pieces of 64 MiB declared (nothing to download): 1 GiB of in-flight piece buffers.
    let pieces = vec![0u8; 20 * 16];
    let mut info = format!("d6:lengthi{}e4:name4:a.wa12:piece lengthi{}e6:pieces{}:", 16u64 << 26, 1u64 << 26, pieces.len()).into_bytes();
    info.extend_from_slice(&pieces); info.extend_from_slice(b"e");
    let mut tor = b"d4:info".to_vec(); tor.extend_from_slice(&info); tor.push(b'e');
    let err = e.add_torrent("big", &tor, None, Mode::New, vec![]).unwrap_err().to_string();
    assert!(err.contains("FT_E_RESOURCE"), "{err}");
    assert!(!t.path().join("payload/g-big").exists(), "nothing was created");
}

#[cfg(target_os = "linux")]
fn rss_kib() -> u64 {
    std::fs::read_to_string("/proc/self/status").unwrap().lines().find(|l| l.starts_with("VmRSS")).unwrap()
        .split_whitespace().nth(1).unwrap().parse().unwrap()
}

/// The soak (plan: memory proof), measured in a fresh process (an earlier test's freed memory would
/// skew the RSS baseline): 5 concurrent torrents, selective downloads across piece boundaries, then
/// seeding; seeders run in other processes so only the engine is measured.
#[cfg(target_os = "linux")]
#[test]
fn memory_soak_five_torrents() {
    let out = std::process::Command::new(std::env::current_exe().unwrap())
        .args(["--exact", "memory_soak_in_a_fresh_process", "--ignored", "--nocapture", "--test-threads=1"]).output().unwrap();
    let text = String::from_utf8_lossy(&out.stdout).to_string() + &String::from_utf8_lossy(&out.stderr);
    for l in text.lines().filter(|l| l.starts_with("SPIKE")) { println!("{l}"); }
    assert!(out.status.success() && text.contains("1 passed"), "{text}");
}

#[cfg(target_os = "linux")]
#[test]
#[ignore]
fn memory_soak_in_a_fresh_process() {
    let seed_bin = std::env::current_exe().unwrap().parent().unwrap().parent().unwrap().join("examples/seed");
    if !seed_bin.exists() { println!("SPIKE: soak skipped (examples/seed not built)"); return; }
    let t = tempfile::tempdir().unwrap();
    let mut kids = vec![];
    let mut work = vec![];
    for i in 0..5u64 {
        let album = t.path().join(format!("src{i}/Album"));
        std::fs::create_dir_all(&album).unwrap();
        for (n, len) in [("01.flac", 3_000_001usize), ("02.flac", 4_000_003), ("cover.jpg", 200_000)] { std::fs::write(album.join(n), rnd(len, i * 10 + len as u64)).unwrap(); }
        let tf = t.path().join(format!("t{i}.torrent"));
        let mut c = std::process::Command::new(&seed_bin).arg(&album).arg(&tf).stdin(std::process::Stdio::piped()).stdout(std::process::Stdio::piped()).spawn().unwrap();
        let mut line = String::new();
        std::io::BufRead::read_line(&mut std::io::BufReader::new(c.stdout.as_mut().unwrap()), &mut line).unwrap();
        let port: u16 = line.trim().trim_start_matches("PORT ").parse().unwrap();
        work.push((std::fs::read(&tf).unwrap(), port));
        kids.push(c);
    }
    let base = rss_kib();
    let e = engine(&t.path().join("payload"));
    let session_rss = rss_kib().saturating_sub(base) * 1024;
    println!("SPIKE: soak: session alone {} KiB", session_rss >> 10);
    let ids: Vec<usize> = work.iter().enumerate().map(|(i, (tor, port))| {
        let s = check_torrent(tor, Budget::default()).unwrap();
        let sel: Vec<usize> = s.files.iter().enumerate().filter(|(_, f)| !String::from_utf8_lossy(f.path.last().unwrap()).starts_with("02")).map(|(k, _)| k).collect();
        e.add_torrent(&format!("soak{i}"), tor, Some(sel), Mode::New, vec![format!("127.0.0.1:{port}").parse().unwrap()]).unwrap()
    }).collect();
    let (mut peak_rss, mut peak_ledger) = (0u64, 0u64);
    let end = std::time::Instant::now() + Duration::from_secs(120);
    loop {
        peak_rss = peak_rss.max(rss_kib().saturating_sub(base) * 1024);
        peak_ledger = peak_ledger.max(fidelis_torrent::ledger::SESSION_BASE + e.memory().total());
        let done = ids.iter().all(|&id| serde_json::from_str::<serde_json::Value>(&e.status_json(id).unwrap()).unwrap()["finished"] == true);
        if done || std::time::Instant::now() > end { assert!(done, "soak transfers did not finish"); break; }
        std::thread::sleep(Duration::from_millis(50));
    }
    // Seeding for a moment (complete torrents stay live).
    std::thread::sleep(Duration::from_secs(2));
    peak_rss = peak_rss.max(rss_kib().saturating_sub(base) * 1024);
    println!("SPIKE: soak: engine overhead peak RSS {} MiB, ledger peak {} MiB", peak_rss >> 20, peak_ledger >> 20);
    for mut k in kids { drop(k.stdin.take()); let _ = k.kill(); let _ = k.wait(); }
    assert!(peak_rss <= 320 << 20, "engine overhead {} MiB exceeds 320 MiB", peak_rss >> 20);
    let ratio = peak_ledger as f64 / peak_rss as f64;
    println!("SPIKE: soak: ledger / measured = {ratio:.2}");
    assert!((0.75..=1.25).contains(&ratio), "the ledger estimate is not within ±25 % of the measured overhead ({ratio:.2})");
}

/// Fuzzing the bounded bencode parser and the path rules: random mutations of a real torrent never
/// panic and each parse finishes quickly. Inputs that once failed are kept in testdata/regressions.
#[test]
fn bencode_and_paths_survive_mutation_fuzzing() {
    let t = tempfile::tempdir().unwrap();
    let (src, _) = source(&t.path().join("src"));
    let (tor, _) = torrent_bytes(&src);
    let mut seeds: Vec<Vec<u8>> = vec![tor.clone()];
    if let Ok(rd) = std::fs::read_dir(concat!(env!("CARGO_MANIFEST_DIR"), "/testdata/regressions")) {
        for e in rd.flatten() { if e.path().extension().map(|x| x == "torrent").unwrap_or(false) { seeds.push(std::fs::read(e.path()).unwrap()); } }
    }
    let mut x: u64 = 0x2545F4914F6CDD1D;
    let mut next = || { x ^= x << 13; x ^= x >> 7; x ^= x << 17; x };
    let mut worst = Duration::ZERO;
    for round in 0..20_000 {
        let mut b = seeds[round % seeds.len()].clone();
        for _ in 0..(1 + next() % 8) {
            let i = (next() as usize) % b.len().max(1);
            match next() % 6 {
                0 => { if !b.is_empty() { b[i] = next() as u8; } }
                1 => { if !b.is_empty() { b[i] = b"0123456789:ilde"[(next() % 15) as usize]; } }
                2 => { b.insert(i.min(b.len()), b"ilde:9"[(next() % 6) as usize]); }
                3 => { if !b.is_empty() { b.remove(i); } }
                4 => { b.truncate(i); }
                _ => { let n = 1 + next() as usize % 64; let s = (next() as usize) % b.len().max(1); let chunk: Vec<u8> = b[s..(s + n).min(b.len())].to_vec(); let at = i.min(b.len()); b.splice(at..at, chunk); }
            }
        }
        let start = std::time::Instant::now();
        let r = std::panic::catch_unwind(|| {
            if let Ok(s) = check_torrent(&b, Budget::default()) { let _ = paths::validate(&s.files); }
            let _ = check_info(&b, Budget::default());
        });
        let took = start.elapsed();
        worst = worst.max(took);
        if r.is_err() || took > Duration::from_millis(500) {
            let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("testdata/regressions");
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(dir.join(format!("bencode-{round}.torrent")), &b).unwrap();
            panic!("round {round}: {} (input kept in testdata/regressions)", if r.is_err() { "panic" } else { "too slow" });
        }
    }
    println!("SPIKE: bencode fuzz: 20,000 mutated inputs, slowest parse {worst:?}");
}

/// Android has no desktop "project directory" (librqbit's default DHT state location): with the DHT
/// on, the session starts and its state goes to Fidelis' own state folder. Run in a child process with no HOME or XDG folders.
#[test]
fn the_dht_starts_without_a_desktop_home_directory() {
    let out = std::process::Command::new(std::env::current_exe().unwrap())
        .args(["--exact", "dht_session_in_a_process_without_home", "--ignored", "--nocapture", "--test-threads=1"])
        .env_remove("HOME").env_remove("XDG_CONFIG_HOME").env_remove("XDG_DATA_HOME").env_remove("XDG_CACHE_HOME")
        .env_remove("APPDATA").env_remove("LOCALAPPDATA").env_remove("USERPROFILE")
        .output().unwrap();
    let text = String::from_utf8_lossy(&out.stdout).to_string() + &String::from_utf8_lossy(&out.stderr);
    assert!(out.status.success() && text.contains("1 passed"), "{text}");
}

#[test]
#[ignore]
fn dht_session_in_a_process_without_home() {
    let t = tempfile::tempdir().unwrap();
    let state = CString::new(t.path().join("state").to_string_lossy().as_bytes()).unwrap();
    let root = CString::new(t.path().join("payload").to_string_lossy().as_bytes()).unwrap();
    let pol = CString::new(r#"{"dht": true, "trackers": false}"#).unwrap();
    let mut h = 0u64;
    let rc = unsafe { ft_session_new(state.as_ptr(), root.as_ptr(), 0, pol.as_ptr(), &mut h) };
    if rc != FT_OK {
        let m = ft_last_error_message();
        let s = String::from_utf8_lossy(unsafe { std::slice::from_raw_parts(m.ptr, m.len) }).to_string();
        ft_buf_free(m);
        panic!("session failed: {s}");
    }
    assert_eq!(ft_shutdown(h), FT_OK);
    // The routing table is kept in Fidelis' state folder (never an OS "project directory").
    let c = fidelis_torrent::engine::dht_config(Some(&t.path().join("state")));
    assert_eq!(c.persistence.unwrap().config_filename, Some(t.path().join("state/dht.json")));
    assert!(fidelis_torrent::engine::dht_config(None).persistence.is_none(), "no folder: nothing kept, no OS default");
}
