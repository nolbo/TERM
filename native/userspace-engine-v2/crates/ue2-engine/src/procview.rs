//! `/proc/<pid>/status` in the guest's terms.
//!
//! The kernel's status file of a session process shows the Android user,
//! no capabilities, the engine's signal handlers and the "no new
//! privileges" flag the session filter needed. The guest has identities,
//! capabilities, handlers and a flag of its own. Opening the status file
//! of a session process therefore gives the guest a read-only snapshot of
//! the kernel's text with those lines in guest terms: from the caller's
//! own state, or from the session's process table for another process. The
//! snapshot is a memfd named after the file, which the engine answers for
//! wherever the kernel would name the file (its procfs link, `fstat`).
//! Reads go to the kernel unseen, so the snapshot is taken at open, as
//! every reader that opens the file for each look sees it.

use ue2_core::abi::*;
use ue2_core::path::PathBuf;
use ue2_core::procfs::{self, StatusView};
use ue2_core::syscalls::nr;

use crate::fs::push_decimal;
use crate::shared::ProcessView;
use crate::state;
use crate::sys::{self, sys, Res, Stat, Statx, STATX_NLINK};

const NAME_PREFIX: &[u8] = b"ue2-proc:";
const LINK_PREFIX: &[u8] = b"/memfd:ue2-proc:";
const LINK_SUFFIX: &[u8] = b" (deleted)";
const MFD_CLOEXEC: usize = 1;
const O_NONBLOCK: u64 = 0o4000;
const O_NOCTTY: u64 = 0o400;
const O_LARGEFILE: u64 = 0o400000;
const S_IFMT: u32 = 0o170000;
const S_IFREG: u32 = 0o100000;
const STATUS_MAX: usize = 8192;

/// The host path a snapshot stands for, from the target of its procfs
/// link.
pub fn snapshot_link(target: &[u8]) -> Option<&[u8]> {
    target.strip_prefix(LINK_PREFIX)?.strip_suffix(LINK_SUFFIX).filter(|path| procfs::is_status(path))
}

/// Whether process `pid` runs under this session's engine: its program
/// is the engine file.
pub fn in_session(pid: i32) -> bool {
    let mut path = PathBuf::new();
    if path.set(b"/proc/").and_then(|_| push_decimal(&mut path, pid as u64)).and_then(|_| path.push(b"/exe")).is_err() {
        return false;
    }
    let (mut theirs, mut ours) = (Stat::default(), Stat::default());
    sys!(nr::NEWFSTATAT, AT_FDCWD, path.as_ptr(), &mut theirs as *mut Stat, 0).is_ok()
        && sys::fstat(LOADER_FD, &mut ours).is_ok()
        && (theirs.dev, theirs.ino) == (ours.dev, ours.ino)
}

/// The guest's view of the process a status text describes, or `None`
/// when the process is not the session's and the kernel's text stands.
fn process_of(tgid: i32) -> Option<ProcessView> {
    if tgid == sys::getpid() {
        return Some(state::with(|state| ProcessView::of(state)));
    }
    if in_session(tgid) {
        crate::shared::process(tgid)
    } else {
        None
    }
}

/// The number of threads of this process.
pub fn thread_count() -> Option<i32> {
    let fd = sys::open(b"/proc/self/status\0".as_ptr(), O_CLOEXEC, 0).ok()? as i32;
    let mut text = [0u8; STATUS_MAX];
    let got = sys!(nr::READ, fd, text.as_mut_ptr(), text.len());
    sys::close(fd);
    procfs::status_number(&text[..got.ok()?], b"Threads")
}

/// `open` of the host file `host` with the guest's `flags`, by a thread
/// whose guest signal mask is `sigmask`. `None` when the kernel's file is
/// what the guest should get.
pub fn open_status(host: &PathBuf, flags: u64, sigmask: u64) -> Option<Res> {
    if !procfs::is_status(host.as_bytes()) || flags & O_ACCMODE != 0 || flags & (O_PATH | O_DIRECTORY | O_CREAT) != 0 {
        return None;
    }
    let real = match sys::open(host.as_ptr(), O_CLOEXEC, 0) {
        Ok(fd) => fd as i32,
        Err(errno) => return Some(Err(errno)),
    };
    let mut text = [0u8; STATUS_MAX];
    let mut len = 0;
    while len < text.len() {
        match sys!(nr::READ, real, text[len..].as_mut_ptr(), text.len() - len) {
            Ok(0) | Err(_) => break,
            Ok(got) => len += got,
        }
    }
    sys::close(real);
    if len == text.len() {
        return None;
    }
    let text = &text[..len];
    let thread = procfs::status_number(text, b"Pid")?;
    let process = process_of(procfs::status_number(text, b"Tgid")?)?;
    let [wrapped, ignored, caught] = process.signals;
    let view = StatusView {
        uids: process.uids,
        gids: process.gids,
        groups: process.groups(),
        caps: process.caps,
        sig_ign: (procfs::status_mask(text, b"SigIgn")? & !wrapped) | ignored,
        sig_cgt: (procfs::status_mask(text, b"SigCgt")? & !wrapped) | caught,
        no_new_privs: process.no_new_privs(thread),
        // The text was made while the engine ran with its own mask; a
        // thread reading its own status sees the guest's.
        sig_blk: (thread == state::gettid()).then_some(sigmask),
    };
    let mut shown = [0u8; STATUS_MAX + 512];
    let shown_len = procfs::rewrite_status(text, &view, &mut shown)?;
    if &shown[..shown_len] == text {
        return None;
    }
    Some(snapshot(host, &shown[..shown_len], flags))
}

