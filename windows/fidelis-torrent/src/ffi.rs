//! The C ABI (plan step 7). Every entry point catches panics, sets its outputs to their failure
//! values on entry, and returns a stable error code; messages come from `ft_last_error_message`.
//!
//! Failure values: ids 0; `FtBuf` {NULL, 0}; `FtFileHandle` -1 (Linux/Android: 0 is a valid fd) or
//! INVALID_HANDLE_VALUE (Windows). Strings in are NUL-terminated UTF-8, borrowed for the call.
//! The header is `include/fidelis_torrent.h`; Kotlin mirrors the codes in `FtError`.

use crate::engine::{Engine, EngineOptions};
use crate::storage::Mode;
use parking_lot::{Mutex, RwLock};
use std::cell::RefCell;
use std::collections::HashMap;
use std::ffi::{c_char, CStr};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, OnceLock};

pub const FT_OK: i32 = 0;
pub const FT_E_INVALID_HANDLE: i32 = -1;
pub const FT_E_SHUT_DOWN: i32 = -2;
pub const FT_E_INVALID_ARG: i32 = -3;
pub const FT_E_PANIC: i32 = -4;
pub const FT_E_IO: i32 = -5;
pub const FT_E_NO_SPACE: i32 = -6;
pub const FT_E_BAD_TORRENT: i32 = -7;
pub const FT_E_DUPLICATE: i32 = -8;
pub const FT_E_UNSAFE_PATH: i32 = -9;
pub const FT_E_RESOURCE: i32 = -10;
pub const FT_E_NOT_FOUND: i32 = -11;
pub const FT_E_NOT_COMPLETE: i32 = -12;
/// A stream read waited its whole deadline (the pieces did not arrive): not a lost source.
pub const FT_E_TIMEOUT: i32 = -13;
/// A stream read was cancelled (`ft_stream_cancel_read(s)`, or the stream is closing): nothing was copied.
pub const FT_E_CANCELLED: i32 = -14;
/// The stream's torrent is being removed: every open and read is refused.
pub const FT_E_REMOVED: i32 = -15;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FtBuf { pub ptr: *mut u8, pub len: usize }
impl FtBuf { pub const EMPTY: FtBuf = FtBuf { ptr: std::ptr::null_mut(), len: 0 }; }

#[cfg(unix)] pub type FtFileHandle = std::os::raw::c_int;
#[cfg(windows)] pub type FtFileHandle = isize;
/// -1 on every platform: an invalid fd, and INVALID_HANDLE_VALUE on Windows.
pub const FT_INVALID_FILE: FtFileHandle = -1;

thread_local! { static LAST_ERROR: RefCell<Option<String>> = const { RefCell::new(None) }; }
fn set_error(m: String) { LAST_ERROR.with(|e| *e.borrow_mut() = Some(m)); }

/// pointer → allocation length. A second free is detected only *before* the address is reused (a
/// diagnostic, not a guarantee: exactly one free per buffer). Freed memory is never read.
fn buffers() -> &'static Mutex<HashMap<usize, usize>> { static B: OnceLock<Mutex<HashMap<usize, usize>>> = OnceLock::new(); B.get_or_init(Default::default) }
pub static DOUBLE_FREES: AtomicU32 = AtomicU32::new(0);
pub fn live_buffers() -> usize { buffers().lock().len() }

fn make_buf(s: &[u8], nul: bool) -> FtBuf {
    if s.is_empty() && !nul { return FtBuf::EMPTY; }
    let mut v = s.to_vec();
    if nul { v.push(0); }
    let b = v.into_boxed_slice();
    let alloc = b.len();
    let len = alloc - usize::from(nul);
    let ptr = Box::into_raw(b) as *mut u8;
    buffers().lock().insert(ptr as usize, alloc);
    FtBuf { ptr, len }
}

