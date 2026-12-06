//! Guest path resolution against the real host file system.

use core::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use ue2_core::abi::*;
use ue2_core::dircache::{self, DirCache, HAS_BINDS, VIA_LINK};
use ue2_core::errno::{EBADF, EINVAL, ENOENT};
use ue2_core::path::{self, Host, Link, PathBuf, Resolved, PATH_MAX};
use ue2_core::procfs::{self, Magic};
use ue2_core::syscalls::nr;

use crate::pool::Bufs;
use crate::shared;
use crate::state::{ns, session, Global};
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
    /// The caller's credentials, when its walks need search checks.
    search: Option<ue2_core::creds::Creds>,
}

impl<'a> HostFs<'a> {
    pub fn new(tmp: &'a mut PathBuf) -> Self {
        let search = crate::state::with(|state| crate::dac::checks_search(&state.creds).then_some(state.creds));
        Self { tmp, search }
    }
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
            Ok(len) => {
                // The engine's snapshot of a status file stands for it.
                let len = match crate::procview::snapshot_link(&target[..len]) {
                    Some(path) => {
                        let (at, path_len) = (path.as_ptr() as usize - target.as_ptr() as usize, path.len());
                        target.copy_within(at..at + path_len, 0);
                        path_len
                    }
                    None => len,
                };
                self.to_guest(target, len).map_or(Link::NotLink, Link::Target)
            }
            Err(_) => Link::Unresolvable,
        }
    }
}

impl Host for HostFs<'_> {
    fn checks_search(&self) -> bool {
        self.search.is_some()
    }

    fn may_search(&mut self, dir: &[u8]) -> bool {
        self.search.as_ref().map_or(true, |creds| crate::dac::may_search(creds, dir))
    }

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
    let mut host = HostFs::new(tmp);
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

// --- the fast path ---------------------------------------------------------
//
// Most calls name a file in a directory the process has used before. For
// those the engine does not walk the path at all: it hands the kernel the
// cached directory descriptor and the final name. The final component is
// then the caller's concern: a call that must follow links asks without
// following first and falls back to full resolution only when it meets one.

static CACHE: Global<DirCache> = Global::new(DirCache::new());
static CACHE_LOCK: AtomicBool = AtomicBool::new(false);

pub fn lock_cache() {
    while CACHE_LOCK.compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() {
        core::hint::spin_loop();
    }
}

pub fn unlock_cache() {
    CACHE_LOCK.store(false, Ordering::Release);
}

fn with_cache<R>(f: impl FnOnce(&mut DirCache) -> R) -> R {
    lock_cache();
    // SAFETY: the lock gives exclusive access; the engine never runs guest
    // code while holding it, so it cannot be re-entered.
    let result = f(unsafe { &mut *CACHE.get() });
    unlock_cache();
    result
}

/// What is known about the current directory for single-name lookups, in
/// the low two bits of `CWD`. The remaining bits count changes of
/// directory, so that a classification computed before a change can never
/// be stored after it.
const CWD_UNKNOWN: u32 = 0;
/// Names in it can be handed to the kernel as they are.
const CWD_PLAIN: u32 = 1;
/// It has bind entries or lies in procfs: every name needs resolution.
const CWD_SPECIAL: u32 = 2;
const CWD_STATE: u32 = 3;
static CWD: AtomicU32 = AtomicU32::new(CWD_UNKNOWN);

/// Must be called whenever the current directory may have changed.
pub fn cwd_changed() {
    let _ = CWD.fetch_update(Ordering::AcqRel, Ordering::Acquire, |value| Some((value | CWD_STATE).wrapping_add(1)));
}

fn in_procfs(guest: &[u8]) -> bool {
    guest == b"/proc" || guest.starts_with(b"/proc/")
}

/// Whether some bind sits directly below the canonical guest directory.
fn has_bind_below(dir: &[u8]) -> bool {
    ns().binds.iter().any(|bind| dircache::split_plain(bind.guest).is_some_and(|(parent, _)| parent == dir))
}

