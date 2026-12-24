//! Gate 4: streaming reads (C8) over real loopback transfers from a local seeder.

use fidelis_torrent::bencode::{check_torrent, Budget};
use fidelis_torrent::engine::{Engine, EngineOptions};
use fidelis_torrent::storage::Mode;
use fidelis_torrent::stream::{GroupState, ReadOutcome};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

fn rnd(n: usize, seed: u64) -> Vec<u8> {
    let mut x = seed.wrapping_mul(0x9E3779B97F4A7C15) | 1;
    (0..n).map(|_| { x ^= x << 13; x ^= x >> 7; x ^= x << 17; x as u8 }).collect()
}

/// Album/01 a.flac (600 KB), Album/02 b.flac (300 KB), 16 KiB pieces.
fn source(dir: &Path) -> (PathBuf, Vec<(String, Vec<u8>)>) {
    let root = dir.join("Album");
    std::fs::create_dir_all(&root).unwrap();
    let files = vec![("01 a.flac".to_string(), rnd(600_001, 1)), ("02 b.flac".to_string(), rnd(300_003, 2))];
    for (n, b) in &files { std::fs::write(root.join(n), b).unwrap(); }
    (root, files)
}

fn torrent_bytes(root: &Path) -> Vec<u8> {
    let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
    let r = rt.block_on(async { librqbit::create_torrent(root, librqbit::CreateTorrentOptions { name: Some("Album"), trackers: vec![], piece_length: Some(16384) },
        &librqbit::spawn_utils::BlockingSpawner::new(2)).await }).unwrap();
    r.as_bytes().unwrap().to_vec()
}

struct Seeder { rt: tokio::runtime::Runtime, session: Arc<librqbit::Session> }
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

fn engine(dir: &Path) -> Engine {
    Engine::new(dir, EngineOptions { dht: false, listen_port: None, trackers: false, policy: fidelis_torrent::policy::Policy::for_tests(), state_dir: None }).unwrap()
}

fn file_index(tor: &[u8], name: &str) -> usize {
    check_torrent(tor, Budget::default()).unwrap().files.iter().position(|f| f.path.last().unwrap() == name.as_bytes()).unwrap()
}

/// Reads [len] bytes at [off], waiting through timeouts (at most [total]).
fn read_exact(e: &Engine, sid: u64, off: u64, len: usize, total: Duration) -> Vec<u8> {
    let mut out = vec![0u8; len]; let mut got = 0; let end = Instant::now() + total; let mut rid = 0u64;
    while got < len {
        assert!(Instant::now() < end, "read at {off} timed out at {got}/{len}");
        rid += 1;
        match e.stream_read(sid, rid, off + got as u64, &mut out[got..], Duration::from_millis(500)).unwrap() {
            ReadOutcome::Bytes(n) => got += n,
            ReadOutcome::Timeout => {}
            o => panic!("unexpected {o:?}"),
        }
    }
    out
}

struct Rig { _t: tempfile::TempDir, files: Vec<(String, Vec<u8>)>, tor: Vec<u8>, seeder: Option<Seeder>, payload: PathBuf }
fn rig() -> Rig {
    let t = tempfile::tempdir().unwrap();
    let (src, files) = source(&t.path().join("src"));
    let tor = torrent_bytes(&src);
    let seeder = Seeder::new(&t.path().join("src"), &tor);
    let payload = t.path().join("streams");
    Rig { _t: t, files, tor, seeder: Some(seeder), payload }
}

#[test]
fn a_stream_reads_exact_bytes_while_pieces_arrive_and_reports_verified_ranges() {
    let r = rig();
    let e = engine(&r.payload);
    let f = file_index(&r.tor, "01 a.flac");
    let id = e.add_torrent_limited("s-1", &r.tor, Some(vec![f]), Mode::New, vec![r.seeder.as_ref().unwrap().addr()], Some(150_000)).unwrap();
    let sid = e.stream_open(id, f).unwrap();
    let t0 = Instant::now();
    let head = read_exact(&e, sid, 0, 16_384, Duration::from_secs(20));
    let first = t0.elapsed();
    assert_eq!(head, r.files[0].1[..16_384], "the first piece is exact");
    let st: serde_json::Value = serde_json::from_str(&e.stream_status_json(sid).unwrap()).unwrap();
    assert_eq!(st["finished"], false, "still arriving while the first bytes are read: {st}");
    assert!(first < Duration::from_secs(3), "the first piece came first: {first:?} (the whole file takes ~4 s at 150 KB/s)");
    let all = read_exact(&e, sid, 0, r.files[0].1.len(), Duration::from_secs(60));
    assert_eq!(all, r.files[0].1, "every byte, only from hash-verified pieces");
    let st: serde_json::Value = serde_json::from_str(&e.stream_status_json(sid).unwrap()).unwrap();
    assert_eq!(st["finished"], true);
    assert_eq!(st["have"], serde_json::json!([[0, r.files[0].1.len()]]));
    let mut b = [0u8; 10];
    assert_eq!(e.stream_read(sid, 999, r.files[0].1.len() as u64, &mut b, Duration::from_millis(100)).unwrap(), ReadOutcome::Eof);
    e.stream_close(sid).unwrap();
}