/// Sessions: an opaque u64 = (generation << 32) | slot; one slot per generation, so stale ids never
/// alias. Calls take a read guard; shutdown marks the slot closed first, then takes the write guard,
/// so it waits for in-flight calls and every later call gets FT_E_SHUT_DOWN.
struct Slot { generation: u32, engine: Option<Arc<RwLock<Option<Engine>>>> }
fn sessions() -> &'static Mutex<HashMap<u32, Slot>> { static S: OnceLock<Mutex<HashMap<u32, Slot>>> = OnceLock::new(); S.get_or_init(Default::default) }
static NEXT_GEN: AtomicU32 = AtomicU32::new(1);
fn lifecycle() -> &'static Mutex<()> { static L: OnceLock<Mutex<()>> = OnceLock::new(); L.get_or_init(Default::default) }

enum Lookup { Live(Arc<RwLock<Option<Engine>>>), ShutDown, Invalid }
fn lookup(h: u64) -> Lookup {
    let slot = (h & 0xFFFF_FFFF) as u32;
    let generation = (h >> 32) as u32;
    match sessions().lock().get(&slot) {
        Some(s) if s.generation == generation => match &s.engine { Some(e) => Lookup::Live(e.clone()), None => Lookup::ShutDown },
        _ => Lookup::Invalid,
    }
}

fn code_of(e: &anyhow::Error) -> i32 {
    let m = format!("{e:#}");
    for (tag, code) in [("FT_E_UNSAFE_PATH", FT_E_UNSAFE_PATH), ("FT_E_BAD_TORRENT", FT_E_BAD_TORRENT), ("FT_E_NO_SPACE", FT_E_NO_SPACE),
        ("FT_E_INVALID_ARG", FT_E_INVALID_ARG), ("FT_E_NOT_FOUND", FT_E_NOT_FOUND), ("FT_E_RESOURCE", FT_E_RESOURCE),
        ("FT_E_NOT_COMPLETE", FT_E_NOT_COMPLETE), ("FT_E_DUPLICATE", FT_E_DUPLICATE), ("FT_E_REMOVED", FT_E_REMOVED)] {
        if m.contains(tag) { return code; }
    }
    if let Some(io) = e.downcast_ref::<std::io::Error>() { if io.raw_os_error() == Some(28) || io.raw_os_error() == Some(112) { return FT_E_NO_SPACE; } }
    FT_E_IO
}

fn guard(f: impl FnOnce() -> i32) -> i32 {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(c) => c,
        Err(p) => {
            let why = p.downcast_ref::<&str>().map(|s| s.to_string()).or_else(|| p.downcast_ref::<String>().cloned()).unwrap_or_else(|| "?".into());
            set_error(format!("panic: {why}"));
            FT_E_PANIC
        }
    }
}

/// Runs [f] on the live engine of [h], mapping errors to codes.
fn with_engine(h: u64, f: impl FnOnce(&Engine) -> anyhow::Result<()>) -> i32 {
    let e = match lookup(h) { Lookup::Live(e) => e, Lookup::ShutDown => return FT_E_SHUT_DOWN, Lookup::Invalid => return FT_E_INVALID_HANDLE };
    let g = e.read();
    let Some(engine) = g.as_ref() else { return FT_E_SHUT_DOWN };
    match f(engine) { Ok(()) => FT_OK, Err(e) => { set_error(format!("{e:#}")); code_of(&e) } }
}

unsafe fn cstr<'a>(p: *const c_char) -> Option<&'a str> { if p.is_null() { None } else { unsafe { CStr::from_ptr(p) }.to_str().ok() } }
fn tid(id: u64) -> anyhow::Result<usize> { if id == 0 { anyhow::bail!("FT_E_INVALID_ARG: id 0") } else { Ok((id - 1) as usize) } }
fn selection(json: Option<&str>) -> anyhow::Result<Option<Vec<usize>>> {
    json.map(|j| serde_json::from_str::<Vec<usize>>(j).map_err(|e| anyhow::anyhow!("FT_E_INVALID_ARG: selection: {e}"))).transpose()
}

