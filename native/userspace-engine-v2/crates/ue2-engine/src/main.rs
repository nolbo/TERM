//! The v2 userspace engine: launcher, loader and system call handler in one
//! static executable.
//!
//! The same file is exec'd for every guest program. Without a handoff it is
//! the launcher of a new session; with one it loads the guest image the
//! previous image asked for and stays in the address space to serve it.

#![no_std]
#![no_main]

mod arch;
mod calls;
mod caps;
mod dac;
mod exec;
mod fs;
mod launch;
mod links;
mod loader;
mod meta;
mod log;
mod pool;
mod procview;
mod reloc;
mod shared;
mod signal;
mod state;
mod sys;
mod user;

use ue2_core::abi::*;
use ue2_core::errno::EBADF;
use ue2_core::syscalls::nr;

use loader::{Stack, AT_GID, AT_PAGESZ, AT_PHDR, AT_PHNUM, AT_UID};
use log::{fatal, Arg};
use sys::sys;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    log::write(&[Arg::S(b"ue2: internal error\n")]);
    sys::exit_group(134)
}

const RLIMIT_NOFILE: usize = 7;
const PT_LOAD: u32 = 1;

/// File offset of the vestibule inside the engine executable, from the
/// program headers the kernel mapped.
/// Also records the executable segment, so that the signal handler can tell
/// engine code from guest code.
unsafe fn vestibule_offset(stack: &Stack, base: usize) -> u64 {
    let vaddr = (arch::ue2_vestibule as usize - base) as u64;
    let phdrs = stack.aux(AT_PHDR).unwrap_or(0) as *const u8;
    for index in 0..stack.aux(AT_PHNUM).unwrap_or(0) {
        let phdr = phdrs.add(index * 56);
        let kind = *(phdr as *const u32);
        let offset = *(phdr.add(8) as *const u64);
        let start = *(phdr.add(16) as *const u64);
        let filesz = *(phdr.add(32) as *const u64);
        if kind == PT_LOAD && vaddr >= start && vaddr < start + filesz {
            signal::set_text(base + start as usize, base + (start + filesz) as usize);
            return offset + (vaddr - start);
        }
    }
    fatal(&[Arg::S(b"the engine executable has no vestibule")])
}

/// Maps the vestibule. In an exec'd image this must be the very first
/// system call: the session filter admits exactly this mapping from
/// outside the gate and nothing else.
///
/// Returns true in the first process of a session, which is recognised by
/// the engine's descriptors not being there yet.
unsafe fn map_vestibule(offset: u64) -> bool {
    let map = || {
        sys::mmap(
            VESTIBULE_ADDR as usize,
            VESTIBULE_LEN as usize,
            PROT_READ | PROT_EXEC,
            MAP_PRIVATE | MAP_FIXED_NOREPLACE,
            LOADER_FD,
            offset,
        )
    };
    let mut mapped = map();
    let new_session = mapped == Err(EBADF);
    if new_session {
        // A new session: nothing is inherited, and no filter is active yet.
        let mut limit = [0u64; 2];
        let _ = sys!(nr::PRLIMIT64, 0, RLIMIT_NOFILE, 0, limit.as_mut_ptr());
        let needed = FD_ISLAND_LAST as u64 + 1;
        if limit[0] < needed {
            if limit[1] < needed {
                fatal(&[Arg::S(b"the open file limit is below "), Arg::D(needed as i64)]);
            }
            limit[0] = limit[1];
            let _ = sys!(nr::PRLIMIT64, 0, RLIMIT_NOFILE, limit.as_ptr(), 0);
        }
        let own = match sys::open(b"/proc/self/exe\0".as_ptr(), O_CLOEXEC, 0) {
            Ok(fd) => fd as i32,
            Err(_) => fatal(&[Arg::S(b"cannot open the engine executable")]),
        };
        if sys::dup3(own, LOADER_FD).is_err() {
            fatal(&[Arg::S(b"cannot reserve the engine descriptors")]);
        }
        sys::close(own);
        // Claim the rest of the island. Whatever was inherited on these
        // numbers is dropped; a session never shares them with its caller.
        for fd in LOADER_FD + 1..=FD_ISLAND_LAST as i32 {
            sys::park(fd);
        }
        mapped = map();
    }
    match mapped {
        Ok(addr) if addr == VESTIBULE_ADDR as usize => {}
        Ok(addr) => {
            sys::munmap(addr, VESTIBULE_LEN as usize);
            fatal(&[Arg::S(b"this kernel cannot place the vestibule")]);
        }
        Err(errno) => fatal(&[Arg::S(b"cannot map the vestibule: errno "), Arg::D(errno as i64)]),
    }
    sys::gate_is_ready();
    new_session
}

/// Entry from `_start`, on the stack the kernel prepared.
#[no_mangle]
unsafe extern "C" fn ue2_entry(sp: *mut usize, dynamic: *const reloc::Dyn, base: usize) -> ! {
    reloc::apply(base, dynamic);
    let stack = Stack::parse(sp);

    let session = state::session_mut();
    session.page = stack.aux(AT_PAGESZ).unwrap_or(4096);
    session.real_uid = stack.aux(AT_UID).unwrap_or(0) as u32;
    session.real_gid = stack.aux(AT_GID).unwrap_or(0) as u32;
    session.vestibule_offset = vestibule_offset(&stack, base);
    if map_vestibule(session.vestibule_offset) {
        launch::run(&stack)
    } else {
        loader::run(&stack)
    }
}
