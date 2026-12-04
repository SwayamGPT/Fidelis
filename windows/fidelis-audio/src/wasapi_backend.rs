//! WASAPI exclusive-mode, event-driven backend (Windows only).
//!
//! * Opens exactly the requested format; if the driver refuses it the open fails. There is no
//!   silent fallback to shared mode or to another rate/bit depth.
//! * The render loop waits on the device event, asks the render core for exactly the free space,
//!   and copies it in. The scratch buffer is allocated once before the stream starts.
//! * Windows' own processing is bypassed as far as Windows allows: an exclusive stream skips the
//!   audio engine (mixer, volume, resampler and the SFX/MFX/EFX enhancement APOs that run in it),
//!   and the stream also asks for raw mode (AUDCLNT_STREAMOPTIONS_RAW), which skips processing
//!   except an endpoint's always-on processing. What was granted is reported in [Processing],
//!   never assumed.
//! * AUDCLNT_E_DEVICE_INVALIDATED (unplugged DAC, device change) ends the stream and is reported
//!   as `DEVICE_INVALIDATED`. `exclusive` is cleared, so nothing keeps claiming exclusive output.

use crate::backend::{json_escape, OpenInfo, Processing, FA_UNKNOWN};
use crate::engine::{EngineError, STATE_DEVICE_INVALIDATED, STATE_ERROR};
use crate::format::PcmFormat;
use crate::render::{Control, RenderCore};
use std::sync::atomic::Ordering;
use std::sync::mpsc::Sender;
use std::sync::Arc;
use wasapi::{AudioClientProperties, DeviceEnumerator, Direction, SampleType, StreamCategory, StreamMode, StreamOption, WasapiError, WaveFormat};
use windows::core::w;
use windows::Win32::Foundation::PROPERTYKEY;
use windows::Win32::Media::Audio::{PKEY_AudioEndpoint_Disable_SysFx, AUDIO_EFFECT_STATE_ON};
use windows::Win32::Storage::EnhancedStorage::PKEY_Devices_AudioDevice_RawProcessingSupported;
use windows::Win32::System::Com::StructuredStorage::{PropVariantClear, PropVariantToBoolean};
use windows::Win32::System::Com::STGM_READ;
use windows::Win32::System::Variant::VT_EMPTY;
use windows::Win32::System::Threading::{AvRevertMmThreadCharacteristics, AvSetMmThreadCharacteristicsW};

/// AUDCLNT_E_DEVICE_INVALIDATED
const AUDCLNT_E_DEVICE_INVALIDATED: i32 = 0x8889_0004_u32 as i32;
/// AUDCLNT_E_RESOURCES_INVALIDATED (also seen on unplug / format change)
const AUDCLNT_E_RESOURCES_INVALIDATED: i32 = 0x8889_0026_u32 as i32;
/// AUDCLNT_E_DEVICE_IN_USE: another app holds the device exclusively.
const AUDCLNT_E_DEVICE_IN_USE: i32 = 0x8889_000A_u32 as i32;

fn hresult(e: &WasapiError) -> Option<i32> {
    match e {
        WasapiError::Windows(w) => Some(w.code().0),
        _ => None,
    }
}

fn is_device_lost(e: &WasapiError) -> bool {
    matches!(hresult(e), Some(AUDCLNT_E_DEVICE_INVALIDATED) | Some(AUDCLNT_E_RESOURCES_INVALIDATED))
}

pub fn list_devices_json() -> Vec<String> {
    let _ = wasapi::initialize_mta();
    let mut out = Vec::new();
    let Ok(enumerator) = DeviceEnumerator::new() else { return out };
    let default_id = enumerator
        .get_default_device(Direction::Render)
        .ok()
        .and_then(|d| d.get_id().ok());
    if let Ok(coll) = enumerator.get_device_collection(Direction::Render) {
        let n = coll.get_nbr_devices().unwrap_or(0);
        for i in 0..n {
            if let Ok(dev) = coll.get_device_at_index(i) {
                let id = dev.get_id().unwrap_or_default();
                let name = dev.get_friendlyname().unwrap_or_default();
                let is_default = default_id.as_deref() == Some(id.as_str());
                out.push(format!(
                    r#"{{"id":"{}","name":"{}","default":{},"backend":"wasapi"}}"#,
                    json_escape(&id),
                    json_escape(&name),
                    is_default
                ));
            }
        }
    }
    out
}