#[test]
fn a_seek_gets_its_pieces_first_without_starving_the_playhead() {
    let r = rig();
    let e = engine(&r.payload);
    let f = file_index(&r.tor, "01 a.flac");
    let id = e.add_torrent_limited("s-2", &r.tor, Some(vec![f]), Mode::New, vec![r.seeder.as_ref().unwrap().addr()], Some(100_000)).unwrap();
    let sid = e.stream_open(id, f).unwrap();
    let far = 560_000u64;
    let t0 = Instant::now();
    let tail = read_exact(&e, sid, far, 20_000, Duration::from_secs(30));
    let took = t0.elapsed();
    assert_eq!(tail, r.files[0].1[far as usize..far as usize + 20_000]);
    assert!(took < Duration::from_secs(4), "the seek's pieces came first: {took:?} (in order ~5.6 s at 100 KB/s)");
    // The start of the file still arrives (the playhead is not starved).
    let head = read_exact(&e, sid, 0, 16_384, Duration::from_secs(30));
    assert_eq!(head, r.files[0].1[..16_384]);
    e.stream_close(sid).unwrap();
}

#[test]
fn cancel_and_close_end_a_stalled_read_at_once() {
    let mut r = rig();
    r.seeder = None; // no peer at all: every read stalls
    let e = Arc::new(engine(&r.payload));
    let f = file_index(&r.tor, "01 a.flac");
    let id = e.add_torrent("s-3", &r.tor, Some(vec![f]), Mode::New, vec![]).unwrap();
    let sid = e.stream_open(id, f).unwrap();
    // cancel_read
    let e2 = e.clone();
    let t = std::thread::spawn(move || { let mut b = vec![0u8; 1000]; let t0 = Instant::now(); (e2.stream_read(sid, 7, 0, &mut b, Duration::from_secs(60)).unwrap(), t0.elapsed(), b) });
    std::thread::sleep(Duration::from_millis(200));
    e.stream_cancel_read(sid, 7).unwrap();
    let (o, took, b) = t.join().unwrap();
    assert_eq!(o, ReadOutcome::Cancelled);
    assert!(took < Duration::from_secs(2), "cancel answered at once: {took:?}");
    assert!(b.iter().all(|x| *x == 0), "nothing copied");
    // close during a read: returns quickly (it cancels the read first), never waiting the read's 60 s.
    let e3 = e.clone();
    let t = std::thread::spawn(move || { let mut b = vec![0u8; 1000]; e3.stream_read(sid, 8, 0, &mut b, Duration::from_secs(60)).unwrap() });
    std::thread::sleep(Duration::from_millis(200));
    let t0 = Instant::now();
    e.stream_close(sid).unwrap();
    assert!(t0.elapsed() < Duration::from_secs(2), "close returned quickly: {:?}", t0.elapsed());
    assert_eq!(t.join().unwrap(), ReadOutcome::Cancelled);
    // The closed id is stale now: refused, never aliased.
    let mut b = [0u8; 1];
    assert!(e.stream_read(sid, 9, 0, &mut b, Duration::from_millis(10)).is_err());
    let sid2 = e.stream_open(id, f).unwrap();
    assert_ne!(sid, sid2, "a reused slot has a new generation");
    e.stream_close(sid2).unwrap();
}

#[test]
fn removal_during_a_read_is_controlled_and_deletes_after_the_last_stream() {
    let mut r = rig();
    r.seeder = None;
    let e = Arc::new(engine(&r.payload));
    let f = file_index(&r.tor, "01 a.flac");
    let id = e.add_torrent("s-4", &r.tor, Some(vec![f]), Mode::New, vec![]).unwrap();
    let a = e.stream_open(id, f).unwrap();
    let b = e.stream_open(id, f).unwrap();
    let e2 = e.clone();
    let t = std::thread::spawn(move || { let mut buf = vec![0u8; 100]; e2.stream_read(a, 1, 0, &mut buf, Duration::from_secs(60)).unwrap() });
    std::thread::sleep(Duration::from_millis(200));
    e.group_remove(id, true).unwrap();
    assert_eq!(t.join().unwrap(), ReadOutcome::Removed, "a blocked read ends with Removed");
    assert_eq!(e.group_state(id), GroupState::Removing, "two streams still open");
    assert!(e.stream_open(id, f).is_err(), "no new open while removing");
    let mut buf = [0u8; 10];
    assert_eq!(e.stream_read(b, 2, 0, &mut buf, Duration::from_millis(100)).unwrap(), ReadOutcome::Removed);
    assert!(r.payload.join("g-s-4").exists(), "the payload stays while a stream holds the group");
    e.stream_close(a).unwrap();
    assert_eq!(e.group_state(id), GroupState::Removing);
    e.stream_close(b).unwrap();
    assert_eq!(e.group_state(id), GroupState::Removed, "deleted with its last stream");
    assert!(!r.payload.join("g-s-4").exists());
}

