//! Signals: the SIGSYS trap path, and the wrapper the engine places around
//! guest signal handlers.
//!
//! The engine runs with guest signals unblocked, so that a call that can
//! block for ever (opening a FIFO) remains interruptible and an idle engine
//! costs nothing. A signal that arrives while the engine is working is not
//! delivered there: the wrapper puts it back in the queue, blocks
//! everything until the engine is done, and lets the kernel deliver it at
//! the guest's own instruction once the trap returns. A call the signal
//! interrupted then either restarts from the guest instruction or fails
//! with EINTR, by the guest handler's `SA_RESTART`, as in the kernel.
//!
//! The wrapper is registered for every signal the guest has a handler for,
//! and always for SIGSEGV and SIGBUS, whose faults inside the engine's
//! user-access routines become EFAULT.

use core::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use ue2_core::abi::*;
use ue2_core::errno::{EINTR, EINVAL};
use ue2_core::syscalls::nr;

use crate::arch::{ue2_signal_wrapper, ue2_sigsys_entry, ue2_uaccess_fault, ue2_uaccess_start};
use crate::calls::{self, Call, Outcome};
use crate::exec::{self, Tail};
use crate::log::{debug, fatal, Arg};
use crate::pool;
use crate::state;
use crate::sys::{self, sys, SigAction, SA_ONSTACK, SA_RESETHAND, SA_RESTART, SA_SIGINFO};

/// Guest system calls that arrived through SIGSYS in this process.
pub static TRAPS: AtomicU64 = AtomicU64::new(0);

const SYS_SECCOMP: i32 = 1;
pub const SIG_DFL: usize = 0;
pub const SIG_IGN: usize = 1;
const SS_DISABLE: u32 = 2;
const SIGBUS: u32 = 7;
const NSIG: usize = 64;

// Layout of the arm64 signal frame: `siginfo` followed by `ucontext`.
const SIGINFO_LEN: usize = 128;
const UC_STACK: usize = 16;
const UC_SIGMASK: usize = 40;
const UC_REGS: usize = 184;
const UC_SP: usize = 432;
const UC_PC: usize = 440;
const UC_RESERVED: usize = 464;
const FPSIMD_MAGIC: u32 = 0x4650_8001;
const FPSIMD_LEN: usize = 528;
/// A frame holding only what a new thread of execution needs restored.
const CHILD_FRAME_LEN: usize = SIGINFO_LEN + UC_RESERVED + FPSIMD_LEN + 16;

/// What the engine blocks while it finishes a call after deferring a
/// signal. Faults stay deliverable so that user access still works.
pub const ENGINE_BLOCK: u64 = !(sigbit(SIGSEGV) | sigbit(SIGBUS) | sigbit(SIGKILL) | sigbit(SIGSTOP));

/// The saved user context of the interrupted code.
#[derive(Clone, Copy)]
pub struct Uc(pub *mut u8);

impl Uc {
    unsafe fn word(self, offset: usize) -> *mut usize {
        self.0.add(offset) as *mut usize
    }
    pub unsafe fn reg(self, index: usize) -> usize {
        *self.word(UC_REGS + 8 * index)
    }
    pub unsafe fn set_reg(self, index: usize, value: usize) {
        *self.word(UC_REGS + 8 * index) = value;
    }
    pub unsafe fn sp(self) -> usize {
        *self.word(UC_SP)
    }
    pub unsafe fn pc(self) -> usize {
        *self.word(UC_PC)
    }
    pub unsafe fn set_pc(self, pc: usize) {
        *self.word(UC_PC) = pc;
    }
    pub unsafe fn sigmask(self) -> u64 {
        *self.word(UC_SIGMASK) as u64
    }
    pub unsafe fn set_sigmask(self, mask: u64) {
        *self.word(UC_SIGMASK) = mask as usize;
    }
}

// --- where code runs --------------------------------------------------------

static TEXT_LO: AtomicUsize = AtomicUsize::new(0);
static TEXT_HI: AtomicUsize = AtomicUsize::new(0);

