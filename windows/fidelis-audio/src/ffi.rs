//! C ABI for the Kotlin control plane (JNA). See `include/fidelis_audio.h`.
//!
//! # Safety (applies to every `unsafe extern "C"` function below)
//! Pointers must be NULL or valid: `Engine*` from `fa_engine_create` and not yet destroyed,
//! output structs writable, `buf` writable for `len` bytes, strings NUL-terminated UTF-8.
//!
//! Threading contract:
//! * One **control thread** calls create/open/close/destroy/begin_generation/status.
//! * One **producer thread** calls acquire/submit/release (may be the same as the control thread).
//! * The render thread is internal; the JVM never runs on it.

#![allow(clippy::missing_safety_doc)] // documented once at module level

use crate::backend::{list_devices_json, OpenOptions, NULL_SIMULATE_DEVICE_LOSS};
use crate::engine::Engine;
use crate::format::PcmFormat;
use crate::pool::SubmitError;
use std::ffi::{c_char, CStr};
use std::sync::atomic::Ordering;

pub const FA_OK: i32 = 0;
/// Every buffer is in flight: backpressure, try again after a short wait.
pub const FA_NO_BUFFER: i32 = 1;
pub const FA_ERR_INVALID_ARG: i32 = -1;
pub const FA_ERR_BAD_STATE: i32 = -2;
pub const FA_ERR_NOT_OWNED: i32 = -3;
pub const FA_ERR_FORMAT_UNSUPPORTED: i32 = -4;
pub const FA_ERR_DEVICE: i32 = -5;
pub const FA_ERR_TOO_LARGE: i32 = -6;
pub const FA_ERR_BUFFER_TOO_SMALL: i32 = -7;

pub const FA_ABI_VERSION: u32 = 4;

/// A buffer the producer now owns: write up to `capacity_bytes` at `data`, then submit.
#[repr(C)]
pub struct FaBuffer {
    pub buffer_id: u32,
    pub capacity_bytes: u32,
    pub data: *mut u8,
}

#[repr(C)]
#[derive(Default)]
pub struct FaStatus {
    pub state: u32,
    pub exclusive: u32,
    pub device_invalidated: u32,
    pub sample_rate: u32,
    pub container_bits: u32,
    pub valid_bits: u32,
    pub channels: u32,
    pub period_frames: u32,
    pub generation: u64,
    pub frames_rendered: u64,
    pub silent_frames: u64,
    pub underrun_events: u64,
    pub underrun_frames: u64,
    pub stale_buffers_dropped: u64,
    pub discarded_buffers: u64,
    pub buffers_played: u64,
    pub buffers_free: u32,
    pub buffers_producer: u32,
    pub buffers_queued: u32,
    pub buffers_rendering: u32,
    pub last_hresult: u32,
    // ---- ABI 2 ----
    pub paused: u32,
    pub audio_frames: u64,
    pub generation_audio_frames: u64,
    pub audio_generation: u64,
    // ---- ABI 3: Windows signal processing (each 0/1 or a count; u32::MAX = unknown) ----
    pub raw_supported: u32,
    pub raw_applied: u32,
    pub sysfx_disabled: u32,
    pub active_effects: u32,
    // ---- ABI 4 ----
    /// 1 = shared mode (Windows mixes and converts; never bit-perfect).
    pub shared: u32,
    /// Shared mode: the Windows mixer's rate / valid bits / channels (0 = not applicable).
    pub mix_rate: u32,
    pub mix_bits: u32,
    pub mix_channels: u32,
    /// Device position from IAudioClock, in frames.
    pub clock_frames: u64,
    /// Device notifications while open (removed, disabled, default changed).
    pub device_events: u64,
}

/// # Safety
/// `e` must be NULL or a live pointer from `fa_engine_create`.
unsafe fn eng<'a>(e: *mut Engine) -> Option<&'a mut Engine> {
    e.as_mut()
}

