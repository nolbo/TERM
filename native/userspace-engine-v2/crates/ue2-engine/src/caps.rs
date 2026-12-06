//! File capabilities of the session's files (see `ue2_core::caps`).
//!
//! The guest's `security.capability` lives in `user.ue2.c`, and a file
//! that has one always carries the metadata marker, so that calls on
//! ordinary files never look for it. Files that are not the session's
//! (bound host files, shared folders) keep the kernel's answers.

use ue2_core::caps::{self, FileCaps, Fingerprint, Record, RECORD_MAX, RECORD_NAME, VALUE_MAX};
use ue2_core::creds::CAP_SETFCAP;
use ue2_core::errno::{EEXIST, EINVAL, ENODATA, EPERM, ERANGE};
use ue2_core::meta::{marked, S_IFDIR, S_IFMT, S_IFREG};
use ue2_core::syscalls::nr;

use crate::meta::{self, Scratch, Source};
use crate::state::{self, session};
use crate::sys::{sys, Res, Stat};
use crate::user;

const XATTR_CREATE: usize = 1;
const XATTR_REPLACE: usize = 2;

/// A guest call on `security.capability`.
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Op {
    Get,
    Set,
    Remove,
}

fn fingerprint(stat: &Stat) -> Fingerprint {
    Fingerprint { mtime_sec: stat.times[2] as i64, mtime_nsec: stat.times[3] as u32, size: stat.size }
}

/// Whether the engine answers for the capabilities of this file.
fn owned(source: Source, stat: &Stat) -> bool {
    stat.uid == session().real_uid && matches!(stat.mode & S_IFMT, S_IFREG | S_IFDIR) && !meta::in_share(source)
}

/// The record on a file, whether or not it still applies.
unsafe fn load(scratch: &mut Scratch, source: Source) -> Option<Record> {
    let (path, follow) = meta::host_path(scratch, source).ok()?;
    let number = if follow { nr::GETXATTR } else { nr::LGETXATTR };
    let mut bytes = [0u8; RECORD_MAX];
    let len = sys!(number, path, RECORD_NAME.as_ptr(), bytes.as_mut_ptr(), RECORD_MAX).ok()?;
    Record::decode(&bytes[..len])
}

/// Whether the file at `path` carries a record at all.
pub unsafe fn recorded(path: usize, follow: bool) -> bool {
    let number = if follow { nr::GETXATTR } else { nr::LGETXATTR };
    sys!(number, path, RECORD_NAME.as_ptr(), 0, 0).is_ok()
}

/// Drops the capabilities of a file, as Linux does on chown.
pub unsafe fn forget(scratch: &mut Scratch, source: Source) {
    if let Ok((path, follow)) = meta::host_path(scratch, source) {
        let number = if follow { nr::REMOVEXATTR } else { nr::LREMOVEXATTR };
        let _ = meta::owner_write(path, follow, || sys!(number, path, RECORD_NAME.as_ptr()));
    }
}

unsafe fn store(scratch: &mut Scratch, source: Source, stat: &Stat, value: &[u8]) -> Res {
    let mut bytes = [0u8; RECORD_MAX];
    let len = Record::new(fingerprint(stat), value).encode(&mut bytes);
    let (path, follow) = meta::host_path(scratch, source)?;
    let number = if follow { nr::SETXATTR } else { nr::LSETXATTR };
    meta::owner_write(path, follow, || sys!(number, path, RECORD_NAME.as_ptr(), bytes.as_ptr(), len, 0))?;
    meta::keep_record(scratch, source, stat)
}

/// The capabilities the guest sees on a file of the session: none unless
/// the marker is there and, for a regular file, it was not written since
/// they were set. A directory is never written, and its time changes with
/// its entries.
unsafe fn current(scratch: &mut Scratch, source: Source, stat: &Stat) -> Option<Record> {
    if !marked(stat.mode) {
        return None;
    }
    load(scratch, source).filter(|record| stat.mode & S_IFMT != S_IFREG || record.applies_to(fingerprint(stat)))
}

/// `getxattr`, `setxattr` or `removexattr` of `security.capability`, with
/// the guest's arguments `a`. `None` leaves the call to the kernel.
pub unsafe fn xattr(scratch: &mut Scratch, op: Op, source: Source, a: [usize; 6]) -> Option<Res> {
    let stat = match meta::stat_of(source, false) {
        Ok(stat) => stat,
        Err(errno) => return Some(Err(errno)),
    };
    if !owned(source, &stat) {
        return None;
    }
    let existing = current(scratch, source, &stat);
    Some(match op {
        Op::Get => match existing {
            None => Err(ENODATA),
            Some(record) => {
                let value = record.value();
                match a[3] {
                    0 => Ok(value.len()),
                    size if size < value.len() => Err(ERANGE),
                    _ => user::write_bytes(a[2], value).map(|_| value.len()),
                }
            }
        },
        Op::Set => (|| {
            let size = a[3];
            if size > VALUE_MAX {
                return Err(EINVAL);
            }
            let mut given = [0u8; VALUE_MAX];
            user::read_bytes(a[2], &mut given[..size])?;
            let mut value = [0u8; VALUE_MAX];
            let len = caps::normalize(&given[..size], &mut value)?;
            if !state::with(|state| state.creds.capable(CAP_SETFCAP)) {
                return Err(EPERM);
            }
            match (a[4] & (XATTR_CREATE | XATTR_REPLACE), existing.is_some()) {
                (XATTR_CREATE, true) => return Err(EEXIST),
                (XATTR_REPLACE, false) => return Err(ENODATA),
                _ => {}
            }
            store(scratch, source, &stat, &value[..len]).map(|_| 0)
        })(),
        Op::Remove => {
            if !state::with(|state| state.creds.capable(CAP_SETFCAP)) {
                Err(EPERM)
            } else if existing.is_none() {
                Err(ENODATA)
            } else {
                forget(scratch, source);
                Ok(0)
            }
        }
    })
}

/// Whether `listxattr` of the file must name `security.capability`.
pub unsafe fn listed(scratch: &mut Scratch, source: Source) -> bool {
    match meta::stat_of(source, false) {
        Ok(stat) => owned(source, &stat) && current(scratch, source, &stat).is_some(),
        Err(_) => false,
    }
}

/// The capabilities an exec of the program open on `fd` takes.
pub unsafe fn for_exec(scratch: &mut Scratch, fd: i32, stat: &Stat) -> Option<FileCaps> {
    let source = Source::Fd(fd);
    if !owned(source, stat) {
        return None;
    }
    current(scratch, source, stat).and_then(|record| caps::for_exec(record.value()))
}

/// Before a change of times: the capabilities to carry over it. Linux
/// keeps them, while the engine's record names the old time; a record
/// that no longer applies is dropped now, so that a time set back to the
/// old one cannot revive it.
pub unsafe fn before_times(scratch: &mut Scratch, source: Source, follow: bool) -> Option<Record> {
    let stat = meta::stat_of(source, follow).ok()?;
    if stat.mode & S_IFMT != S_IFREG || !marked(stat.mode) || !owned(source, &stat) {
        return None;
    }
    let record = load(scratch, source)?;
    if record.applies_to(fingerprint(&stat)) {
        Some(record)
    } else {
        forget(scratch, source);
        None
    }
}

/// After a change of times: the record follows the new time.
pub unsafe fn after_times(scratch: &mut Scratch, source: Source, follow: bool, record: Record) {
    if let Ok(stat) = meta::stat_of(source, follow) {
        let _ = store(scratch, source, &stat, record.value());
    }
}
