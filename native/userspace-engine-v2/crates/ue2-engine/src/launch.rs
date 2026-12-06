//! Starting a session: the only code that runs without the filter.

use ue2_core::abi::*;
use ue2_core::bpf::{self, Insn};
use ue2_core::path::Bind;
use ue2_core::state::{encode_config, CONFIG_MAX, FLAG_DEBUG, FLAG_FORCE_LINK_EMULATION, FLAG_LINK_STORE, MAX_BINDS};
use ue2_core::syscalls::nr;

use crate::exec;
use crate::fs::{resolve_buffered, Loc};
use crate::loader::Stack;
use crate::log::{fatal, Arg};
use crate::pool::{self, Work};
use crate::state::{self, session};
use crate::sys::{self, sys, SigAction};

const MFD_CLOEXEC: usize = 1;
const MFD_ALLOW_SEALING: usize = 2;
const F_ADD_SEALS: usize = 1033;
const ALL_SEALS: usize = 0xf;
const PR_SET_NO_NEW_PRIVS: usize = 38;
const PR_GET_NO_NEW_PRIVS: usize = 39;
const SECCOMP_SET_MODE_FILTER: usize = 1;

const USAGE: &[u8] = b"usage: ue2 --rootfs DIR [--bind HOST:GUEST]... [--share HOST:GUEST]... [--cwd DIR] [--link-store DIR [--emulate-links]] [--supervise | --kill-on-exit] [--debug] [--] PROGRAM [ARG]...\n       ue2 --version\n";

unsafe fn cstr(ptr: usize) -> &'static [u8] {
    let mut len = 0;
    while *((ptr + len) as *const u8) != 0 {
        len += 1;
    }
    core::slice::from_raw_parts(ptr as *const u8, len)
}

fn usage(problem: &[u8]) -> ! {
    crate::log::write(&[Arg::S(b"ue2: "), Arg::S(problem), Arg::S(b"\n"), Arg::S(USAGE)]);
    sys::exit_group(2)
}

/// Opens the host directory for emulated hard links on `LINK_STORE_FD`,
/// where every process of the session inherits it.
fn open_link_store(path: &[u8]) {
    let mut name = ue2_core::path::PathBuf::new();
    if name.set(path).is_err() {
        usage(b"--link-store path is too long");
    }
    let opened = sys::open(name.as_ptr(), O_PATH | O_DIRECTORY | O_CLOEXEC, 0).and_then(|fd| {
        let moved = sys::dup3(fd as i32, LINK_STORE_FD);
        sys::close(fd as i32);
        moved
    });
    if let Err(errno) = opened {
        fatal(&[Arg::S(b"cannot open the link store "), Arg::S(path), Arg::S(b": errno "), Arg::D(errno as i64)]);
    }
}

/// The name the kernel itself gives the file at `path`, written into `out`.
/// Every path the kernel reports later (the working directory, procfs
/// links) uses that name, and the engine maps them back by prefix, so a
/// root reached through a symbolic link or another mount of the same
/// directory must be named the kernel's way. Android's app data isolation
/// is such a case: inside an app, `/data/user/0/<app>` reaches the files
/// through the `/data/data/<app>` mount. A path that cannot be opened is
/// kept as given.
fn canonical<'a>(path: &'a [u8], out: &'a mut [u8; ue2_core::path::PATH_MAX]) -> &'a [u8] {
    let mut name = ue2_core::path::PathBuf::new();
    if name.set(path).is_err() {
        return path;
    }
    let Ok(fd) = sys::open(name.as_ptr(), O_PATH | O_CLOEXEC, 0) else { return path };
    let mut link = ue2_core::path::PathBuf::new();
    let read = link
        .set(b"/proc/self/fd/")
        .and_then(|_| crate::fs::push_decimal(&mut link, fd as u64))
        .and_then(|_| sys::readlink(link.as_ptr(), &mut out[..]));
    sys::close(fd as i32);
    match read {
        Ok(len) if len < out.len() && out[0] == b'/' && !out[..len].ends_with(b" (deleted)") => &out[..len],
        _ => path,
    }
}

