//! Pure, allocation-free logic of the v2 userspace engine.
//!
//! Nothing in this crate performs a system call. The engine binary supplies
//! the host operations through small traits, which keeps every decision in
//! here testable on any machine with `cargo test`.

#![cfg_attr(not(test), no_std)]

pub mod abi;
pub mod bpf;
pub mod caps;
pub mod creds;
pub mod dac;
pub mod dircache;
pub mod elf;
pub mod errno;
pub mod links;
pub mod meta;
pub mod path;
pub mod procfs;
pub mod shebang;
pub mod state;
pub mod syscalls;
