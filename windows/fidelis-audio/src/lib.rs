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

/// ASIO is optional and never part of the release build: Steinberg's licence forbids
/// redistributing its SDK, so the backend can only be built locally against a copy the user
/// downloaded (see docs/windows-asio.md).
#[cfg(feature = "asio")]
compile_error!("The `asio` feature needs the Steinberg ASIO SDK, which Fidelis cannot ship: see docs/windows-asio.md. Release builds use WASAPI.");