/// Stores the configuration in a sealed memory file on `CONFIG_FD`.
fn publish_config(flags: u32, root: &[u8], binds: &[Bind]) {
    let Ok(area) = sys::mmap(0, CONFIG_MAX, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0) else {
        fatal(&[Arg::S(b"out of memory")]);
    };
    // SAFETY: a fresh private mapping of that length.
    let blob = unsafe { core::slice::from_raw_parts_mut(area as *mut u8, CONFIG_MAX) };
    let Ok(len) = encode_config(flags, root, binds, blob) else {
        usage(b"paths must be absolute, without `.`, `..` or doubled or trailing slashes");
    };
    let stored = (|| -> Result<(), i32> {
        let memory = sys!(nr::MEMFD_CREATE, b"ue2-session\0".as_ptr(), MFD_CLOEXEC | MFD_ALLOW_SEALING)? as i32;
        sys::write_all(memory, &blob[..len])?;
        sys!(nr::FCNTL, memory, F_ADD_SEALS, ALL_SEALS)?;
        sys::dup3(memory, CONFIG_FD)?;
        sys::close(memory);
        Ok(())
    })();
    if let Err(errno) = stored {
        fatal(&[Arg::S(b"cannot store the session configuration: errno "), Arg::D(errno as i64)]);
    }
    sys::munmap(area, CONFIG_MAX);
}

fn install_filter() {
    #[repr(C)]
    struct Program {
        len: u16,
        insns: *const Insn,
    }
    let program = bpf::build(session().vestibule_offset);
    let insns = program.as_slice();
    let descriptor = Program { len: insns.len() as u16, insns: insns.as_ptr() };
    let installed = sys!(nr::PRCTL, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0)
        .and_then(|_| sys!(nr::SECCOMP, SECCOMP_SET_MODE_FILTER, 0, &descriptor as *const Program));
    if let Err(errno) = installed {
        fatal(&[Arg::S(b"cannot install the session filter: errno "), Arg::D(errno as i64)]);
    }
}


/// Calls `found` with every child of this process: from the kernel's list
/// where it keeps one, else from the parent fields of all processes.
fn for_each_child(found: &mut dyn FnMut(i32)) {
    let mut entries = [0u8; 4096];
    let mut path = ue2_core::path::PathBuf::new();
    let mut listed = false;
    if let Ok(dir) = sys::open(b"/proc/self/task\0".as_ptr(), O_DIRECTORY | O_CLOEXEC, 0) {
        listed = true;
        for_each_entry(dir as i32, &mut entries, &mut |name| {
            if path.set(b"/proc/self/task/").and_then(|_| path.push(name)).and_then(|_| path.push(b"/children")).is_err() {
                return;
            }
            let mut children = [0u8; 4096];
            let Ok(fd) = sys::open(path.as_ptr(), O_CLOEXEC, 0) else {
                listed = false;
                return;
            };
            // The list may not fit in one read: only whole numbers are
            // taken, and a number cut at the end of the buffer is kept for
            // the next read.
            let mut kept = 0;
            loop {
                let Ok(read) = sys!(nr::READ, fd, children[kept..].as_mut_ptr(), children.len() - kept) else { break };
                let end = kept + read;
                let whole = if read == 0 { end } else { children[..end].iter().rposition(|byte| *byte == b' ').map_or(0, |at| at + 1) };
                for pid in children[..whole].split(|byte| *byte == b' ') {
                    if let Some(pid) = ue2_core::procfs::parse_pid(pid) {
                        found(pid);
                    }
                }
                if read == 0 || whole == 0 && end == children.len() {
                    break;
                }
                children.copy_within(whole..end, 0);
                kept = end - whole;
            }
            sys::close(fd as i32);
        });
        sys::close(dir as i32);
    }
    if listed {
        return;
    }
    // Kernels without the children list: scan every process's parent.
    let me = sys::getpid();
    let Ok(dir) = sys::open(b"/proc\0".as_ptr(), O_DIRECTORY | O_CLOEXEC, 0) else { return };
    for_each_entry(dir as i32, &mut entries, &mut |name| {
        let Some(pid) = ue2_core::procfs::parse_pid(name) else { return };
        if path.set(b"/proc/").and_then(|_| path.push(name)).and_then(|_| path.push(b"/stat")).is_err() {
            return;
        }
        let mut stat = [0u8; 512];
        let Ok(fd) = sys::open(path.as_ptr(), O_CLOEXEC, 0) else { return };
        let read = sys!(nr::READ, fd, stat.as_mut_ptr(), stat.len()).unwrap_or(0);
        sys::close(fd as i32);
        if ue2_core::procfs::parent_in_stat(&stat[..read]) == Some(me) {
            found(pid);
        }
    });
    sys::close(dir as i32);
}