/// A read-only memfd holding `text`, named after `host`, on the lowest
/// free descriptor as `open` would give.
fn snapshot(host: &PathBuf, text: &[u8], flags: u64) -> Res {
    let mut name = PathBuf::new();
    name.set(NAME_PREFIX)?;
    name.push(host.as_bytes())?;
    let memory = sys!(nr::MEMFD_CREATE, name.as_ptr(), MFD_CLOEXEC)? as i32;
    let result = (|| {
        sys::write_all(memory, text)?;
        let mut stat = Stat::default();
        sys::fstat(memory, &mut stat)?;
        crate::shared::set_snapshot_dev(stat.dev);
        let mut path = PathBuf::new();
        path.set(b"/proc/self/fd/")?;
        push_decimal(&mut path, memory as u64)?;
        let keep = flags & (O_CLOEXEC | O_NONBLOCK | O_NOCTTY | O_LARGEFILE);
        sys::open(path.as_ptr(), keep, 0)
    })();
    // The memfd took the number a plain open would have used.
    let reader = match result {
        Ok(fd) => fd as i32,
        Err(errno) => {
            sys::close(memory);
            return Err(errno);
        }
    };
    let moved = sys!(nr::DUP3, reader, memory, flags & O_CLOEXEC);
    sys::close(reader);
    match moved {
        Ok(fd) => Ok(fd),
        Err(errno) => {
            sys::close(memory);
            Err(errno)
        }
    }
}

/// Whether a file with these attributes may be a snapshot: a cheap test
/// that every `fstat` makes, so it touches no buffer.
fn may_be_snapshot(dev: u64, nlink: u32, mode: u32) -> bool {
    nlink == 0 && mode & S_IFMT == S_IFREG && dev != 0 && dev == crate::shared::snapshot_dev()
}

/// The host path of the snapshot open on `fd`, if it is one.
fn snapshot_of(fd: i32, out: &mut PathBuf) -> bool {
    let mut link = PathBuf::new();
    let mut target = [0u8; ue2_core::path::PATH_MAX];
    if link.set(b"/proc/self/fd/").and_then(|_| push_decimal(&mut link, fd as u32 as u64)).is_err() {
        return false;
    }
    let Ok(len) = sys::readlink(link.as_ptr(), &mut target[..ue2_core::path::PATH_MAX - 1]) else { return false };
    snapshot_link(&target[..len]).is_some_and(|path| out.set(path).is_ok())
}

/// After `fstat` (or `fstatat` of an empty path) on `fd`: a snapshot shows
/// the status file it stands for.
pub fn fix_stat(fd: i32, stat: &mut Stat) {
    if !may_be_snapshot(stat.dev, stat.nlink, stat.mode) {
        return;
    }
    let mut path = PathBuf::new();
    if snapshot_of(fd, &mut path) {
        let mut real = Stat::default();
        if sys!(nr::NEWFSTATAT, AT_FDCWD, path.as_ptr(), &mut real as *mut Stat, 0).is_ok() {
            *stat = real;
        }
    }
}

/// The same after `statx` of an empty path.
pub fn fix_statx(fd: i32, flags: usize, mask: usize, statx: &mut Statx) {
    const STATX_DEV_MAJOR: usize = 136;
    const STATX_DEV_MINOR: usize = 140;
    let (major, minor) = (statx.u32(STATX_DEV_MAJOR), statx.u32(STATX_DEV_MINOR));
    // The encoding `struct stat` carries (the kernel's new_encode_dev).
    let dev = ((minor & 0xff) | major.wrapping_shl(8) | (minor & !0xff).wrapping_shl(12)) as u64;
    if !may_be_snapshot(dev, statx.u32(STATX_NLINK), statx.u16(crate::sys::STATX_MODE) as u32) {
        return;
    }
    let mut path = PathBuf::new();
    if snapshot_of(fd, &mut path) {
        let mut real = Statx::default();
        let flags = flags & !(AT_EMPTY_PATH as usize);
        if sys!(nr::STATX, AT_FDCWD, path.as_ptr(), flags, mask, &mut real as *mut Statx).is_ok() {
            *statx = real;
        }
    }
}
