//! Guest `execve`: validation before the point of no return, the handoff,
//! and the real exec of the engine with the guest's own vectors.

use ue2_core::abi::*;
use ue2_core::elf::EHDR_LEN;
use ue2_core::errno::{E2BIG, EACCES, ELOOP, ENOEXEC};
use ue2_core::shebang::{self, HEADER_LEN};
use ue2_core::creds::Program;
use ue2_core::state::{Handoff, HANDOFF_HAS_INTERP, HANDOFF_NO_NEW_PRIVS, HANDOFF_SECURE, NO_LIMIT_OVERRIDE};
use ue2_core::syscalls::nr;

use crate::fs::{resolve_buffered, Loc};
use crate::loader::inspect;
use crate::pool::Work;
use crate::state;
use crate::sys::{self, sys, Stat, S_IFMT, S_IFREG};
use crate::user;

const MFD_CLOEXEC: usize = 1;
const MAX_SCRIPT_DEPTH: usize = 4;
const MAX_ARGS: usize = 1 << 20;

/// What the final exec needs, and what to undo if it fails. This is stored
/// in memory that outlives the engine stack (see `ue2_exec_tail`).
#[repr(C)]
#[derive(Clone, Copy)]
pub struct Tail {
    pub argv: usize,
    pub envp: usize,
    /// Argument vectors rewritten for scripts. A later one points into the
    /// strings of the earlier ones, so all of them live until the end.
    regions: [(usize, usize); MAX_SCRIPT_DEPTH],
    nregions: usize,
}

/// Builds `[interpreter, argument?, script, old[1..]]` in a new mapping
/// and makes it the argument vector of `tail`.
unsafe fn script_argv(tail: &mut Tail, interpreter: &[u8], argument: Option<&[u8]>, script: &[u8]) -> Result<(), i32> {
    if tail.nregions == MAX_SCRIPT_DEPTH {
        return Err(ELOOP);
    }
    // The old vector may be the guest's: every read of it may fault.
    let old = tail.argv;
    let mut count = 0usize;
    if old != 0 {
        while user::read::<usize>(old + count * 8)? != 0 {
            count += 1;
            if count > MAX_ARGS {
                return Err(E2BIG);
            }
        }
    }
    let strings = interpreter.len() + argument.map_or(0, |arg| arg.len() + 1) + script.len() + 2;
    let strings = (strings + 7) & !7;
    let len = strings + (count + 4) * 8;
    let region = sys::mmap(0, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0)?;

    let mut text = region as *mut u8;
    let mut slot = (region + strings) as *mut usize;
    let mut put = |bytes: &[u8]| {
        core::ptr::copy_nonoverlapping(bytes.as_ptr(), text, bytes.len());
        *text.add(bytes.len()) = 0;
        *slot = text as usize;
        slot = slot.add(1);
        text = text.add(bytes.len() + 1);
    };
    put(interpreter);
    if let Some(argument) = argument {
        put(argument);
    }
    put(script);
    for index in 1..count {
        match user::read::<usize>(old + index * 8) {
            Ok(arg) => *slot = arg,
            Err(errno) => {
                sys::munmap(region, len);
                return Err(errno);
            }
        }
        slot = slot.add(1);
    }
    *slot = 0;
    tail.regions[tail.nregions] = (region, len);
    tail.nregions += 1;
    tail.argv = region + strings;
    Ok(())
}

fn release(tail: &Tail) {
    for (region, len) in &tail.regions[..tail.nregions] {
        sys::munmap(*region, *len);
    }
}

/// Undoes `prepare` after the final exec failed.
pub fn abandon(tail: &Tail) {
    sys::park(HANDOFF_FD);
    sys::park(NEXT_EXE_FD);
    sys::park(INTERP_FD);
    release(tail);
}

unsafe fn open_program(top: Option<usize>, work: &mut Work) -> Result<(i32, Stat), i32> {
    let path = work.r1.host.as_ptr() as usize;
    let fd = match sys::open(work.r1.host.as_ptr(), O_CLOEXEC, 0) {
        // An emulated hard link: execute its data.
        Err(EACCES) => match crate::links::probe(AT_FDCWD as usize, path, 0) {
            Some(stub) => crate::links::open_data(top, stub, O_CLOEXEC, 0)?,
            None => return Err(EACCES),
        },
        result => result?,
    } as i32;
    let mut stat = Stat::default();
    // Execute permission as the guest sees the file: its class's bit, or
    // for root any execute bit.
    let usable = sys::fstat(fd, &mut stat).is_ok() && stat.mode & S_IFMT == S_IFREG && {
        let source = crate::meta::Source::Fd(fd);
        if crate::meta::in_share(source) {
            // Host semantics: any execute bit.
            stat.mode & 0o111 != 0
        } else {
            let shown = crate::meta::view(&mut work.meta, source, &stat);
            crate::dac::may_exec(&crate::dac::creds(), &shown)
        }
    };
    if !usable {
        sys::close(fd);
        return Err(EACCES);
    }
    Ok((fd, stat))
}

/// What the program open on `fd` confers through its set-user-ID and
/// set-group-ID bits and its file capabilities, as the guest sees them.
///
/// Only a file of the session itself confers anything: one reached
/// through a bind belongs to the host, and a shared folder is treated as
/// a file system mounted `nosuid`. Nothing real changes; the Android user
/// stays.
unsafe fn conferred(work: &mut Work, fd: i32, stat: &Stat) -> Program {
    if stat.uid != state::session().real_uid {
        return Program::default();
    }
    let shown = crate::meta::view(&mut work.meta, crate::meta::Source::Fd(fd), stat);
    let (set_uid, set_gid) = ue2_core::meta::set_ids(&shown);
    let caps = crate::caps::for_exec(&mut work.meta, fd, stat);
    let program = Program { set_uid, set_gid, caps };
    if program == Program::default() || crate::fs::in_share(fd as usize, b"\0".as_ptr() as usize) {
        return Program::default();
    }
    program
}

