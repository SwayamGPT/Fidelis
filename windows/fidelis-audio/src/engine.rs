//! Engine: owns the buffer pool, the shared counters and the render thread.
//! Control operations (open/close) are serialized by the caller (one control thread);
//! the producer hot path (acquire/submit) is lock-free.

use crate::backend::{self, BackendKind, OpenInfo, OpenOptions};
use crate::format::PcmFormat;
use crate::pool::{Pool, SubmitError};
use crate::render::{Control, RenderCore, Stats};
use std::sync::atomic::Ordering;
use std::sync::mpsc;
use std::sync::Arc;
use std::thread::JoinHandle;

pub const STATE_CLOSED: u32 = 0;
pub const STATE_RUNNING: u32 = 1;
pub const STATE_DEVICE_INVALIDATED: u32 = 2;
pub const STATE_ERROR: u32 = 3;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EngineError {
    InvalidArgument(String),
    BadState(String),
    FormatUnsupported(String),
    Device(String),
}

impl EngineError {
    pub fn code(&self) -> i32 {
        match self {
            EngineError::InvalidArgument(_) => crate::ffi::FA_ERR_INVALID_ARG,
            EngineError::BadState(_) => crate::ffi::FA_ERR_BAD_STATE,
            EngineError::FormatUnsupported(_) => crate::ffi::FA_ERR_FORMAT_UNSUPPORTED,
            EngineError::Device(_) => crate::ffi::FA_ERR_DEVICE,
        }
    }

    pub fn message(&self) -> &str {
        match self {
            EngineError::InvalidArgument(m)
            | EngineError::BadState(m)
            | EngineError::FormatUnsupported(m)
            | EngineError::Device(m) => m,
        }
    }
}

pub struct Engine {
    pub pool: Arc<Pool>,
    pub stats: Arc<Stats>,
    pub control: Arc<Control>,
    format: Option<PcmFormat>,
    open_info: Option<OpenInfo>,
    thread: Option<JoinHandle<()>>,
    pub last_message: String,
}

impl Engine {
    pub fn new(buffer_count: usize, buffer_bytes: usize) -> Result<Self, EngineError> {
        if !(2..=256).contains(&buffer_count) || !(256..=16 << 20).contains(&buffer_bytes) {
            return Err(EngineError::InvalidArgument("buffer_count 2..=256, buffer_bytes 256..=16MiB".into()));
        }
        Ok(Self {
            pool: Arc::new(Pool::new(buffer_count, buffer_bytes)),
            stats: Arc::new(Stats::default()),
            control: Arc::new(Control::default()),
            format: None,
            open_info: None,
            thread: None,
            last_message: String::new(),
        })
    }

    pub fn format(&self) -> Option<PcmFormat> {
        self.format
    }

    pub fn open_info(&self) -> Option<&OpenInfo> {
        self.open_info.as_ref()
    }

    /// Opens `device` (None = default) exclusively in exactly `fmt` and starts rendering
    /// (silence until the producer submits buffers). Never falls back to another format.
    pub fn open(&mut self, device: Option<String>, fmt: PcmFormat) -> Result<OpenInfo, EngineError> {
        self.open_with(device, fmt, OpenOptions::default())
    }

    /// As [Engine::open], with shared mode (explicit fallback) and the device buffer size.
    pub fn open_with(&mut self, device: Option<String>, fmt: PcmFormat, opts: OpenOptions) -> Result<OpenInfo, EngineError> {
        if self.thread.is_some() {
            return Err(EngineError::BadState("already open; close first (format switch = close + open)".into()));
        }
        fmt.validate().map_err(|e| EngineError::InvalidArgument(e.into()))?;
        let kind = BackendKind::select(device.as_deref());

        self.pool.reset();
        self.control.stop.store(false, Ordering::Release);
        self.control.device_invalidated.store(false, Ordering::Release);
        self.control.exclusive.store(false, Ordering::Release);
        self.control.last_error.store(0, Ordering::Release);
        self.control.device_events.store(0, Ordering::Release);
        self.control.clock_frames.store(0, Ordering::Release);
        // New stream: nothing from before may play.
        self.control.generation.fetch_add(1, Ordering::AcqRel);

        let (tx, rx) = mpsc::channel::<Result<OpenInfo, EngineError>>();
        let core = RenderCore::new(self.pool.clone(), self.stats.clone(), self.control.clone(), fmt.bytes_per_frame());
        let control = self.control.clone();
        let handle = std::thread::Builder::new()
            .name("fidelis-render".into())
            .spawn(move || backend::run(kind, device, fmt, opts, core, control, tx))
            .map_err(|e| EngineError::Device(format!("spawn render thread: {e}")))?;

        match rx.recv() {
            Ok(Ok(info)) => {
                self.control.state.store(STATE_RUNNING, Ordering::Release);
                self.thread = Some(handle);
                self.format = Some(fmt);
                self.open_info = Some(info.clone());
                Ok(info)
            }
            Ok(Err(e)) => {
                let _ = handle.join();
                self.last_message = e.message().to_string();
                Err(e)
            }
            Err(_) => {
                let _ = handle.join();
                Err(EngineError::Device("render thread exited during open".into()))
            }
        }
    }

    pub fn close(&mut self) {
        self.control.stop.store(true, Ordering::Release);
        if let Some(h) = self.thread.take() {
            let _ = h.join();
        }
        self.control.exclusive.store(false, Ordering::Release);
        if self.control.state.load(Ordering::Acquire) == STATE_RUNNING {
            self.control.state.store(STATE_CLOSED, Ordering::Release);
        }
        self.format = None;
        self.open_info = None;
        self.pool.reset();
    }

    /// Seek / stop / track change: everything decoded before this point is dropped unplayed.
    pub fn begin_generation(&self) -> u64 {
        self.control.generation.fetch_add(1, Ordering::AcqRel) + 1
    }

    pub fn generation(&self) -> u64 {
        self.control.generation.load(Ordering::Acquire)
    }

    pub fn mark_end_of_stream(&self, generation: u64) {
        self.control.eos_generation.store(generation, Ordering::Release);
    }

    pub fn acquire(&self) -> Option<u32> {
        self.format?;
        self.pool.acquire()
    }

    pub fn submit(&self, id: u32, generation: u64, frames: u32) -> Result<(), SubmitError> {
        let bpf = self.format.map(|f| f.bytes_per_frame()).unwrap_or(1);
        self.pool.submit(id, generation, frames, bpf)
    }

    pub fn running(&self) -> bool {
        self.thread.as_ref().is_some_and(|t| !t.is_finished())
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        self.close();
    }
}