#[test]
fn a_crash_mid_removal_leaves_nothing_behind() {
    let r = rig();
    let f = file_index(&r.tor, "01 a.flac");
    {
        let e = engine(&r.payload);
        let id = e.add_torrent("s-keep", &r.tor, Some(vec![f]), Mode::New, vec![r.seeder.as_ref().unwrap().addr()]).unwrap();
        e.wait_completed(id, Duration::from_secs(60)).unwrap();
        // A second, different torrent (another info hash) with its own seeder.
        let other = r._t.path().join("src2/Album");
        std::fs::create_dir_all(&other).unwrap();
        std::fs::write(other.join("x.flac"), rnd(200_000, 9)).unwrap();
        let tor2 = torrent_bytes(&other);
        let seeder2 = Seeder::new(&r._t.path().join("src2"), &tor2);
        let id2 = e.add_torrent("s-gone", &tor2, None, Mode::New, vec![seeder2.addr()]).unwrap();
        assert_ne!(id, id2);
        e.wait_completed(id2, Duration::from_secs(60)).unwrap();
        let sid = e.stream_open(id2, 0).unwrap();
        e.group_remove(id2, true).unwrap(); // Removing, but a stream is open: not deleted yet ...
        assert!(r.payload.join("g-s-gone").exists());
        let _ = sid; // ... and the process "dies" here (the engine is dropped without closing it)
    }
    std::fs::create_dir_all(r.payload.join("g-s-stray")).unwrap(); // a directory the manifest never had
    std::fs::create_dir_all(r.payload.join("g-library")).unwrap(); // a library group: never touched
    let _e = engine(&r.payload);
    assert!(r.payload.join("g-library").exists(), "library groups are never cleaned");
    assert!(r.payload.join("g-s-keep").exists(), "an active group survives a restart");
    assert!(!r.payload.join("g-s-gone").exists(), "a group that was being removed is deleted at start");
    assert!(!r.payload.join("g-s-stray").exists(), "a group not in the manifest is deleted at start");
}

#[test]
fn a_v2_only_torrent_is_refused_clearly() {
    // librqbit 9.1 verifies BitTorrent v1 pieces only. A v2-only torrent (no `pieces`) cannot stream
    // with checked integrity: it is refused rather than streamed unchecked.
    let mut info = Vec::new();
    info.extend_from_slice(b"d9:file treed4:a.wavd0:d6:lengthi1000e11:pieces root32:");
    info.extend_from_slice(&[7u8; 32]);
    info.extend_from_slice(b"eee12:meta versioni2e4:name5:Album12:piece lengthi16384ee");
    let mut tor = b"d4:info".to_vec(); tor.extend_from_slice(&info); tor.push(b'e');
    let t = tempfile::tempdir().unwrap();
    let e = engine(&t.path().join("p"));
    let err = e.add_torrent("v2", &tor, None, Mode::New, vec![]).unwrap_err();
    assert!(format!("{err:#}").contains("FT_E_BAD_TORRENT"), "{err:#}");
}

#[test]
fn a_corrupt_piece_is_never_delivered_and_a_good_peer_heals_it() {
    let t = tempfile::tempdir().unwrap();
    let (src, files) = source(&t.path().join("src"));
    let tor = torrent_bytes(&src);
    // A second copy of the source with one corrupted byte in piece 5 of "01 a.flac": its pieces fail the hash.
    let bad_root = t.path().join("bad");
    std::fs::create_dir_all(bad_root.join("Album")).unwrap();
    let mut a = files[0].1.clone(); a[5 * 16384 + 100] ^= 0xFF;
    std::fs::write(bad_root.join("Album/01 a.flac"), &a).unwrap();
    std::fs::write(bad_root.join("Album/02 b.flac"), &files[1].1).unwrap();
    let bad = Seeder::new(&bad_root, &tor);
    let e = engine(&t.path().join("p"));
    let f = file_index(&tor, "01 a.flac");
    let id = e.add_torrent("s-c", &tor, Some(vec![f]), Mode::New, vec![bad.addr()]).unwrap();
    let sid = e.stream_open(id, f).unwrap();
    // A good piece reads fine; the corrupted one is never delivered (only a timeout).
    assert_eq!(read_exact(&e, sid, 0, 16_384, Duration::from_secs(20)), files[0].1[..16_384]);
    let mut buf = vec![0u8; 1000];
    let o = e.stream_read(sid, 50, 5 * 16384 + 50, &mut buf, Duration::from_secs(3)).unwrap();
    assert_eq!(o, ReadOutcome::Timeout, "the bad piece never became readable");
    assert!(buf.iter().all(|b| *b == 0));
    let st: serde_json::Value = serde_json::from_str(&e.stream_status_json(sid).unwrap()).unwrap();
    assert_eq!(st["finished"], false);
    // A good peer: the piece is fetched again and verified.
    let r = rig();
    e.add_peer(id, r.seeder.as_ref().unwrap().addr()).unwrap();
    let got = read_exact(&e, sid, 5 * 16384, 16_384, Duration::from_secs(30));
    assert_eq!(got, files[0].1[5 * 16384..6 * 16384], "the healed piece holds the right bytes");
    e.stream_close(sid).unwrap();
}
