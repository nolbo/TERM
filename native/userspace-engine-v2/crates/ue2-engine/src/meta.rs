//! Stored ownership, permissions and device nodes (see `ue2_core::meta`).
//!
//! Reading costs nothing unless the host mode carries the marker; writing
//! happens only in the calls that change metadata.

use ue2_core::abi::*;
use ue2_core::creds::{CAP_CHOWN, CAP_FOWNER, CAP_MKNOD};
use ue2_core::errno::*;
use ue2_core::meta::{self, Meta, NAME, RECORD_LEN, S_IFBLK, S_IFCHR, S_IFDIR, S_IFMT, S_IFREG};
use ue2_core::path::PathBuf;
use ue2_core::syscalls::nr;

use crate::fs::push_decimal;
use crate::state::{self, session};
use crate::sys::{self, sys, Res, Stat, Statx, STATX_GID, STATX_MODE, STATX_RDEV_MAJOR, STATX_RDEV_MINOR, STATX_UID};
use crate::user;

const S_IFLNK: u32 = 0o120000;
const XATTR_CREATE_OR_REPLACE: usize = 0;
const KEEP: u32 = u32::MAX;
const MARK_BIT: u32 = meta::MARK;

/// How to name a file for the calls that take a path only.
#[derive(Clone, Copy)]
pub enum Source {
    /// `(dirfd, path)` as for an `*at` call; `path` is a NUL-terminated
    /// string in engine or guest memory and may be empty (the descriptor).
    At(usize, usize),
    /// A descriptor.
    Fd(i32),
}

/// A NUL-terminated host path for `source`, written to `out`. The final
/// component is not followed unless it is the descriptor itself.
pub(crate) unsafe fn path_of(source: Source, out: &mut PathBuf, name: &mut [u8; ue2_core::path::PATH_MAX]) -> Result<(usize, bool), i32> {
    let (dirfd, path) = match source {
        Source::Fd(fd) => (fd as usize, 0),
        Source::At(dirfd, path) => (dirfd, path),
    };
    let len = if path == 0 { 0 } else { user::read_cstr(path, name)? };
    if dirfd as i32 == AT_FDCWD {
        out.set(&name[..len])?;
        return Ok((out.as_ptr() as usize, false));
    }
    out.set(b"/proc/self/fd/")?;
    push_decimal(out, dirfd as u32 as u64)?;
    if len == 0 {
        // The descriptor itself: follow the procfs link to its file.
        return Ok((out.as_ptr() as usize, true));
    }
    out.push(b"/")?;
    out.push(&name[..len])?;
    Ok((out.as_ptr() as usize, false))
}

/// `path_of` into the scratch buffers.
pub unsafe fn host_path(scratch: &mut Scratch, source: Source) -> Result<(usize, bool), i32> {
    path_of(source, &mut scratch.path, &mut scratch.name)
}

/// Runs `f`, a change of a user attribute on the file at `path`; when the
/// file's permissions keep its Android owner from writing it, which such
/// a change requires, grants owner write for the moment of `f`.
pub unsafe fn owner_write(path: usize, follow: bool, f: impl Fn() -> Res) -> Res {
    match f() {
        Err(EACCES) => {
            let mut stat = Stat::default();
            sys!(nr::NEWFSTATAT, AT_FDCWD, path, &mut stat as *mut Stat, if follow { 0 } else { AT_SYMLINK_NOFOLLOW })?;
            let original = stat.mode & 0o7777;
            sys!(nr::FCHMODAT, AT_FDCWD, path, original | 0o600)?;
            let result = f();
            let _ = sys!(nr::FCHMODAT, AT_FDCWD, path, original);
            result
        }
        result => result,
    }
}

/// Gives a file of the session a record and its marker if it has none,
/// keeping what the guest sees. A file with stored capabilities always
/// has one (see `caps`).
pub unsafe fn keep_record(scratch: &mut Scratch, source: Source, stat: &Stat) -> Res {
    if meta::marked(stat.mode) {
        return Ok(0);
    }
    let current = view(scratch, source, stat);
    write(scratch, source, stat.mode & S_IFMT, false, &current, true)
}

/// Working memory, part of a call's slot (zero is a valid value).
pub struct Scratch {
    path: PathBuf,
    name: [u8; ue2_core::path::PATH_MAX],
}


/// The record of a file, if it has one.
pub unsafe fn read(scratch: &mut Scratch, source: Source) -> Option<Meta> {
    let (path, follow) = path_of(source, &mut scratch.path, &mut scratch.name).ok()?;
    let mut record = [0u8; RECORD_LEN];
    let number = if follow { nr::GETXATTR } else { nr::LGETXATTR };
    let len = sys!(number, path, NAME.as_ptr(), record.as_mut_ptr(), RECORD_LEN).ok()?;
    Meta::decode(&record[..len])
}

