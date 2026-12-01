//! the Rust core of rmapi, exported through uniffi for rmapi-kt
//!
//! Each export converts its arguments, calls `rmapi`, and converts the result. The host
//! supplies a foreign platform with its http client, hashers, blob store, state store,
//! websockets and timer. Randomness is Rust's own and the clock is the system's. Async
//! exports are polled by the host's executor, so no Rust runtime is needed.
//!
//! These exports are the Kotlin module's internals: its public classes wrap them.

#![forbid(unsafe_code)]
#![expect(
    clippy::needless_pass_by_value,
    reason = "uniffi hands every argument over owned"
)]

mod blocks;
mod bytes;
mod client;
mod conflict;
mod error;
mod files;
mod held;
mod ids;
mod library;
mod library_error;
mod library_sync;
mod notifications;
mod page;
mod page_client;
mod platform;
mod raw;
mod template;
mod views;

/// the system's wall clock, in milliseconds since the unix epoch, with a time before 1970 read
/// as the epoch
fn system_millis() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |since| {
            u64::try_from(since.as_millis()).unwrap_or(u64::MAX)
        })
}

/// fill `bytes` from the system's source of randomness
#[expect(
    clippy::expect_used,
    reason = "a system without randomness can mint no ids, and minting has no error"
)]
fn system_random(bytes: &mut [u8]) {
    getrandom::fill(bytes).expect("the system has a source of randomness");
}

rmapi::define_platform! {
    clock => system_millis,
    rand => system_random,
}

pub use blocks::*;
pub use bytes::{Bytes, HeldBytes, LentBytes, Payload, parked_from};
pub use client::*;
pub use conflict::*;
pub use error::*;
pub use files::*;
pub use held::FfiHeldRun;
pub use ids::*;
pub use library::*;
pub use library_error::*;
pub use library_sync::*;
pub use notifications::*;
pub use page::*;
pub use page_client::*;
pub use platform::*;
pub use raw::*;
pub use template::*;
pub use views::{ItemListing, LibraryChanges, LibraryItems, PageChanges, TemplateMarks};

uniffi::setup_scaffolding!();