/// Records the engine's executable segment, as mapped in this image.
pub fn set_text(lo: usize, hi: usize) {
    TEXT_LO.store(lo, Ordering::Relaxed);
    TEXT_HI.store(hi, Ordering::Relaxed);
}

fn in_engine(pc: usize) -> bool {
    (pc >= TEXT_LO.load(Ordering::Relaxed) && pc < TEXT_HI.load(Ordering::Relaxed))
        || (pc as u64 >= VESTIBULE_ADDR && (pc as u64) < VESTIBULE_ADDR + VESTIBULE_LEN)
}

fn in_user_access(pc: usize) -> bool {
    // SAFETY: only the addresses of the symbols are taken.
    let (start, fault) = unsafe { (&ue2_uaccess_start as *const u8 as usize, &ue2_uaccess_fault as *const u8 as usize) };
    pc >= start && pc < fault
}

// --- the guest's view of signal actions -----------------------------------

/// The guest's action for each signal whose kernel action is the wrapper.
/// Written under `ACTIONS_LOCK`; read without it by the wrapper.
struct Shadow {
    wrapped: [AtomicBool; NSIG + 1],
    handler: [AtomicUsize; NSIG + 1],
    flags: [AtomicU64; NSIG + 1],
    restorer: [AtomicUsize; NSIG + 1],
    mask: [AtomicU64; NSIG + 1],
}

static SHADOW: Shadow = Shadow {
    wrapped: [const { AtomicBool::new(false) }; NSIG + 1],
    handler: [const { AtomicUsize::new(0) }; NSIG + 1],
    flags: [const { AtomicU64::new(0) }; NSIG + 1],
    restorer: [const { AtomicUsize::new(0) }; NSIG + 1],
    mask: [const { AtomicU64::new(0) }; NSIG + 1],
};
static ACTIONS_LOCK: AtomicBool = AtomicBool::new(false);

fn lock_actions() {
    while ACTIONS_LOCK.compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() {
        core::hint::spin_loop();
    }
}

fn unlock_actions() {
    ACTIONS_LOCK.store(false, Ordering::Release);
}

/// Taken around a clone that makes a new process, which gets a copy of the
/// engine's memory: no thread may hold one of the engine's locks at that
/// instant, or the child would inherit it locked for ever; and no thread may
/// be between placing a cached directory descriptor and recording it, or
/// the child's table and cache would disagree. Both sides release them,
/// with `unlock_after_fork`.
pub fn lock_for_fork() {
    lock_actions();
    crate::fs::lock_cache();
    state::lock();
}

pub fn unlock_after_fork() {
    state::unlock();
    crate::fs::unlock_cache();
    unlock_actions();
}

/// Signals whose wrapper the engine needs whatever the guest wants.
fn always_wrapped(signal: u32) -> bool {
    signal == SIGSEGV || signal == SIGBUS
}

fn shadow_of(signal: u32) -> SigAction {
    let index = signal as usize;
    SigAction {
        handler: SHADOW.handler[index].load(Ordering::Acquire),
        flags: SHADOW.flags[index].load(Ordering::Acquire),
        restorer: SHADOW.restorer[index].load(Ordering::Acquire),
        mask: SHADOW.mask[index].load(Ordering::Acquire),
    }
}

fn set_shadow(signal: u32, action: &SigAction, wrapped: bool) {
    let index = signal as usize;
    SHADOW.handler[index].store(action.handler, Ordering::Release);
    SHADOW.flags[index].store(action.flags, Ordering::Release);
    SHADOW.restorer[index].store(action.restorer, Ordering::Release);
    SHADOW.mask[index].store(action.mask, Ordering::Release);
    SHADOW.wrapped[index].store(wrapped, Ordering::Release);
}

/// The kernel action that sends `signal` to the wrapper on behalf of the
/// guest action `guest`.
fn wrapper_action(guest: &SigAction) -> SigAction {
    let real_handler = guest.handler > SIG_IGN;
    SigAction {
        handler: ue2_signal_wrapper as usize,
        // A reset on delivery would also reset a signal the wrapper only
        // defers; the wrapper performs it when it delivers.
        flags: if real_handler { (guest.flags | SA_SIGINFO) & !SA_RESETHAND } else { SA_SIGINFO | SA_ONSTACK },
        restorer: if real_handler { guest.restorer } else { 0 },
        mask: if real_handler { guest.mask & !sigbit(SIGSYS) } else { 0 },
    }
}

