//! The system calls the engine handles itself.
//!
//! Each handler sees the call exactly as the guest issued it. Most of them
//! translate a path and forward the same call; a few answer from engine
//! state. A handler never reports success for something it did not do.

use ue2_core::abi::*;
use ue2_core::creds::{CAP_DAC_OVERRIDE, CAP_FOWNER, CAP_LAST_CAP, CAP_SYS_ADMIN, KEEP, MAX_GROUPS};
use ue2_core::errno::*;
use ue2_core::path::{Host, Link, PATH_MAX};
use ue2_core::syscalls::nr;

use crate::exec::{self, Tail};
use crate::fs::{self, resolve_buffered, resolve_user, HostFs, Loc};
use crate::links;
use crate::meta;
use crate::log::{debug, Arg};
use crate::pool::{self, Work};
use crate::shared;
use crate::signal::{self, Uc};
use crate::state::{self, session};
use crate::sys::{self, sys, Res, SigAction, Stat, Statx, STATX_MODE};
use crate::user;

pub struct Call<'a> {
    pub nr: u32,
    pub a: [usize; 6],
    pub uc: Uc,
    pub top: usize,
    pub work: &'a mut Work,
    /// Length of the path most recently read into `work.bufs.upath`.
    pub len: usize,
    /// Cache slots used by this call whose directories are unconfirmed.
    pub unconfirmed: [Option<usize>; 2],
}

pub enum Outcome {
    /// The value the guest sees in `x0`.
    Return(isize),
    /// Everything is staged; exec once the engine stack is released.
    Exec(Tail),
    /// A guest signal interrupted the call and its handler restarts system
    /// calls: re-execute the guest's instruction after delivering it.
    Restart,
}

/// Where a path argument ended up, as the pair `(dirfd, path)` to pass on.
enum Where {
    /// A trusted directory descriptor and the final name. The final
    /// component has not been examined.
    Fast(usize, usize),
    /// Fully resolved to a host path, or left exactly as the guest gave it.
    Full(usize, usize),
}

const AF_UNIX: u16 = 1;
const SUN_PATH_MAX: usize = 108;
const IN_DONT_FOLLOW: usize = 0x0200_0000;
const RLIMIT_NOFILE: usize = 7;
const PR_GET_SECCOMP: usize = 21;
const PR_SET_SECCOMP: usize = 22;
/// `prctl` option answered by the engine: writes the number of trapped
/// calls and of host calls made by this process to the two words at `arg2`.
const PR_UE2_COUNTERS: usize = 0x5545_3200;
const PR_GET_KEEPCAPS: usize = 7;
const PR_SET_KEEPCAPS: usize = 8;
const PR_CAPBSET_READ: usize = 23;
const PR_SET_NO_NEW_PRIVS: usize = 38;
const PR_GET_NO_NEW_PRIVS: usize = 39;
const PR_CAPBSET_DROP: usize = 24;
const PR_CAP_AMBIENT: usize = 47;
const PR_CAP_AMBIENT_IS_SET: usize = 1;
const PR_CAP_AMBIENT_RAISE: usize = 2;
const PR_CAP_AMBIENT_LOWER: usize = 3;
const PR_CAP_AMBIENT_CLEAR_ALL: usize = 4;
const CAP_VERSION_1: u32 = 0x1998_0330;
const CAP_VERSION_2: u32 = 0x2007_1026;
const CAP_VERSION_3: u32 = 0x2008_0522;
const SIG_BLOCK: usize = 0;
const SIG_UNBLOCK: usize = 1;
const SIG_SETMASK: usize = 2;
const CLONE_FILES: usize = 0x400;
const CLONE_FS: usize = 0x200;
const CLONE_SYSVSEM: usize = 0x4_0000;
const S_IFMT: u32 = 0o170000;
const S_IFDIR: u32 = 0o040000;
const S_IFLNK: u32 = 0o120000;
const STATX_TYPE: usize = 1;
const RENAME_EXCHANGE: usize = 2;

impl Call<'_> {
    fn forward(&self) -> Res {
        sys::call(self.nr, self.a)
    }

    /// Full resolution of the path already read into the work buffer.
    fn full(&mut self, dirfd: usize, path: usize, follow: bool, second: bool) -> Result<Where, i32> {
        let work = &mut *self.work;
        let out = if second { &mut work.r2 } else { &mut work.r1 };
        Ok(match resolve_buffered(&mut work.bufs, out, self.a[dirfd] as i32, self.len, follow)? {
            Loc::Host => Where::Full(AT_FDCWD as usize, out.host.as_ptr() as usize),
            Loc::Raw => Where::Full(self.a[dirfd], self.a[path]),
        })
    }

    /// Places the path argument `path`, relative to descriptor argument
    /// `dirfd`. Without `follow` the fast path may answer; with it, only
    /// when the caller says it can cope with an unexamined final component.
    unsafe fn place(&mut self, dirfd: usize, path: usize, follow: bool, allow_empty: bool, second: bool, fast: bool) -> Result<Where, i32> {
        let work = &mut *self.work;
        self.len = user::read_cstr(self.a[path], &mut work.bufs.upath)?;
        if self.len == 0 {
            return if allow_empty { Ok(Where::Full(self.a[dirfd], self.a[path])) } else { Err(ENOENT) };
        }
        if fast {
            let out = if second { &mut work.r2 } else { &mut work.r1 };
            if let Some(fast) = fs::fast(&mut work.bufs, out, self.a[dirfd] as i32, self.a[path], self.len) {
                self.unconfirmed[second as usize] = fast.unconfirmed;
                return Ok(Where::Fast(fast.dirfd, fast.name));
            }
        }
        self.full(dirfd, path, follow, second)
    }

    /// Places a path whose final component the call acts on itself, never
    /// through a link, or must be followed before the call (`follow`).
    unsafe fn at(&mut self, dirfd: usize, path: usize, follow: bool, allow_empty: bool) -> Result<(usize, usize), i32> {
        match self.place(dirfd, path, follow, allow_empty, false, !follow)? {
            Where::Fast(dirfd, path) | Where::Full(dirfd, path) => Ok((dirfd, path)),
        }
    }

    /// The same for a second path, never followed, into the second buffer.
    unsafe fn at2(&mut self, dirfd: usize, path: usize) -> Result<(usize, usize), i32> {
        match self.place(dirfd, path, false, false, true, true)? {
            Where::Fast(dirfd, path) | Where::Full(dirfd, path) => Ok((dirfd, path)),
        }
    }

    /// Resolves a path argument of a call that has no directory descriptor.
    unsafe fn path(&mut self, path: usize, follow: bool) -> Result<usize, i32> {
        let work = &mut *self.work;
        match resolve_user(&mut work.bufs, &mut work.r1, AT_FDCWD, self.a[path], follow, false)? {
            Loc::Host => Ok(work.r1.host.as_ptr() as usize),
            Loc::Raw => Ok(self.a[path]),
        }
    }

    /// Type bits of a directory entry, without following a link.
    unsafe fn kind(&mut self, dirfd: usize, path: usize) -> Result<u32, i32> {
        Ok(self.lstat(dirfd, path)?.mode & S_IFMT)
    }

    unsafe fn lstat(&mut self, dirfd: usize, path: usize) -> Result<Stat, i32> {
        let mut stat = Stat::default();
        sys!(nr::NEWFSTATAT, dirfd, path, &mut stat as *mut Stat, AT_SYMLINK_NOFOLLOW)?;
        Ok(stat)
    }
}


/// Whether an open can block: only one that waits for the other end of a
/// FIFO, a device or a remote file, which none of these flags allow.
fn open_may_block(flags: u64) -> bool {
    const O_NONBLOCK: u64 = 0o4000;
    flags & (O_PATH | O_DIRECTORY | O_NONBLOCK) == 0 && flags & (O_CREAT | O_EXCL) != (O_CREAT | O_EXCL)
}

/// Opens with the interruptible window only when the open could block.
fn open_raw(top: usize, dirfd: usize, path: usize, flags: u64, mode: usize) -> Res {
    let a = [dirfd, path, flags as usize, mode, 0, 0];
    if open_may_block(flags) {
        pool::interruptible(Some(top), nr::OPENAT, a)
    } else {
        sys::call(nr::OPENAT, a)
    }
}

/// An open that may create a file. A file created by anyone but root
/// records its creator; to know whether the open created it, it is tried
/// exclusively first.
unsafe fn open_at(top: usize, scratch: &mut meta::Scratch, dirfd: usize, path: usize, flags: u64, mode: usize) -> Res {
    if flags & O_CREAT == 0 || state::with(|state| state.creds.fsuid == 0 && state.creds.fsgid == 0) {
        return open_raw(top, dirfd, path, flags, mode);
    }
    let fd = match open_raw(top, dirfd, path, flags | O_EXCL, mode) {
        Err(EEXIST) if flags & O_EXCL == 0 => return open_raw(top, dirfd, path, flags, mode),
        result => result?,
    };
    meta::created(scratch, meta::Source::Fd(fd as i32))?;
    Ok(fd)
}