pub fn run(
    device: Option<String>,
    fmt: PcmFormat,
    mut core: RenderCore,
    control: Arc<Control>,
    opened: Sender<Result<OpenInfo, EngineError>>,
) {
    // Everything below happens on this (render) thread: COM apartment, client, event, MMCSS.
    match open_stream(device.as_deref(), fmt) {
        Err(e) => {
            let _ = opened.send(Err(e));
        }
        Ok(mut s) => {
            // Real-time scheduling class for audio threads.
            let mut task_index = 0u32;
            let mmcss = unsafe { AvSetMmThreadCharacteristicsW(w!("Pro Audio"), &mut task_index) }.ok();

            // Exclusive event mode: prime one full buffer of silence before starting.
            let silence = &s.scratch[..s.buffer_frames as usize * s.bpf];
            let primed = s.render.write_to_device(silence, None).and_then(|_| s.client.start_stream());
            if let Err(e) = primed {
                let _ = opened.send(Err(EngineError::Device(format!("start stream: {e}"))));
                return;
            }
            control.exclusive.store(true, Ordering::Release);
            let _ = opened.send(Ok(OpenInfo {
                device_name: s.name.clone(),
                exclusive: true,
                period_frames: s.buffer_frames,
                backend: "wasapi-exclusive",
                processing: s.processing,
            }));

            loop {
                if control.stop.load(Ordering::Acquire) {
                    break;
                }
                if let Err(e) = s.event.wait_for_event(1000) {
                    if matches!(e, WasapiError::EventTimeout) {
                        continue; // stopped/stalled device: re-check stop flag
                    }
                    fail(&control, &e);
                    break;
                }
                let frames = match s.client.get_available_space_in_frames() {
                    Ok(f) => f as usize,
                    Err(e) => {
                        fail(&control, &e);
                        break;
                    }
                };
                if frames == 0 {
                    continue;
                }
                let bytes = frames * s.bpf;
                let buf = &mut s.scratch[..bytes];
                core.render(buf);
                if let Err(e) = s.render.write_to_device(buf, None) {
                    fail(&control, &e);
                    break;
                }
            }
            let _ = s.client.stop_stream();
            core.release_all();
            control.exclusive.store(false, Ordering::Release);
            if let Some(h) = mmcss {
                let _ = unsafe { AvRevertMmThreadCharacteristics(h) };
            }
        }
    }
}

fn fail(control: &Control, e: &WasapiError) {
    control.exclusive.store(false, Ordering::Release);
    control.last_error.store(hresult(e).unwrap_or(-1) as u32 as u64, Ordering::Release);
    if is_device_lost(e) {
        control.device_invalidated.store(true, Ordering::Release);
        control.state.store(STATE_DEVICE_INVALIDATED, Ordering::Release);
    } else {
        control.state.store(STATE_ERROR, Ordering::Release);
    }
}

struct Stream {
    client: wasapi::AudioClient,
    render: wasapi::AudioRenderClient,
    event: wasapi::Handle,
    buffer_frames: u32,
    bpf: usize,
    scratch: Vec<u8>,
    name: String,
    processing: Processing,
}

/// Reads a boolean endpoint property: 1 / 0, or [FA_UNKNOWN] when absent or unreadable.
fn endpoint_bool(dev: &wasapi::Device, key: &PROPERTYKEY) -> u32 {
    // SAFETY: COM calls on the render thread's MTA, where `dev` was created; the PROPVARIANT is cleared.
    unsafe {
        let Ok(store) = dev.as_immdevice().OpenPropertyStore(STGM_READ) else { return FA_UNKNOWN };
        let Ok(mut v) = store.GetValue(key) else { return FA_UNKNOWN };
        let r = if v.vt() == VT_EMPTY {
            FA_UNKNOWN
        } else {
            PropVariantToBoolean(&v).map(|b| b.as_bool() as u32).unwrap_or(FA_UNKNOWN)
        };
        let _ = PropVariantClear(&mut v);
        r
    }
}

