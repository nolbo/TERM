//! Guest path resolution against the real host file system.

use ue2_core::abi::*;
use ue2_core::errno::{EBADF, EINVAL, ENOENT};
use ue2_core::path::{self, Host, Link, PathBuf, Resolved, PATH_MAX};
use ue2_core::procfs::{self, Magic};
use ue2_core::syscalls::nr;

use crate::pool::Bufs;
use crate::state::{ns, session};
use crate::sys::{self, sys};
use crate::user;

/// Appends a decimal number.
pub fn push_decimal(out: &mut PathBuf, mut value: u64) -> Result<(), i32> {
    let mut digits = [0u8; 20];
    let mut at = digits.len();
    loop {
        at -= 1;
        digits[at] = b'0' + (value % 10) as u8;
        value /= 10;
        if value == 0 {
            break;
        }
    }
    out.push(&digits[at..])
}

/// The host as seen by the resolver: one `readlinkat` per question, plus
/// the procfs links that must be answered in guest terms.
pub struct HostFs<'a> {
    pub tmp: &'a mut PathBuf,
}

impl HostFs<'_> {
    /// Rewrites a host path in `target` as a guest path, if it has one.
    fn to_guest(&mut self, target: &mut [u8; PATH_MAX], len: usize) -> Option<usize> {
        if len == 0 || target[0] != b'/' || ns().to_guest(&target[..len], self.tmp) != Ok(true) {
            return None;
        }
        let guest = self.tmp.as_bytes();
        target[..guest.len()].copy_from_slice(guest);
        Some(guest.len())
    }

    fn magic(&mut self, magic: Magic, host: &PathBuf, target: &mut [u8; PATH_MAX]) -> Link {
        if let Magic::Exe(pid) = magic {
            if procfs::parse_pid(pid) == Some(sys::getpid()) {
                let exe = session().exe.as_bytes();
                target[..exe.len()].copy_from_slice(exe);
                return Link::Target(exe.len());
            }
            // Every process of a session keeps its program open on EXE_FD.
            let built = self
                .tmp
                .set(b"/proc/")
                .and_then(|_| self.tmp.push(pid))
                .and_then(|_| self.tmp.push(b"/fd/"))
                .and_then(|_| push_decimal(self.tmp, EXE_FD as u64));
            if built.is_ok() {
                if let Ok(len) = sys::readlink(self.tmp.as_ptr(), &mut target[..PATH_MAX - 1]) {
                    if let Some(len) = self.to_guest(target, len) {
                        return Link::Target(len);
                    }
                }
            }
        }
        match sys::readlink(host.as_ptr(), &mut target[..PATH_MAX - 1]) {
            // Not expressible in guest terms (a pipe, a host-only file):
            // leave the component alone and let the kernel follow it.
            Ok(len) => self.to_guest(target, len).map_or(Link::NotLink, Link::Target),
            Err(_) => Link::Unresolvable,
        }
    }
}

impl Host for HostFs<'_> {
    fn readlink(&mut self, guest: &[u8], host: &PathBuf, target: &mut [u8; PATH_MAX]) -> Link {
        if guest.starts_with(b"/proc/") {
            if let Some(magic) = procfs::classify(guest) {
                return self.magic(magic, host, target);
            }
        }
        match sys::readlink(host.as_ptr(), &mut target[..PATH_MAX - 1]) {
            Ok(len) => Link::Target(len),
            Err(EINVAL) => Link::NotLink,
            Err(_) => Link::Unresolvable,
        }
    }
}

/// Where the path of a system call ended up.
pub enum Loc {
    /// Resolved: use the host path with `AT_FDCWD`.
    Host,
    /// Outside the engine's concern: pass the original arguments through.
    Raw,
}

/// Resolves the `len` bytes in `bufs.upath` relative to `dirfd`.
pub fn resolve_buffered(bufs: &mut Bufs, out: &mut Resolved, dirfd: i32, len: usize, follow: bool) -> Result<Loc, i32> {
    let Bufs { scratch, upath, start, tmp, buf } = bufs;
    let path = &upath[..len];
    let ns = ns();
    if path.first() != Some(&b'/') {
        let dir_len = if dirfd == AT_FDCWD {
            // The kernel counts the terminator.
            sys!(nr::GETCWD, buf.as_mut_ptr(), PATH_MAX)?.saturating_sub(1)
        } else {
            tmp.set(b"/proc/self/fd/")?;
            push_decimal(tmp, dirfd as u32 as u64)?;
            sys::readlink(tmp.as_ptr(), &mut buf[..PATH_MAX - 1]).map_err(|_| EBADF)?
        };
        // A directory that has no guest name (unreachable, or inherited
        // from outside the session) is left to the kernel.
        if dir_len == 0 || buf[0] != b'/' || !ns.to_guest(&buf[..dir_len], start)? {
            return Ok(Loc::Raw);
        }
    }
    let mut host = HostFs { tmp };
    path::resolve(&ns, &mut host, start.as_bytes(), path, follow, scratch, out)?;
    Ok(Loc::Host)
}

/// Resolves the guest string at `ptr` relative to `dirfd`.
///
/// # Safety
///
/// `ptr` is a guest pointer; see the `user` module.
pub unsafe fn resolve_user(
    bufs: &mut Bufs,
    out: &mut Resolved,
    dirfd: i32,
    ptr: usize,
    follow: bool,
    allow_empty: bool,
) -> Result<Loc, i32> {
    let len = user::read_cstr(ptr, &mut bufs.upath)?;
    if len == 0 {
        return if allow_empty { Ok(Loc::Raw) } else { Err(ENOENT) };
    }
    resolve_buffered(bufs, out, dirfd, len, follow)
}