unsafe fn open(c: &mut Call) -> Res {
    let flags = c.a[2] as u64;
    let creds = crate::dac::creds();
    let follow = flags & O_NOFOLLOW == 0 && !(flags & O_CREAT != 0 && flags & O_EXCL != 0);
    // A path descriptor cannot tell a link from its target afterwards, so
    // that combination is resolved in full.
    let fast = !follow || flags & O_PATH == 0;
    let (dirfd, path, flags) = match c.place(0, 1, follow, false, false, fast)? {
        Where::Full(dirfd, path) => (dirfd, path, flags),
        Where::Fast(dirfd, path) => {
            // Ask without following; only a link (or what may be one behind
            // O_DIRECTORY) needs the engine to look at the final component.
            let nofollow = flags | O_NOFOLLOW;
            crate::dac::check_open(&mut c.work.meta, &creds, dirfd, path, flags, false)?;
            match open_at(c.top, &mut c.work.meta, dirfd, path, nofollow, c.a[3]) {
                Err(ELOOP) | Err(ENOTDIR) if follow => match c.full(0, 1, true, false)? {
                    Where::Fast(dirfd, path) | Where::Full(dirfd, path) => (dirfd, path, flags),
                },
                Err(EACCES) => return open_as_root(c.top, &mut c.work.meta, dirfd, path, nofollow, c.a[3]),
                // `O_PATH|O_NOFOLLOW` opens a stub as readily as anything.
                Ok(fd) if flags & O_PATH != 0 && links::enabled() => return path_handle(c.top, fd, flags, c.a[3]),
                result => return result,
            }
        }
    };
    if dirfd == AT_FDCWD as usize && path == c.work.r1.host.as_ptr() as usize {
        if let Some(result) = crate::procview::open_status(&c.work.r1.host, flags, c.uc.sigmask()) {
            return result;
        }
    }
    crate::dac::check_open(&mut c.work.meta, &creds, dirfd, path, flags, flags & O_NOFOLLOW == 0)?;
    match open_at(c.top, &mut c.work.meta, dirfd, path, flags, c.a[3]) {
        Err(EACCES) => open_as_root(c.top, &mut c.work.meta, dirfd, path, flags, c.a[3]),
        Ok(fd) if flags & O_PATH != 0 && links::enabled() => path_handle(c.top, fd, flags, c.a[3]),
        result => result,
    }
}

/// A path descriptor opens whatever it names, an emulated hard link's stub
/// included; give the guest one on the data instead.
fn path_handle(top: usize, fd: usize, flags: u64, mode: usize) -> Res {
    let mut stat = Stat::default();
    if sys::fstat(fd as i32, &mut stat).is_ok() {
        if let Some(stub) = links::stub_of(&stat) {
            sys::close(fd as i32);
            return links::open_data(Some(top), stub, flags, mode);
        }
    }
    Ok(fd)
}

/// Opens a file the guest may open (as root, or by its group or other
/// bits) although the permission bits keep out its Android owner: owner
/// access is granted for the moment of the open and the bits are put back.
/// Only for files the session owns.
unsafe fn open_as_root(top: usize, scratch: &mut meta::Scratch, dirfd: usize, path: usize, flags: u64, mode: usize) -> Res {
    // An emulated hard link refuses every open; its data is elsewhere.
    if let Some(stub) = links::probe(dirfd, path, 0) {
        return links::open_data(Some(top), stub, flags, mode);
    }
    if !crate::dac::grants_open(scratch, &crate::dac::creds(), dirfd, path, flags) {
        return Err(EACCES);
    }
    let pin = sys!(nr::OPENAT, dirfd, path, (flags & (O_NOFOLLOW | O_DIRECTORY)) | O_PATH | O_CLOEXEC)
        .map_err(|_| EACCES)? as i32;
    let result = (|| {
        let mut stat = Stat::default();
        sys::fstat(pin, &mut stat)?;
        let want = match flags & O_ACCMODE {
            0 => 0o400,
            1 => 0o200,
            _ => 0o600,
        };
        if stat.uid != session().real_uid || stat.mode & want == want {
            return Err(EACCES);
        }
        let mut name = ue2_core::path::PathBuf::new();
        name.set(b"/proc/self/fd/")?;
        fs::push_decimal(&mut name, pin as u64)?;
        let original = stat.mode & 0o7777;
        sys!(nr::FCHMODAT, AT_FDCWD, name.as_ptr(), original | want)?;
        let opened = sys!(nr::OPENAT, AT_FDCWD, name.as_ptr(), flags & !(O_CREAT | O_EXCL | O_NOFOLLOW), mode);
        let _ = sys!(nr::FCHMODAT, AT_FDCWD, name.as_ptr(), original);
        opened
    })();
    sys::close(pin);
    result
}

unsafe fn stat_at(c: &mut Call) -> Res {
    let flags = c.a[3] as u64;
    let follow = flags & AT_SYMLINK_NOFOLLOW == 0;
    // The kernel fills the engine's copy; the guest's buffer is written
    // once, when its contents are final.
    let mut stat = Stat::default();
    let (dirfd, path) = match c.place(0, 1, follow, flags & AT_EMPTY_PATH != 0, false, true)? {
        Where::Full(dirfd, path) => (dirfd, path),
        Where::Fast(dirfd, path) => {
            sys!(nr::NEWFSTATAT, dirfd, path, &mut stat as *mut Stat, flags | AT_SYMLINK_NOFOLLOW)?;
            if !follow || stat.mode & S_IFMT != S_IFLNK {
                return finish_stat(c, stat, dirfd, path);
            }
            match c.full(0, 1, true, false)? {
                Where::Fast(dirfd, path) | Where::Full(dirfd, path) => (dirfd, path),
            }
        }
    };
    sys!(nr::NEWFSTATAT, dirfd, path, &mut stat as *mut Stat, c.a[3])?;
    if c.len == 0 {
        crate::procview::fix_stat(c.a[0] as i32, &mut stat);
    }
    finish_stat(c, stat, dirfd, path)
}

/// Shows the guest's metadata in `stat`, which the kernel filled from
/// `(dirfd, path)`, or from the data of an emulated hard link, and hands
/// it to the guest at `c.a[2]`.
unsafe fn finish_stat(c: &mut Call, mut stat: Stat, dirfd: usize, path: usize) -> Res {
    match links::fix_stat(&mut stat)? {
        Some(stub) => {
            let (store, data) = links::data_at(stub);
            meta::present_stat(&mut c.work.meta, meta::Source::At(store, data.ptr()), &mut stat);
        }
        None => meta::present_stat(&mut c.work.meta, meta::Source::At(dirfd, path), &mut stat),
    }
    user::write(c.a[2], stat)?;
    Ok(0)
}

/// The same for a `struct statx`, handed to the guest at `c.a[4]`.
unsafe fn finish_statx(c: &mut Call, mut statx: Statx, dirfd: usize, path: usize) -> Res {
    match links::fix_statx(&mut statx, c.a[2], c.a[3])? {
        Some(stub) => {
            let (store, data) = links::data_at(stub);
            meta::present_statx(&mut c.work.meta, meta::Source::At(store, data.ptr()), &mut statx);
        }
        None => meta::present_statx(&mut c.work.meta, meta::Source::At(dirfd, path), &mut statx),
    }
    user::write(c.a[4], statx)?;
    Ok(0)
}

unsafe fn statx(c: &mut Call) -> Res {
    let flags = c.a[2] as u64;
    let follow = flags & AT_SYMLINK_NOFOLLOW == 0;
    let mut statx = Statx::default();
    let (dirfd, path) = match c.place(0, 1, follow, flags & AT_EMPTY_PATH != 0, false, true)? {
        Where::Full(dirfd, path) => (dirfd, path),
        Where::Fast(dirfd, path) => {
            // The file type is needed to recognise a link.
            sys!(nr::STATX, dirfd, path, flags | AT_SYMLINK_NOFOLLOW, c.a[3] | STATX_TYPE | 0x2 | links::statx_mask(), &mut statx as *mut Statx)?;
            if !follow || statx.u16(STATX_MODE) as u32 & S_IFMT != S_IFLNK {
                return finish_statx(c, statx, dirfd, path);
            }
            match c.full(0, 1, true, false)? {
                Where::Fast(dirfd, path) | Where::Full(dirfd, path) => (dirfd, path),
            }
        }
    };
    // The engine needs the mode to recognise a record.
    sys!(nr::STATX, dirfd, path, c.a[2], c.a[3] | links::statx_mask() | STATX_TYPE | 0x2, &mut statx as *mut Statx)?;
    if c.len == 0 {
        crate::procview::fix_statx(c.a[0] as i32, c.a[2], c.a[3] | links::statx_mask() | STATX_TYPE | 0x2, &mut statx);
    }
    finish_statx(c, statx, dirfd, path)
}