/// What the guest sees for a host inode: from its record, or the default.
pub unsafe fn view(scratch: &mut Scratch, source: Source, stat: &Stat) -> Meta {
    if meta::marked(stat.mode) {
        // Read before the record, so that a write after it is noticed.
        let generation = crate::shared::record_writes();
        if let Some(record) = recently_read(stat, generation) {
            return Meta { mode: meta::recorded_mode(stat.mode, &record), ..record };
        }
        if let Some(record) = read(scratch, source) {
            remember(stat, generation, record);
            return Meta { mode: meta::recorded_mode(stat.mode, &record), ..record };
        }
    }
    let session = session();
    let uid = if stat.uid == session.real_uid { 0 } else { stat.uid };
    let gid = if stat.gid == session.real_gid { 0 } else { stat.gid };
    Meta { uid, gid, mode: meta::plain_mode(stat.mode), rdev: stat.rdev }
}

/// Rewrites a `struct stat` the kernel filled for `source` to show the
/// guest's metadata.
pub unsafe fn present_stat(scratch: &mut Scratch, source: Source, stat: &mut Stat) {
    let shown = view(scratch, source, stat);
    stat.mode = shown.mode;
    stat.uid = shown.uid;
    stat.gid = shown.gid;
    stat.rdev = shown.rdev;
}

/// The same for a `struct statx`.
pub unsafe fn present_statx(scratch: &mut Scratch, source: Source, statx: &mut Statx) {
    let mut stat = Stat::default();
    stat.mode = statx.u16(STATX_MODE) as u32;
    stat.uid = statx.u32(STATX_UID);
    stat.gid = statx.u32(STATX_GID);
    stat.rdev = encode_dev(statx.u32(STATX_RDEV_MAJOR), statx.u32(STATX_RDEV_MINOR));
    let shown = view(scratch, source, &stat);
    statx.set_u16(STATX_MODE, shown.mode as u16);
    statx.set_u32(STATX_UID, shown.uid);
    statx.set_u32(STATX_GID, shown.gid);
    if shown.rdev != stat.rdev {
        let [major, minor] = decode_dev(shown.rdev);
        statx.set_u32(STATX_RDEV_MAJOR, major);
        statx.set_u32(STATX_RDEV_MINOR, minor);
    }
}

/// The kernel's `dev_t` encoding, as `mknod(2)` takes it.
fn encode_dev(major: u32, minor: u32) -> u64 {
    ((minor & 0xff) | (major & 0xfff) << 8 | (minor & !0xff) << 12) as u64
}

fn decode_dev(dev: u64) -> [u32; 2] {
    let dev = dev as u32;
    [(dev & 0xfff00) >> 8, (dev & 0xff) | ((dev >> 12) & 0xfff00)]
}

/// Stores `meta` for a host inode of type `host_kind`: the record when one
/// is needed, and the host permissions that go with it. With `keep`, or
/// when the file has stored capabilities, the record is kept whatever it
/// holds.
// --- records read lately -----------------------------------------------------
//
// Permission checks and stat read the records of the same files again and
// again. A record read is kept with its inode and the session's count of
// record writes; any write in the session makes every kept record stale.

const RECENT: usize = 64;

#[derive(Clone, Copy)]
struct Recent {
    dev: u64,
    ino: u64,
    generation: u64,
    record: Meta,
}

static RECENTLY_READ: crate::state::Global<[Option<Recent>; RECENT]> = crate::state::Global::new([None; RECENT]);
static RECENT_LOCK: core::sync::atomic::AtomicBool = core::sync::atomic::AtomicBool::new(false);

fn with_recent<R>(f: impl FnOnce(&mut [Option<Recent>; RECENT]) -> R) -> R {
    use core::sync::atomic::Ordering;
    while RECENT_LOCK.compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() {
        core::hint::spin_loop();
    }
    // SAFETY: the lock gives exclusive access; nothing in `f` takes it.
    let result = f(unsafe { &mut *RECENTLY_READ.get() });
    RECENT_LOCK.store(false, Ordering::Release);
    result
}

/// The one place an inode's record may be kept.
fn recent_slot(stat: &Stat) -> usize {
    (stat.ino ^ stat.dev.rotate_left(17)) as usize % RECENT
}

fn recently_read(stat: &Stat, generation: u64) -> Option<Meta> {
    let slot = recent_slot(stat);
    with_recent(|recent| match recent[slot] {
        Some(entry) if entry.dev == stat.dev && entry.ino == stat.ino && entry.generation == generation => Some(entry.record),
        _ => None,
    })
}

