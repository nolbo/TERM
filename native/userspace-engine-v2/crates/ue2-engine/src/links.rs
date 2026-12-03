//! Emulated hard links (see `ue2_core::links` for the representation).
//!
//! Only sessions with a link store use this, and only for the files that
//! actually have several names; everything else takes no extra system call.

use ue2_core::abi::*;
use ue2_core::errno::{ENOENT, EPERM};
use ue2_core::links::{self, Stub, STUB_MODE};
use ue2_core::state::{FLAG_FORCE_LINK_EMULATION, FLAG_LINK_STORE};
use ue2_core::syscalls::nr;

use crate::state::session;
use crate::sys::{self, sys, Res, Stat, Statx, STATX_MODE, STATX_MTIME, STATX_NLINK, STATX_SIZE, S_IFMT, S_IFREG};

const O_WRONLY: u64 = 1;
const UTIME_OMIT: i64 = (1 << 30) - 2;
const RENAME_EXCHANGE: usize = 2;
/// Slot numbers tried before giving up on adding a name.
const MAX_SLOTS: u64 = 1 << 16;

pub fn enabled() -> bool {
    session().flags & FLAG_LINK_STORE != 0
}

fn forced() -> bool {
    session().flags & FLAG_FORCE_LINK_EMULATION != 0
}

/// A NUL-terminated name relative to the store.
struct Name([u8; 64]);

impl Name {
    fn object(object: u64) -> Self {
        let mut name = [0u8; 64];
        links::name(object, None, &mut name);
        Self(name)
    }
    fn data(object: u64) -> Self {
        let mut name = [0u8; 64];
        links::name(object, Some(b"data"), &mut name);
        Self(name)
    }
    fn slot(object: u64, slot: u64) -> Self {
        let mut leaf = [0u8; 20];
        let len = links::slot_leaf(slot, &mut leaf);
        let mut name = [0u8; 64];
        links::name(object, Some(&leaf[..len]), &mut name);
        Self(name)
    }
    fn ptr(&self) -> usize {
        self.0.as_ptr() as usize
    }
}

/// The names an object has.
fn count(object: u64) -> Result<u32, i32> {
    let mut stat = Stat::default();
    sys!(nr::NEWFSTATAT, LINK_STORE_FD, Name::object(object).ptr(), &mut stat as *mut Stat, 0)?;
    Ok(stat.nlink.saturating_sub(2))
}

/// Where the data of a stub is, as a `(dirfd, path)` pair for `*at` calls.
/// The name must stay alive for as long as the pair is used.
pub fn data_at(stub: Stub) -> (usize, DataName) {
    let name = DataName(Name::data(stub.object));
    (LINK_STORE_FD as usize, name)
}

pub struct DataName(Name);

impl DataName {
    pub fn ptr(&self) -> usize {
        self.0.ptr()
    }
}

/// Reads the stub a `(dirfd, path)` names, without following a link.
pub fn probe(dirfd: usize, path: usize, flags: u64) -> Option<Stub> {
    if !enabled() {
        return None;
    }
    let mut stat = Stat::default();
    sys!(nr::NEWFSTATAT, dirfd, path, &mut stat as *mut Stat, AT_SYMLINK_NOFOLLOW | (flags & AT_EMPTY_PATH)).ok()?;
    stub_of(&stat)
}

pub fn stub_of(stat: &Stat) -> Option<Stub> {
    if links::is_stub(stat.mode) {
        Stub::from_stat(stat.size, stat.times[2] as i64)
    } else {
        None
    }
}

/// When `stat` is a stub's, replaces it with the data's, link count
/// included.
///
/// Returns the stub when it replaced one, so that the caller can find the
/// data's other metadata.
pub fn fix_stat(stat: &mut Stat) -> Result<Option<Stub>, i32> {
    if !enabled() || !links::is_stub(stat.mode) {
        return Ok(None);
    }
    let stub = Stub::from_stat(stat.size, stat.times[2] as i64).ok_or(ENOENT)?;
    sys!(nr::NEWFSTATAT, LINK_STORE_FD, Name::data(stub.object).ptr(), stat as *mut Stat, 0)?;
    stat.nlink = count(stub.object)?;
    Ok(Some(stub))
}