fn is_bind(dir: &[u8], name: &[u8]) -> bool {
    ns().binds.iter().any(|bind| dircache::split_plain(bind.guest) == Some((dir, name)))
}

/// Whether names in the directory with host path `host` may bypass
/// resolution: it must have a guest name, no binds below it, and not be
/// procfs, whose links name host paths.
fn is_plain_directory(host: &[u8], tmp: &mut PathBuf) -> bool {
    !host.is_empty()
        && host[0] == b'/'
        && ns().to_guest(host, tmp) == Ok(true)
        && !in_procfs(tmp.as_bytes())
        && !has_bind_below(tmp.as_bytes())
}

/// Caches the directory part of a plain absolute path and returns its
/// descriptor, or `None` when the directory cannot be cached.
fn cache_directory(bufs: &mut Bufs, out: &mut Resolved, dir_len: usize) -> Option<i32> {
    let Bufs { scratch, upath, tmp, .. } = bufs;
    let dir = &upath[..dir_len];
    let epoch = shared::epoch();
    let mut host = HostFs::new(tmp);
    path::resolve(&ns(), &mut host, b"/", dir, true, scratch, out).ok()?;
    let canonical = out.guest.as_bytes();
    if in_procfs(canonical) {
        return None;
    }
    let mut flags = if canonical == dir { 0 } else { VIA_LINK };
    if has_bind_below(canonical) {
        // The bind check compares against the key, so the key must be the
        // canonical name itself rather than a path through a link.
        if flags & VIA_LINK != 0 {
            return None;
        }
        flags |= HAS_BINDS;
    }
    // Fails for anything that is not a real directory, including the
    // unexamined remainder of a path that could not be resolved.
    let fd = sys::open(out.host.as_ptr(), O_PATH | O_DIRECTORY | O_NOFOLLOW, 0).ok()? as i32;
    let slot = with_cache(|cache| {
        if shared::epoch() != epoch {
            return None;
        }
        let slot = cache.reserve(epoch);
        let target = DIR_CACHE_FIRST_FD + slot as i32;
        sys::dup3(fd, target).ok()?;
        cache.commit(epoch, slot, dir, flags);
        Some(target)
    });
    sys::close(fd);
    slot
}

/// A path placed without resolution.
pub struct Fast {
    pub dirfd: usize,
    /// Pointer to the final name inside the guest's own string.
    pub name: usize,
    /// Cache slot whose directory has not been seen alive since the last
    /// removal in the session. A "no such file" result through it must be
    /// checked with [`settle`].
    pub unconfirmed: Option<usize>,
}

/// Decides what a result obtained through an unconfirmed cache slot is
/// worth. Returns true when the directory in the slot turned out to be
/// dead, in which case the entry is gone and the call must be repeated.
pub fn settle(slot: usize, missing: bool) -> bool {
    let removals = shared::epoch().removals;
    if missing {
        // A removed directory has no links left; a live one always has.
        let mut stat = sys::Stat::default();
        if sys::fstat(DIR_CACHE_FIRST_FD + slot as i32, &mut stat).is_err() || stat.nlink == 0 {
            with_cache(|cache| cache.forget(slot));
            return true;
        }
    }
    with_cache(|cache| cache.confirm(slot, removals));
    false
}