/// Parses `network_policy_json`: `{"allow_lan": bool, "dht": bool, "trackers": bool}`. The test-only
/// `allow_loopback` field is refused unless the crate is built with the `test-policy` feature.
fn options(listen_port: u16, json: Option<&str>) -> Result<EngineOptions, String> {
    let pol: serde_json::Value = match json { Some(j) => serde_json::from_str(j).map_err(|e| format!("policy: {e}"))?, None => serde_json::json!({}) };
    let lan = pol.get("allow_lan").and_then(|v| v.as_bool()).unwrap_or(false);
    let mut o = EngineOptions::production(if listen_port == 0 { None } else { Some(listen_port) }, lan);
    if let Some(d) = pol.get("dht").and_then(|v| v.as_bool()) { o.dht = d; }
    if let Some(t) = pol.get("trackers").and_then(|v| v.as_bool()) { o.trackers = t; }
    if pol.get("allow_loopback").and_then(|v| v.as_bool()) == Some(true) {
        #[cfg(feature = "test-policy")] { o.policy = crate::policy::Policy::for_tests(); }
        #[cfg(not(feature = "test-policy"))] { return Err("allow_loopback is a test-only field; this build refuses it".into()); }
    }
    Ok(o)
}

/// # Safety
/// Strings are NUL-terminated UTF-8; `network_policy_json` may be NULL (production defaults); `out`
/// non-NULL. `state_dir` holds Fidelis' engine state (the DHT routing table, `dht.json`); librqbit's
/// own session persistence is not used.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_session_new(state_dir: *const c_char, payload_root: *const c_char, listen_port: u16, network_policy_json: *const c_char, out: *mut u64) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = 0; }
        let Some(state) = (unsafe { cstr(state_dir) }) else { set_error("state_dir is NULL or not UTF-8".into()); return FT_E_INVALID_ARG; };
        let Some(root) = (unsafe { cstr(payload_root) }) else { set_error("payload_root is NULL or not UTF-8".into()); return FT_E_INVALID_ARG; };
        let opts = match options(listen_port, unsafe { cstr(network_policy_json) }) { Ok(o) => o, Err(m) => { set_error(m); return FT_E_INVALID_ARG; } };
        let _l = lifecycle().lock();
        if sessions().lock().values().any(|s| s.engine.is_some()) { set_error("a session is already live".into()); return FT_E_DUPLICATE; }
        if let Err(e) = std::fs::create_dir_all(state) { set_error(format!("state_dir: {e}")); return FT_E_IO; }
        let mut opts = opts;
        opts.state_dir = Some(std::path::PathBuf::from(state));
        match Engine::new(std::path::Path::new(root), opts) {
            Ok(e) => {
                let generation = NEXT_GEN.fetch_add(1, Ordering::Relaxed);
                sessions().lock().insert(generation, Slot { generation, engine: Some(Arc::new(RwLock::new(Some(e)))) });
                unsafe { *out = ((generation as u64) << 32) | generation as u64; }
                FT_OK
            }
            Err(e) => { set_error(format!("{e:#}")); FT_E_IO }
        }
    })
}

/// Blocks while it stops every torrent and joins the runtime. Never call it on a UI thread.
#[unsafe(no_mangle)]
pub extern "C" fn ft_shutdown(h: u64) -> i32 {
    guard(|| {
        let _l = lifecycle().lock();
        let e = match lookup(h) { Lookup::Live(e) => e, Lookup::ShutDown => return FT_OK, Lookup::Invalid => return FT_E_INVALID_HANDLE };
        if let Some(s) = sessions().lock().get_mut(&((h & 0xFFFF_FFFF) as u32)) { s.engine = None; } // closing: later calls get FT_E_SHUT_DOWN
        if let Some(mut engine) = e.write().take() { engine.shutdown(); } // waits for in-flight calls
        FT_OK
    })
}

