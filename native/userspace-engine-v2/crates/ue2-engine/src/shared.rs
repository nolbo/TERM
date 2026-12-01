//! The one page every process of a session shares.
//!
//! It counts the events that can change what a directory path resolves to.
//! Caches in all processes compare against the counters on every use, so
//! one process renaming a directory is seen by the others at their next
//! lookup. A process that scribbles on the page can only cause needless
//! forgetting or leave caches stale; nothing else is kept here.

use core::sync::atomic::{AtomicPtr, AtomicU64, Ordering};
use ue2_core::abi::*;
use ue2_core::dircache::Epoch;
use ue2_core::syscalls::nr;

use crate::log::{fatal, Arg};
use crate::state::session;
use crate::sys::{self, sys};

#[repr(C)]
struct Page {
    /// Directories renamed: any directory path may mean something else.
    renames: AtomicU64,
    /// Symbolic links removed or replaced: paths through links may differ.
    links: AtomicU64,
    /// Directories removed: a held directory may be dead.
    removals: AtomicU64,
}

static PAGE: AtomicPtr<Page> = AtomicPtr::new(core::ptr::null_mut());

const MFD_CLOEXEC: usize = 1;

/// Creates the page for a new session on `SHARED_FD`.
pub fn create() {
    let made = (|| -> Result<(), i32> {
        let memory = sys!(nr::MEMFD_CREATE, b"ue2-shared\0".as_ptr(), MFD_CLOEXEC)? as i32;
        sys!(nr::FTRUNCATE, memory, session().page)?;
        sys::dup3(memory, SHARED_FD)?;
        sys::close(memory);
        Ok(())
    })();
    if let Err(errno) = made {
        fatal(&[Arg::S(b"cannot create the shared session page: errno "), Arg::D(errno as i64)]);
    }
}

/// Maps the session's page into this process.
pub fn map() {
    match sys::mmap(0, session().page, PROT_READ | PROT_WRITE, MAP_SHARED, SHARED_FD, 0) {
        Ok(addr) => PAGE.store(addr as *mut Page, Ordering::Release),
        Err(errno) => fatal(&[Arg::S(b"cannot map the shared session page: errno "), Arg::D(errno as i64)]),
    }
}

fn page() -> &'static Page {
    // SAFETY: mapped during start-up, before any path is resolved, and
    // never unmapped.
    unsafe { &*PAGE.load(Ordering::Acquire) }
}

/// The session's name-space event counters right now. The counters start
/// above zero so that a cache created at zero begins empty.
pub fn epoch() -> Epoch {
    let page = page();
    Epoch {
        renames: page.renames.load(Ordering::Acquire) + 1,
        links: page.links.load(Ordering::Acquire) + 1,
        removals: page.removals.load(Ordering::Acquire) + 1,
    }
}

pub fn directory_renamed() {
    page().renames.fetch_add(1, Ordering::AcqRel);
}

pub fn link_changed() {
    page().links.fetch_add(1, Ordering::AcqRel);
}

pub fn directory_removed() {
    page().removals.fetch_add(1, Ordering::AcqRel);
}
