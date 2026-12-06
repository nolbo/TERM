//! Guest path resolution.
//!
//! The guest root is a host directory. A guest path must behave as if that
//! directory were `/`: absolute symbolic links and `..` never leave it, and
//! bind entries graft other host locations at fixed guest paths. This module
//! is the reference resolver: it walks every component itself and asks the
//! host only one question per component, "is this a symbolic link, and to
//! where?". It allocates nothing and performs no system call of its own.

use crate::errno::{EACCES, ELOOP, ENAMETOOLONG, ENOENT};

/// Size of a path buffer, terminator included.
pub const PATH_MAX: usize = 4096;

/// Symbolic links followed in one resolution before `ELOOP`, as in Linux.
pub const MAX_LINKS: u32 = 40;

/// A bounded, always NUL-terminated byte path.
#[derive(Clone)]
pub struct PathBuf {
    buf: [u8; PATH_MAX],
    len: usize,
}

impl Default for PathBuf {
    fn default() -> Self {
        Self::new()
    }
}

impl PathBuf {
    pub const fn new() -> Self {
        Self { buf: [0; PATH_MAX], len: 0 }
    }

    pub fn as_bytes(&self) -> &[u8] {
        &self.buf[..self.len]
    }

    /// Pointer to the NUL-terminated contents, for system calls.
    pub fn as_ptr(&self) -> *const u8 {
        self.buf.as_ptr()
    }

    pub fn len(&self) -> usize {
        self.len
    }

    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    pub fn clear(&mut self) {
        self.len = 0;
        self.buf[0] = 0;
    }

    /// Replaces the contents; fails when `bytes` does not fit.
    pub fn set(&mut self, bytes: &[u8]) -> Result<(), i32> {
        self.clear();
        self.push(bytes)
    }

    /// Appends raw bytes.
    pub fn push(&mut self, bytes: &[u8]) -> Result<(), i32> {
        if self.len + bytes.len() >= PATH_MAX {
            return Err(ENAMETOOLONG);
        }
        self.buf[self.len..self.len + bytes.len()].copy_from_slice(bytes);
        self.len += bytes.len();
        self.buf[self.len] = 0;
        Ok(())
    }

    /// Appends one component to a canonical path (`/` or `/a/b`).
    pub fn push_component(&mut self, name: &[u8]) -> Result<(), i32> {
        if self.len != 1 {
            self.push(b"/")?;
        }
        self.push(name)
    }

    /// Removes the last component of a canonical path; `/` stays `/`.
    pub fn pop_component(&mut self) {
        let cut = self.as_bytes().iter().rposition(|byte| *byte == b'/').unwrap_or(0);
        self.len = cut.max(1);
        self.buf[0] = b'/';
        self.buf[self.len] = 0;
    }

    fn truncate(&mut self, len: usize) {
        self.len = len;
        self.buf[len] = 0;
    }
}

/// A host location grafted at a guest path. Both are absolute and carry no
/// trailing slash. The guest side may name a directory or a single file.
#[derive(Clone, Copy, Debug)]
pub struct Bind<'a> {
    pub guest: &'a [u8],
    pub host: &'a [u8],
    /// A directory shared with other environments or apps: the engine
    /// stores no metadata and emulates no hard links inside it.
    pub share: bool,
}

impl<'a> Bind<'a> {
    pub const fn new(guest: &'a [u8], host: &'a [u8]) -> Self {
        Self { guest, host, share: false }
    }
}

/// The guest name space: a root directory and its binds.
#[derive(Clone, Copy)]
pub struct Namespace<'a> {
    pub root: &'a [u8],
    pub binds: &'a [Bind<'a>],
}

/// Whether `prefix` equals `path` or is one of its ancestors.
fn covers(prefix: &[u8], path: &[u8]) -> bool {
    if prefix == b"/" {
        return path.first() == Some(&b'/');
    }
    path.starts_with(prefix) && (path.len() == prefix.len() || path[prefix.len()] == b'/')
}