/// Registers the engine's own handlers in this process image: SIGSYS, and
/// the wrappers for faults. `ignored` lists such signals the guest ignores.
pub fn install(ignored: u64) {
    // Asynchronous signals wait until the trap returns: the trap frame may
    // be at the top of the alternate stack, which is exactly where the
    // kernel would put the frame of another signal arriving meanwhile (the
    // engine stack is not the alternate stack). Calls that may block open
    // a window for them (`pool::interruptible`).
    let action = SigAction { handler: ue2_sigsys_entry as usize, flags: SA_SIGINFO | SA_ONSTACK, restorer: 0, mask: ENGINE_BLOCK };
    if sys::sigaction(SIGSYS, Some(&action), None).is_err() {
        fatal(&[Arg::S(b"cannot install the system call handler")]);
    }
    for signal in [SIGSEGV, SIGBUS] {
        let guest = SigAction { handler: if ignored & sigbit(signal) != 0 { SIG_IGN } else { SIG_DFL }, ..SigAction::default() };
        set_shadow(signal, &guest, true);
        if sys::sigaction(signal, Some(&wrapper_action(&guest)), None).is_err() {
            fatal(&[Arg::S(b"cannot install the fault handler")]);
        }
    }
}

/// Signals among SIGSEGV and SIGBUS the guest ignores, to carry over exec.
pub fn ignored_faults() -> u64 {
    [SIGSEGV, SIGBUS]
        .iter()
        .filter(|signal| shadow_of(**signal).handler == SIG_IGN)
        .fold(0, |mask, signal| mask | sigbit(*signal))
}

/// `rt_sigaction` for any signal but SIGSYS, which the caller handles.
pub unsafe fn guest_sigaction(signal: u32, new: Option<SigAction>) -> Result<SigAction, i32> {
    if signal == 0 || signal as usize > NSIG || signal == SIGKILL || signal == SIGSTOP {
        // Let the kernel produce its own answer, including errors.
        let mut old = SigAction::default();
        sys::sigaction(signal, new.as_ref(), Some(&mut old))?;
        return Ok(old);
    }
    lock_actions();
    let result = (|| {
        let old = if SHADOW.wrapped[signal as usize].load(Ordering::Acquire) {
            shadow_of(signal)
        } else {
            let mut old = SigAction::default();
            sys::sigaction(signal, None, Some(&mut old))?;
            old
        };
        let Some(mut new) = new else { return Ok(old) };
        new.mask &= !sigbit(SIGSYS);
        if state::in_vfork_child() {
            // The shadow belongs to the parent, which shares this memory.
            // A child about to exec only resets actions; give it the kernel.
            sys::sigaction(signal, Some(&new), None)?;
            return Ok(old);
        }
        if new.handler > SIG_IGN || always_wrapped(signal) {
            // The shadow first, so that the wrapper never acts on a stale
            // one; it is put back if the kernel refuses.
            let (before, was_wrapped) = (shadow_of(signal), SHADOW.wrapped[signal as usize].load(Ordering::Acquire));
            set_shadow(signal, &new, true);
            if let Err(errno) = sys::sigaction(signal, Some(&wrapper_action(&new)), None) {
                set_shadow(signal, &before, was_wrapped);
                return Err(errno);
            }
        } else {
            sys::sigaction(signal, Some(&new), None)?;
            SHADOW.wrapped[signal as usize].store(false, Ordering::Release);
        }
        Ok(old)
    })();
    unlock_actions();
    result
}

fn requeue(signal: u32, info: *mut u8) {
    let _ = sys!(nr::RT_TGSIGQUEUEINFO, sys::getpid(), sys!(nr::GETTID).unwrap_or(0), signal, info);
}

