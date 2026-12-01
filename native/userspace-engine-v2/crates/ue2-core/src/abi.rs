//! Session ABI constants shared by the launcher, the loader and the filter.
//!
//! The seccomp filter is installed once per session and survives every exec,
//! so anything the filter compares against must be identical in every process
//! of the session. For this revision they are build-time constants.

/// Fixed address of the vestibule: the only place a system call instruction
/// is accepted from. It must be free in a freshly exec'd image on 39-bit and
/// 48-bit address spaces alike.
pub const VESTIBULE_ADDR: u64 = 0x30_0000_0000;

/// Length of the vestibule mapping. One 64 KiB block covers every supported
/// host page size with a single file-backed mapping.
pub const VESTIBULE_LEN: u64 = 0x1_0000;

/// Address of the instruction following the gate `svc`, as reported by the
/// kernel in `seccomp_data.instruction_pointer`.
pub const GATE_RETURN_PC: u64 = VESTIBULE_ADDR + 4;

/// The engine's descriptors live on a small island of fixed numbers.
///
/// The numbers are low on purpose. The kernel sizes a process's descriptor
/// table by its highest open descriptor and copies the whole table at every
/// fork: with the engine near the top of the number space each fork and
/// vfork cost about 100 microseconds more (measured). Below 1024 the table
/// is the size any ordinary process has. Guest descriptors simply flow
/// around the island; only an explicit request for one of these numbers is
/// refused.
pub const FD_ISLAND_FIRST: u32 = 960;
pub const FD_ISLAND_LAST: u32 = 1023;

/// The engine executable itself, kept open so that guest exec can re-exec it
/// and so that the vestibule can be mapped before any other system call.
pub const LOADER_FD: i32 = FD_ISLAND_FIRST as i32;
/// Sealed session configuration (root, binds), shared by every process.
pub const CONFIG_FD: i32 = LOADER_FD + 1;
/// Per-exec handoff written by the old image and consumed by the loader.
pub const HANDOFF_FD: i32 = LOADER_FD + 2;
/// The guest executable. Stays open for the life of the process so that
/// other processes can answer `/proc/<pid>/exe` from it.
pub const EXE_FD: i32 = LOADER_FD + 3;
/// The guest program interpreter, open only across an exec.
pub const INTERP_FD: i32 = LOADER_FD + 4;
/// The executable of the image being exec'd. The loader moves it to
/// `EXE_FD`; until then a failed exec leaves the current one untouched.
pub const NEXT_EXE_FD: i32 = LOADER_FD + 5;
/// One shared page of session-wide counters (see the engine's `shared`).
pub const SHARED_FD: i32 = LOADER_FD + 6;
/// The directory holding the data of emulated hard links, when the session
/// has one (see `links`).
pub const LINK_STORE_FD: i32 = LOADER_FD + 7;

/// Descriptors of cached guest directories occupy the end of the island.
pub const DIR_CACHE_SLOTS: usize = 32;
pub const DIR_CACHE_FIRST_FD: i32 = FD_ISLAND_LAST as i32 + 1 - DIR_CACHE_SLOTS as i32;

/// Returns true when `fd` lies on the engine's island. The whole island is
/// off limits to the guest, including the numbers not yet in use.
pub const fn is_engine_fd(fd: i32) -> bool {
    fd >= FD_ISLAND_FIRST as i32 && fd <= FD_ISLAND_LAST as i32
}

pub const AUDIT_ARCH_AARCH64: u32 = 0xC000_00B7;

pub const PROT_READ: u64 = 1;
pub const PROT_WRITE: u64 = 2;
pub const PROT_EXEC: u64 = 4;
pub const MAP_SHARED: u64 = 0x01;
pub const MAP_PRIVATE: u64 = 0x02;
pub const MAP_FIXED: u64 = 0x10;
pub const MAP_ANONYMOUS: u64 = 0x20;
pub const MAP_NORESERVE: u64 = 0x4000;
pub const MADV_DONTNEED: usize = 4;
pub const MAP_STACK: u64 = 0x20000;
pub const MAP_FIXED_NOREPLACE: u64 = 0x10_0000;

pub const CLONE_VM: u64 = 0x100;
pub const CLONE_VFORK: u64 = 0x4000;
pub const CLONE_THREAD: u64 = 0x1_0000;

pub const AT_FDCWD: i32 = -100;
pub const AT_SYMLINK_NOFOLLOW: u64 = 0x100;
pub const AT_REMOVEDIR: u64 = 0x200;
pub const AT_SYMLINK_FOLLOW: u64 = 0x400;
pub const AT_EMPTY_PATH: u64 = 0x1000;

// arm64 open(2) flags; several differ from the x86 values.
pub const O_ACCMODE: u64 = 0o3;
pub const O_CREAT: u64 = 0o100;
pub const O_EXCL: u64 = 0o200;
pub const O_DIRECTORY: u64 = 0o40000;
pub const O_NOFOLLOW: u64 = 0o100000;
pub const O_CLOEXEC: u64 = 0o2000000;
pub const O_PATH: u64 = 0o10000000;

pub const SIGKILL: u32 = 9;
pub const SIGSEGV: u32 = 11;
pub const SIGSTOP: u32 = 19;
pub const SIGSYS: u32 = 31;

/// Bit of signal `sig` in a kernel `sigset_t` word.
pub const fn sigbit(sig: u32) -> u64 {
    1u64 << (sig - 1)
}

/// Signals a guest can never block: the kernel refuses two of them and the
/// engine needs SIGSYS deliverable at all times, because a blocked SIGSYS
/// raised by seccomp terminates the process.
pub const UNBLOCKABLE: u64 = sigbit(SIGKILL) | sigbit(SIGSTOP) | sigbit(SIGSYS);