unsafe fn copy_out(s: &str, buf: *mut c_char, len: u32) -> i32 {
    let bytes = s.as_bytes();
    if buf.is_null() || (len as usize) < bytes.len() + 1 {
        return -(bytes.len() as i32 + 1); // negative = required size
    }
    // SAFETY: caller guarantees `len` writable bytes.
    unsafe {
        std::ptr::copy_nonoverlapping(bytes.as_ptr(), buf as *mut u8, bytes.len());
        *buf.add(bytes.len()) = 0;
    }
    bytes.len() as i32
}

#[no_mangle]
pub extern "C" fn fa_abi_version() -> u32 {
    FA_ABI_VERSION
}

#[no_mangle]
pub unsafe extern "C" fn fa_engine_create(buffer_count: u32, buffer_bytes: u32, out: *mut *mut Engine) -> i32 {
    if out.is_null() {
        return FA_ERR_INVALID_ARG;
    }
    match Engine::new(buffer_count as usize, buffer_bytes as usize) {
        Ok(e) => {
            unsafe { *out = Box::into_raw(Box::new(e)) };
            FA_OK
        }
        Err(e) => e.code(),
    }
}

#[no_mangle]
pub unsafe extern "C" fn fa_engine_destroy(e: *mut Engine) {
    if !e.is_null() {
        // SAFETY: created by fa_engine_create; dropping closes the stream.
        drop(unsafe { Box::from_raw(e) });
    }
}

/// JSON array of output devices. Returns bytes written, or -(required size) if `buf` is too small.
#[no_mangle]
pub unsafe extern "C" fn fa_list_devices(buf: *mut c_char, len: u32) -> i32 {
    copy_out(&list_devices_json(), buf, len)
}

/// Opens `device_id` (UTF-8; NULL = default output; "null" = simulated device) exclusively.
#[no_mangle]
pub unsafe extern "C" fn fa_open(
    e: *mut Engine,
    device_id: *const c_char,
    sample_rate: u32,
    container_bits: u32,
    valid_bits: u32,
    channels: u32,
) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    let device = if device_id.is_null() {
        None
    } else {
        match unsafe { CStr::from_ptr(device_id) }.to_str() {
            Ok(s) => Some(s.to_owned()),
            Err(_) => return FA_ERR_INVALID_ARG,
        }
    };
    let fmt = PcmFormat::new(sample_rate, container_bits as u16, valid_bits as u16, channels as u16);
    match engine.open(device, fmt) {
        Ok(_) => FA_OK,
        Err(err) => err.code(),
    }
}

unsafe fn device_arg(device_id: *const c_char) -> Result<Option<String>, i32> {
    if device_id.is_null() {
        return Ok(None);
    }
    match unsafe { CStr::from_ptr(device_id) }.to_str() {
        Ok(s) => Ok(Some(s.to_owned())),
        Err(_) => Err(FA_ERR_INVALID_ARG),
    }
}

/// ABI 4: as `fa_open`, with `flags` (bit 0 = shared mode, an explicit fallback) and the device
/// buffer in ms (0 = the driver's default).
#[no_mangle]
pub unsafe extern "C" fn fa_open2(
    e: *mut Engine,
    device_id: *const c_char,
    sample_rate: u32,
    container_bits: u32,
    valid_bits: u32,
    channels: u32,
    flags: u32,
    buffer_ms: u32,
) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    let device = match unsafe { device_arg(device_id) } { Ok(d) => d, Err(c) => return c };
    let fmt = PcmFormat::new(sample_rate, container_bits as u16, valid_bits as u16, channels as u16);
    match engine.open_with(device, fmt, OpenOptions { shared: flags & 1 != 0, buffer_ms }) {
        Ok(_) => FA_OK,
        Err(err) => err.code(),
    }
}

/// ABI 4: 1 = the device accepts this format exclusively, 0 = it refuses; negative = error.
/// Does not open the device.
#[no_mangle]
pub unsafe extern "C" fn fa_probe(device_id: *const c_char, sample_rate: u32, container_bits: u32, valid_bits: u32, channels: u32, is_float: u32) -> i32 {
    let device = match unsafe { device_arg(device_id) } { Ok(d) => d, Err(c) => return c };
    let mut fmt = PcmFormat::new(sample_rate, container_bits as u16, valid_bits as u16, channels as u16);
    fmt.is_float = is_float as u16;
    match crate::backend::probe(device.as_deref(), fmt) {
        Ok(ok) => ok as i32,
        Err(err) => err.code(),
    }
}