fn set_default(signal: u32) {
    let default = SigAction::default();
    let _ = sys::sigaction(signal, Some(&default), None);
}

/// Decides what to do with a wrapped signal; called by
/// `ue2_signal_wrapper`. Returns the guest handler to enter with the
/// delivered registers, or 0 when the signal has been dealt with.
#[no_mangle]
unsafe extern "C" fn ue2_signal_decide(signal: i32, info: *mut u8, context: *mut u8) -> usize {
    let uc = Uc(context);
    let signal = signal as u32;
    let code = *(info.add(8) as *const i32);
    let synchronous = always_wrapped(signal) && code > 0;
    let pc = uc.pc();

    if in_engine(pc) {
        if synchronous {
            if in_user_access(pc) {
                uc.set_pc(&ue2_uaccess_fault as *const u8 as usize);
            } else {
                // A fault in the engine itself: report it and die of it.
                let address = *(info.add(16) as *const usize);
                crate::log::write(&[
                    Arg::S(b"ue2: engine fault, signal "),
                    Arg::D(signal as i64),
                    Arg::S(b" at text+"),
                    Arg::X((pc - TEXT_LO.load(Ordering::Relaxed)) as u64),
                    Arg::S(b" address "),
                    Arg::X(address as u64),
                    Arg::S(b" sp "),
                    Arg::X(uc.sp() as u64),
                    Arg::S(b"\n"),
                ]);
                set_default(signal);
            }
            return 0;
        }
        // Deliver at the guest instruction once the engine is done.
        requeue(signal, info);
        uc.set_sigmask(uc.sigmask() | ENGINE_BLOCK);
        let action = shadow_of(signal);
        let restarts = action.handler <= SIG_IGN || action.flags & SA_RESTART != 0;
        pool::record_deferral(uc.sp(), restarts);
        if pc as u64 == VESTIBULE_ADDR && uc.reg(9) == 1 {
            // An interruptible call that has not run, or that the kernel
            // was about to restart: it fails now, and the engine decides.
            uc.set_pc(pc + 4);
            uc.set_reg(0, -(EINTR as isize) as usize);
        }
        return 0;
    }

    let action = shadow_of(signal);
    match action.handler {
        SIG_DFL => {
            set_default(signal);
            if !synchronous {
                requeue(signal, info);
            }
            0
        }
        SIG_IGN => {
            if synchronous {
                set_default(signal);
            }
            0
        }
        handler => {
            if action.flags & SA_RESETHAND != 0 {
                lock_actions();
                let default = SigAction::default();
                set_shadow(signal, &default, always_wrapped(signal));
                let kernel = if always_wrapped(signal) { wrapper_action(&default) } else { default };
                let _ = sys::sigaction(signal, Some(&kernel), None);
                unlock_actions();
            }
            handler
        }
    }
}

/// Largest part of a trap frame the engine sets aside.
pub const FRAME_COPY_MAX: usize = 4096 + 768;
const EXTRA_MAGIC: u32 = 0x4558_5401;

/// Length of the part of the trap frame `rt_sigreturn` reads: the signal
/// information, the context up to its record area, and the records up to
/// and including the terminator.
pub unsafe fn frame_len(info: *const u8, uc: *const u8) -> usize {
    let head = uc as usize - info as usize + UC_RESERVED;
    let mut used = 0usize;
    let records = uc.add(UC_RESERVED);
    while used + 8 <= 4096 {
        let magic = *(records.add(used) as *const u32);
        let size = *(records.add(used + 4) as *const u32) as usize;
        if magic == 0 {
            used += 16;
            break;
        }
        if magic == EXTRA_MAGIC || size < 8 || used + size > 4096 {
            // Out-of-line state: keep the whole record area.
            used = 4096;
            break;
        }
        used += size;
    }
    (head + used.min(4096)).min(FRAME_COPY_MAX)
}

