//! Host system calls, as the engine issues them.

use crate::arch::{ue2_gate_syscall, ue2_pregate_syscall};
use core::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use ue2_core::abi::*;
use ue2_core::syscalls::nr;

static GATE_READY: AtomicBool = AtomicBool::new(false);

/// System calls this process has sent through the gate. Together with the
/// trap count it lets a test hold the engine to its cost per guest call.
pub static HOST_CALLS: AtomicU64 = AtomicU64::new(0);

/// Called once the vestibule is mapped; from then on every call uses it.
pub fn gate_is_ready() {
    GATE_READY.store(true, Ordering::Relaxed);
}

/// Raw system call returning the kernel's value (negative errno on error).
pub fn raw(number: u32, a: [usize; 6]) -> isize {
    // SAFETY: both routines only load registers and trap into the kernel;
    // the memory safety of the request itself is the caller's concern.
    unsafe {
        if GATE_READY.load(Ordering::Relaxed) {
            HOST_CALLS.fetch_add(1, Ordering::Relaxed);
            ue2_gate_syscall(number as usize, a[0], a[1], a[2], a[3], a[4], a[5], 0)
        } else {
            ue2_pregate_syscall(number as usize, a[0], a[1], a[2], a[3], a[4], a[5])
        }
    }
}

/// A system call a guest signal may interrupt: it returns `EINTR` then,
/// and the signal is delivered to the guest once the engine is done.
/// For calls that can block indefinitely, such as opening a FIFO.
pub fn interruptible(number: u32, a: [usize; 6]) -> Res {
    HOST_CALLS.fetch_add(1, Ordering::Relaxed);
    // SAFETY: as for `raw`.
    check(unsafe { ue2_gate_syscall(number as usize, a[0], a[1], a[2], a[3], a[4], a[5], 1) })
}

/// A clone whose child resumes the guest from the signal frame its new
/// stack pointer designates, after running `hook(frame)` there. Only the
/// parent returns.
pub fn clone_onto_frame(number: u32, a: [usize; 6], hook: unsafe extern "C" fn(usize)) -> isize {
    // SAFETY: as for `raw`; the caller prepared the child's frame.
    unsafe { ue2_gate_syscall(number as usize, a[0], a[1], a[2], a[3], a[4], a[5], hook as usize) }
}

pub type Res = Result<usize, i32>;

pub fn check(value: isize) -> Res {
    if (-4095..0).contains(&value) {
        Err(-value as i32)
    } else {
        Ok(value as usize)
    }
}

pub fn call(number: u32, a: [usize; 6]) -> Res {
    check(raw(number, a))
}

macro_rules! sys {
    ($nr:expr) => { $crate::sys::call($nr, [0, 0, 0, 0, 0, 0]) };
    ($nr:expr, $a:expr) => { $crate::sys::call($nr, [$a as usize, 0, 0, 0, 0, 0]) };
    ($nr:expr, $a:expr, $b:expr) => { $crate::sys::call($nr, [$a as usize, $b as usize, 0, 0, 0, 0]) };
    ($nr:expr, $a:expr, $b:expr, $c:expr) => { $crate::sys::call($nr, [$a as usize, $b as usize, $c as usize, 0, 0, 0]) };
    ($nr:expr, $a:expr, $b:expr, $c:expr, $d:expr) => {
        $crate::sys::call($nr, [$a as usize, $b as usize, $c as usize, $d as usize, 0, 0])
    };
    ($nr:expr, $a:expr, $b:expr, $c:expr, $d:expr, $e:expr) => {
        $crate::sys::call($nr, [$a as usize, $b as usize, $c as usize, $d as usize, $e as usize, 0])
    };
    ($nr:expr, $a:expr, $b:expr, $c:expr, $d:expr, $e:expr, $f:expr) => {
        $crate::sys::call($nr, [$a as usize, $b as usize, $c as usize, $d as usize, $e as usize, $f as usize])
    };
}
pub(crate) use sys;

/// `struct stat` of the generic 64-bit ABI.
#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct Stat {
    pub dev: u64,
    pub ino: u64,
    pub mode: u32,
    pub nlink: u32,
    pub uid: u32,
    pub gid: u32,
    pub rdev: u64,
    pad1: u64,
    pub size: i64,
    pub blksize: i32,
    pad2: i32,
    pub blocks: i64,
    pub times: [u64; 6],
    unused: [u32; 2],
}

const _: () = assert!(core::mem::size_of::<Stat>() == 128);

/// `struct statx`, as raw bytes: the engine only touches a few fields, at
/// the offsets below. The kernel always writes the whole structure.
#[repr(C, align(8))]
#[derive(Clone, Copy)]
pub struct Statx(pub [u8; 256]);

pub const STATX_NLINK: usize = 16;
pub const STATX_UID: usize = 20;
pub const STATX_GID: usize = 24;
pub const STATX_MODE: usize = 28;
pub const STATX_SIZE: usize = 40;
pub const STATX_MTIME: usize = 112;
pub const STATX_RDEV_MAJOR: usize = 128;
pub const STATX_RDEV_MINOR: usize = 132;

