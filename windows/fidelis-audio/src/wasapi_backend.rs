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

use crate::backend::{json_escape, OpenInfo, OpenOptions, Processing, FA_UNKNOWN};
use crate::engine::{EngineError, STATE_DEVICE_INVALIDATED, STATE_ERROR};
use crate::format::PcmFormat;
use crate::render::{Control, RenderCore};
use std::sync::atomic::Ordering;
use std::sync::mpsc::Sender;
use std::sync::Arc;
use wasapi::{AudioClientProperties, DeviceEnumerator, DeviceEventCallbacks, DeviceState, Direction, SampleType, StreamCategory, StreamMode, StreamOption, WasapiError, WaveFormat};
use windows::Win32::Media::Audio::Endpoints::IAudioEndpointVolume;
use windows::Win32::System::Com::CLSCTX_ALL;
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
/// AUDCLNT_E_BUFFER_SIZE_NOT_ALIGNED: the driver wants another exclusive buffer length.
const AUDCLNT_E_BUFFER_SIZE_NOT_ALIGNED: i32 = 0x8889_0019_u32 as i32;

/// The 100-ns period for [frames] at [rate], as Microsoft documents for the not-aligned retry.
pub(crate) fn period_for_frames(frames: u32, rate: u32) -> i64 {
    ((10_000_000.0 * frames as f64 / rate as f64) + 0.5) as i64
}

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

fn wave_format(fmt: PcmFormat) -> WaveFormat {
    let sample_type = if fmt.is_float == 1 { SampleType::Float } else { SampleType::Int };
    WaveFormat::new(fmt.container_bits as usize, fmt.valid_bits as usize, sample_type, fmt.sample_rate as usize, fmt.channels as usize, None)
}

fn device_of(enumerator: &DeviceEnumerator, device: Option<&str>) -> Result<wasapi::Device, EngineError> {
    match device {
        Some(id) => enumerator.get_device(id).map_err(|e| EngineError::Device(format!("get device: {e}"))),
        None => enumerator.get_default_device(Direction::Render).map_err(|e| EngineError::Device(format!("default device: {e}"))),
    }
}

/// IsFormatSupported in exclusive mode (with the WAVEFORMATEX/EXTENSIBLE quirks), without opening.
pub fn probe(device: Option<&str>, fmt: PcmFormat) -> Result<bool, EngineError> {
    let _ = wasapi::initialize_mta();
    let enumerator = DeviceEnumerator::new().map_err(|e| EngineError::Device(format!("device enumerator: {e}")))?;
    let dev = device_of(&enumerator, device)?;
    let client = dev.get_iaudioclient().map_err(|e| EngineError::Device(format!("activate IAudioClient: {e}")))?;
    Ok(client.is_supported_exclusive_with_quirks(&wave_format(fmt)).is_ok())
}

/// The endpoint's master volume (read only): dB, scalar and mute.
pub fn endpoint_volume(device: Option<&str>) -> Result<(f32, f32, bool), EngineError> {
    let _ = wasapi::initialize_mta();
    let enumerator = DeviceEnumerator::new().map_err(|e| EngineError::Device(format!("device enumerator: {e}")))?;
    let dev = device_of(&enumerator, device)?;
    // SAFETY: COM on this thread's MTA; the interface is released when dropped.
    unsafe {
        let vol: IAudioEndpointVolume = dev.as_immdevice().Activate(CLSCTX_ALL, None).map_err(|e| EngineError::Device(format!("IAudioEndpointVolume: {e}")))?;
        let db = vol.GetMasterVolumeLevel().map_err(|e| EngineError::Device(format!("volume level: {e}")))?;
        let scalar = vol.GetMasterVolumeLevelScalar().map_err(|e| EngineError::Device(format!("volume scalar: {e}")))?;
        let mute = vol.GetMute().map_err(|e| EngineError::Device(format!("mute: {e}")))?.as_bool();
        Ok((db, scalar, mute))
    }
}

