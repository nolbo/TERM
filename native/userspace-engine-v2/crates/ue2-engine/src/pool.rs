//! Engine stacks and per-call working memory.
//!
//! A call borrows one slot for its duration; there is no per-thread state.
//! A slot is one mapping: a guard page, the stack, then the working buffers.
//! Fresh anonymous memory is zero, which is a valid `Work`, so the buffers
//! are never cleared: each use overwrites what it reads.

use core::sync::atomic::{AtomicU32, AtomicU64, AtomicUsize, Ordering};
use ue2_core::abi::*;
use ue2_core::path::{PathBuf, Resolved, Scratch, PATH_MAX};
use ue2_core::state::Handoff;
use ue2_core::syscalls::nr;

use crate::log::{fatal, Arg};
use crate::state::session;
use crate::sys::{self, sys};

const SLOTS: usize = 64;
const STACK_LEN: usize = 128 * 1024;

/// Size of the largest signal frame a vfork can set aside.
pub const FRAME_SAVE: usize = 16 * 1024;

/// Buffers shared by every path operation.
pub struct Bufs {
    pub scratch: Scratch,
    /// The path as the guest passed it.
    pub upath: [u8; PATH_MAX],
    /// Canonical guest directory a relative path starts from.
    pub start: PathBuf,
    pub tmp: PathBuf,
    pub buf: [u8; PATH_MAX],
}

pub struct Work {
    pub bufs: Bufs,
    pub r1: Resolved,
    pub r2: Resolved,
    pub handoff: Handoff,
    pub frame: [u8; FRAME_SAVE],
}

/// Stored at the top of every slot stack. Its size keeps the stack top at
/// the 16-byte alignment the architecture requires of the stack pointer.
#[repr(C, align(16))]
struct Footer {
    index: usize,
    work: *mut Work,
    /// Guest signals that arrived during the current call and were put
    /// back for delivery after it (see `signal`).
    deferred: AtomicU32,
    /// One of them has a handler that does not restart system calls.
    no_restart: AtomicU32,
}

static BUSY: AtomicU64 = AtomicU64::new(0);
static TOPS: [AtomicUsize; SLOTS] = [const { AtomicUsize::new(0) }; SLOTS];

fn round_up(value: usize, to: usize) -> usize {
    (value + to - 1) & !(to - 1)
}

fn map_slot(index: usize) -> usize {
    let page = session().page;
    let stack = round_up(STACK_LEN, page);
    let work = round_up(core::mem::size_of::<Work>(), page);
    let total = page + stack + work;
    let flags = MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE;
    let base = match sys::mmap(0, total, 0, flags, -1, 0) {
        Ok(base) => base,
        Err(_) => fatal(&[Arg::S(b"cannot allocate an engine stack")]),
    };
    if sys::mprotect(base + page, total - page, PROT_READ | PROT_WRITE).is_err() {
        fatal(&[Arg::S(b"cannot enable an engine stack")]);
    }
    let top = base + page + stack - core::mem::size_of::<Footer>();
    // SAFETY: `top` lies inside the mapping just made writable.
    unsafe {
        (top as *mut Footer).write(Footer {
            index,
            work: (base + page + stack) as *mut Work,
            deferred: AtomicU32::new(0),
            no_restart: AtomicU32::new(0),
        })
    };
    top
}

/// Borrows a slot and returns the top of its stack.
#[no_mangle]
pub extern "C" fn ue2_stack_acquire() -> usize {
    loop {
        let busy = BUSY.load(Ordering::Relaxed);
        if busy == u64::MAX {
            let _ = sys!(nr::SCHED_YIELD);
            continue;
        }
        let index = (!busy).trailing_zeros() as usize;
        if BUSY.compare_exchange_weak(busy, busy | 1 << index, Ordering::Acquire, Ordering::Relaxed).is_err() {
            continue;
        }
        // Only the holder of the bit reads or writes the slot's entry.
        let mut top = TOPS[index].load(Ordering::Relaxed);
        if top == 0 {
            top = map_slot(index);
            TOPS[index].store(top, Ordering::Relaxed);
        }
        return top;
    }
}

#[no_mangle]
pub extern "C" fn ue2_stack_release(top: usize) {
    // SAFETY: `top` came from `ue2_stack_acquire`.
    let index = unsafe { (*(top as *const Footer)).index };
    BUSY.fetch_and(!(1 << index), Ordering::Release);
}

/// The working memory of the slot whose stack top is `top`.
///
/// # Safety
///
/// The caller must hold the slot and must not create a second reference.
pub unsafe fn work_of(top: usize) -> &'static mut Work {
    &mut *(*(top as *const Footer)).work
}

/// In a forked child no other thread exists, so every slot but the
/// caller's is free again.
pub fn only_holder_is(top: usize) {
    // SAFETY: `top` came from `ue2_stack_acquire`.
    let index = unsafe { (*(top as *const Footer)).index };
    BUSY.store(1 << index, Ordering::Release);
}

fn footer(top: usize) -> &'static Footer {
    // SAFETY: `top` came from `ue2_stack_acquire`.
    unsafe { &*(top as *const Footer) }
}

/// Forgets deferrals of an earlier call on this slot.
pub fn begin_call(top: usize) {
    footer(top).deferred.store(0, Ordering::Relaxed);
    footer(top).no_restart.store(0, Ordering::Relaxed);
}

/// Whether guest signals arrived during the call, and whether all of them
/// have handlers that restart system calls.
pub fn deferrals(top: usize) -> (bool, bool) {
    let footer = footer(top);
    (footer.deferred.load(Ordering::Acquire) != 0, footer.no_restart.load(Ordering::Acquire) == 0)
}

/// Records a deferred signal on the slot whose stack holds `sp`, if any.
pub fn record_deferral(sp: usize, restarts: bool) {
    let stack = round_up(STACK_LEN, session().page);
    for top in &TOPS {
        let top = top.load(Ordering::Relaxed);
        if top != 0 && sp <= top && sp > top - stack {
            let footer = footer(top);
            footer.deferred.fetch_add(1, Ordering::AcqRel);
            if !restarts {
                footer.no_restart.store(1, Ordering::Release);
            }
            return;
        }
    }
}
