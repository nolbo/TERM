//! Permission checks on the guest's ownership and modes (see `ue2_core::dac`).
//!
//! The Android user owns every file of a session, so the kernel alone
//! would let an ordinary guest user write root's files. For a caller
//! without the capabilities that bypass permission bits, the engine checks
//! search permission on every directory a path walks through (from the
//! resolver, `fs::HostFs`) and the permission each call needs on its
//! object or the directory it changes, and refuses before the kernel acts.
//! A guest root (`CAP_DAC_OVERRIDE`, `CAP_DAC_READ_SEARCH`) pays nothing.
//! Shared folders keep host semantics, as for ownership: nothing in them
//! is checked here.

use core::sync::atomic::{AtomicBool, Ordering};
use ue2_core::abi::*;
use ue2_core::creds::Creds;
use ue2_core::dac::{self, Who, MAY_EXEC, MAY_READ, MAY_WRITE};
use ue2_core::errno::{EACCES, EPERM};
use ue2_core::meta::{Meta, S_IFDIR, S_IFMT};
use ue2_core::dircache::KEY_MAX;
use ue2_core::path::PathBuf;
use ue2_core::syscalls::nr;

use crate::links;
use crate::meta::{self, Scratch, Source};
use crate::shared;
use crate::state::{self, Global};
use crate::sys::{sys, Stat};
use crate::user;

const S_IFLNK: u32 = 0o120000;
const SEARCH_SLOTS: usize = 32;

/// The caller's credentials.
pub fn creds() -> Creds {
    state::with(|state| state.creds)
}

/// Whether the caller's path walks need search checks.
pub fn checks_search(creds: &Creds) -> bool {
    !Who::effective(creds).searches_everything()
}

// --- the directories a process has looked at ----------------------------------

#[derive(Clone, Copy)]
struct Seen {
    len: u8,
    key: [u8; KEY_MAX],
    uid: u32,
    gid: u32,
    mode: u32,
}

struct SearchCache {
    /// Session counters the entries are valid for: renames, removals and
    /// changes of directory ownership or mode.
    epoch: [u64; 3],
    next: usize,
    entries: [Seen; SEARCH_SLOTS],
}

static SEARCH: Global<SearchCache> =
    Global::new(SearchCache { epoch: [0; 3], next: 0, entries: [Seen { len: 0, key: [0; KEY_MAX], uid: 0, gid: 0, mode: 0 }; SEARCH_SLOTS] });
static SEARCH_LOCK: AtomicBool = AtomicBool::new(false);

fn with_search<R>(f: impl FnOnce(&mut SearchCache) -> R) -> R {
    while SEARCH_LOCK.compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() {
        core::hint::spin_loop();
    }
    // SAFETY: the lock gives exclusive access and is never held across a
    // call that could take it again.
    let cache = unsafe { &mut *SEARCH.get() };
    let epoch = shared::dac_epoch();
    if cache.epoch != epoch {
        cache.epoch = epoch;
        for entry in &mut cache.entries {
            entry.len = 0;
        }
    }
    let result = f(cache);
    SEARCH_LOCK.store(false, Ordering::Release);
    result
}

