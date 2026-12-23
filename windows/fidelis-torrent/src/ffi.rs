//! The C ABI (docs: plan step 7). Every entry point catches panics, sets its outputs to their failure
//! values on entry, and returns a stable error code; messages come from `ft_last_error_message`.

use crate::engine::{Engine, EngineOptions};
use crate::storage::Mode;
use parking_lot::Mutex;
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

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FtBuf { pub ptr: *mut u8, pub len: usize }
impl FtBuf { const EMPTY: FtBuf = FtBuf { ptr: std::ptr::null_mut(), len: 0 }; }

thread_local! { static LAST_ERROR: RefCell<Option<String>> = const { RefCell::new(None) }; }

fn set_error(m: String) { LAST_ERROR.with(|e| *e.borrow_mut() = Some(m)); }

/// Live buffers, so a second free is detected *before reuse* (a diagnostic, not a guarantee:
/// the contract is exactly one free per buffer). Freed memory is never dereferenced.
/// pointer → allocation length (the registry is the only place the length is read from when freeing).
fn buffers() -> &'static Mutex<HashMap<usize, usize>> { static B: OnceLock<Mutex<HashMap<usize, usize>>> = OnceLock::new(); B.get_or_init(Default::default) }
pub static DOUBLE_FREES: AtomicU32 = AtomicU32::new(0);

fn make_buf(s: &[u8], nul: bool) -> FtBuf {
    if s.is_empty() && !nul { return FtBuf::EMPTY; }
    let mut v = s.to_vec();
    if nul { v.push(0); }
    let b = v.into_boxed_slice();
    let alloc = b.len();
    let len = alloc - if nul { 1 } else { 0 };
    let ptr = Box::into_raw(b) as *mut u8;
    buffers().lock().insert(ptr as usize, alloc);
    FtBuf { ptr, len }
}

/// Sessions: an opaque u64 = (generation << 32) | slot. Stale, freed or unknown ids never alias.
struct Slot { generation: u32, engine: Option<Arc<Mutex<Option<Engine>>>> }
fn sessions() -> &'static Mutex<HashMap<u32, Slot>> { static S: OnceLock<Mutex<HashMap<u32, Slot>>> = OnceLock::new(); S.get_or_init(Default::default) }
static NEXT_GEN: AtomicU32 = AtomicU32::new(1);
/// One session per process; creation and shutdown are serialised.
fn lifecycle() -> &'static Mutex<()> { static L: OnceLock<Mutex<()>> = OnceLock::new(); L.get_or_init(Default::default) }

enum Lookup { Live(Arc<Mutex<Option<Engine>>>), ShutDown, Invalid }
fn lookup(h: u64) -> Lookup {
    let slot = (h & 0xFFFF_FFFF) as u32; let generation = (h >> 32) as u32;
    match sessions().lock().get(&slot) {
        Some(s) if s.generation == generation => match &s.engine { Some(e) => Lookup::Live(e.clone()), None => Lookup::ShutDown },
        _ => Lookup::Invalid,
    }
}

fn code_of(e: &anyhow::Error) -> i32 {
    let m = format!("{e:#}");
    for (tag, code) in [("FT_E_UNSAFE_PATH", FT_E_UNSAFE_PATH), ("FT_E_BAD_TORRENT", FT_E_BAD_TORRENT), ("FT_E_NO_SPACE", FT_E_NO_SPACE),
        ("FT_E_INVALID_ARG", FT_E_INVALID_ARG), ("FT_E_NOT_FOUND", FT_E_NOT_FOUND), ("FT_E_RESOURCE", FT_E_RESOURCE)] {
        if m.contains(tag) { return code; }
    }
    FT_E_IO
}

fn guard(f: impl FnOnce() -> i32) -> i32 {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(c) => c,
        Err(p) => { set_error(format!("panic: {}", p.downcast_ref::<&str>().copied().or(p.downcast_ref::<String>().map(|s| s.as_str())).unwrap_or("?"))); FT_E_PANIC }
    }
}

unsafe fn cstr<'a>(p: *const c_char) -> Option<&'a str> { if p.is_null() { None } else { unsafe { CStr::from_ptr(p) }.to_str().ok() } }