unsafe fn fstat(c: &mut Call) -> Res {
    let mut stat = Stat::default();
    sys::fstat(c.a[0] as i32, &mut stat)?;
    crate::procview::fix_stat(c.a[0] as i32, &mut stat);
    meta::present_stat(&mut c.work.meta, meta::Source::Fd(c.a[0] as i32), &mut stat);
    user::write(c.a[1], stat)?;
    Ok(0)
}

/// `access` for root: read and write are granted, execute only when some
/// execute bit is set or the file is a directory.
unsafe fn access_as_root(result: Res, dirfd: usize, path: usize, mode: usize, flags: u64) -> Res {
    if result != Err(EACCES) {
        return result;
    }
    let mut stat = Stat::default();
    let follow = flags & AT_SYMLINK_NOFOLLOW;
    if sys!(nr::NEWFSTATAT, dirfd, path, &mut stat as *mut Stat, follow | (flags & AT_EMPTY_PATH)).is_err()
        || stat.uid != session().real_uid
    {
        return result;
    }
    let root = state::with(|state| state.creds.capable(CAP_DAC_OVERRIDE));
    if let Some(stub) = links::stub_of(&stat) {
        // An emulated hard link: the answer is the data's.
        let (store, data) = links::data_at(stub);
        let shown = sys!(nr::FACCESSAT, store, data.ptr(), mode);
        if shown != Err(EACCES) || !root || sys!(nr::NEWFSTATAT, store, data.ptr(), &mut stat as *mut Stat, 0).is_err() {
            return shown;
        }
    } else if !root {
        return result;
    }
    if mode & 1 != 0 && stat.mode & S_IFMT != S_IFDIR && stat.mode & 0o111 == 0 {
        return result;
    }
    Ok(0)
}

unsafe fn access(c: &mut Call, flags: u64) -> Res {
    let follow = flags & AT_SYMLINK_NOFOLLOW == 0;
    let creds = crate::dac::creds();
    let forward = |c: &mut Call, dirfd: usize, path: usize| {
        // A caller the bits bind gets the answer of the guest's view.
        if let Some(answer) = crate::dac::access(&mut c.work.meta, &creds, dirfd, path, c.a[2], flags) {
            return answer.map(|_| 0);
        }
        let result = if c.nr == nr::FACCESSAT {
            sys!(nr::FACCESSAT, dirfd, path, c.a[2])
        } else {
            sys!(nr::FACCESSAT2, dirfd, path, c.a[2], c.a[3])
        };
        access_as_root(result, dirfd, path, c.a[2], flags)
    };
    match c.place(0, 1, follow, flags & AT_EMPTY_PATH != 0, false, true)? {
        Where::Full(dirfd, path) => forward(c, dirfd, path),
        Where::Fast(dirfd, path) => {
            // The plain call follows links by itself, in host terms, so a
            // link must be ruled out first.
            if follow && c.kind(dirfd, path)? == S_IFLNK {
                return match c.full(0, 1, true, false)? {
                    Where::Fast(dirfd, path) | Where::Full(dirfd, path) => forward(c, dirfd, path),
                };
            }
            // Existence is all that mode 0 asks, and it is now known.
            if follow && c.a[2] & 7 == 0 {
                return Ok(0);
            }
            forward(c, dirfd, path)
        }
    }
}

unsafe fn readlink(c: &mut Call) -> Res {
    let size = c.a[3];
    if (size as isize) <= 0 {
        return Err(EINVAL);
    }
    if let Where::Fast(dirfd, path) = c.place(0, 1, false, true, false, true)? {
        return sys!(nr::READLINKAT, dirfd, path, c.a[2], size);
    }
    if c.len == 0 {
        return readlink_handle(c, size);
    }
    let work = &mut *c.work;
    match resolve_buffered(&mut work.bufs, &mut work.r1, c.a[0] as i32, c.len, false)? {
        Loc::Raw => c.forward(),
        Loc::Host => {
            // The same question resolution asks, so procfs links answer in
            // guest terms here as well.
            let mut host = HostFs::new(&mut work.bufs.tmp);
            match host.readlink(work.r1.guest.as_bytes(), &work.r1.host, &mut work.bufs.buf) {
                Link::Target(len) => {
                    let len = len.min(size);
                    user::write_bytes(c.a[2], &work.bufs.buf[..len])?;
                    Ok(len)
                }
                _ => sys!(nr::READLINKAT, AT_FDCWD, work.r1.host.as_ptr(), c.a[2], size),
            }
        }
    }
}

/// `readlinkat(fd, "")`: the link the descriptor itself refers to. When
/// that is a procfs link opened with `O_PATH|O_NOFOLLOW`, its target is a
/// host path, which is translated like any other procfs link.
unsafe fn readlink_handle(c: &mut Call, size: usize) -> Res {
    let work = &mut *c.work;
    let len = sys!(nr::READLINKAT, c.a[0], b"\0".as_ptr(), work.bufs.buf.as_mut_ptr(), PATH_MAX - 1)?;
    let mut target_len = len;
    if len > 0 && work.bufs.buf[0] == b'/' {
        work.bufs.tmp.set(b"/proc/self/fd/")?;
        fs::push_decimal(&mut work.bufs.tmp, c.a[0] as u32 as u64)?;
        let handle = sys::readlink(work.bufs.tmp.as_ptr(), &mut work.bufs.upath[..PATH_MAX - 1]).unwrap_or(0);
        let mut len = len;
        if let Some(path) = crate::procview::snapshot_link(&work.bufs.buf[..len]) {
            let (at, path_len) = (path.as_ptr() as usize - work.bufs.buf.as_ptr() as usize, path.len());
            work.bufs.buf.copy_within(at..at + path_len, 0);
            len = path_len;
            target_len = len;
        }
        if work.bufs.upath[..handle].starts_with(b"/proc/") && state::ns().to_guest(&work.bufs.buf[..len], &mut work.bufs.tmp)? {
            target_len = work.bufs.tmp.len();
            work.bufs.buf[..target_len].copy_from_slice(work.bufs.tmp.as_bytes());
        }
    }
    let shown = target_len.min(size);
    user::write_bytes(c.a[2], &work.bufs.buf[..shown])?;
    Ok(shown)
}

unsafe fn unlink(c: &mut Call) -> Res {
    let (dirfd, path) = c.at(0, 1, false, false)?;
    crate::dac::check_remove(&mut c.work.meta, &crate::dac::creds(), dirfd, path)?;
    let removes_directory = c.a[2] as u64 & AT_REMOVEDIR != 0;
    let removed = if removes_directory { None } else { c.lstat(dirfd, path).ok() };
    let result = sys!(nr::UNLINKAT, dirfd, path, c.a[2]);
    if result.is_ok() {
        if removes_directory {
            shared::directory_removed();
        } else if let Some(removed) = removed {
            if removed.mode & S_IFMT == S_IFLNK {
                shared::link_changed();
            } else if let Some(stub) = links::stub_of(&removed) {
                links::release(stub);
            }
        }
    }
    result
}

unsafe fn rename(c: &mut Call) -> Res {
    let (old_dirfd, old) = c.at(0, 1, false, false)?;
    let (new_dirfd, new) = c.at2(2, 3)?;
    let creds = crate::dac::creds();
    crate::dac::check_remove(&mut c.work.meta, &creds, old_dirfd, old)?;
    crate::dac::check_remove(&mut c.work.meta, &creds, new_dirfd, new)?;
    crate::dac::check_move(&mut c.work.meta, &creds, old_dirfd, old, new_dirfd, new)?;
    // What moves, and what it replaces, decides which cached paths the
    // rename can affect in this process or any other.
    let moved = c.kind(old_dirfd, old);
    let replaced_stat = c.lstat(new_dirfd, new);
    let replaced = replaced_stat.map(|stat| stat.mode & S_IFMT);
    let exchange = c.nr == nr::RENAMEAT2 && c.a[4] & RENAME_EXCHANGE != 0;
    let result = if c.nr == nr::RENAMEAT {
        sys!(nr::RENAMEAT, old_dirfd, old, new_dirfd, new)
    } else {
        sys!(nr::RENAMEAT2, old_dirfd, old, new_dirfd, new, c.a[4])
    };
    if result.is_ok() && !exchange {
        if let Some(stub) = replaced_stat.ok().and_then(|stat| links::stub_of(&stat)) {
            links::release(stub);
        }
    }
    if result.is_ok() {
        if moved == Ok(S_IFDIR) || replaced == Ok(S_IFDIR) {
            shared::directory_renamed();
        }
        if moved == Ok(S_IFLNK) || replaced == Ok(S_IFLNK) {
            shared::link_changed();
        }
    }
    result
}