/// Effects Windows reports as ON for this (initialized) stream; [FA_UNKNOWN] before Windows 11
/// or when Windows does not report effects for the stream.
fn active_effects(client: &wasapi::AudioClient) -> u32 {
    match client.get_audio_effects_manager().and_then(|m| m.get_audio_effects()) {
        Ok(Some(effects)) => effects.iter().filter(|e| e.state == AUDIO_EFFECT_STATE_ON).count() as u32,
        Ok(None) => 0,
        Err(_) => FA_UNKNOWN,
    }
}

fn open_stream(device: Option<&str>, fmt: PcmFormat) -> Result<Stream, EngineError> {
    let dev_err = |what: &str, e: WasapiError| EngineError::Device(format!("{what}: {e}"));
    if wasapi::initialize_mta().is_err() {
        return Err(EngineError::Device("CoInitializeEx(MTA) failed".into()));
    }
    let enumerator = DeviceEnumerator::new().map_err(|e| dev_err("device enumerator", e))?;
    let dev = match device {
        Some(id) => enumerator.get_device(id).map_err(|e| dev_err("get device", e))?,
        None => enumerator.get_default_device(Direction::Render).map_err(|e| dev_err("default device", e))?,
    };
    let name = dev.get_friendlyname().unwrap_or_else(|_| "unknown".into());
    let mut client = dev.get_iaudioclient().map_err(|e| dev_err("activate IAudioClient", e))?;

    // Ask Windows to skip its processing (must precede Initialize). Raw is refused on endpoints
    // that do not support it: then the stream is still exclusive (no audio-engine APOs), and the
    // refusal is reported. There is never a fallback to shared mode.
    let raw_supported = endpoint_bool(&dev, &PKEY_Devices_AudioDevice_RawProcessingSupported);
    let sysfx_disabled = endpoint_bool(&dev, &PKEY_AudioEndpoint_Disable_SysFx);
    let media = AudioClientProperties::new().set_category(StreamCategory::Media);
    let raw_applied = if client.set_properties(media.set_option(StreamOption::Raw)).is_ok() {
        1
    } else {
        let _ = client.set_properties(media);
        0
    };

    let sample_type = if fmt.is_float == 1 { SampleType::Float } else { SampleType::Int };
    let wanted = WaveFormat::new(
        fmt.container_bits as usize,
        fmt.valid_bits as usize,
        sample_type,
        fmt.sample_rate as usize,
        fmt.channels as usize,
        None,
    );
    // Accepts only this exact format (channel-mask/WAVEFORMATEX variants of it are fine).
    let accepted = client.is_supported_exclusive_with_quirks(&wanted).map_err(|_| {
        EngineError::FormatUnsupported(format!(
            "{name} refuses exclusive {}-bit({} valid)/{} Hz/{} ch",
            fmt.container_bits, fmt.valid_bits, fmt.sample_rate, fmt.channels
        ))
    })?;
    let (default_period, _min) = client.get_device_period().map_err(|e| dev_err("device period", e))?;
    let period = client
        .calculate_aligned_period_near(default_period.max(100_000), Some(128), &accepted)
        .map_err(|e| dev_err("aligned period", e))?;
    client
        .initialize_client(&accepted, Direction::Render, StreamMode::EventsExclusive { period_hns: period }, None)
        .map_err(|e| match hresult(&e) {
            Some(AUDCLNT_E_DEVICE_IN_USE) => EngineError::Device(format!("{name} is in use exclusively by another app")),
            _ => dev_err("initialize exclusive client", e),
        })?;
    let event = client.set_get_eventhandle().map_err(|e| dev_err("event handle", e))?;
    let buffer_frames = client.get_buffer_size().map_err(|e| dev_err("buffer size", e))?;
    let render = client.get_audiorenderclient().map_err(|e| dev_err("render client", e))?;
    let bpf = fmt.bytes_per_frame();
    let processing = Processing { raw_supported, raw_applied, sysfx_disabled, active_effects: active_effects(&client) };
    Ok(Stream { client, render, event, buffer_frames, bpf, scratch: vec![0u8; buffer_frames as usize * bpf], name, processing })
}
