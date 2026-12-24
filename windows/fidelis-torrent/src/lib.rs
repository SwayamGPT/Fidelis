//! Fidelis torrent engine: librqbit 9.1.0 (pinned, minimally patched in vendor/librqbit) behind a C ABI.
//! Fidelis owns the storage (directory handles, no symlinks, exclusive creation), the path rules,
//! the metadata budget (checked before librqbit parses anything) and the lifecycle.

pub mod bencode;
pub mod engine;
pub mod ffi;
pub mod paths;
pub mod policy;
pub mod acl;
pub mod ledger;
pub mod storage;

#[cfg(target_os = "android")]
pub mod jni;
pub mod stream;
