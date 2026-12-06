//! Placing a guest image in a freshly exec'd engine process.
//!
//! The kernel has already built the initial stack from the guest's own
//! argument and environment vectors, because the engine was exec'd with
//! them. The loader maps the program and its interpreter, rewrites the
//! auxiliary vector in place and jumps. The kernel's stack and program
//! break are used as they are.

use ue2_core::abi::*;
use ue2_core::elf::{self, Image, EHDR_LEN, PF_R, PF_W, PF_X};
use ue2_core::errno::{ENOEXEC, ENOMEM};
use ue2_core::state::{HANDOFF_HAS_INTERP, HANDOFF_NO_NEW_PRIVS, HANDOFF_SECURE, NO_LIMIT_OVERRIDE};
use ue2_core::syscalls::nr;

use crate::arch::ue2_enter_guest;
use crate::log::{fatal, Arg};
use crate::pool::{self, Work};
use crate::state::{self, session, session_mut};
use crate::sys::{self, sys, Stat};
use crate::signal;

pub const AT_NULL: usize = 0;
pub const AT_PHDR: usize = 3;
pub const AT_PHENT: usize = 4;
pub const AT_PHNUM: usize = 5;
pub const AT_PAGESZ: usize = 6;
pub const AT_BASE: usize = 7;
pub const AT_ENTRY: usize = 9;
pub const AT_UID: usize = 11;
pub const AT_EUID: usize = 12;
pub const AT_GID: usize = 13;
pub const AT_EGID: usize = 14;
pub const AT_SECURE: usize = 23;
pub const AT_EXECFN: usize = 31;

const PR_SET_NAME: usize = 15;

/// The initial process stack as the kernel laid it out.
pub struct Stack {
    pub sp: *mut usize,
    pub argc: usize,
    pub argv: *mut usize,
    pub envp: *mut usize,
    auxv: *mut [usize; 2],
}

impl Stack {
    /// # Safety
    ///
    /// `sp` must be the stack pointer the kernel passed to the program.
    pub unsafe fn parse(sp: *mut usize) -> Self {
        let argc = *sp;
        let argv = sp.add(1);
        let envp = argv.add(argc + 1);
        let mut end = envp;
        while *end != 0 {
            end = end.add(1);
        }
        Self { sp, argc, argv, envp, auxv: end.add(1) as *mut [usize; 2] }
    }

    pub fn aux(&self, key: usize) -> Option<usize> {
        let mut entry = self.auxv;
        // SAFETY: the vector is terminated by AT_NULL.
        unsafe {
            while (*entry)[0] != AT_NULL {
                if (*entry)[0] == key {
                    return Some((*entry)[1]);
                }
                entry = entry.add(1);
            }
        }
        None
    }

    fn set_aux(&self, key: usize, value: usize) {
        let mut entry = self.auxv;
        // SAFETY: as above; the stack is ours to edit before the guest runs.
        unsafe {
            while (*entry)[0] != AT_NULL {
                if (*entry)[0] == key {
                    (*entry)[1] = value;
                }
                entry = entry.add(1);
            }
        }
    }
}

struct Mapped {
    /// Difference between run-time and link addresses.
    bias: usize,
    entry: usize,
    phdr: usize,
    phnum: usize,
}

fn floor(value: u64, page: u64) -> u64 {
    value & !(page - 1)
}

fn ceil(value: u64, page: u64) -> u64 {
    (value + page - 1) & !(page - 1)
}

/// Reads and validates the headers of the image open on `fd`.
pub fn inspect(fd: i32, phdrs: &mut [u8]) -> Result<Image, i32> {
    let mut stat = Stat::default();
    sys::fstat(fd, &mut stat)?;
    let mut ehdr = [0u8; EHDR_LEN];
    sys::pread_exact(fd, &mut ehdr, 0).map_err(|_| ENOEXEC)?;
    let header = elf::parse_header(&ehdr)?;
    let table = phdrs.get_mut(..header.phdrs_len()).ok_or(ENOEXEC)?;
    sys::pread_exact(fd, table, header.phoff).map_err(|_| ENOEXEC)?;
    elf::parse_phdrs(&header, table, stat.size as u64)
}