pub fn run(
    device: Option<String>,
    fmt: PcmFormat,
    opts: OpenOptions,
    mut core: RenderCore,
    control: Arc<Control>,
    opened: Sender<Result<OpenInfo, EngineError>>,
) {
    // Everything below happens on this (render) thread: COM apartment, client, event, MMCSS.
    match open_stream(device.as_deref(), fmt, opts) {
        Err(e) => {
            let _ = opened.send(Err(e));
        }
        Ok(mut s) => {
            // Real-time scheduling class for audio threads.
            let mut task_index = 0u32;
            let mmcss = unsafe { AvSetMmThreadCharacteristicsW(w!("Pro Audio"), &mut task_index) }.ok();

            // Device notifications (IMMNotificationClient): our endpoint removed or no longer active
            // ends the stream as lost; the default endpoint changing is counted, so the player can
            // pause instead of letting Windows reroute anything.
            let mut callbacks = DeviceEventCallbacks::new();
            {
                let (c, id) = (control.clone(), s.id.clone());
                callbacks.set_device_removed_callback(move |gone: String| {
                    if gone == id { c.device_events.fetch_add(1, Ordering::AcqRel); c.device_invalidated.store(true, Ordering::Release); }
                });
            }
            {
                let (c, id) = (control.clone(), s.id.clone());
                callbacks.set_device_state_callback(move |dev: String, st: DeviceState| {
                    if dev == id && !matches!(st, DeviceState::Active) { c.device_events.fetch_add(1, Ordering::AcqRel); c.device_invalidated.store(true, Ordering::Release); }
                });
            }
            {
                let c = control.clone();
                callbacks.set_default_device_callback(move |dir, _role, _id| {
                    if matches!(dir, Direction::Render) { c.device_events.fetch_add(1, Ordering::AcqRel); }
                });
            }
            let registration = s.enumerator.register_notification_callback(callbacks).ok();
            let clock = s.client.get_audioclock().ok();
            let clock_freq = clock.as_ref().and_then(|c| c.get_frequency().ok()).unwrap_or(0);

            // Prime the free space with silence before starting (all of it in exclusive mode).
            let prime = if s.shared { s.client.get_available_space_in_frames().unwrap_or(0) as usize } else { s.buffer_frames as usize };
            let silence = &s.scratch[..prime * s.bpf];
            let primed = s.render.write_to_device(silence, None).and_then(|_| s.client.start_stream());
            if let Err(e) = primed {
                let _ = opened.send(Err(EngineError::Device(format!("start stream: {e}"))));
                return;
            }
            control.exclusive.store(!s.shared, Ordering::Release);
            let _ = opened.send(Ok(OpenInfo {
                device_name: s.name.clone(),
                exclusive: !s.shared,
                period_frames: s.buffer_frames,
                backend: if s.shared { "wasapi-shared" } else { "wasapi-exclusive" },
                processing: s.processing,
                mix_format: s.mix_format,
            }));
            let mut ticks = 0u32;

            loop {
                if control.stop.load(Ordering::Acquire) {
                    break;
                }
                if control.device_invalidated.load(Ordering::Acquire) {
                    control.exclusive.store(false, Ordering::Release);
                    control.state.store(STATE_DEVICE_INVALIDATED, Ordering::Release);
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
                // Device position from the audio clock, a few times a second.
                ticks = ticks.wrapping_add(1);
                if ticks.is_multiple_of(8) && clock_freq > 0 {
                    if let Some(Ok((pos, _))) = clock.as_ref().map(|c| c.get_position()) {
                        control.clock_frames.store((pos as u128 * fmt.sample_rate as u128 / clock_freq as u128) as u64, Ordering::Release);
                    }
                }
            }
            drop(registration);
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
    enumerator: DeviceEnumerator,
    id: String,
    shared: bool,
    mix_format: Option<(u32, u32, u32)>,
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

fn open_stream(device: Option<&str>, fmt: PcmFormat, opts: OpenOptions) -> Result<Stream, EngineError> {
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
    let id = dev.get_id().unwrap_or_default();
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

    let wanted = wave_format(fmt);
    if opts.shared {
        // Shared mode, asked for explicitly: Windows' mixer converts to its own format and may
        // process. Reported as such (never bit-perfect).
        let mix = client.get_mixformat().ok().map(|m| (m.get_samplespersec(), m.get_validbitspersample() as u32, m.get_nchannels() as u32));
        let hns = if opts.buffer_ms == 0 { 0 } else { opts.buffer_ms as i64 * 10_000 };
        client
            .initialize_client(&wanted, Direction::Render, StreamMode::EventsShared { autoconvert: true, buffer_duration_hns: hns }, None)
            .map_err(|e| dev_err("initialize shared client", e))?;
        let event = client.set_get_eventhandle().map_err(|e| dev_err("event handle", e))?;
        let buffer_frames = client.get_buffer_size().map_err(|e| dev_err("buffer size", e))?;
        let render = client.get_audiorenderclient().map_err(|e| dev_err("render client", e))?;
        let bpf = fmt.bytes_per_frame();
        let processing = Processing { raw_supported, raw_applied, sysfx_disabled, active_effects: active_effects(&client) };
        return Ok(Stream { enumerator, id, shared: true, mix_format: mix, client, render, event, buffer_frames, bpf,
            scratch: vec![0u8; buffer_frames as usize * bpf], name, processing });
    }
    // Accepts only this exact format (channel-mask/WAVEFORMATEX variants of it are fine).
    let accepted = client.is_supported_exclusive_with_quirks(&wanted).map_err(|_| {
        EngineError::FormatUnsupported(format!(
            "{name} refuses exclusive {}-bit({} valid)/{} Hz/{} ch",
            fmt.container_bits, fmt.valid_bits, fmt.sample_rate, fmt.channels
        ))
    })?;
    let (default_period, _min) = client.get_device_period().map_err(|e| dev_err("device period", e))?;
    let want_hns = if opts.buffer_ms == 0 { default_period.max(100_000) } else { (opts.buffer_ms as i64 * 10_000).max(_min) };
    let period = client
        .calculate_aligned_period_near(want_hns, Some(128), &accepted)
        .map_err(|e| dev_err("aligned period", e))?;
    let init_err = |e: WasapiError| match hresult(&e) {
        Some(AUDCLNT_E_DEVICE_IN_USE) => EngineError::Device(format!("{name} is in use exclusively by another app")),
        _ => dev_err("initialize exclusive client", e),
    };
    if let Err(e) = client.initialize_client(&accepted, Direction::Render, StreamMode::EventsExclusive { period_hns: period }, None) {
        if hresult(&e) != Some(AUDCLNT_E_BUFFER_SIZE_NOT_ALIGNED) {
            return Err(init_err(e));
        }
        // Some USB drivers want their own buffer alignment (often at 44.1 kHz). As documented:
        // read the size the driver asks for from the failed client, then initialise a new client
        // with exactly that period. Same format, same raw-mode request.
        let frames = client.get_buffer_size().map_err(|e| dev_err("aligned buffer size", e))?;
        client = dev.get_iaudioclient().map_err(|e| dev_err("activate IAudioClient", e))?;
        if raw_applied == 1 { let _ = client.set_properties(media.set_option(StreamOption::Raw)); } else { let _ = client.set_properties(media); }
        client
            .initialize_client(&accepted, Direction::Render, StreamMode::EventsExclusive { period_hns: period_for_frames(frames, fmt.sample_rate) }, None)
            .map_err(init_err)?;
    }
    let event = client.set_get_eventhandle().map_err(|e| dev_err("event handle", e))?;
    let buffer_frames = client.get_buffer_size().map_err(|e| dev_err("buffer size", e))?;
    let render = client.get_audiorenderclient().map_err(|e| dev_err("render client", e))?;
    let bpf = fmt.bytes_per_frame();
    let processing = Processing { raw_supported, raw_applied, sysfx_disabled, active_effects: active_effects(&client) };
    Ok(Stream { enumerator, id, shared: false, mix_format: None, client, render, event, buffer_frames, bpf, scratch: vec![0u8; buffer_frames as usize * bpf], name, processing })
}

#[cfg(test)]
mod align_tests {
    #[test]
    fn period_for_driver_aligned_frames() {
        // 448 frames at 44.1 kHz (a 128-byte-aligned 16-bit stereo size) is 101587 x 100 ns.
        assert_eq!(super::period_for_frames(448, 44_100), 101_587);
        assert_eq!(super::period_for_frames(480, 48_000), 100_000);
    }
}