/// Calls `found` with every entry name of the directory open on `dir` that
/// starts with a digit.
pub fn for_each_entry(dir: i32, buffer: &mut [u8; 4096], found: &mut dyn FnMut(&[u8])) {
    loop {
        let Ok(count) = sys!(nr::GETDENTS64, dir, buffer.as_mut_ptr(), buffer.len()) else { break };
        if count == 0 {
            break;
        }
        let mut at = 0;
        while at < count {
            let length = u16::from_ne_bytes([buffer[at + 16], buffer[at + 17]]) as usize;
            let name = &buffer[at + 19..at + length];
            let name = &name[..name.iter().position(|byte| *byte == 0).unwrap_or(name.len())];
            at += length;
            if name.first().is_some_and(|byte| byte.is_ascii_digit()) {
                found(name);
            }
        }
    }
}

fn signal_children(signal: u32) {
    for_each_child(&mut |pid| {
        let _ = sys!(nr::KILL, pid, signal);
    });
}

/// How the launcher looks after a session.
#[derive(Clone, Copy, PartialEq)]
enum Supervision {
    /// It becomes the program: the session's process is the program's.
    None,
    /// `--supervise`: it stays behind as the parent of every process of the
    /// session, as a tracer does, and exits with the program's status when
    /// the last of them has exited. Interactive sessions use this.
    WaitAll,
    /// `--kill-on-exit`: the same, but whatever the program leaves behind
    /// is killed when it exits. Maintenance commands use this.
    KillOnExit,
}

/// The supervisor adopts every orphan of the session, passes on the
/// signals that would end it, and never runs guest code; it waits without
/// polling. The program dies with it.
unsafe fn supervise(mode: Supervision) {
    const PR_SET_CHILD_SUBREAPER: usize = 36;
    const PR_SET_PDEATHSIG: usize = 1;
    const SIGCHLD: usize = 17;
    const WALL: usize = 0x4000_0000;
    let _ = sys!(nr::PRCTL, PR_SET_CHILD_SUBREAPER, 1);
    let main = match sys!(nr::CLONE, SIGCHLD, 0, 0, 0, 0) {
        Ok(0) => {
            let _ = sys!(nr::PRCTL, PR_SET_PDEATHSIG, ue2_core::abi::SIGKILL);
            fresh_signal_state();
            return;
        }
        Ok(pid) => pid as i32,
        Err(errno) => fatal(&[Arg::S(b"cannot start the session: errno "), Arg::D(errno as i64)]),
    };
    // The signals the supervisor acts on stay blocked and are taken one at
    // a time, so none is lost or left waiting: a child's exit and a signal
    // to forward are both just the next signal. The program was forked
    // before this, with the mask it had.
    const FORWARDED: [u32; 4] = [1, 2, 3, 15];
    const HOW_BLOCK: usize = 0;
    const WNOHANG: usize = 1;
    let set: u64 = FORWARDED.iter().fold(1 << (SIGCHLD - 1), |set, signal| set | 1 << (signal - 1));
    let _ = sys!(nr::RT_SIGPROCMASK, HOW_BLOCK, &set as *const u64, 0, 8);
    let mut code = 0;
    let mut main_done = false;
    loop {
        // Reap whatever has exited.
        loop {
            let mut status = 0i32;
            match sys!(nr::WAIT4, -1i64, &mut status as *mut i32, WALL | WNOHANG, 0) {
                Ok(0) => break,
                Ok(pid) => {
                    if pid as i32 == main {
                        main_done = true;
                        code = if status & 0x7f == 0 { (status >> 8) & 0xff } else { 128 + (status & 0x7f) };
                    }
                    if main_done && mode == Supervision::KillOnExit {
                        // Again after every exit: orphans arrive as their
                        // parents die.
                        signal_children(ue2_core::abi::SIGKILL);
                    }
                }
                Err(ue2_core::errno::EINTR) => {}
                // No child left: the session is over.
                Err(_) => sys::exit_group(code),
            }
        }
        match sys!(nr::RT_SIGTIMEDWAIT, &set as *const u64, 0, 0, 8) {
            Ok(signal) if signal != SIGCHLD => {
                let kill = main_done && mode == Supervision::KillOnExit;
                signal_children(if kill { ue2_core::abi::SIGKILL } else { signal as u32 });
            }
            _ => {}
        }
    }
}