fn map_image(fd: i32, phdrs: &mut [u8]) -> Result<Mapped, i32> {
    let image = inspect(fd, phdrs)?;
    let page = session().page as u64;
    let lo = floor(image.lo, page);
    let span = (ceil(image.hi, page) - lo) as usize;
    let reserve = MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE;

    // Reserve the whole span first; segments are then placed only inside it.
    let bias = if image.header.pie {
        let align = image.align.max(page) as usize;
        let area = sys::mmap(0, span + align, 0, reserve, -1, 0)?;
        let start = (area + align - 1) & !(align - 1);
        if start > area {
            sys::munmap(area, start - area);
        }
        let tail = area + span + align - (start + span);
        if tail > 0 {
            sys::munmap(start + span, tail);
        }
        start.wrapping_sub(lo as usize)
    } else {
        let area = sys::mmap(lo as usize, span, 0, reserve | MAP_FIXED_NOREPLACE, -1, 0)?;
        if area != lo as usize {
            // An old kernel ignored the flag and placed the area elsewhere.
            sys::munmap(area, span);
            return Err(ENOMEM);
        }
        0
    };

    let mut mapped_end = 0u64;
    for load in image.loads() {
        let start = floor(load.vaddr, page);
        // Segments that share a host page cannot both be mapped from the
        // file; this happens to 4 KiB images on a larger host page.
        if (load.vaddr ^ load.offset) & (page - 1) != 0 || start < mapped_end {
            return Err(ENOEXEC);
        }
        let prot = (if load.flags & PF_R != 0 { PROT_READ } else { 0 })
            | (if load.flags & PF_W != 0 { PROT_WRITE } else { 0 })
            | (if load.flags & PF_X != 0 { PROT_EXEC } else { 0 });
        let file_end = load.vaddr + load.filesz;
        let file_pages_end = ceil(file_end, page);
        let mem_end = ceil(load.vaddr + load.memsz, page);
        if load.filesz > 0 {
            sys::mmap(
                bias.wrapping_add(start as usize),
                (file_pages_end - start) as usize,
                prot,
                MAP_PRIVATE | MAP_FIXED,
                fd,
                floor(load.offset, page),
            )?;
        }
        if load.memsz > load.filesz {
            if load.filesz > 0 && file_end < file_pages_end && load.flags & PF_W != 0 {
                // Zero the part of the last file page that belongs to bss.
                let from = bias.wrapping_add(file_end as usize) as *mut u8;
                // SAFETY: the page was just mapped writable and private.
                unsafe { core::ptr::write_bytes(from, 0, (file_pages_end - file_end) as usize) };
            }
            let anon_start = if load.filesz > 0 { file_pages_end } else { start };
            if mem_end > anon_start {
                sys::mmap(
                    bias.wrapping_add(anon_start as usize),
                    (mem_end - anon_start) as usize,
                    prot,
                    MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED,
                    -1,
                    0,
                )?;
            }
        }
        mapped_end = mem_end;
    }
    Ok(Mapped {
        bias,
        entry: bias.wrapping_add(image.header.entry as usize),
        phdr: bias.wrapping_add(image.phdr_vaddr as usize),
        phnum: image.header.phnum,
    })
}

fn load(fd: i32, work: &mut Work, what: &[u8]) -> Mapped {
    match map_image(fd, &mut work.bufs.buf) {
        Ok(mapped) => mapped,
        Err(errno) => fatal(&[Arg::S(b"cannot load the "), Arg::S(what), Arg::S(b": errno "), Arg::D(errno as i64)]),
    }
}

/// Becomes the guest program described by the handoff.
///
/// # Safety
///
/// Called once, on the kernel-provided stack of a freshly exec'd engine.
pub unsafe fn run(stack: &Stack) -> ! {
    let top = pool::ue2_stack_acquire();
    let work = pool::work_of(top);

    let handoff = &mut work.handoff;
    if sys::pread_exact(HANDOFF_FD, handoff.as_bytes_mut(), 0).is_err() || !handoff.is_valid() {
        fatal(&[Arg::S(b"exec handoff is missing or damaged")]);
    }
    sys::park(HANDOFF_FD);
    let has_interp = handoff.flags & HANDOFF_HAS_INTERP != 0;
    let no_new_privs = handoff.flags & HANDOFF_NO_NEW_PRIVS != 0;
    let sigmask = handoff.sigmask;
    // The image that exec'd already applied the rules of exec to them.
    let creds = handoff.creds;
    let secure = handoff.flags & HANDOFF_SECURE != 0;
    let nofile = (handoff.nofile != NO_LIMIT_OVERRIDE).then_some(handoff.nofile);
    let ignored = handoff.ignored;
    let comm = *handoff.comm();

    state::load_config();
    crate::shared::map();
    if session_mut().exe.set(handoff.exe()).is_err() {
        fatal(&[Arg::S(b"exec handoff names no program")]);
    }
    state::with(|state| {
        state.creds = creds;
        state.nofile = nofile;
        state.no_new_privs = no_new_privs;
        if ignored & sigbit(SIGSYS) != 0 {
            state.sigsys.handler = signal::SIG_IGN;
        }
    });
    if no_new_privs {
        crate::shared::note_no_new_privs();
    }

    if sys::dup3(NEXT_EXE_FD, EXE_FD).is_err() {
        fatal(&[Arg::S(b"the program descriptor was not handed over")]);
    }
    sys::park(NEXT_EXE_FD);
    signal::install(ignored);

    let program = load(EXE_FD, work, b"program");
    let interp = if has_interp {
        let mapped = load(INTERP_FD, work, b"program interpreter");
        sys::park(INTERP_FD);
        Some(mapped)
    } else {
        None
    };

    let exe = &session().exe;
    stack.set_aux(AT_PHDR, program.phdr);
    stack.set_aux(AT_PHENT, elf::PHDR_LEN);
    stack.set_aux(AT_PHNUM, program.phnum);
    stack.set_aux(AT_ENTRY, program.entry);
    stack.set_aux(AT_BASE, interp.as_ref().map_or(0, |mapped| mapped.bias));
    stack.set_aux(AT_UID, creds.ruid as usize);
    stack.set_aux(AT_EUID, creds.euid as usize);
    stack.set_aux(AT_GID, creds.rgid as usize);
    stack.set_aux(AT_EGID, creds.egid as usize);
    stack.set_aux(AT_SECURE, secure as usize);
    stack.set_aux(AT_EXECFN, exe.as_ptr() as usize);

    // The kernel named the process after the engine file; tools such as
    // `ps` and `pgrep` expect the name the program was executed by.
    let _ = sys!(nr::PRCTL, PR_SET_NAME, comm.as_ptr());

    let entry = interp.map_or(program.entry, |mapped| mapped.entry);
    // Nothing in the slot's working memory is needed from here on.
    pool::discard_work(top);
    pool::ue2_stack_release(top);
    sys::set_sigmask(sigmask);
    ue2_enter_guest(entry, stack.sp as usize)
}