/// # Safety
/// `payload_root` is a NUL-terminated UTF-8 string borrowed for the call; `out` must be non-NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_session_new(payload_root: *const c_char, listen_port: u16, out: *mut u64) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = 0; }
        let Some(root) = (unsafe { cstr(payload_root) }) else { set_error("payload_root is NULL or not UTF-8".into()); return FT_E_INVALID_ARG; };
        let _l = lifecycle().lock();
        if sessions().lock().values().any(|s| s.engine.is_some()) { set_error("a session is already live".into()); return FT_E_DUPLICATE; }
        match Engine::new(std::path::Path::new(root), EngineOptions { dht: false, listen_port: if listen_port == 0 { None } else { Some(listen_port) } }) {
            Ok(e) => {
                let generation = NEXT_GEN.fetch_add(1, Ordering::Relaxed);
                let slot = generation; // one slot per generation: an old id can never refer to a new session
                sessions().lock().insert(slot, Slot { generation, engine: Some(Arc::new(Mutex::new(Some(e)))) });
                unsafe { *out = ((generation as u64) << 32) | slot as u64; }
                FT_OK
            }
            Err(e) => { set_error(format!("{e:#}")); FT_E_IO }
        }
    })
}

/// Blocks while it stops every torrent and joins the runtime. Never call on a UI thread.
#[unsafe(no_mangle)]
pub extern "C" fn ft_shutdown(h: u64) -> i32 {
    guard(|| {
        let _l = lifecycle().lock();
        let e = match lookup(h) { Lookup::Live(e) => e, Lookup::ShutDown => return FT_OK, Lookup::Invalid => return FT_E_INVALID_HANDLE };
        if let Some(mut engine) = e.lock().take() { engine.shutdown(); }
        if let Some(s) = sessions().lock().get_mut(&((h & 0xFFFF_FFFF) as u32)) { s.engine = None; }
        FT_OK
    })
}

/// # Safety
/// `group` is NUL-terminated UTF-8; `bytes` is `len` readable bytes; `out_id` must be non-NULL.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_add_torrent(h: u64, group: *const c_char, bytes: *const u8, len: usize, out_id: *mut u64) -> i32 {
    guard(|| {
        if out_id.is_null() { set_error("out_id is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out_id = 0; }
        let Some(group) = (unsafe { cstr(group) }) else { set_error("group is NULL".into()); return FT_E_INVALID_ARG; };
        if bytes.is_null() && len > 0 { set_error("bytes is NULL".into()); return FT_E_INVALID_ARG; }
        let data = if len == 0 { &[][..] } else { unsafe { std::slice::from_raw_parts(bytes, len) } };
        let e = match lookup(h) { Lookup::Live(e) => e, Lookup::ShutDown => return FT_E_SHUT_DOWN, Lookup::Invalid => return FT_E_INVALID_HANDLE };
        let g = e.lock();
        let Some(engine) = g.as_ref() else { return FT_E_SHUT_DOWN };
        match engine.add_torrent(group, data, None, Mode::New, vec![]) {
            Ok(id) => { unsafe { *out_id = id as u64 + 1; } FT_OK } // 0 is never a valid id
            Err(e) => { set_error(format!("{e:#}")); code_of(&e) }
        }
    })
}

/// # Safety
/// `out` must be non-NULL; the buffer is freed with `ft_buf_free`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ft_status_json(h: u64, id: u64, out: *mut FtBuf) -> i32 {
    guard(|| {
        if out.is_null() { set_error("out is NULL".into()); return FT_E_INVALID_ARG; }
        unsafe { *out = FtBuf::EMPTY; }
        if id == 0 { return FT_E_INVALID_ARG; }
        let e = match lookup(h) { Lookup::Live(e) => e, Lookup::ShutDown => return FT_E_SHUT_DOWN, Lookup::Invalid => return FT_E_INVALID_HANDLE };
        let g = e.lock();
        let Some(engine) = g.as_ref() else { return FT_E_SHUT_DOWN };
        match engine.status_json((id - 1) as usize) {
            Ok(s) => { unsafe { *out = make_buf(s.as_bytes(), false); } FT_OK }
            Err(e) => { set_error(format!("{e:#}")); code_of(&e) }
        }
    })
}

/// The calling thread's last error, as UTF-8 with a terminating NUL (`len` excludes it); `{NULL, 0}` = none.
#[unsafe(no_mangle)]
pub extern "C" fn ft_last_error_message() -> FtBuf {
    LAST_ERROR.with(|e| e.borrow().as_ref().map(|m| make_buf(m.as_bytes(), true)).unwrap_or(FtBuf::EMPTY))
}

/// Frees a buffer exactly once. `{NULL, 0}` is a no-op; an unknown pointer is ignored and counted.
#[unsafe(no_mangle)]
pub extern "C" fn ft_buf_free(b: FtBuf) {
    if b.ptr.is_null() { return; }
    // Removed from the registry *before* the memory is released; freed memory is never read.
    let Some(alloc) = buffers().lock().remove(&(b.ptr as usize)) else { DOUBLE_FREES.fetch_add(1, Ordering::Relaxed); return; };
    unsafe { drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(b.ptr, alloc))) };
}

/// Live buffers (tests).
pub fn live_buffers() -> usize { buffers().lock().len() }