/// A session starts as a login would: every signal at its default action
/// and none blocked. An Android application ignores SIGHUP and blocks
/// others, and both would pass to every guest process otherwise, so that
/// closing the terminal could not hang up background jobs.
fn fresh_signal_state() {
    const SIGSTOP: u32 = 19;
    const HOW_SETMASK: usize = 2;
    let default = SigAction::default();
    for signal in (1..=64).filter(|signal| *signal != ue2_core::abi::SIGKILL && *signal != SIGSTOP) {
        let _ = sys::sigaction(signal, Some(&default), None);
    }
    let empty: u64 = 0;
    let _ = sys!(nr::RT_SIGPROCMASK, HOW_SETMASK, &empty as *const u64, 0, 8);
}

/// Makes the guest path of every bind exist in the root file system, as a
/// directory or an empty file like its source, so that it can be listed and
/// entered like a mount point. Paths under another bind are left alone.
fn create_mount_points(root: &[u8], binds: &[Bind]) {
    let mut host = ue2_core::path::PathBuf::new();
    for bind in binds {
        if binds.iter().any(|other| other.guest.len() < bind.guest.len()
            && bind.guest.starts_with(other.guest)
            && (other.guest == b"/" || bind.guest[other.guest.len()] == b'/'))
        {
            continue;
        }
        let mut source = ue2_core::path::PathBuf::new();
        let mut stat = sys::Stat::default();
        if source.set(bind.host).is_err() || sys!(nr::NEWFSTATAT, AT_FDCWD, source.as_ptr(), &mut stat as *mut sys::Stat, 0).is_err() {
            continue;
        }
        let directory = stat.mode & sys::S_IFMT == 0o040000;
        // Create each missing ancestor, then the mount point itself.
        let mut end = 1;
        while end <= bind.guest.len() {
            let next = bind.guest[end..].iter().position(|byte| *byte == b'/').map_or(bind.guest.len(), |at| end + at);
            if host.set(root).and_then(|_| host.push(&bind.guest[..next])).is_err() {
                break;
            }
            let last = next == bind.guest.len();
            if !last || directory {
                let _ = sys!(nr::MKDIRAT, AT_FDCWD, host.as_ptr(), 0o755);
            } else if let Ok(fd) = sys::open(host.as_ptr(), O_CREAT | O_EXCL | O_CLOEXEC | 1, 0o644) {
                sys::close(fd as i32);
            }
            end = next + 1;
        }
    }
}

/// Changes to a guest directory; false when it cannot be entered.
fn enter_directory(work: &mut Work, path: &[u8]) -> bool {
    if path.len() >= work.bufs.upath.len() {
        return false;
    }
    work.bufs.upath[..path.len()].copy_from_slice(path);
    matches!(resolve_buffered(&mut work.bufs, &mut work.r1, AT_FDCWD, path.len(), true), Ok(Loc::Host))
        && sys!(nr::CHDIR, work.r1.host.as_ptr()).is_ok()
}

/// Resolves a guest path given on the command line into `work.r1`.
fn enter(work: &mut Work, path: &[u8]) {
    if path.len() >= work.bufs.upath.len() {
        fatal(&[Arg::S(b"path too long: "), Arg::S(path)]);
    }
    work.bufs.upath[..path.len()].copy_from_slice(path);
    match resolve_buffered(&mut work.bufs, &mut work.r1, AT_FDCWD, path.len(), true) {
        Ok(Loc::Host) => {}
        _ => fatal(&[Arg::S(b"cannot resolve "), Arg::S(path)]),
    }
}

