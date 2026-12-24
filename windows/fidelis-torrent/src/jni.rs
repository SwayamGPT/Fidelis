//! Android: a thin JNI shim over the C ABI (plan step 7, "Android over a JNI shim", arm64-v8a only).
//! Every function returns the same stable code as the C ABI and writes its outputs into the array it
//! was given; the message of a failure comes from `lastError` on the same thread. Kotlin:
//! `com.fidelis.torrent.TorrentJni`.

use crate::ffi::*;
use jni::objects::{JByteArray, JClass, JIntArray, JLongArray, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jstring};
use jni::JNIEnv;
use std::ffi::CString;

fn cs(env: &mut JNIEnv, s: &JString) -> Option<CString> {
    if s.is_null() { return None; }
    env.get_string(s).ok().and_then(|j| CString::new(String::from(j)).ok())
}
fn ptr(c: &Option<CString>) -> *const std::ffi::c_char { c.as_ref().map(|c| c.as_ptr()).unwrap_or(std::ptr::null()) }
fn put_long(env: &mut JNIEnv, out: &JLongArray, v: u64) { let _ = env.set_long_array_region(out, 0, &[v as jlong]); }

fn put_buf(env: &mut JNIEnv, out: &JObjectArray, b: FtBuf) {
    if b.ptr.is_null() { return; }
    let text = String::from_utf8_lossy(unsafe { std::slice::from_raw_parts(b.ptr, b.len) }).into_owned();
    ft_buf_free(b);
    if let Ok(js) = env.new_string(text) { let _ = env.set_object_array_element(out, 0, js); }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_sessionNew<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, state: JString<'l>, root: JString<'l>, port: jint, policy: JString<'l>, out: JLongArray<'l>) -> jint {
    let (s, r, p) = (cs(&mut env, &state), cs(&mut env, &root), cs(&mut env, &policy));
    let mut h = 0u64;
    let rc = unsafe { ft_session_new(ptr(&s), ptr(&r), port as u16, ptr(&p), &mut h) };
    put_long(&mut env, &out, h);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_shutdown<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, h: jlong) -> jint { ft_shutdown(h as u64) }

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_addTorrent<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, group: JString<'l>, bytes: JByteArray<'l>, sel: JString<'l>, mode: jint, out: JLongArray<'l>) -> jint {
    let g = cs(&mut env, &group); let s = cs(&mut env, &sel);
    let data = env.convert_byte_array(&bytes).unwrap_or_default();
    let mut id = 0u64;
    let rc = unsafe { ft_add_torrent(h as u64, ptr(&g), data.as_ptr(), data.len(), ptr(&s), mode, &mut id) };
    put_long(&mut env, &out, id);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_addMagnet<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, group: JString<'l>, magnet: JString<'l>, sel: JString<'l>, out: JLongArray<'l>) -> jint {
    let (g, m, s) = (cs(&mut env, &group), cs(&mut env, &magnet), cs(&mut env, &sel));
    let mut id = 0u64;
    let rc = unsafe { ft_add_magnet(h as u64, ptr(&g), ptr(&m), ptr(&s), &mut id) };
    put_long(&mut env, &out, id);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_addPeer<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, id: jlong, addr: JString<'l>) -> jint {
    let a = cs(&mut env, &addr);
    unsafe { ft_add_peer(h as u64, id as u64, ptr(&a)) }
}

/// which: 0 status, 1 metadata, 2 groups (id ignored).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_json<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, which: jint, h: jlong, id: jlong, out: JObjectArray<'l>) -> jint {
    let mut b = FtBuf::EMPTY;
    let rc = unsafe { match which { 0 => ft_status_json(h as u64, id as u64, &mut b), 1 => ft_metadata_json(h as u64, id as u64, &mut b), _ => ft_list_groups_json(h as u64, &mut b) } };
    put_buf(&mut env, &out, b);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_selectFiles<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, id: jlong, sel: JString<'l>, out: JLongArray<'l>) -> jint {
    let s = cs(&mut env, &sel);
    let mut n = 0u64;
    let rc = unsafe { ft_select_files(h as u64, id as u64, ptr(&s), &mut n) };
    put_long(&mut env, &out, n);
    rc
}