/// What the guest sees of the directory at the canonical guest path `dir`:
/// owner, group and full mode. `None` for something that is not a
/// directory or cannot be examined: the kernel answers for those.
fn directory(dir: &[u8]) -> Option<(u32, u32, u32)> {
    if dir.len() <= KEY_MAX {
        let hit = with_search(|cache| {
            cache.entries.iter().find(|entry| entry.len as usize == dir.len() && &entry.key[..dir.len()] == dir).map(|entry| (entry.uid, entry.gid, entry.mode))
        });
        if hit.is_some() {
            return hit;
        }
    }
    let mut host = PathBuf::new();
    state::ns().to_host(dir, &mut host).ok()?;
    if in_shared_folder(host.as_bytes()) {
        return None;
    }
    let mut stat = Stat::default();
    sys!(nr::NEWFSTATAT, AT_FDCWD, host.as_ptr(), &mut stat as *mut Stat, 0).ok()?;
    if stat.mode & S_IFMT != S_IFDIR {
        return None;
    }
    let mut scratch = Scratch::new();
    // SAFETY: the path is engine memory and NUL-terminated.
    let shown = unsafe { meta::view(&mut scratch, Source::At(AT_FDCWD as usize, host.as_ptr() as usize), &stat) };
    let found = (shown.uid, shown.gid, shown.mode);
    if dir.len() <= KEY_MAX {
        with_search(|cache| {
            let slot = cache.next % SEARCH_SLOTS;
            cache.next = cache.next.wrapping_add(1);
            let entry = &mut cache.entries[slot];
            entry.key[..dir.len()].copy_from_slice(dir);
            entry.len = dir.len() as u8;
            (entry.uid, entry.gid, entry.mode) = found;
        });
    }
    Some(found)
}

/// Whether the host path lies in a shared folder (`--share`).
fn in_shared_folder(host: &[u8]) -> bool {
    state::ns().binds.iter().any(|bind| {
        let prefix = bind.host.strip_suffix(b"/").unwrap_or(bind.host);
        bind.share && host.starts_with(prefix) && (host.len() == prefix.len() || host[prefix.len()] == b'/')
    })
}

/// Whether `(dirfd, path)` lies in a shared folder, where host semantics hold.
unsafe fn shared(dirfd: usize, path: usize) -> bool {
    meta::in_share(Source::At(dirfd, path))
}

/// Whether `creds` may look names up in the canonical guest directory `dir`.
pub fn may_search(creds: &Creds, dir: &[u8]) -> bool {
    match directory(dir) {
        Some((uid, gid, mode)) => dac::permits(&Who::effective(creds), uid, gid, mode, MAY_EXEC),
        None => true,
    }
}

/// Whether every directory on the canonical guest path `dir`, itself
/// included, lets anyone search it: a cached directory with this property
/// may be used by any caller without walking it again.
pub fn everyone_searches(dir: &[u8]) -> bool {
    let mut end = 0;
    loop {
        let prefix = if end == 0 { &b"/"[..] } else { &dir[..end] };
        match directory(prefix) {
            Some((_, _, mode)) if mode & 0o001 != 0 => {}
            _ => return false,
        }
        if end == dir.len() || dir == b"/" {
            return true;
        }
        end = dir[end + 1..].iter().position(|byte| *byte == b'/').map_or(dir.len(), |at| end + 1 + at);
    }
}

// --- the objects of calls -------------------------------------------------------

/// The guest's view of `(dirfd, path)`, an emulated hard link's data's
/// for a link stub, or the kernel's error.
unsafe fn object(scratch: &mut Scratch, dirfd: usize, path: usize, follow: bool) -> Result<Meta, i32> {
    let source = Source::At(dirfd, path);
    let stat = meta::stat_of(source, follow)?;
    if let Some(stub) = links::stub_of(&stat) {
        let (store, data) = links::data_at(stub);
        let data_source = Source::At(store, data.ptr());
        let data_stat = meta::stat_of(data_source, false)?;
        return Ok(meta::view(scratch, data_source, &data_stat));
    }
    Ok(meta::view(scratch, source, &stat))
}

/// The directory `path` names its last component in, relative to `dirfd`,
/// written to `out`.
unsafe fn parent_of(path: usize, out: &mut PathBuf) -> Result<(), i32> {
    let mut name = [0u8; ue2_core::path::PATH_MAX];
    let len = user::read_cstr(path, &mut name)?;
    let mut end = len;
    while end > 1 && name[end - 1] == b'/' {
        end -= 1;
    }
    match name[..end].iter().rposition(|byte| *byte == b'/') {
        Some(0) => out.set(b"/"),
        Some(at) => out.set(&name[..at]),
        None => out.set(b"."),
    }
}