/// The child hook must reinstall the engine's handlers: the kernel will
/// have reset the child's.
pub const CHILD_REINSTALL: usize = 1;
/// The child is a vfork child running in its parent's memory.
pub const CHILD_VFORK: usize = 2;
/// The child is a new process with a copy of the parent's memory, made
/// under `lock_for_fork`.
pub const CHILD_FORK: usize = 4;
/// The child is a new thread of the parent's process.
pub const CHILD_THREAD: usize = 8;
/// The thread that made the child gave up new privileges, which the
/// child inherits.
pub const CHILD_NO_NEW_PRIVS: usize = 16;

/// The guest's dispositions where the kernel's differ, for status files:
/// the signals whose kernel action is the engine's (those wrapped, and
/// SIGSYS, whose guest action is `sigsys`), and which of them the guest
/// ignores and which it catches.
pub fn guest_dispositions(sigsys: usize) -> [u64; 3] {
    let (mut wrapped, mut ignored, mut caught) = (sigbit(SIGSYS), 0, 0);
    let mut put = |signal: u32, handler: usize| match handler {
        SIG_DFL => {}
        SIG_IGN => ignored |= sigbit(signal),
        _ => caught |= sigbit(signal),
    };
    put(SIGSYS, sigsys);
    for signal in 1..=NSIG as u32 {
        if SHADOW.wrapped[signal as usize].load(Ordering::Acquire) {
            wrapped |= sigbit(signal);
            put(signal, SHADOW.handler[signal as usize].load(Ordering::Acquire));
        }
    }
    [wrapped, ignored, caught]
}

/// Writes, below `frame_top`, a signal frame from which `rt_sigreturn`
/// resumes the guest in a clone child: same registers and signal mask as
/// the parent, result 0, stack pointer `resume_sp`. Returns the frame,
/// which is also where the child's stack starts.
pub unsafe fn build_child_frame(uc: Uc, frame_top: usize, resume_sp: usize, thread: bool, flags: usize) -> Result<usize, i32> {
    let frame = (frame_top & !15).checked_sub(CHILD_FRAME_LEN).ok_or(EINVAL)?;
    let dst = frame as *mut u8;
    core::ptr::write_bytes(dst, 0, CHILD_FRAME_LEN);
    // The signal information part of the frame is not read by the kernel.
    *(dst as *mut usize) = flags;
    let child = Uc(dst.add(SIGINFO_LEN));
    core::ptr::copy_nonoverlapping(uc.0, child.0, UC_RESERVED);
    child.set_reg(0, 0);
    *child.word(UC_SP) = resume_sp;
    if thread {
        // A new thread starts without an alternate stack; restoring the
        // parent's here would make two threads share one.
        *child.word(UC_STACK) = 0;
        *(child.0.add(UC_STACK + 8) as *mut u32) = SS_DISABLE;
        *child.word(UC_STACK + 16) = 0;
    }
    // Copy the floating point record; the kernel insists on one.
    let mut record = uc.0.add(UC_RESERVED);
    let end = record.add(4096 - 8);
    while record < end {
        let magic = *(record as *const u32);
        let size = *(record.add(4) as *const u32) as usize;
        if magic == 0 || size < 8 {
            break;
        }
        if magic == FPSIMD_MAGIC && size == FPSIMD_LEN {
            core::ptr::copy_nonoverlapping(record, child.0.add(UC_RESERVED), FPSIMD_LEN);
            return Ok(frame);
        }
        record = record.add(size);
    }
    Err(EINVAL)
}

/// First code of a clone child that starts on a prepared frame. It runs on
/// the child's new stack, just below that frame.
pub unsafe extern "C" fn child_hook(frame: usize) {
    let flags = *(frame as *const usize);
    let no_new_privs = flags & CHILD_NO_NEW_PRIVS != 0;
    if flags & CHILD_FORK != 0 {
        unlock_after_fork();
        // It runs on no engine stack, and no other thread exists in it.
        pool::only_holder_is(None);
        if no_new_privs {
            state::with(|state| state.only_thread(true));
        }
        crate::shared::publish_alone();
    }
    if flags & CHILD_VFORK != 0 && state::enter_vfork_child() {
        state::with(|state| state.only_thread(no_new_privs));
        crate::shared::publish();
    }
    if flags & CHILD_THREAD != 0 {
        let tid = state::gettid();
        if state::with(|state| state.thread_started(tid, no_new_privs)) {
            crate::shared::publish();
        }
    }
    if flags & CHILD_REINSTALL != 0 {
        install(ignored_faults());
    }
}