/// Parses the command line, establishes the session and execs the program.
///
/// # Safety
///
/// Called once, single threaded, with the vestibule already mapped.
pub unsafe fn run(stack: &Stack) -> ! {
    let arg = |index: usize| -> &'static [u8] { cstr(*stack.argv.add(index)) };
    let mut root: &[u8] = b"";
    let mut cwd: &[u8] = b"/";
    let mut link_store: &[u8] = b"";
    let mut supervision = Supervision::None;
    let mut flags = 0;
    let mut binds = [Bind::new(b"", b""); MAX_BINDS];
    let mut nbinds = 0;
    let mut index = 1;
    while index < stack.argc {
        let word = arg(index);
        let mut value = || -> &'static [u8] {
            index += 1;
            if index >= stack.argc {
                usage(b"an option is missing its value");
            }
            arg(index)
        };
        match word {
            b"--rootfs" => root = value(),
            b"--cwd" => cwd = value(),
            b"--bind" | b"--share" => {
                let share = word == b"--share";
                let spec = value();
                // The guest side never contains a colon; the host side may.
                let Some(colon) = spec.iter().rposition(|byte| *byte == b':') else {
                    usage(b"--bind and --share take HOST:GUEST");
                };
                if nbinds == MAX_BINDS {
                    usage(b"too many binds");
                }
                binds[nbinds] = Bind { host: &spec[..colon], guest: &spec[colon + 1..], share };
                nbinds += 1;
            }
            b"--version" => {
                for part in [b"ue2 ".as_slice(), env!("CARGO_PKG_VERSION").as_bytes(), b" ", env!("UE2_SOURCE").as_bytes(), b"\n"] {
                    let _ = sys::write_all(1, part);
                }
                sys::exit_group(0);
            }
            b"--debug" => flags |= FLAG_DEBUG,
            b"--link-store" => link_store = value(),
            b"--emulate-links" => flags |= FLAG_FORCE_LINK_EMULATION,
            b"--kill-on-exit" => supervision = Supervision::KillOnExit,
            b"--supervise" => supervision = Supervision::WaitAll,
            b"--" => {
                index += 1;
                break;
            }
            _ if word.first() == Some(&b'-') => usage(b"unknown option"),
            _ => break,
        }
        index += 1;
    }
    if root.is_empty() {
        usage(b"--rootfs is required");
    }
    if index >= stack.argc {
        usage(b"no program given");
    }

    if !link_store.is_empty() {
        open_link_store(link_store);
        flags |= FLAG_LINK_STORE;
    } else if flags & FLAG_FORCE_LINK_EMULATION != 0 {
        usage(b"--emulate-links needs --link-store");
    }
    // Name the root and every bind source as the kernel does (see
    // `canonical`). The names are needed until the configuration is
    // published and when mount points are made.
    let Ok(names) = sys::mmap(0, (MAX_BINDS + 1) * ue2_core::path::PATH_MAX, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0) else {
        fatal(&[Arg::S(b"out of memory")]);
    };
    let names = core::slice::from_raw_parts_mut(names as *mut [u8; ue2_core::path::PATH_MAX], MAX_BINDS + 1);
    let (root_name, bind_names) = names.split_first_mut().unwrap();
    let root = canonical(root, root_name);
    for (bind, name) in binds[..nbinds].iter_mut().zip(bind_names.iter_mut()) {
        bind.host = canonical(bind.host, name);
    }
    publish_config(flags, root, &binds[..nbinds]);
    state::load_config();
    crate::shared::create();
    crate::shared::map();

    create_mount_points(root, &binds[..nbinds]);
    let top = pool::ue2_stack_acquire();
    let work = pool::work_of(top);
    if cwd.first() != Some(&b'/') {
        usage(b"--cwd must be an absolute guest path");
    }
    if !enter_directory(work, cwd) {
        // A working directory that went away is not worth refusing the
        // session for: start at the root, and say so.
        crate::log::write(&[Arg::S(b"ue2: cannot enter "), Arg::S(cwd), Arg::S(b"; starting in /\n")]);
        if !enter_directory(work, b"/") {
            fatal(&[Arg::S(b"cannot enter the root directory")]);
        }
    }

    if supervision != Supervision::None {
        supervise(supervision);
    }
    crate::signal::install(0);
    // A session started without new privileges keeps that for its guest;
    // the flag the filter needs below is the engine's own.
    if sys!(nr::PRCTL, PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) == Ok(1) {
        state::with(|state| state.no_new_privs = true);
    }
    // From here on only the gate may issue system calls.
    install_filter();

    let program = arg(index);
    enter(work, program);
    let argv = stack.argv.add(index) as usize;
    let errno = match exec::prepare(None, work, program, argv, stack.envp as usize, sys::sigmask() & !UNBLOCKABLE) {
        Ok(tail) => {
            let errno = exec::commit(&tail);
            exec::abandon(&tail);
            errno
        }
        Err(errno) => errno,
    };
    fatal(&[Arg::S(b"cannot execute "), Arg::S(program), Arg::S(b": errno "), Arg::D(errno as i64)])
}