/// ABI 4: the endpoint's master volume (read only). Writes dB, scalar (0..1) and mute (0/1).
#[no_mangle]
pub unsafe extern "C" fn fa_endpoint_volume(device_id: *const c_char, db: *mut f32, scalar: *mut f32, muted: *mut u32) -> i32 {
    if db.is_null() || scalar.is_null() || muted.is_null() {
        return FA_ERR_INVALID_ARG;
    }
    let device = match unsafe { device_arg(device_id) } { Ok(d) => d, Err(c) => return c };
    match crate::backend::endpoint_volume(device.as_deref()) {
        Ok((d, s, m)) => {
            unsafe { *db = d; *scalar = s; *muted = m as u32; }
            FA_OK
        }
        Err(err) => err.code(),
    }
}

/// Test hook (null backend only): this engine's stream reports a device event, as if the
/// default device changed.
#[no_mangle]
pub unsafe extern "C" fn fa_debug_simulate_device_event(e: *mut Engine) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    engine.control.simulate_event.store(true, Ordering::Release);
    FA_OK
}

#[no_mangle]
pub unsafe extern "C" fn fa_close(e: *mut Engine) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    engine.close();
    FA_OK
}

/// Last error message (open failures). Same return convention as `fa_list_devices`.
#[no_mangle]
pub unsafe extern "C" fn fa_last_message(e: *mut Engine, buf: *mut c_char, len: u32) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    let msg = match engine.open_info() {
        Some(i) if engine.last_message.is_empty() => format!("open: {} ({}, period {} frames)", i.device_name, i.backend, i.period_frames),
        _ => engine.last_message.clone(),
    };
    copy_out(&msg, buf, len)
}

/// Seek / stop / track change. Returns the new generation; tag subsequent buffers with it.
#[no_mangle]
pub unsafe extern "C" fn fa_begin_generation(e: *mut Engine) -> u64 {
    eng(e).map(|x| x.begin_generation()).unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn fa_current_generation(e: *mut Engine) -> u64 {
    eng(e).map(|x| x.generation()).unwrap_or(0)
}

/// The producer delivered the last buffer for `generation`; trailing silence is not an underrun.
#[no_mangle]
pub unsafe extern "C" fn fa_mark_end_of_stream(e: *mut Engine, generation: u64) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    engine.mark_end_of_stream(generation);
    FA_OK
}

#[no_mangle]
pub unsafe extern "C" fn fa_acquire_buffer(e: *mut Engine, out: *mut FaBuffer) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    if out.is_null() {
        return FA_ERR_INVALID_ARG;
    }
    if engine.format().is_none() {
        return FA_ERR_BAD_STATE;
    }
    match engine.acquire() {
        None => FA_NO_BUFFER,
        Some(id) => {
            let slot = engine.pool.slot(id).expect("valid id");
            unsafe {
                *out = FaBuffer { buffer_id: id, capacity_bytes: slot.capacity as u32, data: slot.data_ptr() };
            }
            FA_OK
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn fa_submit_buffer(e: *mut Engine, buffer_id: u32, generation: u64, frame_count: u32) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    match engine.submit(buffer_id, generation, frame_count) {
        Ok(()) => FA_OK,
        Err(SubmitError::BadId) | Err(SubmitError::Empty) => FA_ERR_INVALID_ARG,
        Err(SubmitError::NotOwnedByProducer) => FA_ERR_NOT_OWNED,
        Err(SubmitError::TooLarge) => FA_ERR_TOO_LARGE,
    }
}

/// Give back an acquired buffer without playing it.
#[no_mangle]
pub unsafe extern "C" fn fa_release_buffer(e: *mut Engine, buffer_id: u32) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    match engine.pool.release_unplayed(buffer_id) {
        Ok(()) => FA_OK,
        Err(SubmitError::NotOwnedByProducer) => FA_ERR_NOT_OWNED,
        Err(_) => FA_ERR_INVALID_ARG,
    }
}