unsafe fn link(c: &mut Call) -> Res {
    let flags = c.a[4] as u64;
    let (old_dirfd, old) = c.at(0, 1, flags & AT_SYMLINK_FOLLOW != 0, flags & AT_EMPTY_PATH != 0)?;
    let (new_dirfd, new) = c.at2(2, 3)?;
    crate::dac::check_create(&mut c.work.meta, &crate::dac::creds(), new_dirfd, new)?;
    let host = || sys!(nr::LINKAT, old_dirfd, old, new_dirfd, new, c.a[4]);
    if c.len == 0 && flags & AT_EMPTY_PATH != 0 {
        // A descriptor has no name the emulation could move.
        return host();
    }
    links::link((old_dirfd, old), (new_dirfd, new), host)
}

unsafe fn chown_at(c: &mut Call) -> Res {
    let flags = c.a[4] as u64;
    let follow = flags & AT_SYMLINK_NOFOLLOW == 0;
    let (dirfd, path) = c.at(0, 1, follow, flags & AT_EMPTY_PATH != 0)?;
    let data;
    let source = match links::probe(dirfd, path, flags) {
        Some(stub) => {
            data = links::data_at(stub);
            meta::Source::At(data.0, data.1.ptr())
        }
        None => meta::Source::At(dirfd, path),
    };
    meta::chown(&mut c.work.meta, source, follow, c.a[2] as u32, c.a[3] as u32)
}

/// The file a chmod-like call acts on, with emulated hard links redirected
/// to their data. `data` keeps the data's name alive.
unsafe fn metadata_target(
    dirfd: usize,
    path: usize,
    flags: u64,
    data: &mut Option<links::DataName>,
) -> meta::Source {
    match links::probe(dirfd, path, flags) {
        Some(stub) => {
            let (store, name) = links::data_at(stub);
            // The pointer must be taken where the name lives from now on.
            let ptr = data.insert(name).ptr();
            meta::Source::At(store, ptr)
        }
        None => meta::Source::At(dirfd, path),
    }
}

unsafe fn getcwd(c: &mut Call) -> Res {
    let work = &mut *c.work;
    let len = sys!(nr::GETCWD, work.bufs.buf.as_mut_ptr(), PATH_MAX)?.saturating_sub(1);
    if len == 0 || work.bufs.buf[0] != b'/' || !state::ns().to_guest(&work.bufs.buf[..len], &mut work.bufs.tmp)? {
        return Err(ENOENT);
    }
    let guest = work.bufs.tmp.as_bytes();
    if c.a[1] < guest.len() + 1 {
        return Err(ERANGE);
    }
    user::write_bytes(c.a[0], core::slice::from_raw_parts(work.bufs.tmp.as_ptr(), guest.len() + 1))?;
    Ok(guest.len() + 1)
}

unsafe fn chroot(c: &mut Call) -> Res {
    c.path(0, true)?;
    // Changing the root is not implemented; only the no-op is honest.
    if c.work.r1.guest.as_bytes() == b"/" {
        Ok(0)
    } else {
        Err(EPERM)
    }
}

/// A socket address rewritten for the host, and a descriptor to close
/// after the call when the rewrite needed one.
struct SocketAddress {
    addr: usize,
    len: usize,
    dir: Option<i32>,
}

impl SocketAddress {
    fn done<T>(self, result: T) -> T {
        if let Some(fd) = self.dir {
            sys::close(fd);
        }
        result
    }
}

/// Rewrites a UNIX socket address so that its path names the host file.
///
/// A host path longer than a socket address can hold is reached through
/// its directory instead: `/proc/self/fd/<dir>/<name>`.
unsafe fn socket_address(c: &mut Call, addr: usize, len: usize, follow: bool) -> Result<SocketAddress, i32> {
    let unchanged = SocketAddress { addr, len, dir: None };
    if addr == 0 || len < 3 || user::read::<u16>(addr)? != AF_UNIX {
        return Ok(unchanged);
    }
    let work = &mut *c.work;
    let max = (len - 2).min(SUN_PATH_MAX);
    user::read_bytes(addr + 2, &mut work.bufs.upath[..max])?;
    let path_len = work.bufs.upath[..max].iter().position(|byte| *byte == 0).unwrap_or(max);
    // An empty first byte is the abstract name space, which has no path.
    if path_len == 0 {
        return Ok(unchanged);
    }
    if !matches!(resolve_buffered(&mut work.bufs, &mut work.r1, AT_FDCWD, path_len, follow)?, Loc::Host) {
        return Ok(unchanged);
    }
    let mut dir = None;
    let mut host = work.r1.host.as_bytes();
    if host.len() >= SUN_PATH_MAX {
        let slash = host.iter().rposition(|byte| *byte == b'/').ok_or(ENAMETOOLONG)?;
        let name_at = slash + 1;
        // Open the directory through a terminated copy of its path.
        work.bufs.tmp.set(&host[..slash.max(1)])?;
        let fd = sys::open(work.bufs.tmp.as_ptr(), O_PATH | O_DIRECTORY | O_CLOEXEC, 0)? as i32;
        work.bufs.tmp.set(b"/proc/self/fd/")?;
        fs::push_decimal(&mut work.bufs.tmp, fd as u64)?;
        work.bufs.tmp.push(b"/")?;
        work.bufs.tmp.push(&host[name_at..])?;
        dir = Some(fd);
        host = work.bufs.tmp.as_bytes();
        if host.len() >= SUN_PATH_MAX {
            sys::close(fd);
            return Err(ENAMETOOLONG);
        }
    }
    let out = &mut work.bufs.buf;
    out[..2].copy_from_slice(&AF_UNIX.to_ne_bytes());
    out[2..2 + host.len()].copy_from_slice(host);
    out[2 + host.len()] = 0;
    Ok(SocketAddress { addr: out.as_ptr() as usize, len: 2 + host.len() + 1, dir })
}

/// Owner permissions every directory keeps on the host. Root is not bound
/// by permission bits, but the Android user that owns the files is: a
/// directory dpkg creates with mode 0 and fixes up later would otherwise
/// refuse the files dpkg extracts into it.
const OWNER_DIR: u32 = 0o700;

/// For a path naming an emulated hard link, the absolute path of its data.
unsafe fn linked_data_path(c: &mut Call, path: usize) -> Result<usize, i32> {
    match links::probe(AT_FDCWD as usize, path, 0) {
        Some(stub) => {
            let (store, data) = links::data_at(stub);
            links::absolute(store, &data, &mut c.work.bufs.tmp)
        }
        None => Ok(path),
    }
}

/// The extended attribute calls, with the engine's own record hidden:
/// it can be neither read, set, removed nor listed. `target` replaces the
/// path or descriptor argument.
unsafe fn xattr(c: &mut Call, target: usize, source: meta::Source) -> Res {
    let a = c.a;
    let lists = matches!(c.nr, nr::LISTXATTR | nr::LLISTXATTR | nr::FLISTXATTR);
    if !lists {
        let mut name = [0u8; 32];
        let mut len = 0;
        while len < name.len() {
            let byte = user::read::<u8>(a[1] + len)?;
            if byte == 0 {
                break;
            }
            name[len] = byte;
            len += 1;
        }
        if ue2_core::meta::is_reserved(&name[..len]) {
            return Err(match c.nr {
                nr::GETXATTR | nr::LGETXATTR | nr::FGETXATTR => ENODATA,
                _ => EPERM,
            });
        }
        // User attributes take read permission to get and write permission
        // to change, as file contents do.
        if name[..len].starts_with(b"user.") {
            let want = if matches!(c.nr, nr::GETXATTR | nr::LGETXATTR | nr::FGETXATTR) { ue2_core::dac::MAY_READ } else { ue2_core::dac::MAY_WRITE };
            let follow = !matches!(c.nr, nr::LGETXATTR | nr::LSETXATTR | nr::LREMOVEXATTR);
            let (dirfd, path) = match source {
                meta::Source::At(dirfd, path) => (dirfd, path),
                meta::Source::Fd(fd) => (fd as usize, b"\0".as_ptr() as usize),
            };
            crate::dac::check(&mut c.work.meta, &crate::dac::creds(), dirfd, path, follow, want)?;
        }
        if len < name.len() && ue2_core::caps::is_capability_name(&name[..len]) {
            let op = match c.nr {
                nr::GETXATTR | nr::LGETXATTR | nr::FGETXATTR => crate::caps::Op::Get,
                nr::SETXATTR | nr::LSETXATTR | nr::FSETXATTR => crate::caps::Op::Set,
                _ => crate::caps::Op::Remove,
            };
            if let Some(result) = crate::caps::xattr(&mut c.work.meta, op, source, a) {
                return result;
            }
        }
    }
    let result = sys!(c.nr, target, a[1], a[2], a[3], a[4]);
    if matches!(c.nr, nr::SETXATTR | nr::LSETXATTR | nr::FSETXATTR) && privileged_xattr(a[1]) {
        return meta::as_root(result, CAP_SYS_ADMIN);
    }
    if !lists {
        return result;
    }
    // Stored file capabilities are listed too, after the kernel's names.
    const CAPABILITY: &[u8] = b"security.capability\0";
    let capability = result.is_ok() && crate::caps::listed(&mut c.work.meta, source);
    if a[2] == 0 {
        return result.map(|len| len + if capability { CAPABILITY.len() } else { 0 });
    }
    let len = result?;
    // Filtered in pieces of whole names, each moved down over the names
    // removed before it: the list may be longer than the buffer.
    let list = &mut c.work.bufs.buf;
    let (mut read, mut kept) = (0, 0);
    while read < len {
        let piece = (len - read).min(list.len());
        user::read_bytes(a[1] + read, &mut list[..piece])?;
        let whole = if read + piece == len {
            piece
        } else {
            // A name is far shorter than the buffer, so one always ends in it.
            list[..piece].iter().rposition(|byte| *byte == 0).map_or(piece, |at| at + 1)
        };
        let left = ue2_core::meta::filter_list(&mut list[..whole]);
        user::write_bytes(a[1] + kept, &list[..left])?;
        kept += left;
        read += whole;
    }
    if capability {
        if kept + CAPABILITY.len() > a[2] {
            return Err(ERANGE);
        }
        user::write_bytes(a[1] + kept, CAPABILITY)?;
        kept += CAPABILITY.len();
    }
    Ok(kept)
}