/// Tries to place the path in `bufs.upath[..len]` without resolving it.
///
/// The final component has not been examined: it may be a symbolic link or
/// missing.
pub fn fast(bufs: &mut Bufs, out: &mut Resolved, dirfd: i32, ptr: usize, len: usize) -> Option<Fast> {
    // A vfork child has its own descriptor table but shares the parent's
    // memory: neither the cached descriptors nor what is known about the
    // current directory are its own.
    if crate::state::in_vfork_child() {
        return None;
    }
    // A caller that permission bits can stop needs search permission on
    // every directory walked through. The cached directory is used for it
    // only when everyone may search all of it; anything else is resolved
    // in full, which checks each directory.
    let search = crate::state::with(|state| crate::dac::checks_search(&state.creds));
    let path = &bufs.upath[..len];
    if path[0] == b'/' {
        let (dir, name) = dircache::split_plain(path)?;
        let (dir_len, name_at) = (dir.len(), ptr + len - name.len());
        let hit = with_cache(|cache| cache.lookup(shared::epoch(), dir));
        let (fd, unconfirmed) = match hit {
            Some(hit) => {
                if hit.flags & HAS_BINDS != 0 && is_bind(dir, name) {
                    return None;
                }
                if search && (hit.flags & VIA_LINK != 0 || !everyone_searches_slot(hit.slot, dir)) {
                    return None;
                }
                (DIR_CACHE_FIRST_FD + hit.slot as i32, (!hit.alive).then_some(hit.slot))
            }
            None => {
                let fd = cache_directory(bufs, out, dir_len)?;
                let (dir, name) = dircache::split_plain(&bufs.upath[..len])?;
                if is_bind(dir, name) {
                    return None;
                }
                // The walk to it was checked; the name is looked up in it.
                if search && !crate::dac::may_search(&crate::dac::creds(), out.guest.as_bytes()) {
                    return None;
                }
                (fd, None)
            }
        };
        return Some(Fast { dirfd: fd as usize, name: name_at, unconfirmed });
    }
    if !dircache::is_plain_name(path) {
        return None;
    }
    // A single name is looked up in the start directory alone, so only that
    // directory needs search permission.
    if dirfd == AT_FDCWD {
        let seen = CWD.load(Ordering::Acquire);
        let mut state = seen & CWD_STATE;
        if state == CWD_UNKNOWN {
            let host_len = sys!(nr::GETCWD, bufs.buf.as_mut_ptr(), PATH_MAX).map_or(0, |len| len.saturating_sub(1));
            state = if is_plain_directory(&bufs.buf[..host_len], &mut bufs.tmp) { CWD_PLAIN } else { CWD_SPECIAL };
            // Fails, harmlessly, if the directory changed in the meantime.
            let _ = CWD.compare_exchange(seen, seen | state, Ordering::AcqRel, Ordering::Acquire);
            if state == CWD_PLAIN {
                note_cwd_searchable(seen | state, bufs.tmp.as_bytes());
            }
        }
        if state != CWD_PLAIN || (search && !cwd_searchable(seen | state, bufs)) {
            return None;
        }
        return Some(Fast { dirfd: dirfd as usize, name: ptr, unconfirmed: None });
    }
    // Nothing is remembered about an arbitrary descriptor, so ask where it
    // points. This costs one call but still spares the walk.
    bufs.tmp.set(b"/proc/self/fd/").ok()?;
    push_decimal(&mut bufs.tmp, dirfd as u32 as u64).ok()?;
    let host_len = sys::readlink(bufs.tmp.as_ptr(), &mut bufs.buf[..PATH_MAX - 1]).ok()?;
    let plain = is_plain_directory(&bufs.buf[..host_len], &mut bufs.tmp);
    (plain && (!search || crate::dac::may_search_fd(&crate::dac::creds(), dirfd))).then_some(Fast { dirfd: dirfd as u32 as usize, name: ptr, unconfirmed: None })
}

/// Whether anyone may search every directory of the cached entry in
/// `slot`, whose key is `dir`; remembered in the entry.
fn everyone_searches_slot(slot: usize, dir: &[u8]) -> bool {
    let generation = shared::dac_generation();
    if let Some(known) = with_cache(|cache| cache.searchable(slot, generation)) {
        return known;
    }
    let value = crate::dac::everyone_searches(dir);
    with_cache(|cache| cache.set_searchable(slot, generation, value));
    value
}

/// The current directory as classified at `CWD` value `seen`, when anyone
/// may search it, with the permission generation it was seen at.
static CWD_SEARCHABLE: core::sync::atomic::AtomicU64 = core::sync::atomic::AtomicU64::new(0);

fn cwd_tag(seen: u32) -> u64 {
    (seen as u64) << 32 | (shared::dac_generation() & 0xffff_ffff)
}