fn remember(stat: &Stat, generation: u64, record: Meta) {
    let slot = recent_slot(stat);
    with_recent(|recent| recent[slot] = Some(Recent { dev: stat.dev, ino: stat.ino, generation, record }));
}

/// `view` of the file at the absolute host path `path` (not followed when
/// it is a link) or open on `fd`, with no scratch memory.
pub unsafe fn view_direct(target: Direct, stat: &Stat) -> Meta {
    if meta::marked(stat.mode) {
        let generation = crate::shared::record_writes();
        if let Some(record) = recently_read(stat, generation) {
            return Meta { mode: meta::recorded_mode(stat.mode, &record), ..record };
        }
        let mut bytes = [0u8; RECORD_LEN];
        let read = match target {
            Direct::Path(path) => sys!(nr::LGETXATTR, path, NAME.as_ptr(), bytes.as_mut_ptr(), RECORD_LEN),
            Direct::Fd(fd) => match sys!(nr::FGETXATTR, fd, NAME.as_ptr(), bytes.as_mut_ptr(), RECORD_LEN) {
                // A path descriptor: through its procfs name.
                Err(EBADF) => {
                    let mut name = PathBuf::new();
                    let _ = name.set(b"/proc/self/fd/").and_then(|_| push_decimal(&mut name, fd as u32 as u64));
                    sys!(nr::GETXATTR, name.as_ptr(), NAME.as_ptr(), bytes.as_mut_ptr(), RECORD_LEN)
                }
                result => result,
            },
        };
        if let Some(record) = read.ok().and_then(|len| Meta::decode(&bytes[..len])) {
            remember(stat, generation, record);
            return Meta { mode: meta::recorded_mode(stat.mode, &record), ..record };
        }
    }
    let session = session();
    let uid = if stat.uid == session.real_uid { 0 } else { stat.uid };
    let gid = if stat.gid == session.real_gid { 0 } else { stat.gid };
    Meta { uid, gid, mode: meta::plain_mode(stat.mode), rdev: stat.rdev }
}

/// A file named without scratch memory, for `view_direct`.
#[derive(Clone, Copy)]
pub enum Direct {
    Path(usize),
    Fd(i32),
}

/// Writes to `scratch` the directory the last component of `path` lies
/// in, relative to the same directory descriptor, and returns it as a
/// NUL-terminated string.
pub unsafe fn parent_path(scratch: &mut Scratch, path: usize) -> Result<usize, i32> {
    let len = user::read_cstr(path, &mut scratch.name)?;
    let mut end = len;
    while end > 1 && scratch.name[end - 1] == b'/' {
        end -= 1;
    }
    match scratch.name[..end].iter().rposition(|byte| *byte == b'/') {
        Some(0) => scratch.path.set(b"/")?,
        Some(at) => scratch.path.set(&scratch.name[..at])?,
        None => scratch.path.set(b".")?,
    }
    Ok(scratch.path.as_ptr() as usize)
}

unsafe fn write(scratch: &mut Scratch, source: Source, host_kind: u32, was_marked: bool, meta: &Meta, keep: bool) -> Res {
    let result = write_record(scratch, source, host_kind, was_marked, meta, keep);
    // After the write: a reader that saw the count before it reads again.
    crate::shared::record_written();
    result
}

