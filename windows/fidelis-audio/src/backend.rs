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
    /// Shared mode only: the Windows mixer's format (rate, bits, channels) the stream is converted to.
    pub mix_format: Option<(u32, u32, u32)>,
}

/// How to open: exclusive (never converts) or shared (an honest, explicitly requested fallback:
/// Windows mixes and converts), and the device buffer (0 = the driver's default).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct OpenOptions {
    pub shared: bool,
    pub buffer_ms: u32,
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
    opts: OpenOptions,
    core: RenderCore,
    control: Arc<Control>,
    opened: Sender<Result<OpenInfo, EngineError>>,
) {
    match kind {
        BackendKind::Null => run_null(fmt, opts, core, control, opened),
        #[cfg(windows)]
        BackendKind::Wasapi => crate::wasapi_backend::run(device, fmt, opts, core, control, opened),
    }
    #[cfg(not(windows))]
    let _ = device;
}

/// Would `device` accept `fmt` exclusively? Asks the driver (IsFormatSupported) without opening.
/// The simulated device accepts every valid integer format.
pub fn probe(device: Option<&str>, fmt: PcmFormat) -> Result<bool, EngineError> {
    fmt.validate().map_err(|e| EngineError::InvalidArgument(e.into()))?;
    match BackendKind::select(device) {
        BackendKind::Null => Ok(fmt.is_float == 0),
        #[cfg(windows)]
        BackendKind::Wasapi => crate::wasapi_backend::probe(device, fmt),
    }
}

/// Endpoint (Windows master) volume of `device`: (dB, scalar 0..1, muted). Not available on the
/// simulated device. Read only: Fidelis never changes the system volume.
pub fn endpoint_volume(device: Option<&str>) -> Result<(f32, f32, bool), EngineError> {
    match BackendKind::select(device) {
        BackendKind::Null => Err(EngineError::Device("the simulated device has no endpoint volume".into())),
        #[cfg(windows)]
        BackendKind::Wasapi => crate::wasapi_backend::endpoint_volume(device),
    }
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

fn run_null(fmt: PcmFormat, opts: OpenOptions, mut core: RenderCore, control: Arc<Control>, opened: Sender<Result<OpenInfo, EngineError>>) {
    NULL_SIMULATE_DEVICE_LOSS.store(false, Ordering::Release);
    let ms = if opts.buffer_ms == 0 { 10 } else { opts.buffer_ms.clamp(2, 500) };
    let period_frames = (fmt.sample_rate * ms / 1000).max(1);
    let period = Duration::from_secs_f64(period_frames as f64 / fmt.sample_rate as f64);
    let mut scratch = vec![0u8; period_frames as usize * fmt.bytes_per_frame()]; // allocated once, before start
    control.exclusive.store(!opts.shared, Ordering::Release); // the null device is trivially "exclusive"
    let _ = opened.send(Ok(OpenInfo {
        device_name: "Null device".into(),
        exclusive: !opts.shared,
        period_frames,
        backend: if opts.shared { "null-shared" } else { "null" },
        // A simulated device has no Windows audio path to report on.
        processing: Processing::UNKNOWN,
        mix_format: if opts.shared { Some((48_000, 32, fmt.channels as u32)) } else { None },
    }));
    let mut played: u64 = 0;
    let mut next = Instant::now();
    while !control.stop.load(Ordering::Acquire) {
        if NULL_SIMULATE_DEVICE_LOSS.swap(false, Ordering::AcqRel) {
            control.exclusive.store(false, Ordering::Release);
            control.device_invalidated.store(true, Ordering::Release);
            control.state.store(STATE_DEVICE_INVALIDATED, Ordering::Release);
            core.release_all();
            return;
        }
        if control.simulate_event.swap(false, Ordering::AcqRel) {
            control.device_events.fetch_add(1, Ordering::AcqRel);
        }
        core.render(&mut scratch);
        played += period_frames as u64;
        control.clock_frames.store(played, Ordering::Release);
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