/// The guest's view of the directory `path` would create or remove its
/// last component in.
unsafe fn parent(scratch: &mut Scratch, dirfd: usize, path: usize) -> Result<Meta, i32> {
    let mut dir = PathBuf::new();
    parent_of(path, &mut dir)?;
    object(scratch, dirfd, dir.as_ptr() as usize, true)
}

/// Refuses unless the caller may access `(dirfd, path)` as `want`; a
/// missing object is left to the kernel.
pub unsafe fn check(scratch: &mut Scratch, creds: &Creds, dirfd: usize, path: usize, follow: bool, want: u32) -> Result<(), i32> {
    let who = Who::effective(creds);
    if (who.overrides() && want & MAY_EXEC == 0) || shared(dirfd, path) {
        return Ok(());
    }
    match object(scratch, dirfd, path, follow) {
        Ok(shown) if shown.mode & S_IFMT != S_IFLNK && !dac::permits(&who, shown.uid, shown.gid, shown.mode, want) => Err(EACCES),
        _ => Ok(()),
    }
}

/// Refuses unless the caller may add an entry to the directory `path`
/// names its last component in.
pub unsafe fn check_create(scratch: &mut Scratch, creds: &Creds, dirfd: usize, path: usize) -> Result<(), i32> {
    let who = Who::effective(creds);
    if who.overrides() || shared(dirfd, path) {
        return Ok(());
    }
    match parent(scratch, dirfd, path) {
        Ok(dir) if !dac::permits(&who, dir.uid, dir.gid, dir.mode, MAY_WRITE | MAY_EXEC) => Err(EACCES),
        _ => Ok(()),
    }
}

/// Refuses unless the caller may remove (or rename away) the entry
/// `(dirfd, path)`: write and search in its directory, and in a sticky
/// directory ownership of the entry or the directory.
pub unsafe fn check_remove(scratch: &mut Scratch, creds: &Creds, dirfd: usize, path: usize) -> Result<(), i32> {
    let who = Who::effective(creds);
    if (who.overrides() && creds.capable(ue2_core::creds::CAP_FOWNER)) || shared(dirfd, path) {
        return Ok(());
    }
    let Ok(dir) = parent(scratch, dirfd, path) else { return Ok(()) };
    if !who.overrides() && !dac::permits(&who, dir.uid, dir.gid, dir.mode, MAY_WRITE | MAY_EXEC) {
        return Err(EACCES);
    }
    if dir.mode & 0o1000 != 0 {
        if let Ok(entry) = object(scratch, dirfd, path, false) {
            if !dac::sticky_permits(&who, dir.uid, dir.mode, entry.uid) {
                return Err(EPERM);
            }
        }
    }
    Ok(())
}

/// The permission an `open` with these flags needs on an existing file.
pub fn open_wants(flags: u64) -> u32 {
    const O_TRUNC: u64 = 0o1000;
    let mut want = match flags & O_ACCMODE {
        0 => MAY_READ,
        1 => MAY_WRITE,
        _ => MAY_READ | MAY_WRITE,
    };
    if flags & O_TRUNC != 0 {
        want |= MAY_WRITE;
    }
    want
}

/// `open`: the file's permissions, or the directory's when it is created.
pub unsafe fn check_open(scratch: &mut Scratch, creds: &Creds, dirfd: usize, path: usize, flags: u64, follow: bool) -> Result<(), i32> {
    if flags & O_PATH != 0 || Who::effective(creds).overrides() || shared(dirfd, path) {
        return Ok(());
    }
    match object(scratch, dirfd, path, follow) {
        Ok(shown) if shown.mode & S_IFMT == S_IFLNK => Ok(()),
        // An exclusive create of something that exists fails anyway.
        Ok(_) if flags & (O_CREAT | O_EXCL) == O_CREAT | O_EXCL => Ok(()),
        Ok(shown) if !dac::permits(&Who::effective(creds), shown.uid, shown.gid, shown.mode, open_wants(flags)) => Err(EACCES),
        Ok(_) => Ok(()),
        Err(_) if flags & O_CREAT != 0 => check_create(scratch, creds, dirfd, path),
        Err(_) => Ok(()),
    }
}