#[no_mangle]
pub unsafe extern "C" fn fa_get_status(e: *mut Engine, out: *mut FaStatus) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    if out.is_null() {
        return FA_ERR_INVALID_ARG;
    }
    let c = &engine.control;
    let s = &engine.stats;
    let f = engine.format();
    let census = engine.pool.census();
    let proc_ = engine.open_info().map(|i| i.processing).unwrap_or(crate::backend::Processing::UNKNOWN);
    let st = FaStatus {
        state: c.state.load(Ordering::Acquire),
        exclusive: c.exclusive.load(Ordering::Acquire) as u32,
        device_invalidated: c.device_invalidated.load(Ordering::Acquire) as u32,
        sample_rate: f.map(|f| f.sample_rate).unwrap_or(0),
        container_bits: f.map(|f| f.container_bits as u32).unwrap_or(0),
        valid_bits: f.map(|f| f.valid_bits as u32).unwrap_or(0),
        channels: f.map(|f| f.channels as u32).unwrap_or(0),
        period_frames: engine.open_info().map(|i| i.period_frames).unwrap_or(0),
        generation: c.generation.load(Ordering::Acquire),
        frames_rendered: s.frames_rendered.load(Ordering::Relaxed),
        silent_frames: s.silent_frames.load(Ordering::Relaxed),
        underrun_events: s.underrun_events.load(Ordering::Relaxed),
        underrun_frames: s.underrun_frames.load(Ordering::Relaxed),
        stale_buffers_dropped: s.stale_buffers_dropped.load(Ordering::Relaxed),
        discarded_buffers: s.discarded_buffers.load(Ordering::Relaxed),
        buffers_played: s.buffers_played.load(Ordering::Relaxed),
        buffers_free: census[0],
        buffers_producer: census[1],
        buffers_queued: census[2],
        buffers_rendering: census[3],
        last_hresult: c.last_error.load(Ordering::Acquire) as u32,
        paused: c.paused.load(Ordering::Acquire) as u32,
        audio_frames: s.audio_frames.load(Ordering::Relaxed),
        // Read the generation first: the counter is reset before a new generation id is published.
        audio_generation: s.audio_generation.load(Ordering::Acquire),
        generation_audio_frames: s.generation_audio_frames.load(Ordering::Acquire),
        raw_supported: proc_.raw_supported,
        raw_applied: proc_.raw_applied,
        sysfx_disabled: proc_.sysfx_disabled,
        active_effects: proc_.active_effects,
        shared: engine.open_info().map(|i| !i.exclusive as u32).unwrap_or(0),
        mix_rate: engine.open_info().and_then(|i| i.mix_format).map(|m| m.0).unwrap_or(0),
        mix_bits: engine.open_info().and_then(|i| i.mix_format).map(|m| m.1).unwrap_or(0),
        mix_channels: engine.open_info().and_then(|i| i.mix_format).map(|m| m.2).unwrap_or(0),
        clock_frames: c.clock_frames.load(Ordering::Acquire),
        device_events: c.device_events.load(Ordering::Acquire),
    };
    unsafe { *out = st };
    FA_OK
}

/// Pause (1) or resume (0) output. While paused the device plays silence and queued audio waits.
#[no_mangle]
pub unsafe extern "C" fn fa_set_paused(e: *mut Engine, paused: u32) -> i32 {
    let Some(engine) = eng(e) else { return FA_ERR_INVALID_ARG };
    engine.control.paused.store(paused != 0, Ordering::Release);
    FA_OK
}

/// Test hook (null backend only): behave as if the device was unplugged.
#[no_mangle]
pub extern "C" fn fa_debug_simulate_device_loss() {
    NULL_SIMULATE_DEVICE_LOSS.store(true, Ordering::Release);
}

#[cfg(test)]
mod processing_tests {
    use super::*;