/// Checks the program whose resolved path is in `work.r1` and stages
/// everything the loader needs. Nothing irreversible has happened when
/// this returns; on error nothing is left behind.
///
/// `name` is the program path as the caller wrote it, which a script's
/// interpreter receives as its argument. `top` is the slot of the trap
/// being handled, if any.
///
/// # Safety
///
/// `argv` and `envp` are guest pointers: NULL-terminated pointer arrays.
pub unsafe fn prepare(top: Option<usize>, work: &mut Work, name: &[u8], argv: usize, envp: usize, sigmask: u64) -> Result<Tail, i32> {
    let mut tail = Tail { argv, envp, regions: [(0, 0); MAX_SCRIPT_DEPTH], nregions: 0 };
    let mut script = [0u8; HEADER_LEN];
    let mut script_len = name.len().min(HEADER_LEN);
    script[..script_len].copy_from_slice(&name[..script_len]);

    let (fd, stat, image) = loop {
        let (fd, stat) = match open_program(top, work) {
            Ok(opened) => opened,
            Err(errno) => {
                release(&tail);
                return Err(errno);
            }
        };
        let mut header = [0u8; HEADER_LEN];
        let got = sys::pread(fd, &mut header, 0).unwrap_or(0);
        if let Some(line) = shebang::parse(&header[..got]) {
            sys::close(fd);
            if let Err(errno) = script_argv(&mut tail, line.interpreter, line.argument, &script[..script_len]) {
                release(&tail);
                return Err(errno);
            }
            // The interpreter is the next program, and the name a nested
            // interpreter would be handed.
            script_len = line.interpreter.len();
            script[..script_len].copy_from_slice(line.interpreter);
            work.bufs.upath[..script_len].copy_from_slice(line.interpreter);
            match resolve_buffered(&mut work.bufs, &mut work.r1, AT_FDCWD, script_len, true) {
                Ok(Loc::Host) => continue,
                Ok(Loc::Raw) => {
                    release(&tail);
                    return Err(ENOEXEC);
                }
                Err(errno) => {
                    release(&tail);
                    return Err(errno);
                }
            }
        }
        if got < EHDR_LEN {
            sys::close(fd);
            release(&tail);
            return Err(ENOEXEC);
        }
        match inspect(fd, &mut work.bufs.buf) {
            Ok(image) => break (fd, stat, image),
            Err(errno) => {
                sys::close(fd);
                release(&tail);
                return Err(errno);
            }
        }
    };

    // The set-id bits that count are those of the program finally loaded:
    // a script's are ignored, as by Linux.
    let program = conferred(work, fd, &stat);
    let staged = (|| -> Result<(), i32> {
        let tid = state::gettid();
        let (mut creds, nofile, no_new_privs) = state::with(|state| (state.creds, state.nofile, state.no_new_privs(tid)));
        let secure = creds.exec(&program, no_new_privs);
        work.handoff = Handoff::new(creds, sigmask);
        if no_new_privs {
            work.handoff.flags |= HANDOFF_NO_NEW_PRIVS;
        }
        if secure {
            work.handoff.flags |= HANDOFF_SECURE;
        }
        work.handoff.nofile = nofile.unwrap_or(NO_LIMIT_OVERRIDE);
        let sigsys_ignored = state::with(|state| state.sigsys.handler == crate::signal::SIG_IGN);
        work.handoff.ignored = crate::signal::ignored_faults() | if sigsys_ignored { sigbit(SIGSYS) } else { 0 };
        work.handoff.set_exe(work.r1.guest.as_bytes())?;
        work.handoff.set_comm(name);
        if let Some((offset, len)) = image.interp {
            sys::pread_exact(fd, &mut work.bufs.upath[..len], offset).map_err(|_| ENOEXEC)?;
            let len = work.bufs.upath[..len].iter().position(|byte| *byte == 0).ok_or(ENOEXEC)?;
            if len == 0 || !matches!(resolve_buffered(&mut work.bufs, &mut work.r2, AT_FDCWD, len, true)?, Loc::Host) {
                return Err(ENOEXEC);
            }
            let interp = sys::open(work.r2.host.as_ptr(), O_CLOEXEC, 0)? as i32;
            let moved = sys::dup3(interp, INTERP_FD);
            sys::close(interp);
            moved?;
            work.handoff.flags |= HANDOFF_HAS_INTERP;
        }
        let memory = sys!(nr::MEMFD_CREATE, b"ue2-handoff\0".as_ptr(), MFD_CLOEXEC)? as i32;
        let written = sys::write_all(memory, work.handoff.as_bytes()).and_then(|_| sys::dup3(memory, HANDOFF_FD).map(|_| ()));
        sys::close(memory);
        written?;
        sys::dup3(fd, NEXT_EXE_FD)?;
        Ok(())
    })();
    sys::close(fd);
    match staged {
        Ok(()) => Ok(tail),
        Err(errno) => {
            abandon(&tail);
            Err(errno)
        }
    }
}

/// The point of no return. Returns the errno when the kernel refuses.
pub fn commit(tail: &Tail) -> i32 {
    match sys!(nr::EXECVEAT, LOADER_FD, b"\0".as_ptr(), tail.argv, tail.envp, AT_EMPTY_PATH) {
        Err(errno) => errno,
        Ok(_) => unreachable!(),
    }
}