/// What a `utimensat` times argument asks: `None` for nothing (both
/// omitted), `Some(true)` for explicit times, which only the owner may
/// set, `Some(false)` for the current time.
unsafe fn explicit_times(times: usize) -> Result<Option<bool>, i32> {
    const UTIME_NOW: i64 = (1 << 30) - 1;
    const UTIME_OMIT: i64 = (1 << 30) - 2;
    if times == 0 {
        return Ok(Some(false));
    }
    let [_, atime, _, mtime] = user::read::<[i64; 4]>(times)?;
    Ok(match (atime, mtime) {
        (UTIME_OMIT, UTIME_OMIT) => None,
        (UTIME_NOW, UTIME_NOW) => Some(false),
        _ => Some(true),
    })
}

/// Whether an extended attribute name is one only a privileged process may set.
unsafe fn privileged_xattr(name: usize) -> bool {
    let mut prefix = [0u8; 9];
    user::read_bytes(name, &mut prefix).is_ok() && (prefix.starts_with(b"security.") || prefix.starts_with(b"trusted."))
}

unsafe fn identity(c: &mut Call) -> Res {
    let a = c.a;
    let id = |value: usize| value as u32;
    state::with(|state| {
        let creds = &mut state.creds;
        match c.nr {
            nr::GETUID => Ok(creds.ruid as usize),
            nr::GETEUID => Ok(creds.euid as usize),
            nr::GETGID => Ok(creds.rgid as usize),
            nr::GETEGID => Ok(creds.egid as usize),
            nr::GETRESUID => {
                user::write(a[0], creds.ruid)?;
                user::write(a[1], creds.euid)?;
                user::write(a[2], creds.suid)?;
                Ok(0)
            }
            nr::GETRESGID => {
                user::write(a[0], creds.rgid)?;
                user::write(a[1], creds.egid)?;
                user::write(a[2], creds.sgid)?;
                Ok(0)
            }
            nr::SETUID => creds.setuid(id(a[0])).map(|_| 0),
            nr::SETGID => creds.setgid(id(a[0])).map(|_| 0),
            nr::SETREUID => creds.setreuid(id(a[0]), id(a[1])).map(|_| 0),
            nr::SETREGID => creds.setregid(id(a[0]), id(a[1])).map(|_| 0),
            nr::SETRESUID => creds.setresuid(id(a[0]), id(a[1]), id(a[2])).map(|_| 0),
            nr::SETRESGID => creds.setresgid(id(a[0]), id(a[1]), id(a[2])).map(|_| 0),
            nr::SETFSUID => Ok(creds.setfsuid(id(a[0])) as usize),
            nr::SETFSGID => Ok(creds.setfsgid(id(a[0])) as usize),
            nr::GETGROUPS => {
                let groups = creds.groups();
                let size = a[0] as i32;
                if size == 0 {
                    return Ok(groups.len());
                }
                if size < 0 || (size as usize) < groups.len() {
                    return Err(EINVAL);
                }
                for (index, group) in groups.iter().enumerate() {
                    user::write(a[1] + 4 * index, *group)?;
                }
                Ok(groups.len())
            }
            nr::SETGROUPS => {
                let count = a[0];
                if count > MAX_GROUPS {
                    return Err(EINVAL);
                }
                let mut groups = [KEEP; MAX_GROUPS];
                for (index, group) in groups.iter_mut().enumerate().take(count) {
                    *group = user::read(a[1] + 4 * index)?;
                }
                creds.setgroups(&groups[..count]).map(|_| 0)
            }
            _ => Err(ENOSYS),
        }
    })
}

/// `capget` and `capset` for the calling process, in the emulated sets.
unsafe fn capabilities(c: &mut Call) -> Res {
    let version = user::read::<u32>(c.a[0])?;
    let words = match version {
        CAP_VERSION_1 => 1,
        CAP_VERSION_2 | CAP_VERSION_3 => 2,
        _ => {
            user::write(c.a[0], CAP_VERSION_3)?;
            return if c.nr == nr::CAPGET && c.a[1] == 0 { Ok(0) } else { Err(EINVAL) };
        }
    };
    let pid = user::read::<i32>(c.a[0] + 4)?;
    // A thread of this process shares its sets; another session process
    // shows its record; anything else only the kernel knows.
    let mut own = pid == 0 || pid == sys::getpid();
    let mut other = None;
    if !own {
        if c.nr == nr::CAPSET {
            return Err(EPERM);
        }
        let mut task = ue2_core::path::PathBuf::new();
        task.set(b"/proc/self/task/")?;
        fs::push_decimal(&mut task, pid as u32 as u64)?;
        let mut stat = Stat::default();
        own = sys!(nr::NEWFSTATAT, AT_FDCWD, task.as_ptr(), &mut stat as *mut Stat, 0).is_ok();
        if !own {
            other = if crate::procview::in_session(pid) { shared::process(pid) } else { None };
            if other.is_none() {
                return c.forward();
            }
        }
    }
    if c.a[1] == 0 {
        return if c.nr == nr::CAPGET { Ok(0) } else { Err(EFAULT) };
    }
    if c.nr == nr::CAPGET {
        let sets = match other {
            Some(process) => [process.caps[2], process.caps[1], process.caps[0]],
            None => {
                let creds = state::with(|state| state.creds);
                [creds.effective.bits(), creds.permitted.bits(), creds.inheritable.bits()]
            }
        };
        for word in 0..words {
            let shift = 32 * word;
            let data = [(sets[0] >> shift) as u32, (sets[1] >> shift) as u32, (sets[2] >> shift) as u32];
            user::write(c.a[1] + 12 * word, data)?;
        }
        return Ok(0);
    }
    let mut sets = [0u64; 3];
    for word in 0..words {
        let data = user::read::<[u32; 3]>(c.a[1] + 12 * word)?;
        for (set, value) in sets.iter_mut().zip(data) {
            *set |= (value as u64) << (32 * word);
        }
    }
    state::with(|state| state.creds.capset(sets[0], sets[1], sets[2]))?;
    shared::publish();
    Ok(0)
}

unsafe fn sigaction(c: &mut Call) -> Res {
    let signal = c.a[0] as u32;
    if c.a[3] != 8 {
        return Err(EINVAL);
    }
    let new = if c.a[1] != 0 { Some(user::read::<SigAction>(c.a[1])?) } else { None };
    let old = if signal == SIGSYS {
        // The kernel keeps the engine's handler; remember the guest's.
        state::with(|state| {
            let old = state.sigsys;
            if let Some(new) = new {
                state.sigsys = new;
            }
            old
        })
    } else {
        signal::guest_sigaction(signal, new)?
    };
    if new.is_some() {
        shared::publish();
    }
    if c.a[2] != 0 {
        user::write(c.a[2], old)?;
    }
    Ok(0)
}