fn note_cwd_searchable(seen: u32, guest: &[u8]) {
    let open = crate::dac::directory_mode(guest).is_some_and(|mode| mode & 0o001 != 0);
    CWD_SEARCHABLE.store(if open { cwd_tag(seen) } else { 0 }, Ordering::Release);
}

/// Whether the caller may look names up in the current directory, known
/// plain at `CWD` value `seen`.
fn cwd_searchable(seen: u32, bufs: &mut Bufs) -> bool {
    if CWD_SEARCHABLE.load(Ordering::Acquire) == cwd_tag(seen) {
        return true;
    }
    let host_len = sys!(nr::GETCWD, bufs.buf.as_mut_ptr(), PATH_MAX).map_or(0, |len| len.saturating_sub(1));
    if host_len == 0 || ns().to_guest(&bufs.buf[..host_len], &mut bufs.tmp) != Ok(true) {
        return false;
    }
    note_cwd_searchable(seen, bufs.tmp.as_bytes());
    crate::dac::may_search(&crate::dac::creds(), bufs.tmp.as_bytes())
}

/// The absolute host path `path` names relative to `dirfd`, made absolute
/// through procfs when relative. False when it cannot be found.
fn absolute_host_path(dirfd: usize, path: usize, full: &mut PathBuf) -> bool {
    let mut name = [0u8; PATH_MAX];
    let Ok(len) = (unsafe { crate::user::read_cstr(path, &mut name) }) else { return false };
    let name = &name[..len];
    if name.first() == Some(&b'/') {
        return full.set(name).is_ok();
    }
    let mut link = PathBuf::new();
    let made = if dirfd as i32 == AT_FDCWD {
        link.set(b"/proc/self/cwd")
    } else {
        link.set(b"/proc/self/fd/").and_then(|_| push_decimal(&mut link, dirfd as u32 as u64))
    };
    let mut target = [0u8; PATH_MAX];
    let Ok(got) = made.and_then(|_| crate::sys::readlink(link.as_ptr(), &mut target)) else { return false };
    full.set(&target[..got]).is_ok() && (name.is_empty() || full.push(b"/").and_then(|_| full.push(name)).is_ok())
}

/// Whether host path `full` is `prefix` or lies below it.
fn below(full: &[u8], prefix: &[u8]) -> bool {
    let prefix = prefix.strip_suffix(b"/").unwrap_or(prefix);
    full.starts_with(prefix) && (full.len() == prefix.len() || full[prefix.len()] == b'/')
}

/// Whether the host file `path` names relative to `dirfd` lies inside a
/// shared folder (`--share`). Such folders belong to the host and to other
/// environments: the engine stores no records and emulates no links there.
/// The test is by host path, made absolute through procfs when relative.
pub fn in_share(dirfd: usize, path: usize) -> bool {
    let binds = ns().binds;
    if !binds.iter().any(|bind| bind.share) {
        return false;
    }
    let mut full = PathBuf::new();
    if !absolute_host_path(dirfd, path, &mut full) {
        return false;
    }
    let full = full.as_bytes();
    binds.iter().any(|bind| bind.share && below(full, bind.host))
}

/// Whether the host file `path` names relative to `dirfd` belongs to this
/// environment alone, so that the engine may move it into its link store:
/// it lies below the root or a directory bound with `--bind`, is in no
/// shared folder, and is not itself a bound file (`--bind FILE:GUEST`),
/// which other environments or the app may use too. Anything that cannot
/// be placed is not owned.
pub fn owned(dirfd: usize, path: usize) -> bool {
    let mut full = PathBuf::new();
    if !absolute_host_path(dirfd, path, &mut full) {
        return false;
    }
    let full = full.as_bytes();
    let namespace = ns();
    let binds = namespace.binds;
    if binds.iter().any(|bind| (bind.share && below(full, bind.host)) || full == bind.host.strip_suffix(b"/").unwrap_or(bind.host)) {
        return false;
    }
    below(full, namespace.root) || binds.iter().any(|bind| below(full, bind.host))
}