impl Namespace<'_> {
    /// Host path of a canonical guest path.
    pub fn to_host(&self, guest: &[u8], out: &mut PathBuf) -> Result<(), i32> {
        let mut best: Option<&Bind> = None;
        for bind in self.binds {
            if covers(bind.guest, guest) && best.map_or(true, |b| bind.guest.len() > b.guest.len()) {
                best = Some(bind);
            }
        }
        match best {
            Some(bind) => {
                out.set(bind.host)?;
                out.push(&guest[bind.guest.len()..])
            }
            None if self.root == b"/" => out.set(guest),
            None if guest == b"/" => out.set(self.root),
            None => {
                out.set(self.root)?;
                out.push(guest)
            }
        }
    }

    /// Guest path of a host path, or `false` when the host path is not
    /// reachable through the name space.
    pub fn to_guest(&self, host: &[u8], out: &mut PathBuf) -> Result<bool, i32> {
        let mut best: Option<&Bind> = None;
        for bind in self.binds {
            if covers(bind.host, host) && best.map_or(true, |b| bind.host.len() > b.host.len()) {
                best = Some(bind);
            }
        }
        // A bind below the root directory is more specific than the root.
        let root_covers = covers(self.root, host);
        if let Some(bind) = best {
            if !root_covers || bind.host.len() >= self.root.len() {
                let rest = if bind.host == b"/" { host } else { &host[bind.host.len()..] };
                if bind.guest == b"/" {
                    out.set(if rest.is_empty() { b"/" } else { rest })?;
                } else {
                    out.set(bind.guest)?;
                    out.push(rest)?;
                }
                return Ok(true);
            }
        }
        if !root_covers {
            return Ok(false);
        }
        let rest = if self.root == b"/" { host } else { &host[self.root.len()..] };
        out.set(if rest.is_empty() { b"/" } else { rest })?;
        Ok(true)
    }
}

/// Answer of the host about one path component.
pub enum Link {
    /// A symbolic link; the target, in guest terms, is the first `n` bytes
    /// of the output buffer.
    Target(usize),
    /// Exists and is not a symbolic link.
    NotLink,
    /// Cannot be examined (missing, not a directory, no permission, ...).
    /// Resolution stops and the kernel reports the error for the real call.
    Unresolvable,
}

/// The single host operation resolution depends on.
pub trait Host {
    /// Examines `host`, the host location of the canonical guest path
    /// `guest`. A target must be written to `target` in guest terms.
    fn readlink(&mut self, guest: &[u8], host: &PathBuf, target: &mut [u8; PATH_MAX]) -> Link;

    /// Whether resolution must ask [`Host::may_search`] before each lookup.
    fn checks_search(&self) -> bool {
        false
    }

    /// Whether names may be looked up in the canonical guest directory
    /// `dir` (search permission). Something that is not a directory must
    /// answer true: the kernel reports that itself.
    fn may_search(&mut self, _dir: &[u8]) -> bool {
        true
    }
}

/// Working memory of one resolution, kept out of the result so that callers
/// can place it where stack space is plentiful.
pub struct Scratch {
    pending: [[u8; PATH_MAX]; 2],
    target: [u8; PATH_MAX],
    probe: PathBuf,
}

impl Default for Scratch {
    fn default() -> Self {
        Self::new()
    }
}

impl Scratch {
    pub const fn new() -> Self {
        Self { pending: [[0; PATH_MAX]; 2], target: [0; PATH_MAX], probe: PathBuf::new() }
    }
}

/// A resolved path: the guest name and where it lives on the host.
#[derive(Default)]
pub struct Resolved {
    pub guest: PathBuf,
    pub host: PathBuf,
}