/// A SIGSYS that did not come from the session filter.
unsafe fn foreign(signal: i32, info: *mut u8, uc: Uc) {
    let action = state::with(|state| state.sigsys);
    match action.handler {
        SIG_IGN => {}
        SIG_DFL => {
            // Let the kernel perform the default action once we return.
            let default = SigAction::default();
            let _ = sys::sigaction(SIGSYS, Some(&default), None);
            let _ = sys!(nr::TGKILL, sys::getpid(), sys!(nr::GETTID).unwrap_or(0), SIGSYS);
        }
        handler => {
            let handler: extern "C" fn(i32, *mut u8, *mut u8) = core::mem::transmute(handler);
            handler(signal, info, uc.0);
        }
    }
}

/// Handles one trapped system call on an engine stack.
///
/// Returns 0 normally, 2 when the caller must finish an exec after
/// releasing the stack.
#[no_mangle]
unsafe extern "C" fn ue2_sigsys_dispatch(info: *mut u8, uc: *mut u8, top: usize) -> usize {
    let uc = Uc(uc);
    if *(info.add(8) as *const i32) != SYS_SECCOMP {
        foreign(*(info as *const i32), info, uc);
        return 0;
    }
    if uc.pc() as u64 == GATE_RETURN_PC {
        // The engine's own call, refused by a filter installed before the
        // session's (an Android application inherits one from zygote).
        // Dispatching it would only issue it again.
        uc.set_reg(0, -(ue2_core::errno::ENOSYS as isize) as usize);
        return 0;
    }
    TRAPS.fetch_add(1, Ordering::Relaxed);
    pool::begin_call(top, info, uc.0);
    let mut call = Call {
        nr: uc.reg(8) as u32,
        a: [uc.reg(0), uc.reg(1), uc.reg(2), uc.reg(3), uc.reg(4), uc.reg(5)],
        uc,
        top,
        work: pool::work_of(top),
        len: 0,
        unconfirmed: [None, None],
    };
    match calls::handle(&mut call) {
        Outcome::Return(value) => {
            debug!(
                Arg::S(b"ue2: "),
                Arg::D(call.nr as i64),
                Arg::S(b" ("),
                Arg::X(call.a[0] as u64),
                Arg::S(b", "),
                Arg::X(call.a[1] as u64),
                Arg::S(b", "),
                Arg::X(call.a[2] as u64),
                Arg::S(b", "),
                Arg::X(call.a[3] as u64),
                Arg::S(b") "),
                Arg::S(&call.work.bufs.upath[..call.len.min(160)]),
                Arg::S(b" -> "),
                Arg::D(value as i64),
                Arg::S(b"\n")
            );
            uc.set_reg(0, value as usize);
            0
        }
        Outcome::Restart => {
            // Back to the guest's system call instruction, with its
            // arguments untouched: the deferred signal is delivered there
            // first, as before a kernel restart.
            debug!(Arg::S(b"ue2: "), Arg::D(call.nr as i64), Arg::S(b" restarts\n"));
            uc.set_pc(uc.pc() - 4);
            0
        }
        Outcome::Exec(tail) => {
            // The signal information is no longer needed, and unlike the
            // engine stack it stays ours until the handler returns.
            (info as *mut Tail).write(tail);
            2
        }
    }
}

/// Performs the exec a dispatch prepared, after the engine stack was
/// released. A process that shares its address space (a vfork child) must
/// not take a stack with it into the new image.
#[no_mangle]
unsafe extern "C" fn ue2_exec_tail(info: *mut u8, uc: *mut u8) {
    // Signals stay blocked (the trap's mask) until the new image's loader
    // puts the guest's mask back; on failure the trap frame restores it.
    let tail = (info as *const Tail).read();
    let errno = exec::commit(&tail);
    exec::abandon(&tail);
    Uc(uc).set_reg(0, -(errno as isize) as usize);
}
