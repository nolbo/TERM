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
    /// The trap frame, set aside while something may overwrite it.
    pub frame: [u8; crate::signal::FRAME_COPY_MAX],
    pub meta: crate::meta::Scratch,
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
    /// The trap frame of the current call.
    info: AtomicUsize,
    uc: AtomicUsize,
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
            info: AtomicUsize::new(0),
            uc: AtomicUsize::new(0),
        })
    };
    top
}

/// Threads waiting in `ue2_stack_acquire` for a slot to come free, and the
/// futex word they wait on, which every release that sees one bumps.
static WAITERS: AtomicU32 = AtomicU32::new(0);
static RELEASES: AtomicU32 = AtomicU32::new(0);
const FUTEX_WAIT_PRIVATE: usize = 128;
const FUTEX_WAKE_PRIVATE: usize = 129;
/// A waiter looks again at least this often, in nanoseconds, whatever
/// happens to the wake-ups.
const WAIT_LIMIT_NS: i64 = 10_000_000;

/// Sleeps until a slot is released, while all of them are busy.
fn wait_for_slot() {
    WAITERS.fetch_add(1, Ordering::SeqCst);
    let seen = RELEASES.load(Ordering::SeqCst);
    if BUSY.load(Ordering::SeqCst) == u64::MAX {
        let limit: [i64; 2] = [0, WAIT_LIMIT_NS];
        let _ = sys!(nr::FUTEX, RELEASES.as_ptr(), FUTEX_WAIT_PRIVATE, seen, limit.as_ptr());
    }
    WAITERS.fetch_sub(1, Ordering::SeqCst);
}

/// Borrows a slot and returns the top of its stack.
#[no_mangle]
pub extern "C" fn ue2_stack_acquire() -> usize {
    loop {
        let busy = BUSY.load(Ordering::Relaxed);
        if busy == u64::MAX {
            wait_for_slot();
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
    BUSY.fetch_and(!(1 << index), Ordering::SeqCst);
    if WAITERS.load(Ordering::SeqCst) != 0 {
        RELEASES.fetch_add(1, Ordering::SeqCst);
        let _ = sys!(nr::FUTEX, RELEASES.as_ptr(), FUTEX_WAKE_PRIVATE, 1);
    }
}

/// The working memory of the slot whose stack top is `top`.
///
/// # Safety
///
/// The caller must hold the slot and must not create a second reference.
pub unsafe fn work_of(top: usize) -> &'static mut Work {
    &mut *(*(top as *const Footer)).work
}

/// Gives the working memory of the slot at `top` back to the kernel; it
/// reads as zero next time. The loader fills it once per exec (handoff,
/// path resolution, image loading) and most programs never need that much
/// again, so without this every process would keep those pages.
pub fn discard_work(top: usize) {
    let page = session().page;
    // SAFETY: `top` came from `ue2_stack_acquire`.
    let work = unsafe { (*(top as *const Footer)).work } as usize;
    let len = round_up(core::mem::size_of::<Work>(), page);
    let _ = sys!(nr::MADVISE, work, len, ue2_core::abi::MADV_DONTNEED);
}

/// In a forked child no other thread exists, so every slot but the
/// caller's (if it runs on one) is free again, and nobody waits for one.
pub fn only_holder_is(top: Option<usize>) {
    // SAFETY: `top` came from `ue2_stack_acquire`.
    let busy = top.map_or(0, |top| 1 << unsafe { (*(top as *const Footer)).index });
    BUSY.store(busy, Ordering::Release);
    WAITERS.store(0, Ordering::Release);
}

fn footer(top: usize) -> &'static Footer {
    // SAFETY: `top` came from `ue2_stack_acquire`.
    unsafe { &*(top as *const Footer) }
}

/// Starts a call on this slot: forgets earlier deferrals and records where
/// the trap frame is.
pub fn begin_call(top: usize, info: *mut u8, uc: *mut u8) {
    let footer = footer(top);
    footer.deferred.store(0, Ordering::Relaxed);
    footer.no_restart.store(0, Ordering::Relaxed);
    footer.info.store(info as usize, Ordering::Relaxed);
    footer.uc.store(uc as usize, Ordering::Relaxed);
}

/// A copy of the current trap frame, to put back after something that may
/// overwrite it: a vfork child on the shared stack, or the frame of a
/// signal delivered in an interruptible window.
pub struct FrameGuard {
    frame: usize,
    len: usize,
    saved: *mut [u8; crate::signal::FRAME_COPY_MAX],
}

impl FrameGuard {
    /// `only_on_altstack`: set the frame aside only when it lies on the
    /// thread's alternate signal stack, the one place another signal's
    /// frame can land on it while the engine runs on its own stack.
    pub fn new(top: usize, only_on_altstack: bool) -> Option<Self> {
        let footer = footer(top);
        let (info, uc) = (footer.info.load(Ordering::Relaxed), footer.uc.load(Ordering::Relaxed));
        if info == 0 {
            return None;
        }
        // SAFETY: the frame is the current trap's, and the slot is ours.
        unsafe {
            if only_on_altstack {
                // uc_stack: ss_sp, ss_flags, ss_size.
                let base = *((uc + 16) as *const usize);
                let flags = *((uc + 24) as *const u32);
                let size = *((uc + 32) as *const usize);
                if flags & 2 != 0 || info < base || info >= base + size {
                    return None;
                }
            }
            let len = crate::signal::frame_len(info as *const u8, uc as *const u8);
            let saved = &mut (*footer.work).frame as *mut [u8; crate::signal::FRAME_COPY_MAX];
            core::ptr::copy_nonoverlapping(info as *const u8, (*saved).as_mut_ptr(), len);
            Some(Self { frame: info, len, saved })
        }
    }
}

impl Drop for FrameGuard {
    fn drop(&mut self) {
        // SAFETY: as in `new`.
        unsafe { core::ptr::copy_nonoverlapping((*self.saved).as_ptr(), self.frame as *mut u8, self.len) };
    }
}

/// A host call a guest signal may interrupt: for calls that can block for
/// ever, such as opening a FIFO. Guest signals are let in for its duration;
/// one that arrives makes the call fail with EINTR (see `signal`). `top` is
/// the slot of the trap being handled, if any.
pub fn interruptible(top: Option<usize>, number: u32, a: [usize; 6]) -> crate::sys::Res {
    let Some(top) = top else { return crate::sys::call(number, a) };
    let uc = footer(top).uc.load(Ordering::Relaxed);
    if uc == 0 {
        return crate::sys::call(number, a);
    }
    // SAFETY: the current trap's context.
    let guest = unsafe { *((uc + 40) as *const u64) };
    let open = guest & !ue2_core::abi::sigbit(ue2_core::abi::SIGSYS);
    if open == crate::signal::ENGINE_BLOCK & !ue2_core::abi::sigbit(ue2_core::abi::SIGSYS) {
        // The guest blocks everything anyway.
        return crate::sys::call(number, a);
    }
    let guard = FrameGuard::new(top, true);
    crate::sys::set_sigmask(open);
    let result = crate::sys::interruptible(number, a);
    crate::sys::set_sigmask(crate::signal::ENGINE_BLOCK);
    drop(guard);
    result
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