/// Whether the guest may open `(dirfd, path)` with `flags` although its
/// Android owner's bits refuse: the guest's view grants it.
pub unsafe fn grants_open(scratch: &mut Scratch, creds: &Creds, dirfd: usize, path: usize, flags: u64) -> bool {
    match object(scratch, dirfd, path, flags & O_NOFOLLOW == 0) {
        Ok(shown) => dac::permits(&Who::effective(creds), shown.uid, shown.gid, shown.mode, open_wants(flags)),
        Err(_) => false,
    }
}

/// Executing the regular file with the guest view `shown`.
pub fn may_exec(creds: &Creds, shown: &Meta) -> bool {
    dac::permits(&Who::effective(creds), shown.uid, shown.gid, shown.mode, MAY_EXEC)
}

/// `access(2)`: `Some(answer)` when the guest's view decides, `None` when
/// the caller bypasses the bits and the kernel's answer stands.
pub unsafe fn access(scratch: &mut Scratch, creds: &Creds, dirfd: usize, path: usize, mode: usize, flags: u64) -> Option<Result<(), i32>> {
    const AT_EACCESS: u64 = 0x200;
    let who = if flags & AT_EACCESS != 0 { Who::effective(creds) } else { Who::real(creds) };
    if who.overrides() || shared(dirfd, path) {
        return None;
    }
    let shown = match object(scratch, dirfd, path, flags & AT_SYMLINK_NOFOLLOW == 0) {
        Ok(shown) => shown,
        Err(errno) => return Some(Err(errno)),
    };
    let want = (mode & 7) as u32;
    Some(if want == 0 || dac::permits(&who, shown.uid, shown.gid, shown.mode, want) { Ok(()) } else { Err(EACCES) })
}

/// `utimensat`: explicit times need the owner, the current time the owner
/// or write permission (CAP_FOWNER and CAP_DAC_OVERRIDE as in the kernel).
pub unsafe fn check_times(scratch: &mut Scratch, creds: &Creds, dirfd: usize, path: usize, follow: bool, explicit: bool) -> Result<(), i32> {
    let who = Who::effective(creds);
    if shared(dirfd, path) {
        return Ok(());
    }
    let Ok(shown) = object(scratch, dirfd, path, follow) else { return Ok(()) };
    if dac::owns(&who, shown.uid) {
        return Ok(());
    }
    if explicit {
        return Err(EPERM);
    }
    if dac::permits(&who, shown.uid, shown.gid, shown.mode, MAY_WRITE) {
        Ok(())
    } else {
        Err(EACCES)
    }
}

/// `rename` of a directory into another directory changes its `..`, which
/// takes write permission on the directory itself.
pub unsafe fn check_move(scratch: &mut Scratch, creds: &Creds, old_dirfd: usize, old: usize, new_dirfd: usize, new: usize) -> Result<(), i32> {
    let who = Who::effective(creds);
    if who.overrides() || shared(old_dirfd, old) {
        return Ok(());
    }
    let Ok(moved) = object(scratch, old_dirfd, old, false) else { return Ok(()) };
    if moved.mode & S_IFMT != S_IFDIR {
        return Ok(());
    }
    let (mut from, mut to) = (PathBuf::new(), PathBuf::new());
    parent_of(old, &mut from)?;
    parent_of(new, &mut to)?;
    let from = meta::stat_of(Source::At(old_dirfd, from.as_ptr() as usize), true);
    let to = meta::stat_of(Source::At(new_dirfd, to.as_ptr() as usize), true);
    match (from, to) {
        (Ok(from), Ok(to)) if (from.dev, from.ino) != (to.dev, to.ino) && !dac::permits(&who, moved.uid, moved.gid, moved.mode, MAY_WRITE) => Err(EACCES),
        _ => Ok(()),
    }
}
