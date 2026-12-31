//! KArchiver Rust core.
//!
//! This crate is a thin, panic-safe layer over a set of archive backends. All
//! business logic lives in the modules below; [`lib.rs`](self) only wires them
//! together and re-exports the public surface.

pub mod backend;
pub mod content_search;
pub mod error;
pub mod format;
pub mod io_util;
// The experimental transaction engine is host-only. Android uses its
// established WAL and the small native primitives below.
#[cfg(not(target_os = "android"))]
pub mod lowspace;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod molt_allocation;
mod molt_primitives;
mod molt_xz_index;

mod jni_bridge;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod molt_reclaim;
mod molt_zstd_blocks;
mod strict_deflate64;
mod time_util;

pub mod sift;
mod sift_jni;

pub use error::{ArchiveError, Result};
pub use format::Format;
pub use io_util::Limits;