/// Resolves `path` against the canonical guest directory `start`.
///
/// With `follow_final` unset the last component is not examined, which is
/// what `lstat`, `unlink`, `rename`, `mkdir` and exclusive creation need. A
/// trailing slash forces the last component to be followed, as in Linux.
///
/// When a component cannot be examined the remainder of the path is appended
/// unchanged to the host path, so the kernel fails the real call with the
/// right error. That remainder can never escape the root: the kernel would
/// have to traverse the very component that could not be examined.
pub fn resolve<H: Host>(
    ns: &Namespace,
    host: &mut H,
    start: &[u8],
    path: &[u8],
    follow_final: bool,
    scratch: &mut Scratch,
    out: &mut Resolved,
) -> Result<(), i32> {
    if path.is_empty() {
        return Err(ENOENT);
    }
    if path.len() >= PATH_MAX {
        return Err(ENAMETOOLONG);
    }
    out.guest.set(if path[0] == b'/' { b"/" } else { start })?;

    let mut which = 0usize;
    scratch.pending[0][..path.len()].copy_from_slice(path);
    let mut end = path.len();
    let mut pos = 0usize;
    let mut links = 0u32;
    // Set while the last pushed component has not been proven a directory.
    let mut unproven = false;
    // Set while `out.host` is the host path of `out.guest`.
    let mut host_current = false;
    let checks_search = host.checks_search();

    loop {
        let pending = &scratch.pending[which];
        while pos < end && pending[pos] == b'/' {
            pos += 1;
        }
        if pos == end {
            break;
        }
        let name_start = pos;
        while pos < end && pending[pos] != b'/' {
            pos += 1;
        }
        let name_end = pos;
        let trailing_slash = pos < end;
        let is_last = pending[pos..end].iter().all(|byte| *byte == b'/');
        let name = &pending[name_start..name_end];

        // Every lookup in a directory, `.` and `..` included, takes search
        // permission on it.
        if checks_search && !host.may_search(out.guest.as_bytes()) {
            return Err(EACCES);
        }
        if name == b"." {
            continue;
        }
        if name == b".." {
            if unproven {
                // `file/..` must fail with ENOTDIR; ask about `file/.`.
                scratch.probe.set(out.guest.as_bytes())?;
                scratch.probe.push(b"/.")?;
                ns.to_host(scratch.probe.as_bytes(), &mut out.host)?;
                match host.readlink(scratch.probe.as_bytes(), &out.host, &mut scratch.target) {
                    Link::NotLink => {}
                    _ => return finish_verbatim(ns, &scratch.pending[which][name_start..end], out),
                }
                unproven = false;
            }
            out.guest.pop_component();
            host_current = false;
            continue;
        }

        let parent_len = out.guest.len();
        let parent_host_current = host_current;
        out.guest.push_component(name)?;
        host_current = false;
        if is_last && !follow_final && !trailing_slash {
            break;
        }

        // Below a directory whose host path is known, a component maps to
        // that path and its name, unless a bind is grafted exactly there:
        // every other bind that covers it covers the directory too.
        if parent_host_current && parent_len > 1 && !ns.binds.iter().any(|bind| bind.guest == out.guest.as_bytes()) {
            out.host.push(b"/")?;
            out.host.push(name)?;
        } else {
            ns.to_host(out.guest.as_bytes(), &mut out.host)?;
        }
        host_current = true;
        match host.readlink(out.guest.as_bytes(), &out.host, &mut scratch.target) {
            Link::NotLink => unproven = true,
            Link::Unresolvable => {
                return finish_verbatim_after(ns, which, name_end, end, scratch, out);
            }
            Link::Target(len) => {
                links += 1;
                if links > MAX_LINKS {
                    return Err(ELOOP);
                }
                if len == 0 {
                    return Err(ENOENT);
                }
                // New pending path: target, then whatever followed the link.
                let rest_len = end - name_end;
                if len + rest_len >= PATH_MAX {
                    return Err(ENAMETOOLONG);
                }
                let (first, second) = scratch.pending.split_at_mut(1);
                let (from, to) = if which == 0 { (&first[0], &mut second[0]) } else { (&second[0], &mut first[0]) };
                to[..len].copy_from_slice(&scratch.target[..len]);
                to[len..len + rest_len].copy_from_slice(&from[name_end..end]);
                which ^= 1;
                end = len + rest_len;
                pos = 0;
                if scratch.target[0] == b'/' {
                    out.guest.set(b"/")?;
                } else {
                    out.guest.truncate(parent_len);
                }
                unproven = false;
                host_current = false;
            }
        }
    }

    let pending = &scratch.pending[which];
    let wants_directory = end > 0 && pending[end - 1] == b'/';
    if !host_current {
        ns.to_host(out.guest.as_bytes(), &mut out.host)?;
    }
    if wants_directory && out.guest.len() > 1 {
        out.host.push(b"/")?;
    }
    Ok(())
}