/// which: 0 pause, 1 resume, 2 remove(flag = delete payload), 3 seeding(flag), 4 limits(a, b), 5 lan(flag).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_control<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, which: jint, h: jlong, id: jlong, flag: jboolean, a: jint, b: jint) -> jint {
    let (h, id, f) = (h as u64, id as u64, flag != 0);
    match which { 0 => ft_pause(h, id), 1 => ft_resume(h, id), 2 => ft_remove(h, id, f), 3 => ft_set_seeding(h, id, f), 4 => ft_set_limits(h, a as u32, b as u32), 5 => ft_set_lan(h, f), _ => FT_E_INVALID_ARG }
}

/// The descriptor is a new, owned fd (Kotlin adopts it with ParcelFileDescriptor.adoptFd); -1 on failure.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_openFile<'l>(env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, id: jlong, index: jint, out: JIntArray<'l>) -> jint {
    let mut fd: FtFileHandle = FT_INVALID_FILE;
    let rc = unsafe { ft_open_file(h as u64, id as u64, index as u32, &mut fd) };
    let _ = env.set_int_array_region(&out, 0, &[fd]);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_lastError<'l>(env: JNIEnv<'l>, _c: JClass<'l>) -> jstring {
    let b = ft_last_error_message();
    let text = if b.ptr.is_null() { String::new() } else { let t = String::from_utf8_lossy(unsafe { std::slice::from_raw_parts(b.ptr, b.len) }).into_owned(); ft_buf_free(b); t };
    env.new_string(text).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

// ---- streaming (C8) -------------------------------------------------------------------------------

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_streamOpen<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, id: jlong, file: jint, out: JLongArray<'l>) -> jint {
    let mut sid = 0u64;
    let rc = unsafe { ft_stream_open(h as u64, id as u64, file as u32, &mut sid) };
    put_long(&mut env, &out, sid);
    rc
}

/// Reads into a native buffer, then copies the bytes read into `buf[off..]` (nothing on failure).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_streamRead<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, stream: jlong, read_id: jlong, offset: jlong,
    buf: JByteArray<'l>, off: jint, len: jint, timeout_ms: jint, out_n: JIntArray<'l>) -> jint {
    if len <= 0 || off < 0 || timeout_ms < 0 { return FT_E_INVALID_ARG; }
    let mut tmp = vec![0u8; len as usize];
    let mut n = 0usize;
    let rc = unsafe { ft_stream_read(h as u64, stream as u64, read_id as u64, offset as u64, tmp.as_mut_ptr(), tmp.len(), timeout_ms as u32, &mut n) };
    if rc == FT_OK && n > 0 {
        let signed: Vec<i8> = tmp[..n].iter().map(|b| *b as i8).collect();
        if env.set_byte_array_region(&buf, off, &signed).is_err() { return FT_E_INVALID_ARG; }
    }
    let _ = env.set_int_array_region(&out_n, 0, &[n as jint]);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_streamControl<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, which: jint, h: jlong, stream: jlong, read_id: jlong) -> jint {
    match which {
        0 => ft_stream_cancel_read(h as u64, stream as u64, read_id as u64),
        1 => ft_stream_cancel_reads(h as u64, stream as u64),
        2 => ft_stream_close(h as u64, stream as u64),
        _ => FT_E_INVALID_ARG,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_streamStatus<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, stream: jlong, out: JObjectArray<'l>) -> jint {
    let mut b = FtBuf::EMPTY;
    let rc = unsafe { ft_stream_status_json(h as u64, stream as u64, &mut b) };
    put_buf(&mut env, &out, b);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_groupRemove<'l>(_env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, id: jlong, delete_payload: jboolean) -> jint {
    ft_group_remove(h as u64, id as u64, delete_payload != 0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_groupState<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, id: jlong, out: JIntArray<'l>) -> jint {
    let mut v = 0i32;
    let rc = unsafe { ft_group_state(h as u64, id as u64, &mut v) };
    let _ = env.set_int_array_region(&out, 0, &[v]);
    rc
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fidelis_torrent_TorrentJni_fileStatus<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>, h: jlong, id: jlong, file: jint, out: JObjectArray<'l>) -> jint {
    let mut b = FtBuf::EMPTY;
    let rc = unsafe { ft_file_status_json(h as u64, id as u64, file as u32, &mut b) };
    put_buf(&mut env, &out, b);
    rc
}
