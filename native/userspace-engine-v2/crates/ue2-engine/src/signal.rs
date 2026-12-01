//! SIGSYS: the trap path every unlinked guest system call arrives on.
//!
//! The handler is registered with every signal blocked, so asynchronous
//! guest signals are held by the kernel for as long as the engine runs and
//! are delivered when the handler returns.

use ue2_core::abi::*;
use ue2_core::errno::EINVAL;
use ue2_core::syscalls::nr;

use crate::arch::ue2_sigsys_entry;
use crate::calls::{self, Call, Outcome};
use crate::exec::{self, Tail};
use crate::log::{debug, fatal, Arg};
use crate::pool;
use crate::state;
use crate::sys::{self, sys, SigAction, SA_ONSTACK, SA_SIGINFO};

/// Guest system calls that arrived through SIGSYS in this process.
pub static TRAPS: core::sync::atomic::AtomicU64 = core::sync::atomic::AtomicU64::new(0);

const SYS_SECCOMP: i32 = 1;
const SIG_DFL: usize = 0;
const SIG_IGN: usize = 1;
const SS_DISABLE: u32 = 2;

// Layout of the arm64 signal frame: `siginfo` followed by `ucontext`.
const SIGINFO_LEN: usize = 128;
const UC_STACK: usize = 16;
const UC_SIGMASK: usize = 40;
const UC_REGS: usize = 184;
const UC_SP: usize = 432;
const UC_RESERVED: usize = 464;
const FPSIMD_MAGIC: u32 = 0x4650_8001;
const FPSIMD_LEN: usize = 528;
/// A frame holding only what a new thread of execution needs restored.
const CHILD_FRAME_LEN: usize = SIGINFO_LEN + UC_RESERVED + FPSIMD_LEN + 16;

/// The saved user context of the interrupted guest code.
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
    pub unsafe fn sigmask(self) -> u64 {
        *self.word(UC_SIGMASK) as u64
    }
    pub unsafe fn set_sigmask(self, mask: u64) {
        *self.word(UC_SIGMASK) = mask as usize;
    }
    /// End of the alternate signal stack recorded in the context.
    unsafe fn altstack_end(self) -> usize {
        *self.word(UC_STACK) + *self.word(UC_STACK + 16)
    }
}

/// Registers the engine's SIGSYS handler for this process image.
pub fn install() {
    let action = SigAction {
        handler: ue2_sigsys_entry as usize,
        flags: SA_SIGINFO | SA_ONSTACK,
        restorer: 0,
        mask: !0,
    };
    if sys::sigaction(SIGSYS, Some(&action), None).is_err() {
        fatal(&[Arg::S(b"cannot install the system call handler")]);
    }
}

/// Bounds of the signal frame the kernel pushed for the current trap.
unsafe fn frame_region(info: *mut u8, uc: Uc) -> Option<(usize, usize)> {
    let base = info as usize;
    let sp = uc.sp();
    // The frame sits just below the interrupted stack pointer unless the
    // kernel switched to the alternate stack.
    let end = if sp > base && sp - base <= 0x1_0000 { sp } else { uc.altstack_end() };
    (end > base && end - base <= pool::FRAME_SAVE).then(|| (base, end - base))
}

/// Sets the current signal frame aside while a vfork child runs on the
/// same stack, where it would otherwise overwrite it.
pub unsafe fn save_frame(info: *mut u8, uc: Uc, save: &mut [u8; pool::FRAME_SAVE]) -> Option<(usize, usize)> {
    let (base, len) = frame_region(info, uc)?;
    core::ptr::copy_nonoverlapping(base as *const u8, save.as_mut_ptr(), len);
    Some((base, len))
}

pub unsafe fn restore_frame(region: (usize, usize), save: &[u8; pool::FRAME_SAVE]) {
    core::ptr::copy_nonoverlapping(save.as_ptr(), region.0 as *mut u8, region.1);
}

/// Writes, below `child_sp`, a signal frame from which `rt_sigreturn`
/// resumes the guest in a clone child: same registers and signal mask as
/// the parent, result 0, on the child's own stack.
///
/// `reinstall` tells the child hook that the kernel will have reset the
/// child's signal handlers, the engine's among them.
pub unsafe fn build_child_frame(uc: Uc, child_sp: usize, thread: bool, reinstall: bool) -> Result<usize, i32> {
    let frame = (child_sp & !15).checked_sub(CHILD_FRAME_LEN).ok_or(EINVAL)?;
    let dst = frame as *mut u8;
    core::ptr::write_bytes(dst, 0, CHILD_FRAME_LEN);
    // The signal information part of the frame is not read by the kernel.
    *(dst as *mut usize) = reinstall as usize;
    let child = Uc(dst.add(SIGINFO_LEN));
    core::ptr::copy_nonoverlapping(uc.0, child.0, UC_RESERVED);
    child.set_reg(0, 0);
    *child.word(UC_SP) = child_sp;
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
    if *(frame as *const usize) != 0 {
        install();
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
/// Returns 0 normally, 1 when the stack must be left to another holder,
/// 2 when the caller must finish an exec after releasing the stack.
#[no_mangle]
unsafe extern "C" fn ue2_sigsys_dispatch(info: *mut u8, uc: *mut u8, top: usize) -> usize {
    let uc = Uc(uc);
    if *(info.add(8) as *const i32) != SYS_SECCOMP {
        foreign(*(info as *const i32), info, uc);
        return 0;
    }
    TRAPS.fetch_add(1, core::sync::atomic::Ordering::Relaxed);
    let mut call = Call {
        nr: uc.reg(8) as u32,
        a: [uc.reg(0), uc.reg(1), uc.reg(2), uc.reg(3), uc.reg(4), uc.reg(5)],
        uc,
        info,
        top,
        work: pool::work_of(top),
        len: 0,
        unconfirmed: [None, None],
    };
    match calls::handle(&mut call) {
        Outcome::Return(value) => {
            debug!(Arg::S(b"ue2: "), Arg::D(call.nr as i64), Arg::S(b" -> "), Arg::D(value as i64), Arg::S(b"\n"));
            uc.set_reg(0, value as usize);
            0
        }
        Outcome::ReturnInChild => {
            uc.set_reg(0, 0);
            1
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
    let tail = (info as *const Tail).read();
    let errno = exec::commit(&tail);
    exec::abandon(&tail);
    Uc(uc).set_reg(0, -(errno as isize) as usize);
}