unsafe fn write_record(scratch: &mut Scratch, source: Source, host_kind: u32, was_marked: bool, meta: &Meta, keep: bool) -> Res {
    if in_share(source) {
        // A shared folder keeps host semantics: permissions only, and no
        // ownership the host cannot hold.
        return match source {
            Source::Fd(fd) => sys!(nr::FCHMOD, fd, meta.mode & 0o7777),
            Source::At(dirfd, path) => sys!(nr::FCHMODAT, dirfd, path, meta.mode & 0o7777),
        }
        .map(|_| 0);
    }
    let (path, follow) = path_of(source, &mut scratch.path, &mut scratch.name)?;
    let (mut real, mut record) = meta::host_form(host_kind, meta);
    if !record && matches!(host_kind, S_IFREG | S_IFDIR) && (keep || (was_marked && crate::caps::recorded(path, follow))) {
        real = meta::host_form_recorded(host_kind, meta);
        record = true;
    }
    let chmod = || match source {
        Source::Fd(fd) => sys!(nr::FCHMOD, fd, real),
        Source::At(..) => sys!(nr::FCHMODAT, AT_FDCWD, path, real),
    };
    if record {
        // The record first: until the marker is set it is not read.
        let number = if follow { nr::SETXATTR } else { nr::LSETXATTR };
        let set = || sys!(number, path, NAME.as_ptr(), meta.encode().as_ptr(), RECORD_LEN, XATTR_CREATE_OR_REPLACE);
        if let Err(EACCES) = set() {
            // Changing a user attribute takes write permission, which a file
            // created with mode 0 (as dpkg does) does not give its owner yet.
            let mut stat = Stat::default();
            match source {
                Source::Fd(fd) => sys::fstat(fd, &mut stat)?,
                Source::At(..) => sys!(nr::NEWFSTATAT, AT_FDCWD, path, &mut stat as *mut Stat, if follow { 0 } else { AT_SYMLINK_NOFOLLOW })?,
            };
            let writable = (stat.mode & 0o7777 & !MARK_BIT) | 0o600;
            match source {
                Source::Fd(fd) => sys!(nr::FCHMOD, fd, writable)?,
                Source::At(..) => sys!(nr::FCHMODAT, AT_FDCWD, path, writable)?,
            };
            set()?;
        }
        chmod()?;
    } else {
        // The marker first: once it is gone the record is not read.
        chmod()?;
        if was_marked {
            let number = if follow { nr::REMOVEXATTR } else { nr::LREMOVEXATTR };
            let _ = sys!(number, path, NAME.as_ptr());
        }
    }
    Ok(0)
}

pub(crate) fn in_share(source: Source) -> bool {
    match source {
        Source::Fd(fd) => crate::fs::in_share(fd as usize, b"\0".as_ptr() as usize),
        Source::At(dirfd, path) => crate::fs::in_share(dirfd, path),
    }
}

pub(crate) unsafe fn stat_of(source: Source, follow: bool) -> Result<Stat, i32> {
    let mut stat = Stat::default();
    match source {
        Source::Fd(fd) => sys::fstat(fd, &mut stat)?,
        Source::At(dirfd, path) => {
            let flags = if follow { 0 } else { AT_SYMLINK_NOFOLLOW } | if user::read::<u8>(path)? == 0 { AT_EMPTY_PATH } else { 0 };
            sys!(nr::NEWFSTATAT, dirfd, path, &mut stat as *mut Stat, flags)?
        }
    };
    Ok(stat)
}

/// Errors that root would not have seen become success when the guest
/// holds the capability that grants the operation, as under fake root: the
/// host refuses because the file belongs to another Android user (a
/// bind-mounted host node, for one).
pub fn as_root(result: Res, capability: u32) -> Res {
    pretend(result, capability, false)
}

/// `as_root` for storing metadata, where a file system without extended
/// attributes is one more refusal root would not have met.
fn as_root_storing(result: Res, capability: u32) -> Res {
    pretend(result, capability, true)
}

fn pretend(result: Res, capability: u32, unsupported: bool) -> Res {
    match result {
        Err(EPERM) | Err(EACCES) if state::with(|state| state.creds.capable(capability)) => Ok(0),
        Err(ENOTSUP) if unsupported && state::with(|state| state.creds.capable(capability)) => Ok(0),
        result => result,
    }
}

fn in_groups(gid: u32) -> bool {
    state::with(|state| state.creds.egid == gid || state.creds.groups().contains(&gid))
}

/// `chown`, `lchown`, `fchown`, `fchownat`.
pub unsafe fn chown(scratch: &mut Scratch, source: Source, follow: bool, uid: u32, gid: u32) -> Res {
    let stat = stat_of(source, follow)?;
    if stat.mode & S_IFMT == S_IFDIR {
        crate::shared::directory_meta_changed();
    }
    let current = view(scratch, source, &stat);
    let (root, fsuid) = state::with(|state| (state.creds.capable(CAP_CHOWN), state.creds.fsuid));
    if !root {
        if uid != KEEP && uid != current.uid {
            return Err(EPERM);
        }
        if gid != KEEP && gid != current.gid && (fsuid != current.uid || !in_groups(gid)) {
            return Err(EPERM);
        }
    }
    let kind = stat.mode & S_IFMT;
    if kind != S_IFDIR && meta::marked(stat.mode) && stat.uid == session().real_uid && !in_share(source) {
        // Linux drops the capabilities of anything but a directory on
        // every chown, even one that changes nothing.
        crate::caps::forget(scratch, source);
    }
    if kind == S_IFLNK || (uid == KEEP && gid == KEEP) {
        // A symbolic link cannot carry a record; it stays root's.
        return Ok(0);
    }
    let next = Meta {
        uid: if uid == KEEP { current.uid } else { uid },
        gid: if gid == KEEP { current.gid } else { gid },
        mode: meta::mode_after_chown(current.mode),
        rdev: current.rdev,
    };
    if next == current {
        return Ok(0);
    }
    if stat.uid != session().real_uid {
        // Not the session's file: nothing can be stored on it.
        return as_root_storing(Err(EPERM), CAP_CHOWN);
    }
    as_root_storing(write(scratch, source, kind, meta::marked(stat.mode), &next, false), CAP_CHOWN)
}

