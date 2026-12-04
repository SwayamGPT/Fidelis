//! Device backends. Each runs entirely on the render thread it is started on.
//!
//! * `Wasapi` (Windows): exclusive-mode, event-driven stream in exactly the requested format.
//! * `Null` (any OS): consumes audio in real time without a device. Used by tests, CI and the
//!   JNA soak/starvation tests on machines with no DAC.

use crate::engine::{EngineError, STATE_DEVICE_INVALIDATED};
use crate::format::PcmFormat;
use crate::render::{Control, RenderCore};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::Arc;
use std::time::{Duration, Instant};

/// "Not known" for a [Processing] field (not observable on this backend or this Windows version).
pub const FA_UNKNOWN: u32 = u32::MAX;

/// What Windows granted about its own signal processing, read once when the stream opens.
/// Each field is 0 / 1 (or a count), or [FA_UNKNOWN]. Nothing here is assumed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Processing {
    /// The endpoint advertises raw mode (PKEY_Devices_AudioDevice_RawProcessingSupported).
    pub raw_supported: u32,
    /// The stream was initialized with AUDCLNT_STREAMOPTIONS_RAW.
    pub raw_applied: u32,
    /// "Disable all enhancements" is set on the endpoint (PKEY_AudioEndpoint_Disable_SysFx).
    pub sysfx_disabled: u32,
    /// Effects Windows reports as ON for this stream (IAudioEffectsManager, Windows 11+).
    pub active_effects: u32,
}

impl Processing {
    pub const UNKNOWN: Processing =
        Processing { raw_supported: FA_UNKNOWN, raw_applied: FA_UNKNOWN, sysfx_disabled: FA_UNKNOWN, active_effects: FA_UNKNOWN };
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OpenInfo {
    pub device_name: String,
    pub exclusive: bool,
    pub period_frames: u32,
    pub backend: &'static str,
    pub processing: Processing,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BackendKind {
    Null,
    #[cfg(windows)]
    Wasapi,
}

/// Test hook: makes the null backend behave as if the device was unplugged.
pub static NULL_SIMULATE_DEVICE_LOSS: AtomicBool = AtomicBool::new(false);

impl BackendKind {
    /// `device == "null"` or `FIDELIS_AUDIO_BACKEND=null` selects the null backend.
    pub fn select(device: Option<&str>) -> Self {
        let forced_null = std::env::var("FIDELIS_AUDIO_BACKEND").map(|v| v == "null").unwrap_or(false);
        if forced_null || device == Some("null") {
            return BackendKind::Null;
        }
        #[cfg(windows)]
        {
            BackendKind::Wasapi
        }
        #[cfg(not(windows))]
        {
            BackendKind::Null
        }
    }
}

pub fn run(
    kind: BackendKind,
    device: Option<String>,
    fmt: PcmFormat,
    core: RenderCore,
    control: Arc<Control>,
    opened: Sender<Result<OpenInfo, EngineError>>,
) {
    match kind {
        BackendKind::Null => run_null(fmt, core, control, opened),
        #[cfg(windows)]
        BackendKind::Wasapi => crate::wasapi_backend::run(device, fmt, core, control, opened),
    }
    #[cfg(not(windows))]
    let _ = device;
}

/// Device listing as JSON: `[{"id":..,"name":..,"default":bool}]`.
pub fn list_devices_json() -> String {
    let null = r#"{"id":"null","name":"Null device (simulated, no audio)","default":false,"backend":"null"}"#;
    #[cfg(windows)]
    let items: Vec<String> = std::iter::once(null.to_string())
        .chain(crate::wasapi_backend::list_devices_json())
        .collect();
    #[cfg(not(windows))]
    let items: Vec<String> = vec![null.to_string()];
    format!("[{}]", items.join(","))
}

pub fn json_escape(s: &str) -> String {
    let mut o = String::with_capacity(s.len() + 2);
    for c in s.chars() {
        match c {
            '"' => o.push_str("\\\""),
            '\\' => o.push_str("\\\\"),
            '\n' => o.push_str("\\n"),
            '\r' => o.push_str("\\r"),
            '\t' => o.push_str("\\t"),
            c if (c as u32) < 0x20 => o.push_str(&format!("\\u{:04x}", c as u32)),
            c => o.push(c),
        }
    }
    o
}

fn run_null(fmt: PcmFormat, mut core: RenderCore, control: Arc<Control>, opened: Sender<Result<OpenInfo, EngineError>>) {
    NULL_SIMULATE_DEVICE_LOSS.store(false, Ordering::Release);
    let period_frames = (fmt.sample_rate / 100).max(1); // 10 ms
    let period = Duration::from_secs_f64(period_frames as f64 / fmt.sample_rate as f64);
    let mut scratch = vec![0u8; period_frames as usize * fmt.bytes_per_frame()]; // allocated once, before start
    control.exclusive.store(true, Ordering::Release); // the null device is trivially "exclusive"
    let _ = opened.send(Ok(OpenInfo {
        device_name: "Null device".into(),
        exclusive: true,
        period_frames,
        backend: "null",
        // A simulated device has no Windows audio path to report on.
        processing: Processing::UNKNOWN,
    }));
    let mut next = Instant::now();
    while !control.stop.load(Ordering::Acquire) {
        if NULL_SIMULATE_DEVICE_LOSS.swap(false, Ordering::AcqRel) {
            control.exclusive.store(false, Ordering::Release);
            control.device_invalidated.store(true, Ordering::Release);
            control.state.store(STATE_DEVICE_INVALIDATED, Ordering::Release);
            core.release_all();
            return;
        }
        core.render(&mut scratch);
        next += period;
        let now = Instant::now();
        if next > now {
            std::thread::sleep(next - now);
        } else if now - next > Duration::from_millis(200) {
            next = now; // we were suspended; don't try to catch up in a burst
        }
    }
    core.release_all();
    control.exclusive.store(false, Ordering::Release);
}
