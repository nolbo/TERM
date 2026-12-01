//! Guest `execve`: validation before the point of no return, the handoff,
//! and the real exec of the engine with the guest's own vectors.

use ue2_core::abi::*;
use ue2_core::elf::EHDR_LEN;
use ue2_core::errno::{E2BIG, EACCES, ELOOP, ENOEXEC};
use ue2_core::shebang::{self, HEADER_LEN};
use ue2_core::state::{Handoff, HANDOFF_HAS_INTERP};
use ue2_core::syscalls::nr;

use crate::fs::{resolve_buffered, Loc};
use crate::loader::inspect;
use crate::pool::Work;
use crate::state;
use crate::sys::{self, sys, Stat, S_IFMT, S_IFREG};

const MFD_CLOEXEC: usize = 1;
const MAX_SCRIPT_DEPTH: u32 = 4;
const MAX_ARGS: usize = 1 << 20;

/// What the final exec needs, and what to undo if it fails. This is stored
/// in memory that outlives the engine stack (see `ue2_exec_tail`).
#[repr(C)]
#[derive(Clone, Copy)]
pub struct Tail {
    pub argv: usize,
    pub envp: usize,
    /// Rewritten argument vector of a script, to unmap on failure.
    region: usize,
    region_len: usize,
}

/// Builds `[interpreter, argument?, script, old[1..]]` in a new mapping.
unsafe fn script_argv(old: usize, interpreter: &[u8], argument: Option<&[u8]>, script: &[u8]) -> Result<Tail, i32> {
    let mut count = 0usize;
    if old != 0 {
        while *((old + count * 8) as *const usize) != 0 {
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
        *slot = *((old + index * 8) as *const usize);
        slot = slot.add(1);
    }
    *slot = 0;
    Ok(Tail { argv: region + strings, envp: 0, region, region_len: len })
}

fn release(tail: &Tail) {
    if tail.region != 0 {
        sys::munmap(tail.region, tail.region_len);
    }
}

/// Undoes `prepare` after the final exec failed.
pub fn abandon(tail: &Tail) {
    sys::close(HANDOFF_FD);
    sys::close(NEXT_EXE_FD);
    sys::close(INTERP_FD);
    release(tail);
}

fn open_program(work: &Work) -> Result<i32, i32> {
    let fd = sys::open(work.r1.host.as_ptr(), O_CLOEXEC, 0)? as i32;
    let mut stat = Stat::default();
    let usable = sys::fstat(fd, &mut stat).is_ok() && stat.mode & S_IFMT == S_IFREG && stat.mode & 0o111 != 0;
    if !usable {
        sys::close(fd);
        return Err(EACCES);
    }
    Ok(fd)
}

/// Checks the program whose resolved path is in `work.r1` and stages
/// everything the loader needs. Nothing irreversible has happened when
/// this returns; on error nothing is left behind.
///
/// `name` is the program path as the caller wrote it, which a script's
/// interpreter receives as its argument.
///
/// # Safety
///
/// `argv` and `envp` must be valid NULL-terminated pointer arrays.
pub unsafe fn prepare(work: &mut Work, name: &[u8], argv: usize, envp: usize, sigmask: u64) -> Result<Tail, i32> {
    let mut tail = Tail { argv, envp, region: 0, region_len: 0 };
    let mut script = [0u8; HEADER_LEN];
    let mut script_len = name.len().min(HEADER_LEN);
    script[..script_len].copy_from_slice(&name[..script_len]);
    let mut depth = 0;

    let (fd, image) = loop {
        let fd = match open_program(work) {
            Ok(fd) => fd,
            Err(errno) => {
                release(&tail);
                return Err(errno);
            }
        };
        let mut header = [0u8; HEADER_LEN];
        let got = sys::pread(fd, &mut header, 0).unwrap_or(0);
        if let Some(line) = shebang::parse(&header[..got]) {
            sys::close(fd);
            depth += 1;
            let rewritten = if depth > MAX_SCRIPT_DEPTH {
                Err(ELOOP)
            } else {
                script_argv(tail.argv, line.interpreter, line.argument, &script[..script_len])
            };
            release(&tail);
            tail = Tail { envp, ..rewritten? };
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
            Ok(image) => break (fd, image),
            Err(errno) => {
                sys::close(fd);
                release(&tail);
                return Err(errno);
            }
        }
    };

    let staged = (|| -> Result<(), i32> {
        work.handoff = Handoff::new(state::with(|state| state.creds), sigmask);
        work.handoff.set_exe(work.r1.guest.as_bytes())?;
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
