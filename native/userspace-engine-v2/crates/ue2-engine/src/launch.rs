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
const SECCOMP_SET_MODE_FILTER: usize = 1;

const USAGE: &[u8] = b"usage: ue2 --rootfs DIR [--bind HOST:GUEST]... [--cwd DIR] [--link-store DIR [--emulate-links]] [--kill-on-exit] [--debug] [--] PROGRAM [ARG]...\n";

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

static FORWARD: core::sync::atomic::AtomicU32 = core::sync::atomic::AtomicU32::new(0);

extern "C" fn remember_signal(signal: i32) {
    FORWARD.store(signal as u32, core::sync::atomic::Ordering::Relaxed);
}

/// Every process the supervisor still has below it.
fn kill_descendants(signal: u32) {
    let mut tasks = [0u8; 4096];
    let Ok(dir) = sys::open(b"/proc/self/task\0".as_ptr(), O_DIRECTORY | O_CLOEXEC, 0) else { return };
    let mut path = ue2_core::path::PathBuf::new();
    loop {
        let Ok(count) = sys!(nr::GETDENTS64, dir, tasks.as_mut_ptr(), tasks.len()) else { break };
        if count == 0 {
            break;
        }
        let mut at = 0;
        while at < count {
            let length = u16::from_ne_bytes([tasks[at + 16], tasks[at + 17]]) as usize;
            let name = &tasks[at + 19..at + length];
            let name = &name[..name.iter().position(|byte| *byte == 0).unwrap_or(name.len())];
            at += length;
            if name.first().is_none_or(|byte| !byte.is_ascii_digit()) {
                continue;
            }
            if path.set(b"/proc/self/task/").and_then(|_| path.push(name)).and_then(|_| path.push(b"/children")).is_err() {
                continue;
            }
            let mut children = [0u8; 4096];
            let Ok(fd) = sys::open(path.as_ptr(), O_CLOEXEC, 0) else { continue };
            let read = sys!(nr::READ, fd, children.as_mut_ptr(), children.len()).unwrap_or(0);
            sys::close(fd as i32);
            for pid in children[..read].split(|byte| *byte == b' ') {
                if let Some(pid) = ue2_core::procfs::parse_pid(pid) {
                    let _ = sys!(nr::KILL, pid, signal);
                }
            }
        }
    }
    sys::close(dir as i32);
}

/// `--kill-on-exit`: the launcher stays behind as a small supervisor that
/// adopts every orphan of the session, and when the program it started
/// exits, kills what is left and exits with the program's status. Signals
/// that would end the supervisor are passed on instead. It never runs guest
/// code and waits without polling.
unsafe fn supervise() {
    const PR_SET_CHILD_SUBREAPER: usize = 36;
    const PR_SET_PDEATHSIG: usize = 1;
    const SIGCHLD: usize = 17;
    const WALL: usize = 0x4000_0000;
    let _ = sys!(nr::PRCTL, PR_SET_CHILD_SUBREAPER, 1);
    let main = match sys!(nr::CLONE, SIGCHLD, 0, 0, 0, 0) {
        Ok(0) => {
            // The session: dies with its supervisor.
            let _ = sys!(nr::PRCTL, PR_SET_PDEATHSIG, ue2_core::abi::SIGKILL);
            return;
        }
        Ok(pid) => pid as i32,
        Err(errno) => fatal(&[Arg::S(b"cannot start the session: errno "), Arg::D(errno as i64)]),
    };
    let action = SigAction { handler: remember_signal as usize, flags: 0, restorer: 0, mask: 0 };
    for signal in [1u32, 2, 3, 15] {
        let _ = sys::sigaction(signal, Some(&action), None);
    }
    let mut code = 0;
    let mut main_done = false;
    loop {
        let mut status = 0i32;
        match sys!(nr::WAIT4, -1i64, &mut status as *mut i32, WALL, 0) {
            Ok(pid) => {
                if pid as i32 == main {
                    main_done = true;
                    code = if status & 0x7f == 0 { (status >> 8) & 0xff } else { 128 + (status & 0x7f) };
                    kill_descendants(ue2_core::abi::SIGKILL);
                }
            }
            Err(ue2_core::errno::EINTR) => {
                let signal = FORWARD.swap(0, core::sync::atomic::Ordering::Relaxed);
                if signal != 0 {
                    kill_descendants(if main_done { ue2_core::abi::SIGKILL } else { signal });
                }
            }
            Err(_) => break,
        }
    }
    sys::exit_group(code)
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
    let mut kill_on_exit = false;
    let mut flags = 0;
    let mut binds = [Bind { guest: b"", host: b"" }; MAX_BINDS];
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
            b"--bind" => {
                let spec = value();
                let Some(colon) = spec.iter().position(|byte| *byte == b':') else {
                    usage(b"--bind takes HOST:GUEST");
                };
                if nbinds == MAX_BINDS {
                    usage(b"too many binds");
                }
                binds[nbinds] = Bind { host: &spec[..colon], guest: &spec[colon + 1..] };
                nbinds += 1;
            }
            b"--debug" => flags |= FLAG_DEBUG,
            b"--link-store" => link_store = value(),
            b"--emulate-links" => flags |= FLAG_FORCE_LINK_EMULATION,
            b"--kill-on-exit" => kill_on_exit = true,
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
    publish_config(flags, root, &binds[..nbinds]);
    state::load_config();
    crate::shared::create();
    crate::shared::map();

    let top = pool::ue2_stack_acquire();
    let work = pool::work_of(top);
    if cwd.first() != Some(&b'/') {
        usage(b"--cwd must be an absolute guest path");
    }
    enter(work, cwd);
    if let Err(errno) = sys!(nr::CHDIR, work.r1.host.as_ptr()) {
        fatal(&[Arg::S(b"cannot enter "), Arg::S(cwd), Arg::S(b": errno "), Arg::D(errno as i64)]);
    }

    if kill_on_exit {
        supervise();
    }
    crate::signal::install(0);
    // From here on only the gate may issue system calls.
    install_filter();

    let program = arg(index);
    enter(work, program);
    let argv = stack.argv.add(index) as usize;
    let errno = match exec::prepare(work, program, argv, stack.envp as usize, sys::sigmask() & !UNBLOCKABLE) {
        Ok(tail) => {
            let errno = exec::commit(&tail);
            exec::abandon(&tail);
            errno
        }
        Err(errno) => errno,
    };
    fatal(&[Arg::S(b"cannot execute "), Arg::S(program), Arg::S(b": errno "), Arg::D(errno as i64)])
}