/// The same for a `struct statx`. `mask` and `flags` are the guest's.
pub fn fix_statx(statx: &mut Statx, flags: usize, mask: usize) -> Result<Option<Stub>, i32> {
    if !enabled() || !links::is_stub(statx.u16(STATX_MODE) as u32) {
        return Ok(None);
    }
    let stub = Stub::from_stat(statx.i64(STATX_SIZE), statx.i64(STATX_MTIME)).ok_or(ENOENT)?;
    let sync = flags & 0x6000;
    sys!(nr::STATX, LINK_STORE_FD, Name::data(stub.object).ptr(), sync, mask, statx as *mut Statx)?;
    statx.set_u32(STATX_NLINK, count(stub.object)?);
    Ok(Some(stub))
}

/// Extra `statx` fields the engine needs to recognise a stub.
pub fn statx_mask() -> usize {
    if enabled() {
        0x2 | 0x40 | 0x200 // STATX_MODE | STATX_MTIME | STATX_SIZE
    } else {
        0
    }
}

/// Opens the data of `stub`. `top` is the slot of the trap being handled.
pub fn open_data(top: Option<usize>, stub: Stub, flags: u64, mode: usize) -> Res {
    let flags = flags & !(O_CREAT | O_EXCL | O_NOFOLLOW);
    crate::pool::interruptible(top, nr::OPENAT, [LINK_STORE_FD as usize, Name::data(stub.object).ptr(), flags as usize, mode, 0, 0])
}

/// Writes a stub for `object` and `slot` at `(dirfd, path)`, which must
/// not exist.
fn write_stub(dirfd: usize, path: usize, object: u64, slot: u64) -> Res {
    let fd = sys!(nr::OPENAT, dirfd, path, O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW | O_CLOEXEC, 0)? as i32;
    let times: [i64; 4] = [0, UTIME_OMIT, slot as i64, 0];
    let written = sys!(nr::FTRUNCATE, fd, object)
        .and_then(|_| sys!(nr::UTIMENSAT, fd, 0, times.as_ptr(), 0))
        .and_then(|_| sys!(nr::FCHMOD, fd, STUB_MODE));
    sys::close(fd);
    if written.is_err() {
        let _ = sys!(nr::UNLINKAT, dirfd, path, 0);
    }
    written
}

/// Turns the regular file at `(dirfd, path)` into an object whose first
/// name is the same path. Returns the object number.
fn convert(dirfd: usize, path: usize, stat: &Stat) -> Result<u64, i32> {
    let object = stat.ino;
    let object_name = Name::object(object);
    match sys!(nr::MKDIRAT, LINK_STORE_FD, object_name.ptr(), 0o700) {
        Ok(_) => {}
        // Left by an interrupted release: no live object can own this
        // number, since its data file would be this very inode.
        Err(ue2_core::errno::EEXIST) => remove_slots(&object_name),
        Err(errno) => return Err(errno),
    }
    let undo = |data: bool| {
        if data {
            let _ = sys!(nr::UNLINKAT, LINK_STORE_FD, Name::data(object).ptr(), 0);
        }
        let _ = sys!(nr::UNLINKAT, LINK_STORE_FD, Name::slot(object, 0).ptr(), AT_REMOVEDIR);
        let _ = sys!(nr::UNLINKAT, LINK_STORE_FD, object_name.ptr(), AT_REMOVEDIR);
    };
    if let Err(errno) = sys!(nr::MKDIRAT, LINK_STORE_FD, Name::slot(object, 0).ptr(), 0o700) {
        undo(false);
        return Err(errno);
    }
    // Make the first name's stub where the data will go, then swap the two
    // in one step: the file never disappears from the guest's view.
    let data = Name::data(object);
    if let Err(errno) = write_stub(LINK_STORE_FD as usize, data.ptr(), object, 0) {
        undo(false);
        return Err(errno);
    }
    if let Err(errno) = sys!(nr::RENAMEAT2, dirfd, path, LINK_STORE_FD, data.ptr(), RENAME_EXCHANGE) {
        undo(true);
        return Err(errno);
    }
    Ok(object)
}