/// # Safety
/// `group` NUL-terminated; `bytes` is `len` readable bytes; `selected_json` (a JSON array of file
/// indexes) may be NULL for all files; `mode` 0 = new, 1 = resume; `out_id` non-NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_add_torrent(h: u64, group: *const c_char, bytes: *const u8, len: usize, selected_json: *const c_char, mode: i32, out_id: *mut u64) -> i32 {
    guard(|| {
        if out_id.is_null() { set_error("out_id is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out_id = 0; }
        let Some(group) = (unsafe { cstr(group) }) else { set_error("group is NULL".into()); return FT_E_INVALID_ARG; };
        if bytes.is_null() && len > 0 { set_error("bytes is NULL".into()); return FT_E_INVALID_ARG; }
        let data = if len == 0 { &[][..] } else { unsafe { std::slice::from_raw_parts(bytes, len) } };
        let sel = unsafe { cstr(selected_json) };
        with_engine(h, |e| {
            let id = e.add_torrent(group, data, selection(sel)?, if mode == 1 { Mode::Resume } else { Mode::New }, vec![])?;
            unsafe { *out_id = id as u64 + 1; }
            Ok(())
        })
    })
}

/// # Safety
/// Strings NUL-terminated; `selected_json` may be NULL; `out_id` non-NULL. Blocks until the metadata
/// has arrived (bounded), so call it off the UI thread.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_add_magnet(h: u64, group: *const c_char, magnet: *const c_char, selected_json: *const c_char, out_id: *mut u64) -> i32 {
    guard(|| {
        if out_id.is_null() { set_error("out_id is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out_id = 0; }
        let (Some(group), Some(magnet)) = (unsafe { cstr(group) }, unsafe { cstr(magnet) }) else { set_error("group or magnet is NULL".into()); return FT_E_INVALID_ARG; };
        if !magnet.starts_with("magnet:") { set_error("not a magnet link".into()); return FT_E_INVALID_ARG; }
        let sel = unsafe { cstr(selected_json) };
        with_engine(h, |e| { let id = e.add_magnet(group, magnet, selection(sel)?, vec![])?; unsafe { *out_id = id as u64 + 1; } Ok(()) })
    })
}

/// Adds a peer to a torrent (a test and LAN aid); the network policy still applies.
///
/// # Safety
/// `addr` is a NUL-terminated socket address such as "192.168.1.5:6881".
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_add_peer(h: u64, id: u64, addr: *const c_char) -> i32 {
    guard(|| {
        let Some(a) = (unsafe { cstr(addr) }).and_then(|s| s.parse().ok()) else { set_error("addr is not a socket address".into()); return FT_E_INVALID_ARG; };
        with_engine(h, |e| e.add_peer(tid(id)?, a))
    })
}

unsafe fn json_out(out: *mut FtBuf, s: anyhow::Result<String>) -> anyhow::Result<()> {
    let s = s?;
    unsafe { *out = make_buf(s.as_bytes(), false); }
    Ok(())
}

macro_rules! json_call {
    ($name:ident, |$e:ident, $id:ident| $body:expr) => {
        /// # Safety
        /// `out` must be non-NULL; free the buffer with `ft_buf_free`.
        #[unsafe(no_mangle)]
        pub unsafe extern "C" fn $name(h: u64, $id: u64, out: *mut FtBuf) -> i32 {
            guard(|| {
                if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
                unsafe { *out = FtBuf::EMPTY; }
                with_engine(h, |$e| unsafe { json_out(out, $body) })
            })
        }
    };
}
json_call!(ft_status_json, |e, id| tid(id).and_then(|i| e.status_json(i)));
json_call!(ft_metadata_json, |e, id| tid(id).and_then(|i| e.metadata_json(i)));

/// # Safety
/// `out` must be non-NULL; free the buffer with `ft_buf_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_list_groups_json(h: u64, out: *mut FtBuf) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = FtBuf::EMPTY; }
        with_engine(h, |e| unsafe { json_out(out, Ok(e.list_groups_json())) })
    })
}