/// `chmod`, `fchmod`, `fchmodat`, `fchmodat2`.
pub unsafe fn chmod(scratch: &mut Scratch, source: Source, follow: bool, mode: u32) -> Res {
    let stat = stat_of(source, follow)?;
    if stat.mode & S_IFMT == S_IFDIR {
        crate::shared::directory_meta_changed();
    }
    let current = view(scratch, source, &stat);
    let (owner_ok, fsuid) = state::with(|state| (state.creds.capable(CAP_FOWNER), state.creds.fsuid));
    if !owner_ok && fsuid != current.uid {
        return Err(EPERM);
    }
    let kind = stat.mode & S_IFMT;
    if kind == S_IFLNK {
        return Err(ENOTSUP);
    }
    let next = Meta { mode: (current.mode & S_IFMT) | (mode & 0o7777), ..current };
    if stat.uid != session().real_uid {
        let result = match source {
            Source::Fd(fd) => sys!(nr::FCHMOD, fd, mode),
            Source::At(dirfd, path) => sys!(nr::FCHMODAT, dirfd, path, mode),
        };
        return as_root_storing(result, CAP_FOWNER);
    }
    as_root_storing(write(scratch, source, kind, meta::marked(stat.mode), &next, false), CAP_FOWNER)
}

/// Records the creator of a file just made, when that is not root.
pub unsafe fn created(scratch: &mut Scratch, source: Source) -> Result<(), i32> {
    let (uid, gid) = state::with(|state| (state.creds.fsuid, state.creds.fsgid));
    if uid == 0 && gid == 0 {
        return Ok(());
    }
    if in_share(source) {
        return Ok(());
    }
    let stat = stat_of(source, false)?;
    let kind = stat.mode & S_IFMT;
    if kind != S_IFREG && kind != S_IFDIR {
        return Ok(());
    }
    let next = Meta { uid, gid, mode: stat.mode, rdev: 0 };
    let _ = write(scratch, source, kind, false, &next, false);
    Ok(())
}

/// A new directory whose mode leaves its owner out needs a record, as the
/// host keeps owner access to every directory.
pub unsafe fn directory_made(scratch: &mut Scratch, source: Source, mode: u32) -> Result<(), i32> {
    let (uid, gid) = state::with(|state| (state.creds.fsuid, state.creds.fsgid));
    if uid == 0 && gid == 0 && mode & 0o700 == 0o700 {
        return Ok(());
    }
    if in_share(source) {
        return Ok(());
    }
    let stat = stat_of(source, false)?;
    // The kernel applied the umask to the permissions it was given.
    let granted = (stat.mode & 0o7777) & (mode | !0o700);
    let next = Meta { uid, gid, mode: S_IFDIR | granted, rdev: 0 };
    let _ = write(scratch, source, S_IFDIR, false, &next, false);
    Ok(())
}

/// `mknod` of a character or block device: a regular file with a record.
pub unsafe fn mknod_device(scratch: &mut Scratch, dirfd: usize, path: usize, mode: u32, dev: u64) -> Res {
    if !state::with(|state| state.creds.capable(CAP_MKNOD)) {
        return Err(EPERM);
    }
    if crate::fs::in_share(dirfd, path) {
        return Err(EPERM);
    }
    let (uid, gid) = state::with(|state| (state.creds.fsuid, state.creds.fsgid));
    let fd = sys!(nr::OPENAT, dirfd, path, O_CREAT | O_EXCL | 1 | O_CLOEXEC | O_NOFOLLOW, mode & 0o7777)? as i32;
    let mut stat = Stat::default();
    let stored = sys::fstat(fd, &mut stat).and_then(|_| {
        let next = Meta { uid, gid, mode: (mode & S_IFMT) | (stat.mode & 0o7777), rdev: dev };
        write(scratch, Source::Fd(fd), S_IFREG, false, &next, false)
    });
    sys::close(fd);
    if stored.is_err() {
        let _ = sys!(nr::UNLINKAT, dirfd, path, 0);
        return Err(EPERM);
    }
    Ok(0)
}

pub fn is_device(mode: u32) -> bool {
    matches!(mode & S_IFMT, S_IFCHR | S_IFBLK)
}