/// Finishes with the canonical prefix followed by an unexamined remainder
/// that starts at a component (used for `file/..`).
fn finish_verbatim(ns: &Namespace, rest: &[u8], out: &mut Resolved) -> Result<(), i32> {
    ns.to_host(out.guest.as_bytes(), &mut out.host)?;
    out.host.push(b"/")?;
    out.host.push(rest)?;
    out.guest.push(b"/")?;
    out.guest.push(rest)
}

fn finish_verbatim_after(
    ns: &Namespace,
    which: usize,
    rest_from: usize,
    end: usize,
    scratch: &Scratch,
    out: &mut Resolved,
) -> Result<(), i32> {
    ns.to_host(out.guest.as_bytes(), &mut out.host)?;
    let rest = &scratch.pending[which][rest_from..end];
    out.host.push(rest)?;
    out.guest.push(rest)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    /// A host file system described by host path: links and plain entries.
    #[derive(Default)]
    struct Fake {
        links: HashMap<Vec<u8>, Vec<u8>>,
        dirs: Vec<Vec<u8>>,
        files: Vec<Vec<u8>>,
        calls: usize,
    }

    impl Fake {
        fn link(mut self, at: &str, to: &str) -> Self {
            self.links.insert(at.into(), to.into());
            self
        }
        fn dir(mut self, at: &str) -> Self {
            self.dirs.push(at.into());
            self
        }
        fn file(mut self, at: &str) -> Self {
            self.files.push(at.into());
            self
        }
    }

    impl Host for Fake {
        fn readlink(&mut self, _guest: &[u8], host: &PathBuf, target: &mut [u8; PATH_MAX]) -> Link {
            self.calls += 1;
            let path = host.as_bytes();
            if let Some(stripped) = path.strip_suffix(b"/.") {
                return if self.dirs.iter().any(|dir| dir == stripped) { Link::NotLink } else { Link::Unresolvable };
            }
            if let Some(to) = self.links.get(path) {
                target[..to.len()].copy_from_slice(to);
                return Link::Target(to.len());
            }
            if self.dirs.iter().any(|dir| dir == path) || self.files.iter().any(|file| file == path) {
                Link::NotLink
            } else {
                Link::Unresolvable
            }
        }
    }

    const ROOT: &[u8] = b"/data/rootfs";

    fn tree() -> Fake {
        Fake::default()
            .dir("/data/rootfs/usr")
            .dir("/data/rootfs/usr/bin")
            .dir("/data/rootfs/usr/lib")
            .dir("/data/rootfs/etc")
            .dir("/data/rootfs/home")
            .file("/data/rootfs/usr/bin/python3.11")
            .file("/data/rootfs/etc/passwd")
            .link("/data/rootfs/bin", "usr/bin")
            .link("/data/rootfs/lib", "/usr/lib")
            .link("/data/rootfs/usr/bin/python3", "python3.11")
            .link("/data/rootfs/etc/alternatives", "/usr/../etc")
            .link("/data/rootfs/escape", "../../../../etc/passwd")
            .link("/data/rootfs/loop", "/loop")
            .link("/data/rootfs/home/up", "..")
            .dir("/storage/shared")
            .link("/storage/shared/out", "/etc/passwd")
    }

    fn run(fake: &mut Fake, binds: &[Bind], start: &str, path: &str, follow: bool) -> Result<(String, String), i32> {
        let ns = Namespace { root: ROOT, binds };
        let mut scratch = Box::new(Scratch::new());
        let mut out = Box::new(Resolved::default());
        resolve(&ns, fake, start.as_bytes(), path.as_bytes(), follow, &mut scratch, &mut out)?;
        Ok((
            String::from_utf8(out.guest.as_bytes().to_vec()).unwrap(),
            String::from_utf8(out.host.as_bytes().to_vec()).unwrap(),
        ))
    }

    fn host_of(path: &str, follow: bool) -> String {
        run(&mut tree(), &[], "/", path, follow).unwrap().1
    }

    #[test]
    fn plain_paths_map_under_the_root() {
        assert_eq!(host_of("/etc/passwd", true), "/data/rootfs/etc/passwd");
        assert_eq!(host_of("/", true), "/data/rootfs");
        assert_eq!(host_of("//usr///bin/./python3.11", true), "/data/rootfs/usr/bin/python3.11");
    }

    #[test]
    fn links_are_resolved_inside_the_root() {
        assert_eq!(host_of("/bin/python3", true), "/data/rootfs/usr/bin/python3.11");
        assert_eq!(host_of("/lib", true), "/data/rootfs/usr/lib");
        assert_eq!(host_of("/etc/alternatives/passwd", true), "/data/rootfs/etc/passwd");
    }

    #[test]
    fn the_final_component_is_kept_when_not_following() {
        assert_eq!(host_of("/bin/python3", false), "/data/rootfs/usr/bin/python3");
        assert_eq!(host_of("/lib", false), "/data/rootfs/lib");
        // A trailing slash names the directory behind the link.
        assert_eq!(host_of("/lib/", false), "/data/rootfs/usr/lib/");
    }

    #[test]
    fn dotdot_and_absolute_links_cannot_leave_the_root() {
        assert_eq!(host_of("/../../etc/passwd", true), "/data/rootfs/etc/passwd");
        assert_eq!(host_of("/escape", true), "/data/rootfs/etc/passwd");
        assert_eq!(host_of("/home/up/etc/passwd", true), "/data/rootfs/etc/passwd");
        assert_eq!(host_of("/usr/bin/../../..", true), "/data/rootfs");
    }

    #[test]
    fn relative_paths_start_at_the_given_directory() {
        let mut fake = tree();
        let (guest, host) = run(&mut fake, &[], "/usr/bin", "../lib", true).unwrap();
        assert_eq!((guest.as_str(), host.as_str()), ("/usr/lib", "/data/rootfs/usr/lib"));
        let (guest, _) = run(&mut fake, &[], "/usr", "bin/python3", true).unwrap();
        assert_eq!(guest, "/usr/bin/python3.11");
    }

    #[test]
    fn missing_components_keep_their_remainder_for_the_kernel() {
        assert_eq!(host_of("/nowhere/../etc/passwd", true), "/data/rootfs/nowhere/../etc/passwd");
        assert_eq!(host_of("/etc/new-file", true), "/data/rootfs/etc/new-file");
        assert_eq!(host_of("/etc/new-dir/", false), "/data/rootfs/etc/new-dir/");
        // A regular file is not a directory, even when followed by `..`.
        assert_eq!(host_of("/etc/passwd/..", true), "/data/rootfs/etc/passwd/..");
        assert_eq!(host_of("/etc/passwd/../x", true), "/data/rootfs/etc/passwd/../x");
        assert_eq!(host_of("/etc/passwd/x", true), "/data/rootfs/etc/passwd/x");
    }

    #[test]
    fn loops_and_overlong_paths_fail() {
        assert_eq!(run(&mut tree(), &[], "/", "/loop", true).unwrap_err(), ELOOP);
        assert_eq!(run(&mut tree(), &[], "/", "", true).unwrap_err(), ENOENT);
        let long = "/".to_string() + &"a".repeat(PATH_MAX);
        assert_eq!(run(&mut tree(), &[], "/", &long, true).unwrap_err(), ENAMETOOLONG);
    }

    #[test]
    fn binds_graft_host_locations() {
        let binds = [
            Bind::new(b"/sdcard", b"/storage/shared"),
            Bind::new(b"/etc/resolv.conf", b"/data/tmp/resolv.conf"),
            Bind::new(b"/proc", b"/proc"),
        ];
        let mut fake = tree();
        let host = |fake: &mut Fake, path: &str| run(fake, &binds, "/", path, true).unwrap().1;
        assert_eq!(host(&mut fake, "/sdcard"), "/storage/shared");
        assert_eq!(host(&mut fake, "/sdcard/DCIM/x.jpg"), "/storage/shared/DCIM/x.jpg");
        assert_eq!(host(&mut fake, "/sdcardx"), "/data/rootfs/sdcardx");
        assert_eq!(host(&mut fake, "/etc/resolv.conf"), "/data/tmp/resolv.conf");
        // Leaving a bind with `..` returns to the guest parent.
        assert_eq!(host(&mut fake, "/sdcard/../etc/passwd"), "/data/rootfs/etc/passwd");
        // An absolute link stored inside a bind is still a guest path.
        assert_eq!(host(&mut fake, "/sdcard/out"), "/data/rootfs/etc/passwd");
    }

    #[test]
    fn one_question_per_examined_component() {
        let mut fake = tree();
        run(&mut fake, &[], "/", "/usr/bin/python3.11", false).unwrap();
        assert_eq!(fake.calls, 2);
        fake.calls = 0;
        run(&mut fake, &[], "/", "/usr/bin/python3.11", true).unwrap();
        assert_eq!(fake.calls, 3);
    }

    /// A host that refuses search in the listed guest directories.
    struct Guarded {
        inner: Fake,
        closed: Vec<&'static str>,
        asked: Vec<String>,
    }

    impl Host for Guarded {
        fn readlink(&mut self, guest: &[u8], host: &PathBuf, target: &mut [u8; PATH_MAX]) -> Link {
            self.inner.readlink(guest, host, target)
        }
        fn checks_search(&self) -> bool {
            true
        }
        fn may_search(&mut self, dir: &[u8]) -> bool {
            let dir = String::from_utf8(dir.to_vec()).unwrap();
            let allowed = !self.closed.contains(&dir.as_str());
            self.asked.push(dir);
            allowed
        }
    }

    #[test]
    fn every_directory_walked_through_is_searched() {
        let ns = Namespace { root: ROOT, binds: &[] };
        let mut scratch = Box::new(Scratch::new());
        let mut out = Box::new(Resolved::default());
        let mut host = Guarded { inner: tree(), closed: vec![], asked: vec![] };
        resolve(&ns, &mut host, b"/", b"/bin/./python3", true, &mut scratch, &mut out).unwrap();
        // / for bin, then /usr and /usr/bin through the link, and the link
        // target's directory for python3.11.
        assert_eq!(host.asked, ["/", "/", "/usr", "/usr/bin", "/usr/bin", "/usr/bin"]);
        host.closed = vec!["/usr"];
        assert_eq!(resolve(&ns, &mut host, b"/", b"/bin/python3", true, &mut scratch, &mut out), Err(EACCES));
        // `..` needs search in the directory it leaves.
        assert_eq!(resolve(&ns, &mut host, b"/usr", b"../etc/passwd", false, &mut scratch, &mut out), Err(EACCES));
        host.closed = vec!["/etc"];
        assert_eq!(resolve(&ns, &mut host, b"/", b"/etc/passwd", false, &mut scratch, &mut out), Err(EACCES));
        assert!(resolve(&ns, &mut host, b"/", b"/etc", false, &mut scratch, &mut out).is_ok());
    }

    #[test]
    fn host_paths_translate_back() {
        let binds = [Bind::new(b"/sdcard", b"/storage/shared"), Bind::new(b"/root", b"/data/home")];
        let ns = Namespace { root: ROOT, binds: &binds };
        let mut out = PathBuf::new();
        let mut back = |host: &str| ns.to_guest(host.as_bytes(), &mut out).unwrap().then(|| String::from_utf8(out.as_bytes().to_vec()).unwrap());
        assert_eq!(back("/data/rootfs").as_deref(), Some("/"));
        assert_eq!(back("/data/rootfs/usr/bin").as_deref(), Some("/usr/bin"));
        assert_eq!(back("/storage/shared/a").as_deref(), Some("/sdcard/a"));
        assert_eq!(back("/data/home").as_deref(), Some("/root"));
        assert_eq!(back("/data/rootfs2/x"), None);
        assert_eq!(back("/system/bin"), None);
    }

    #[test]
    fn a_host_root_name_space_is_the_identity() {
        let ns = Namespace { root: b"/", binds: &[] };
        let mut out = PathBuf::new();
        ns.to_host(b"/usr/bin", &mut out).unwrap();
        assert_eq!(out.as_bytes(), b"/usr/bin");
        assert!(ns.to_guest(b"/usr/bin", &mut out).unwrap());
        assert_eq!(out.as_bytes(), b"/usr/bin");
    }
}