    #[test]
    fn null_device_reports_processing_as_unknown() {
        let mut e: *mut Engine = std::ptr::null_mut();
        unsafe {
            assert_eq!(fa_engine_create(4, 4096, &mut e), FA_OK);
            let dev = std::ffi::CString::new("null").unwrap();
            assert_eq!(fa_open(e, dev.as_ptr(), 48_000, 16, 16, 2), FA_OK);
            let mut s = std::mem::zeroed::<FaStatus>();
            assert_eq!(fa_get_status(e, &mut s), FA_OK);
            let u = crate::backend::FA_UNKNOWN;
            assert_eq!((s.raw_supported, s.raw_applied, s.sysfx_disabled, s.active_effects), (u, u, u, u));
            assert_eq!(std::mem::size_of::<FaStatus>(), 192);
            fa_engine_destroy(e);
        }
    }
}

#[cfg(test)]
mod abi4_tests {
    use super::*;
    use std::ffi::CString;

    fn status(e: *mut Engine) -> FaStatus {
        let mut s = unsafe { std::mem::zeroed::<FaStatus>() };
        assert_eq!(unsafe { fa_get_status(e, &mut s) }, FA_OK);
        s
    }

    #[test]
    fn probe_does_not_open_and_rejects_float_on_the_simulated_device() {
        let dev = CString::new("null").unwrap();
        unsafe {
            assert_eq!(fa_probe(dev.as_ptr(), 96_000, 32, 24, 2, 0), 1);
            assert_eq!(fa_probe(dev.as_ptr(), 96_000, 32, 32, 2, 1), 0);
            assert_eq!(fa_probe(dev.as_ptr(), 96_000, 20, 20, 2, 0), FA_ERR_INVALID_ARG);
        }
    }

    #[test]
    fn shared_mode_is_reported_with_the_mix_format_and_the_clock_advances() {
        let mut e: *mut Engine = std::ptr::null_mut();
        let dev = CString::new("null").unwrap();
        unsafe {
            assert_eq!(fa_engine_create(4, 4096, &mut e), FA_OK);
            assert_eq!(fa_open2(e, dev.as_ptr(), 44_100, 16, 16, 2, 1, 20), FA_OK);
            let s = status(e);
            assert_eq!((s.shared, s.exclusive, s.mix_rate, s.mix_channels), (1, 0, 48_000, 2));
            assert_eq!(s.period_frames, 882, "20 ms buffer at 44.1 kHz");
            std::thread::sleep(std::time::Duration::from_millis(120));
            assert!(status(e).clock_frames > 0, "audio clock position advances");
            fa_close(e);
            assert_eq!(fa_open2(e, dev.as_ptr(), 44_100, 16, 16, 2, 0, 0), FA_OK);
            let s = status(e);
            assert_eq!((s.shared, s.exclusive, s.mix_rate), (0, 1, 0));
            fa_engine_destroy(e);
        }
    }

    #[test]
    fn device_events_are_counted_and_reset_on_open() {
        let mut e: *mut Engine = std::ptr::null_mut();
        let dev = CString::new("null").unwrap();
        unsafe {
            assert_eq!(fa_engine_create(4, 4096, &mut e), FA_OK);
            assert_eq!(fa_open2(e, dev.as_ptr(), 48_000, 16, 16, 2, 0, 0), FA_OK);
            fa_debug_simulate_device_event(e);
            let t = std::time::Instant::now();
            while status(e).device_events == 0 && t.elapsed().as_secs() < 2 { std::thread::sleep(std::time::Duration::from_millis(5)); }
            assert_eq!(status(e).device_events, 1);
            fa_close(e);
            assert_eq!(fa_open2(e, dev.as_ptr(), 48_000, 16, 16, 2, 0, 0), FA_OK);
            assert_eq!(status(e).device_events, 0);
            fa_engine_destroy(e);
        }
    }

    #[test]
    fn endpoint_volume_is_unavailable_on_the_simulated_device() {
        let dev = CString::new("null").unwrap();
        let (mut db, mut sc, mut m) = (0f32, 0f32, 0u32);
        assert_eq!(unsafe { fa_endpoint_volume(dev.as_ptr(), &mut db, &mut sc, &mut m) }, FA_ERR_DEVICE);
    }
}
