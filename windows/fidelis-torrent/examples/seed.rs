//! Test aid (never shipped): makes a torrent of `<dir>` (16 KiB pieces), writes it to `<out.torrent>`,
//! seeds it from plain librqbit storage on 127.0.0.1 and prints `PORT <n>`. Runs until stdin closes.
use std::time::Duration;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let (dir, out) = (std::path::PathBuf::from(&args[1]), std::path::PathBuf::from(&args[2]));
    let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    let t = rt.block_on(async { librqbit::create_torrent(&dir, librqbit::CreateTorrentOptions { name: None, trackers: vec![], piece_length: Some(16384) },
        &librqbit::spawn_utils::BlockingSpawner::new(2)).await }).unwrap();
    let bytes = t.as_bytes().unwrap().to_vec();
    std::fs::write(&out, &bytes).unwrap();
    let parent = dir.parent().unwrap().to_path_buf();
    let session = rt.block_on(librqbit::Session::new_with_opts(parent.clone(), librqbit::SessionOptions {
        dht: None, persistence: None, fastresume: false, ipv4_only: true, disable_trackers: true,
        listen: Some(librqbit::ListenerOptions { mode: librqbit::ListenerMode::TcpOnly, listen_addr: "127.0.0.1:0".parse().unwrap(), enable_upnp_port_forwarding: false, ..Default::default() }),
        ..Default::default() })).unwrap();
    rt.block_on(session.add_torrent(librqbit::AddTorrent::TorrentFileBytes(bytes.into()),
        Some(librqbit::AddTorrentOptions { output_folder: Some(dir.to_string_lossy().into()), overwrite: true, disable_trackers: true, ..Default::default() }))).unwrap();
    std::thread::sleep(Duration::from_millis(500));
    println!("PORT {}", session.listen_addr().unwrap().port());
    let mut s = String::new();
    while std::io::stdin().read_line(&mut s).map(|n| n > 0).unwrap_or(false) { s.clear(); }
}