impl Default for Statx {
    fn default() -> Self {
        Self([0; 256])
    }
}

impl Statx {
    pub fn u16(&self, at: usize) -> u16 {
        u16::from_ne_bytes([self.0[at], self.0[at + 1]])
    }
    pub fn u32(&self, at: usize) -> u32 {
        u32::from_ne_bytes(self.0[at..at + 4].try_into().unwrap_or([0; 4]))
    }
    pub fn i64(&self, at: usize) -> i64 {
        i64::from_ne_bytes(self.0[at..at + 8].try_into().unwrap_or([0; 8]))
    }
    pub fn set_u16(&mut self, at: usize, value: u16) {
        self.0[at..at + 2].copy_from_slice(&value.to_ne_bytes());
    }
    pub fn set_u32(&mut self, at: usize, value: u32) {
        self.0[at..at + 4].copy_from_slice(&value.to_ne_bytes());
    }
}

pub const S_IFMT: u32 = 0o170000;
pub const S_IFREG: u32 = 0o100000;

/// The kernel's `struct sigaction` for arm64.
#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct SigAction {
    pub handler: usize,
    pub flags: u64,
    pub restorer: usize,
    pub mask: u64,
}

pub const SA_SIGINFO: u64 = 4;
pub const SA_ONSTACK: u64 = 0x0800_0000;
pub const SA_RESTART: u64 = 0x1000_0000;
pub const SA_RESETHAND: u64 = 0x8000_0000;
pub const SIG_SETMASK: usize = 2;

pub fn exit_group(status: i32) -> ! {
    loop {
        raw(nr::EXIT_GROUP, [status as usize, 0, 0, 0, 0, 0]);
    }
}

pub fn write(fd: i32, bytes: &[u8]) -> Res {
    sys!(nr::WRITE, fd, bytes.as_ptr(), bytes.len())
}

pub fn write_all(fd: i32, mut bytes: &[u8]) -> Result<(), i32> {
    while !bytes.is_empty() {
        let written = write(fd, bytes)?;
        bytes = &bytes[written..];
    }
    Ok(())
}

pub fn pread(fd: i32, buf: &mut [u8], offset: u64) -> Res {
    sys!(nr::PREAD64, fd, buf.as_mut_ptr(), buf.len(), offset)
}

/// Reads exactly `buf.len()` bytes or fails with `EIO`.
pub fn pread_exact(fd: i32, buf: &mut [u8], offset: u64) -> Result<(), i32> {
    let mut done = 0;
    while done < buf.len() {
        match pread(fd, &mut buf[done..], offset + done as u64)? {
            0 => return Err(ue2_core::errno::EIO),
            count => done += count,
        }
    }
    Ok(())
}

pub fn open(path: *const u8, flags: u64, mode: u32) -> Res {
    sys!(nr::OPENAT, AT_FDCWD, path, flags, mode)
}

pub fn close(fd: i32) {
    let _ = sys!(nr::CLOSE, fd);
}

pub fn dup3(old: i32, new: i32) -> Res {
    sys!(nr::DUP3, old, new, 0)
}

/// Returns an island descriptor to its idle state. Idle slots stay open on
/// a placeholder so that the kernel never hands their numbers to the guest.
pub fn park(fd: i32) {
    let _ = dup3(LOADER_FD, fd);
}

pub fn fstat(fd: i32, stat: &mut Stat) -> Res {
    sys!(nr::FSTAT, fd, stat as *mut Stat)
}

pub fn readlink(path: *const u8, buf: &mut [u8]) -> Res {
    sys!(nr::READLINKAT, AT_FDCWD, path, buf.as_mut_ptr(), buf.len())
}

pub fn mmap(addr: usize, len: usize, prot: u64, flags: u64, fd: i32, offset: u64) -> Res {
    sys!(nr::MMAP, addr, len, prot, flags, fd, offset)
}

pub fn munmap(addr: usize, len: usize) {
    let _ = sys!(nr::MUNMAP, addr, len);
}

pub fn mprotect(addr: usize, len: usize, prot: u64) -> Res {
    sys!(nr::MPROTECT, addr, len, prot)
}

pub fn getpid() -> i32 {
    raw(nr::GETPID, [0; 6]) as i32
}

pub fn sigaction(signal: u32, new: Option<&SigAction>, old: Option<&mut SigAction>) -> Res {
    let new = new.map_or(0, |action| action as *const SigAction as usize);
    let old = old.map_or(0, |action| action as *mut SigAction as usize);
    sys!(nr::RT_SIGACTION, signal, new, old, 8)
}

pub fn set_sigmask(mask: u64) {
    let _ = sys!(nr::RT_SIGPROCMASK, SIG_SETMASK, &mask as *const u64, 0, 8);
}

pub fn sigmask() -> u64 {
    let mut mask = 0u64;
    let _ = sys!(nr::RT_SIGPROCMASK, 0, 0, &mut mask as *mut u64, 8);
    mask
}