/// # Safety
/// `selected_json` is a NUL-terminated JSON array; `out_id` non-NULL (the torrent is re-added under a new id).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_select_files(h: u64, id: u64, selected_json: *const c_char, out_id: *mut u64) -> i32 {
    guard(|| {
        if out_id.is_null() { set_error("out_id is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out_id = 0; }
        let Some(sel) = (unsafe { cstr(selected_json) }) else { set_error("selection is NULL".into()); return FT_E_INVALID_ARG; };
        with_engine(h, |e| { let n = e.select_files(tid(id)?, selection(Some(sel))?.unwrap_or_default())?; unsafe { *out_id = n as u64 + 1; } Ok(()) })
    })
}

#[unsafe(no_mangle)] pub extern "C" fn ft_pause(h: u64, id: u64) -> i32 { guard(|| with_engine(h, |e| e.pause(tid(id)?))) }
#[unsafe(no_mangle)] pub extern "C" fn ft_resume(h: u64, id: u64) -> i32 { guard(|| with_engine(h, |e| e.resume(tid(id)?))) }
#[unsafe(no_mangle)] pub extern "C" fn ft_remove(h: u64, id: u64, delete_payload: bool) -> i32 { guard(|| with_engine(h, |e| e.remove(tid(id)?, delete_payload))) }
#[unsafe(no_mangle)] pub extern "C" fn ft_set_seeding(h: u64, id: u64, on: bool) -> i32 { guard(|| with_engine(h, |e| e.set_seeding(tid(id)?, on))) }
#[unsafe(no_mangle)] pub extern "C" fn ft_set_limits(h: u64, down_bps: u32, up_bps: u32) -> i32 { guard(|| with_engine(h, |e| { e.set_limits(down_bps, up_bps); Ok(()) })) }
#[unsafe(no_mangle)] pub extern "C" fn ft_set_lan(h: u64, on: bool) -> i32 { guard(|| with_engine(h, |e| e.set_lan(on))) }

/// A new, independent read-only handle of a completed file; ownership passes to the caller, who
/// closes it. It stays valid after `ft_remove` and `ft_shutdown`.
///
/// # Safety
/// `out` must be non-NULL; on failure it holds `FT_INVALID_FILE`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_open_file(h: u64, id: u64, index: u32, out: *mut FtFileHandle) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = FT_INVALID_FILE; }
        with_engine(h, |e| {
            let f = e.open_file(tid(id)?, index as usize)?;
            #[cfg(unix)] { use std::os::unix::io::IntoRawFd; unsafe { *out = f.into_raw_fd(); } }
            #[cfg(windows)] { use std::os::windows::io::IntoRawHandle; unsafe { *out = f.into_raw_handle() as isize; } }
            Ok(())
        })
    })
}

// ---- streaming (C8) ---------------------------------------------------------------------------------

/// Runs [f] on the live engine of [h]; [f] returns the code itself (stream reads have several outcomes).
fn with_engine_code(h: u64, f: impl FnOnce(&Engine) -> anyhow::Result<i32>) -> i32 {
    let e = match lookup(h) { Lookup::Live(e) => e, Lookup::ShutDown => return FT_E_SHUT_DOWN, Lookup::Invalid => return FT_E_INVALID_HANDLE };
    let g = e.read();
    let Some(engine) = g.as_ref() else { return FT_E_SHUT_DOWN };
    match f(engine) { Ok(c) => c, Err(e) => { set_error(format!("{e:#}")); code_of(&e) } }
}

/// Opens a stream of file [file] of torrent [id]. `out` receives a stream id (generation-tagged).
///
/// # Safety
/// `out` must be non-NULL; on failure it holds 0.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_stream_open(h: u64, id: u64, file: u32, out: *mut u64) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = 0; }
        with_engine(h, |e| { let sid = e.stream_open(tid(id)?, file as usize)?; unsafe { *out = sid; } Ok(()) })
    })
}

