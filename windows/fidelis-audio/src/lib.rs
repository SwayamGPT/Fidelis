//! Fidelis native audio engine.
//!
//! The Kotlin control plane decodes FLAC and hands PCM to this library through a fixed pool of
//! native buffers (C ABI, called via JNA). This library owns everything real-time: the device
//! stream, the render thread, the queues and underrun detection. The JVM is never on the render
//! thread.

pub mod backend;
pub mod engine;
pub mod ffi;
pub mod format;
pub mod pool;
pub mod render;
#[cfg(windows)]
mod wasapi_backend;