/// The guest's signal mask is the one saved in the trap frame: the kernel
/// reinstates it when the handler returns.
unsafe fn sigprocmask(c: &mut Call) -> Res {
    if c.a[3] != 8 {
        return Err(EINVAL);
    }
    let old = c.uc.sigmask();
    if c.a[1] != 0 {
        let set = user::read::<u64>(c.a[1])?;
        let new = match c.a[0] {
            SIG_BLOCK => old | set,
            SIG_UNBLOCK => old & !set,
            SIG_SETMASK => set,
            _ => return Err(EINVAL),
        };
        c.uc.set_sigmask(new & !UNBLOCKABLE);
    }
    if c.a[2] != 0 {
        user::write(c.a[2], old)?;
    }
    Ok(0)
}

/// The descriptor limit. The real limit must stay above the engine's
/// island or the next exec could not place its descriptors, so a lower
/// request is remembered and reported back without being applied.
unsafe fn rlimit(pid: usize, resource: usize, new: usize, old: usize) -> Res {
    if resource != RLIMIT_NOFILE || (pid != 0 && pid as i32 != sys::getpid()) {
        return sys!(nr::PRLIMIT64, pid, resource, new, old);
    }
    let floor = FD_ISLAND_LAST as u64 + 1;
    let mut real = [0u64; 2];
    sys!(nr::PRLIMIT64, 0, RLIMIT_NOFILE, 0, real.as_mut_ptr())?;
    let shown = state::with(|state| state.nofile).unwrap_or(real);
    if new != 0 {
        let want = user::read::<[u64; 2]>(new)?;
        if want[0] > want[1] {
            return Err(EINVAL);
        }
        // Raising the hard limit takes a capability nobody here has.
        if want[1] > shown[1] {
            return Err(EPERM);
        }
        let applied = [want[0].max(floor), want[1].max(floor)];
        sys!(nr::PRLIMIT64, 0, RLIMIT_NOFILE, applied.as_ptr(), 0)?;
        state::with(|state| state.nofile = (applied != want).then_some(want));
    }
    if old != 0 {
        user::write(old, shown)?;
    }
    Ok(0)
}

unsafe fn close_range(c: &mut Call) -> Res {
    let (first, last) = (c.a[0] as u32, c.a[1] as u32);
    if first > last {
        return Err(EINVAL);
    }
    if last < FD_ISLAND_FIRST || first > FD_ISLAND_LAST {
        return c.forward();
    }
    if first < FD_ISLAND_FIRST {
        sys!(nr::CLOSE_RANGE, first, FD_ISLAND_FIRST - 1, c.a[2])?;
    }
    if last > FD_ISLAND_LAST {
        sys!(nr::CLOSE_RANGE, FD_ISLAND_LAST + 1, last, c.a[2])?;
    }
    Ok(0)
}

unsafe fn mmap(c: &mut Call) -> Res {
    let (addr, len) = (c.a[0] as u64, c.a[1] as u64);
    let fixed = c.a[3] as u64 & MAP_FIXED != 0;
    if fixed && addr < VESTIBULE_ADDR + VESTIBULE_LEN && addr.saturating_add(len) > VESTIBULE_ADDR {
        return Err(ENOMEM);
    }
    c.forward()
}

/// Stack the engine leaves untouched below a clone child's stack pointer.
const CHILD_STACK_GAP: usize = 512;

/// Layout of `struct clone_args` up to the fields the engine reads.
const CLONE_ARGS_STACK: usize = 40;
const CLONE_ARGS_STACK_SIZE: usize = 48;
const CLONE_ARGS_MIN: usize = 64;
const CLONE_ARGS_MAX: usize = 256;
/// `clone3` only: the child starts with every handler reset to default.
const CLONE_CLEAR_SIGHAND: u64 = 0x1_0000_0000;

unsafe fn clone(c: &mut Call) -> Outcome {
    let done = |result: Res| match result {
        Ok(value) => Outcome::Return(value as isize),
        Err(errno) => Outcome::Return(-(errno as isize)),
    };
    let mut a = c.a;
    let mut args = [0u64; CLONE_ARGS_MAX / 8];
    let (flags, stack_top) = if c.nr == nr::CLONE3 {
        let size = c.a[1];
        if size < CLONE_ARGS_MIN {
            return done(Err(EINVAL));
        }
        if size > CLONE_ARGS_MAX {
            return done(Err(E2BIG));
        }
        let bytes = core::slice::from_raw_parts_mut(args.as_mut_ptr() as *mut u8, size);
        if let Err(errno) = user::read_bytes(c.a[0], bytes) {
            return done(Err(errno));
        }
        a[0] = args.as_ptr() as usize;
        let stack = args[CLONE_ARGS_STACK / 8] as usize;
        (args[0], if stack == 0 { 0 } else { stack + args[CLONE_ARGS_STACK_SIZE / 8] as usize })
    } else {
        (c.a[0] as u64, c.a[1])
    };
    let shares_memory = flags & CLONE_VM != 0;
    // The engine's own handler must survive a reset of the guest's.
    let clears_handlers = c.nr == nr::CLONE3 && flags & CLONE_CLEAR_SIGHAND != 0;
    // The C library's vfork passes the current stack pointer as the child
    // stack, which is the same as passing none: both run on this stack.
    let own_stack = stack_top != 0 && stack_top != c.uc.sp();

    let vfork = shares_memory && flags & CLONE_VFORK != 0;
    let thread = shares_memory && !vfork;
    let tid = state::gettid();
    let no_new_privs = state::with(|state| state.no_new_privs(tid));
    let child_flags = if clears_handlers { signal::CHILD_REINSTALL } else { 0 }
        | if vfork { signal::CHILD_VFORK } else { 0 }
        | if shares_memory { 0 } else { signal::CHILD_FORK }
        | if thread && own_stack { signal::CHILD_THREAD } else { 0 }
        | if no_new_privs { signal::CHILD_NO_NEW_PRIVS } else { 0 };

    if own_stack {
        // The child starts on its own stack, where no engine frame exists.
        // It resumes the guest from a frame prepared there in advance.
        // Some runtimes leave data just below the new stack pointer for
        // the child to read (Go's clone keeps four words there), so the
        // frame keeps clear of it.
        let frame = match signal::build_child_frame(c.uc, stack_top.wrapping_sub(CHILD_STACK_GAP), stack_top, thread, child_flags) {
            Ok(frame) => frame,
            Err(errno) => return done(Err(errno)),
        };
        if c.nr == nr::CLONE3 {
            args[CLONE_ARGS_STACK_SIZE / 8] = (frame - args[CLONE_ARGS_STACK / 8] as usize) as u64;
        } else {
            a[1] = frame;
        }
        // A new process (not a thread, not a vfork child) gets a copy of
        // the engine's memory: the same locks as for `fork` must be free
        // in it, which its hook takes care of.
        let new_process = !shares_memory;
        if new_process {
            signal::lock_for_fork();
        }
        let result = sys::check(sys::clone_onto_frame(c.nr, a, signal::child_hook));
        if new_process {
            signal::unlock_after_fork();
        }
        if vfork {
            if let Ok(pid) = result {
                state::leave_vfork_child(pid as i32);
            }
            fs::cwd_changed();
        }
        return done(result);
    }

    if shares_memory {
        // vfork on the caller's stack. The child must not come back through
        // the engine frames the suspended parent still lives in: it starts
        // on an engine stack of its own, from a prepared frame that resumes
        // the guest on the shared guest stack, where it may overwrite the
        // parent's trap frame: that is set aside and put back.
        let child_stack = pool::ue2_stack_acquire();
        let frame = match signal::build_child_frame(c.uc, child_stack, c.uc.sp(), false, child_flags) {
            Ok(frame) => frame,
            Err(errno) => {
                pool::ue2_stack_release(child_stack);
                return done(Err(errno));
            }
        };
        if c.nr == nr::CLONE3 {
            args[CLONE_ARGS_STACK / 8] = (frame - 4096) as u64;
            args[CLONE_ARGS_STACK_SIZE / 8] = 4096;
        } else {
            a[1] = frame;
        }
        let guard = pool::FrameGuard::new(c.top, false);
        let result = sys::check(sys::clone_onto_frame(c.nr, a, signal::child_hook));
        drop(guard);
        // The child has exec'd or exited: its stack is the parent's again.
        if let Ok(pid) = result {
            state::leave_vfork_child(pid as i32);
        }
        pool::ue2_stack_release(child_stack);
        // The child may have changed directory while this side's knowledge
        // of the current directory was shared with it.
        fs::cwd_changed();
        return done(result);
    }
    fork(c, a, clears_handlers, no_new_privs)
}

unsafe fn fork(c: &mut Call, a: [usize; 6], clears_handlers: bool, no_new_privs: bool) -> Outcome {
    // See `signal::lock_for_fork`. Both sides come back through here.
    signal::lock_for_fork();
    let result = sys::call(c.nr, a);
    signal::unlock_after_fork();
    match result {
        Ok(0) => {
            pool::only_holder_is(Some(c.top));
            // The child is one thread, with its creator's flag.
            if no_new_privs {
                state::with(|state| state.only_thread(true));
            }
            shared::publish_alone();
            if clears_handlers {
                signal::install(signal::ignored_faults());
            }
            Outcome::Return(0)
        }
        Ok(pid) => Outcome::Return(pid as isize),
        Err(errno) => Outcome::Return(-(errno as isize)),
    }
}