/// Removes every slot directory left in the object directory `object`,
/// whatever its number: the store's own listing names them.
fn remove_slots(object: &Name) {
    let Ok(dir) = sys!(nr::OPENAT, LINK_STORE_FD, object.ptr(), O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) else { return };
    let mut entries = [0u8; 4096];
    let mut leaf = [0u8; 21];
    // Slots are the decimal names; `data` is not one of them.
    crate::launch::for_each_entry(dir as i32, &mut entries, &mut |name| {
        if name.len() < leaf.len() {
            leaf[..name.len()].copy_from_slice(name);
            leaf[name.len()] = 0;
            let _ = sys!(nr::UNLINKAT, dir, leaf.as_ptr(), AT_REMOVEDIR);
        }
    });
    sys::close(dir as i32);
}

/// Gives `object` one more name, at `(dirfd, path)`.
fn add_name(object: u64, dirfd: usize, path: usize) -> Res {
    let mut slot = count(object)? as u64;
    loop {
        match sys!(nr::MKDIRAT, LINK_STORE_FD, Name::slot(object, slot).ptr(), 0o700) {
            Ok(_) => break,
            Err(ue2_core::errno::EEXIST) if slot < MAX_SLOTS => slot += 1,
            Err(errno) => return Err(errno),
        }
    }
    let drop_slot = || {
        let _ = sys!(nr::UNLINKAT, LINK_STORE_FD, Name::slot(object, slot).ptr(), AT_REMOVEDIR);
    };
    if let Err(errno) = write_stub(dirfd, path, object, slot) {
        drop_slot();
        return Err(errno);
    }
    // The last other name may have gone in the meantime.
    let mut stat = Stat::default();
    if sys!(nr::NEWFSTATAT, LINK_STORE_FD, Name::data(object).ptr(), &mut stat as *mut Stat, 0).is_err() {
        let _ = sys!(nr::UNLINKAT, dirfd, path, 0);
        drop_slot();
        return Err(ENOENT);
    }
    Ok(0)
}

/// `link(2)` where the host refuses one, or always when forced.
/// `host` performs the real call.
pub fn link(old: (usize, usize), new: (usize, usize), host: impl FnOnce() -> Res) -> Res {
    // Shared folders keep host semantics. A first name that this
    // environment does not own alone (in a shared folder, a bound file such
    // as the app's USB client, or outside the root and its directory binds)
    // is never emulated either: converting it would move a file others use
    // into this environment's store and leave a stub in its place.
    if !enabled() || crate::fs::in_share(new.0, new.1) || !crate::fs::owned(old.0, old.1) {
        return host();
    }
    if !forced() {
        match host() {
            Err(EPERM) | Err(ue2_core::errno::EACCES) => {}
            result => return result,
        }
    }
    let mut stat = Stat::default();
    sys!(nr::NEWFSTATAT, old.0, old.1, &mut stat as *mut Stat, AT_SYMLINK_NOFOLLOW)?;
    // The new name must not exist, as for the real call.
    let mut existing = Stat::default();
    if sys!(nr::NEWFSTATAT, new.0, new.1, &mut existing as *mut Stat, AT_SYMLINK_NOFOLLOW).is_ok() {
        return Err(ue2_core::errno::EEXIST);
    }
    let object = match stub_of(&stat) {
        Some(stub) => stub.object,
        None if stat.mode & S_IFMT == S_IFREG => convert(old.0, old.1, &stat)?,
        // Directories cannot be linked; links to symbolic links are not
        // emulated.
        None => return Err(EPERM),
    };
    add_name(object, new.0, new.1)
}

/// A name of `stub` was removed or replaced.
pub fn release(stub: Stub) {
    let _ = sys!(nr::UNLINKAT, LINK_STORE_FD, Name::slot(stub.object, stub.slot).ptr(), AT_REMOVEDIR);
    if count(stub.object) == Ok(0) {
        let _ = sys!(nr::UNLINKAT, LINK_STORE_FD, Name::data(stub.object).ptr(), 0);
        let _ = sys!(nr::UNLINKAT, LINK_STORE_FD, Name::object(stub.object).ptr(), AT_REMOVEDIR);
    }
}

/// An absolute host path for the data, for the few calls without an `*at`
/// form. `out` holds it.
pub fn absolute(store: usize, data: &DataName, out: &mut ue2_core::path::PathBuf) -> Result<usize, i32> {
    out.set(b"/proc/self/fd/")?;
    crate::fs::push_decimal(out, store as u64)?;
    out.push(b"/")?;
    let name = &data.0 .0;
    let len = name.iter().position(|byte| *byte == 0).unwrap_or(0);
    out.push(&name[..len])?;
    Ok(out.as_ptr() as usize)
}
