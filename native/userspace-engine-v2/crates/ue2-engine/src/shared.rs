//! The one page every process of a session shares.
//!
//! It counts the events that can change what a directory path resolves to.
//! Caches in all processes compare against the counters on every use, so
//! one process renaming a directory is seen by the others at their next
//! lookup. A process that scribbles on the page can only cause needless
//! forgetting or leave caches stale.
//!
//! The page also lists the processes whose guest asked for "no new
//! privileges", so that any process can show that flag for another in
//! `/proc/<pid>/status` (see `procview`), and the device of the engine's
//! status snapshots.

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
    /// Device number of the engine's status snapshots; 0 before the first.
    snapshot_dev: AtomicU64,
    /// Processes with the guest's "no new privileges" flag, each as its
    /// process id and start time (see `key`); 0 is a free slot.
    no_new_privs: [AtomicU64; NO_NEW_PRIVS_SLOTS],
}

/// Fits in the 4 KiB every session page has, with the counters.
const NO_NEW_PRIVS_SLOTS: usize = 500;
const _: () = assert!(core::mem::size_of::<Page>() <= 4096);
/// Process ids are below 2^22 (`PID_MAX_LIMIT`).
const PID_BITS: u32 = 22;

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

pub fn snapshot_dev() -> u64 {
    page().snapshot_dev.load(Ordering::Acquire)
}

pub fn set_snapshot_dev(dev: u64) {
    let _ = page().snapshot_dev.compare_exchange(0, dev, Ordering::AcqRel, Ordering::Acquire);
}

/// The start time of process `pid` (or of this one, for 0), which tells
/// a process apart from a later one that reuses its id.
fn start_time(pid: i32) -> Option<u64> {
    let mut path = ue2_core::path::PathBuf::new();
    path.set(b"/proc/").ok()?;
    if pid == 0 {
        path.push(b"self").ok()?;
    } else {
        crate::fs::push_decimal(&mut path, pid as u64).ok()?;
    }
    path.push(b"/stat").ok()?;
    let fd = sys::open(path.as_ptr(), O_CLOEXEC, 0).ok()? as i32;
    let mut text = [0u8; 1024];
    let got = sys!(nr::READ, fd, text.as_mut_ptr(), text.len());
    sys::close(fd);
    ue2_core::procfs::start_time_in_stat(&text[..got.ok()?])
}

fn key(pid: i32, start: u64) -> u64 {
    (pid as u64 & ((1 << PID_BITS) - 1)) | start << PID_BITS
}

/// Records that the guest of this process gave up new privileges. A
/// process keeps that for life, so it is never taken back; entries of
/// processes that are gone are reused when the table fills up.
pub fn note_no_new_privs() {
    let Some(start) = start_time(0) else { return };
    let wanted = key(sys::getpid(), start);
    let slots = &page().no_new_privs;
    if slots.iter().any(|slot| slot.load(Ordering::Acquire) == wanted) {
        return;
    }
    for round in 0..2 {
        for slot in slots {
            if slot.compare_exchange(0, wanted, Ordering::AcqRel, Ordering::Acquire).is_ok() {
                return;
            }
        }
        if round == 0 {
            for slot in slots {
                let held = slot.load(Ordering::Acquire);
                let pid = (held & ((1 << PID_BITS) - 1)) as i32;
                if held != 0 && start_time(pid) != Some(held >> PID_BITS) {
                    let _ = slot.compare_exchange(held, 0, Ordering::AcqRel, Ordering::Acquire);
                }
            }
        }
    }
}

/// Whether the guest of process `pid` gave up new privileges.
pub fn has_no_new_privs(pid: i32) -> bool {
    let mask = (1u64 << PID_BITS) - 1;
    let mut starts = page().no_new_privs.iter().map(|slot| slot.load(Ordering::Acquire)).filter(|held| *held != 0 && (*held & mask) as i32 == pid);
    let Some(first) = starts.next() else { return false };
    let Some(start) = start_time(pid) else { return false };
    first >> PID_BITS == start || starts.any(|held| held >> PID_BITS == start)
}