unsafe fn execve(c: &mut Call) -> Outcome {
    let failed = |errno: i32| Outcome::Return(-(errno as isize));
    let (dirfd, path, argv, envp, follow, allow_empty) = if c.nr == nr::EXECVEAT {
        let flags = c.a[4] as u64;
        (c.a[0] as i32, c.a[1], c.a[2], c.a[3], flags & AT_SYMLINK_NOFOLLOW == 0, flags & AT_EMPTY_PATH != 0)
    } else {
        (AT_FDCWD, c.a[0], c.a[1], c.a[2], true, false)
    };
    let work = &mut *c.work;
    let len = match user::read_cstr(path, &mut work.bufs.upath) {
        Ok(0) if allow_empty => return failed(ENOSYS),
        Ok(0) => return failed(ENOENT),
        Ok(len) => len,
        Err(errno) => return failed(errno),
    };
    // Resolution leaves the path it was given in place.
    let mut name = [0u8; ue2_core::shebang::HEADER_LEN];
    let shown = len.min(name.len());
    name[..shown].copy_from_slice(&work.bufs.upath[..shown]);
    match resolve_buffered(&mut work.bufs, &mut work.r1, dirfd, len, follow) {
        Ok(Loc::Host) => {}
        // Executing a bare descriptor or an unnamed directory entry is not
        // supported yet.
        Ok(Loc::Raw) => return failed(ENOSYS),
        Err(errno) => return failed(errno),
    }
    match exec::prepare(Some(c.top), work, &name[..shown], argv, envp, c.uc.sigmask()) {
        Ok(tail) => Outcome::Exec(tail),
        Err(errno) => failed(errno),
    }
}