/// Reads up to [len] bytes at [offset] of the stream's file, waiting at most [timeout_ms] for pieces.
/// FT_OK with `*out_n` bytes (0 = end of file); FT_E_TIMEOUT; FT_E_CANCELLED (nothing copied);
/// FT_E_REMOVED. Several reads of one stream may run at once (they are served one by one).
///
/// # Safety
/// `buf` must hold [len] writable bytes; `out_n` must be non-NULL (0 on failure).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_stream_read(h: u64, stream: u64, read_id: u64, offset: u64, buf: *mut u8, len: usize, timeout_ms: u32, out_n: *mut usize) -> i32 {
    guard(|| {
        if out_n.is_null() || (buf.is_null() && len > 0) { set_error("buf or out_n is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out_n = 0; }
        if len == 0 { return FT_OK; }
        let b = unsafe { std::slice::from_raw_parts_mut(buf, len) };
        with_engine_code(h, |e| {
            use crate::stream::ReadOutcome as R;
            Ok(match e.stream_read(stream, read_id, offset, b, std::time::Duration::from_millis(timeout_ms as u64))? {
                R::Bytes(n) => { unsafe { *out_n = n; } FT_OK }
                R::Eof => FT_OK,
                R::Timeout => FT_E_TIMEOUT,
                R::Cancelled => FT_E_CANCELLED,
                R::Removed => FT_E_REMOVED,
            })
        })
    })
}

#[unsafe(no_mangle)] pub extern "C" fn ft_stream_cancel_read(h: u64, stream: u64, read_id: u64) -> i32 { guard(|| with_engine(h, |e| e.stream_cancel_read(stream, read_id))) }
#[unsafe(no_mangle)] pub extern "C" fn ft_stream_cancel_reads(h: u64, stream: u64) -> i32 { guard(|| with_engine(h, |e| e.stream_cancel_reads(stream))) }
/// Cancels the stream's reads, waits for them to return (bounded), then frees it.
#[unsafe(no_mangle)] pub extern "C" fn ft_stream_close(h: u64, stream: u64) -> i32 { guard(|| with_engine(h, |e| e.stream_close(stream))) }

/// `{"file_len", "have": [[start, end), ...], "finished", "state"}`; only hash-verified pieces count.
///
/// # Safety
/// `out` must be non-NULL; free the buffer with `ft_buf_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_stream_status_json(h: u64, stream: u64, out: *mut FtBuf) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = FtBuf::EMPTY; }
        with_engine(h, |e| { let j = e.stream_status_json(stream)?; unsafe { *out = make_buf(j.as_bytes(), true); } Ok(()) })
    })
}

/// The same JSON as `ft_stream_status_json`, for file [file] of torrent [id] without a stream.
///
/// # Safety
/// `out` must be non-NULL; free the buffer with `ft_buf_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_file_status_json(h: u64, id: u64, file: u32, out: *mut FtBuf) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = FtBuf::EMPTY; }
        with_engine(h, |e| { let j = e.file_status_json(tid(id)?, file as usize)?; unsafe { *out = make_buf(j.as_bytes(), true); } Ok(()) })
    })
}

/// Removes a stream group: Removing now (opens and reads refused, reads woken, seeding stopped);
/// Removed when its last stream closes. Poll `ft_group_state`.
#[unsafe(no_mangle)] pub extern "C" fn ft_group_remove(h: u64, id: u64, delete_payload: bool) -> i32 { guard(|| with_engine(h, |e| e.group_remove(tid(id)?, delete_payload))) }

/// 0 active, 1 removing, 2 removed.
///
/// # Safety
/// `out` must be non-NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_group_state(h: u64, id: u64, out: *mut i32) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        with_engine(h, |e| {
            let v = match e.group_state(tid(id)?) { crate::stream::GroupState::Active => 0, crate::stream::GroupState::Removing => 1, crate::stream::GroupState::Removed => 2 };
            unsafe { *out = v; } Ok(())
        })
    })
}

/// The calling thread's last error, UTF-8 with a terminating NUL (`len` excludes it); `{NULL, 0}` = none.
/// Read and copy it on the same thread, right after the failing call.
#[unsafe(no_mangle)]
pub extern "C" fn ft_last_error_message() -> FtBuf {
    LAST_ERROR.with(|e| e.borrow().as_ref().map(|m| make_buf(m.as_bytes(), true)).unwrap_or(FtBuf::EMPTY))
}

/// Frees a buffer exactly once. `{NULL, 0}` is a no-op; an unknown pointer is ignored and counted.
#[unsafe(no_mangle)]
pub extern "C" fn ft_buf_free(b: FtBuf) {
    if b.ptr.is_null() { return; }
    let Some(alloc) = buffers().lock().remove(&(b.ptr as usize)) else { DOUBLE_FREES.fetch_add(1, Ordering::Relaxed); return; };
    unsafe { drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(b.ptr, alloc))) };
}