unsafe fn simple(c: &mut Call) -> Res {
    let a = c.a;
    match c.nr {
        nr::OPENAT => open(c),
        nr::NEWFSTATAT => stat_at(c),
        nr::STATX => statx(c),
        nr::FSTAT => fstat(c),
        nr::READLINKAT => readlink(c),
        nr::FACCESSAT => access(c, 0),
        nr::FACCESSAT2 => access(c, a[3] as u64),
        nr::UNLINKAT => unlink(c),
        nr::MKDIRAT => {
            let (dirfd, path) = c.at(0, 1, false, false)?;
            crate::dac::check_create(&mut c.work.meta, &crate::dac::creds(), dirfd, path)?;
            sys!(nr::MKDIRAT, dirfd, path, a[2] | OWNER_DIR as usize)?;
            meta::directory_made(&mut c.work.meta, meta::Source::At(dirfd, path), a[2] as u32)?;
            Ok(0)
        }
        nr::MKNODAT => {
            let (dirfd, path) = c.at(0, 1, false, false)?;
            crate::dac::check_create(&mut c.work.meta, &crate::dac::creds(), dirfd, path)?;
            if meta::is_device(a[2] as u32) {
                return meta::mknod_device(&mut c.work.meta, dirfd, path, a[2] as u32, a[3] as u64);
            }
            sys!(nr::MKNODAT, dirfd, path, a[2], a[3])?;
            meta::created(&mut c.work.meta, meta::Source::At(dirfd, path))?;
            Ok(0)
        }
        nr::SYMLINKAT => {
            // The target is stored as written: it is a guest path.
            let (dirfd, path) = c.at(1, 2, false, false)?;
            crate::dac::check_create(&mut c.work.meta, &crate::dac::creds(), dirfd, path)?;
            sys!(nr::SYMLINKAT, a[0], dirfd, path)
        }
        nr::LINKAT => link(c),
        nr::RENAMEAT | nr::RENAMEAT2 => rename(c),
        nr::FCHMOD => meta::chmod(&mut c.work.meta, meta::Source::Fd(a[0] as i32), true, a[1] as u32),
        nr::FCHMODAT => {
            let (dirfd, path) = c.at(0, 1, true, false)?;
            let mut data = None;
            let source = metadata_target(dirfd, path, 0, &mut data);
            meta::chmod(&mut c.work.meta, source, true, a[2] as u32)
        }
        nr::FCHMODAT2 => {
            let flags = a[3] as u64;
            let follow = flags & AT_SYMLINK_NOFOLLOW == 0;
            let (dirfd, path) = c.at(0, 1, follow, flags & AT_EMPTY_PATH != 0)?;
            let mut data = None;
            let source = metadata_target(dirfd, path, flags, &mut data);
            meta::chmod(&mut c.work.meta, source, follow, a[2] as u32)
        }
        nr::FCHOWNAT => chown_at(c),
        nr::FCHOWN => meta::chown(&mut c.work.meta, meta::Source::Fd(a[0] as i32), true, a[1] as u32, a[2] as u32),
        nr::UTIMENSAT => {
            // Both times omitted (None): nothing to change and nothing to check.
            let explicit = explicit_times(a[2])?;
            if a[1] == 0 {
                if let Some(explicit) = explicit {
                    crate::dac::check_times(&mut c.work.meta, &crate::dac::creds(), a[0], b"\0".as_ptr() as usize, true, explicit)?;
                }
                let source = meta::Source::Fd(a[0] as i32);
                let kept = crate::caps::before_times(&mut c.work.meta, source, true);
                let result = meta::as_root(c.forward(), CAP_FOWNER);
                if let (Some(record), Ok(_)) = (kept, result) {
                    crate::caps::after_times(&mut c.work.meta, source, true, record);
                }
                return result;
            }
            let flags = a[3] as u64;
            let (dirfd, path) = c.at(0, 1, flags & AT_SYMLINK_NOFOLLOW == 0, flags & AT_EMPTY_PATH != 0)?;
            let data;
            let (dirfd, path, flags) = match links::probe(dirfd, path, flags) {
                Some(stub) => {
                    data = links::data_at(stub);
                    (data.0, data.1.ptr(), 0)
                }
                None => (dirfd, path, flags),
            };
            // File capabilities survive a change of times.
            let source = meta::Source::At(dirfd, path);
            let follow = flags & AT_SYMLINK_NOFOLLOW == 0;
            if let Some(explicit) = explicit {
                crate::dac::check_times(&mut c.work.meta, &crate::dac::creds(), dirfd, path, follow, explicit)?;
            }
            let kept = crate::caps::before_times(&mut c.work.meta, source, follow);
            let result = meta::as_root(sys!(nr::UTIMENSAT, dirfd, path, a[2], flags), CAP_FOWNER);
            if let (Some(record), Ok(_)) = (kept, result) {
                crate::caps::after_times(&mut c.work.meta, source, follow, record);
            }
            result
        }
        nr::TRUNCATE | nr::STATFS => {
            let path = c.path(0, true)?;
            if c.nr == nr::TRUNCATE {
                crate::dac::check(&mut c.work.meta, &crate::dac::creds(), AT_FDCWD as usize, path, true, ue2_core::dac::MAY_WRITE)?;
            }
            if c.nr == nr::TRUNCATE {
                if let Some(stub) = links::probe(AT_FDCWD as usize, path, 0) {
                    let (store, data) = links::data_at(stub);
                    return sys!(nr::TRUNCATE, crate::links::absolute(store, &data, &mut c.work.bufs.tmp)?, a[1]);
                }
            }
            sys!(c.nr, path, a[1])
        }
        nr::CHDIR => {
            let path = c.path(0, true)?;
            crate::dac::check(&mut c.work.meta, &crate::dac::creds(), AT_FDCWD as usize, path, true, ue2_core::dac::MAY_EXEC)?;
            let result = sys!(nr::CHDIR, path);
            fs::cwd_changed();
            result
        }
        nr::FCHDIR => {
            crate::dac::check(&mut c.work.meta, &crate::dac::creds(), a[0], b"\0".as_ptr() as usize, true, ue2_core::dac::MAY_EXEC)?;
            let result = c.forward();
            fs::cwd_changed();
            result
        }
        nr::CHROOT => chroot(c),
        nr::SETXATTR | nr::GETXATTR | nr::LISTXATTR | nr::REMOVEXATTR => {
            let path = c.path(0, true)?;
            let path = linked_data_path(c, path)?;
            xattr(c, path, meta::Source::At(AT_FDCWD as usize, path))
        }
        nr::LSETXATTR | nr::LGETXATTR | nr::LLISTXATTR | nr::LREMOVEXATTR => {
            let path = c.path(0, false)?;
            let path = linked_data_path(c, path)?;
            xattr(c, path, meta::Source::At(AT_FDCWD as usize, path))
        }
        nr::FSETXATTR | nr::FGETXATTR | nr::FLISTXATTR | nr::FREMOVEXATTR => xattr(c, a[0], meta::Source::Fd(a[0] as i32)),
        nr::INOTIFY_ADD_WATCH => {
            let work = &mut *c.work;
            let follow = a[2] & IN_DONT_FOLLOW == 0;
            let path = match resolve_user(&mut work.bufs, &mut work.r1, AT_FDCWD, a[1], follow, false)? {
                Loc::Host => work.r1.host.as_ptr() as usize,
                Loc::Raw => a[1],
            };
            crate::dac::check(&mut c.work.meta, &crate::dac::creds(), AT_FDCWD as usize, path, follow, ue2_core::dac::MAY_READ)?;
            sys!(nr::INOTIFY_ADD_WATCH, a[0], path, a[2])
        }
        nr::GETCWD => getcwd(c),
        nr::BIND => {
            let address = socket_address(c, a[1], a[2], false)?;
            let (addr, len) = (address.addr, address.len);
            address.done(sys!(nr::BIND, a[0], addr, len))
        }
        nr::CONNECT => {
            let address = socket_address(c, a[1], a[2], true)?;
            let (addr, len) = (address.addr, address.len);
            address.done(pool::interruptible(Some(c.top), nr::CONNECT, [a[0], addr, len, 0, 0, 0]))
        }
        nr::SENDTO => {
            let address = socket_address(c, a[4], a[5], true)?;
            let (addr, len) = (address.addr, address.len);
            address.done(pool::interruptible(Some(c.top), nr::SENDTO, [a[0], a[1], a[2], a[3], addr, len]))
        }

        nr::GETUID | nr::GETEUID | nr::GETGID | nr::GETEGID | nr::GETRESUID | nr::GETRESGID | nr::SETUID
        | nr::SETGID | nr::SETREUID | nr::SETREGID | nr::SETRESUID | nr::SETRESGID | nr::SETFSUID
        | nr::SETFSGID | nr::GETGROUPS | nr::SETGROUPS => {
            let result = identity(c);
            if !matches!(c.nr, nr::GETUID | nr::GETEUID | nr::GETGID | nr::GETEGID | nr::GETRESUID | nr::GETRESGID | nr::GETGROUPS) {
                shared::publish();
            }
            result
        }
        nr::CAPGET | nr::CAPSET => capabilities(c),

        nr::RT_SIGACTION => sigaction(c),
        nr::RT_SIGPROCMASK => sigprocmask(c),

        // These trap only for a descriptor on the engine's island, which
        // the guest must find closed.
        nr::CLOSE | nr::FCNTL | nr::IOCTL | nr::DUP3 => Err(EBADF),
        nr::CLOSE_RANGE => close_range(c),
        nr::MMAP => mmap(c),
        nr::PRLIMIT64 => rlimit(a[0], a[1], a[2], a[3]),
        nr::GETRLIMIT => rlimit(0, a[0], 0, a[1]),
        nr::SETRLIMIT => rlimit(0, a[0], a[1], 0),
        nr::PRCTL => match a[0] {
            // Guest filters would see the engine's own calls; until they
            // are interpreted in guest terms they are refused, as on a
            // kernel built without seccomp.
            PR_GET_KEEPCAPS => Ok(state::with(|state| state.creds.keepcaps) as usize),
            PR_SET_KEEPCAPS => {
                if a[1] > 1 {
                    return Err(EINVAL);
                }
                state::with(|state| state.creds.keepcaps = a[1] as u32);
                Ok(0)
            }
            PR_CAPBSET_READ => {
                if a[1] > CAP_LAST_CAP as usize {
                    Err(EINVAL)
                } else {
                    Ok(state::with(|state| state.creds.bounding.bits() >> a[1] & 1) as usize)
                }
            }
            PR_CAPBSET_DROP => {
                state::with(|state| state.creds.drop_bounding(a[1].min(u32::MAX as usize) as u32))?;
                shared::publish();
                Ok(0)
            }
            // The arguments are checked as by the kernel; tools probe the
            // valid capability numbers by asking until it says EINVAL.
            PR_CAP_AMBIENT => {
                let result = match a[1] {
                    PR_CAP_AMBIENT_CLEAR_ALL if a[2] | a[3] | a[4] == 0 => {
                        state::with(|state| state.creds.ambient = ue2_core::creds::CapSet::new(0));
                        Ok(0)
                    }
                    PR_CAP_AMBIENT_CLEAR_ALL => Err(EINVAL),
                    _ if a[2] > CAP_LAST_CAP as usize || a[3] | a[4] != 0 => Err(EINVAL),
                    PR_CAP_AMBIENT_IS_SET => return Ok(state::with(|state| state.creds.ambient.bits() >> a[2] & 1) as usize),
                    PR_CAP_AMBIENT_RAISE | PR_CAP_AMBIENT_LOWER => {
                        state::with(|state| state.creds.set_ambient(a[2] as u32, a[1] == PR_CAP_AMBIENT_RAISE)).map(|_| 0)
                    }
                    _ => Err(EINVAL),
                };
                if result.is_ok() {
                    shared::publish();
                }
                result
            }
            PR_SET_SECCOMP => Err(EINVAL),
            PR_GET_SECCOMP => Ok(0),
            // The real flag is always set: the session filter could not
            // be installed without it. The guest has its own, which is
            // what decides whether set-id programs take effect for it.
            PR_SET_NO_NEW_PRIVS => {
                if a[1] != 1 || a[2] | a[3] | a[4] != 0 {
                    return Err(EINVAL);
                }
                // Linux keeps the flag per thread; whether the caller is the
                // only thread decides whether every later one has it too.
                let tid = state::gettid();
                let alone = crate::procview::thread_count() == Some(1);
                state::with(|state| state.set_no_new_privs(tid, alone));
                shared::publish();
                Ok(0)
            }
            PR_GET_NO_NEW_PRIVS => {
                if a[1] | a[2] | a[3] | a[4] != 0 {
                    return Err(EINVAL);
                }
                let tid = state::gettid();
                Ok(state::with(|state| state.no_new_privs(tid)) as usize)
            }
            PR_UE2_COUNTERS => {
                let traps = signal::TRAPS.load(core::sync::atomic::Ordering::Relaxed);
                let host = sys::HOST_CALLS.load(core::sync::atomic::Ordering::Relaxed);
                user::write(a[1], [traps, host])?;
                Ok(0)
            }
            _ => c.forward(),
        },
        nr::SECCOMP => Err(ENOSYS),
        nr::UNSHARE => {
            if a[0] & !(CLONE_FILES | CLONE_FS | CLONE_SYSVSEM) != 0 {
                Err(EPERM)
            } else {
                c.forward()
            }
        }

        nr::MOUNT | nr::UMOUNT2 | nr::PIVOT_ROOT | nr::SETNS | nr::REBOOT | nr::SWAPON | nr::SWAPOFF
        | nr::ACCT | nr::VHANGUP | nr::SETHOSTNAME | nr::SETDOMAINNAME | nr::KEXEC_LOAD
        | nr::KEXEC_FILE_LOAD | nr::INIT_MODULE | nr::FINIT_MODULE | nr::DELETE_MODULE
        | nr::OPEN_BY_HANDLE_AT | nr::MOVE_MOUNT | nr::MOUNT_SETATTR => Err(EPERM),
        nr::NAME_TO_HANDLE_AT => Err(ENOTSUP),
        _ => {
            debug!(Arg::S(b"ue2: unsupported system call "), Arg::D(c.nr as i64), Arg::S(b"\n"));
            Err(ENOSYS)
        }
    }
}

/// Handles one system call that trapped out of guest code.
///
/// # Safety
///
/// The arguments are guest values; pointers among them are dereferenced.
pub unsafe fn handle(c: &mut Call) -> Outcome {
    match c.nr {
        nr::CLONE | nr::CLONE3 => clone(c),
        nr::EXECVE | nr::EXECVEAT => execve(c),
        _ => {
            let mut result = simple(c);
            // A directory taken from the cache may have been removed since
            // it was last seen. That shows as "no such file", and only then
            // is the entry checked; a dead one is dropped and the call
            // repeated, which then resolves the path afresh.
            let slots = core::mem::take(&mut c.unconfirmed);
            let mut repeat = false;
            for slot in slots.into_iter().flatten() {
                repeat |= fs::settle(slot, result == Err(ENOENT));
            }
            if repeat {
                result = simple(c);
            }
            if result == Err(EINTR) {
                let (deferred, restarts) = pool::deferrals(c.top);
                if deferred && restarts {
                    return Outcome::Restart;
                }
            }
            match result {
                Ok(value) => Outcome::Return(value as isize),
                Err(errno) => Outcome::Return(-(errno as isize)),
            }
        }
    }
}
