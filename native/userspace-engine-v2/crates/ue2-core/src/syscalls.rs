//! The arm64 system call table and how each call enters the engine.
//!
//! This table is the single source for the seccomp filter and for the
//! reference decision function the filter is tested against. A call that is
//! not listed traps into the engine, which answers `ENOSYS`.

use crate::abi::*;
use crate::errno::{ENOSYS, EPROTONOSUPPORT};

/// `socket` domain and protocol of the kernel audit interface.
pub const AF_NETLINK: u64 = 16;
pub const NETLINK_AUDIT: u64 = 9;

/// How a system call issued by guest code is routed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Class {
    /// The kernel executes it directly; the engine never sees it.
    Allow,
    /// Direct unless argument `n` names a descriptor on the engine's island.
    FdArg(u8),
    /// Direct when a condition on the arguments holds.
    Cond(Cond),
    /// Always handled by the engine.
    Engine,
    /// Refused by the filter itself with this errno.
    Errno(i32),
}

/// Argument conditions the filter can evaluate without reading memory.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cond {
    /// `mmap`: anonymous, not `MAP_FIXED`, not executable.
    MmapPlainAnonymous,
    /// `clone`: creates a thread of the calling process.
    CloneThread,
    /// `sendto`: no destination address.
    SendtoConnected,
    /// `socket`: anything but the kernel audit interface, which the filter
    /// refuses with `EPROTONOSUPPORT` instead of trapping. Android's policy
    /// denies apps that socket with `EACCES`, and tools such as shadow's
    /// `groupadd` abort on that error but carry on when the kernel reports
    /// no audit support, as it does here in effect.
    SocketNotAudit,
}

/// What the filter does with one system call.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Action {
    Allow,
    Trap,
    Errno(i32),
    Kill,
}

macro_rules! syscall_table {
    ($( $nr:literal $name:ident $class:expr; )*) => {
        /// System call numbers by name.
        #[allow(dead_code)]
        pub mod nr {
            $(pub const $name: u32 = $nr;)*
        }
        /// Every known call as `(number, class)`, in number order. It holds no
        /// pointers: the engine relocates itself, and a pointer here would be
        /// written in every process, turning shared pages into private ones.
        pub const TABLE: &[(u32, Class)] = &[
            $(($nr, $class),)*
        ];
        /// The same with names, for tests.
        #[cfg(test)]
        pub const NAMED: &[(u32, &str, Class)] = &[
            $(($nr, stringify!($name), $class),)*
        ];
    };
}

use Class::{Allow as A, Engine as E};

syscall_table! {
    0 IO_SETUP A;
    1 IO_DESTROY A;
    2 IO_SUBMIT A;
    3 IO_CANCEL A;
    4 IO_GETEVENTS A;
    5 SETXATTR E;
    6 LSETXATTR E;
    7 FSETXATTR E;
    8 GETXATTR E;
    9 LGETXATTR E;
    10 FGETXATTR E;
    11 LISTXATTR E;
    12 LLISTXATTR E;
    13 FLISTXATTR E;
    14 REMOVEXATTR E;
    15 LREMOVEXATTR E;
    16 FREMOVEXATTR E;
    17 GETCWD E;
    18 LOOKUP_DCOOKIE E;
    19 EVENTFD2 A;
    20 EPOLL_CREATE1 A;
    21 EPOLL_CTL A;
    22 EPOLL_PWAIT A;
    23 DUP A;
    24 DUP3 Class::FdArg(1);
    25 FCNTL Class::FdArg(0);
    26 INOTIFY_INIT1 A;
    27 INOTIFY_ADD_WATCH E;
    28 INOTIFY_RM_WATCH A;
    29 IOCTL Class::FdArg(0);
    30 IOPRIO_SET A;
    31 IOPRIO_GET A;
    32 FLOCK A;
    33 MKNODAT E;
    34 MKDIRAT E;
    35 UNLINKAT E;
    36 SYMLINKAT E;
    37 LINKAT E;
    38 RENAMEAT E;
    39 UMOUNT2 E;
    40 MOUNT E;
    41 PIVOT_ROOT E;
    42 NFSSERVCTL E;
    43 STATFS E;
    44 FSTATFS A;
    45 TRUNCATE E;
    46 FTRUNCATE A;
    47 FALLOCATE A;
    48 FACCESSAT E;
    49 CHDIR E;
    50 FCHDIR E;
    51 CHROOT E;
    52 FCHMOD E;
    53 FCHMODAT E;
    54 FCHOWNAT E;
    55 FCHOWN E;
    56 OPENAT E;
    57 CLOSE Class::FdArg(0);
    58 VHANGUP E;
    59 PIPE2 A;
    60 QUOTACTL E;
    61 GETDENTS64 A;
    62 LSEEK A;
    63 READ A;
    64 WRITE A;
    65 READV A;
    66 WRITEV A;
    67 PREAD64 A;
    68 PWRITE64 A;
    69 PREADV A;
    70 PWRITEV A;
    71 SENDFILE A;
    72 PSELECT6 A;
    73 PPOLL A;
    74 SIGNALFD4 A;
    75 VMSPLICE A;
    76 SPLICE A;
    77 TEE A;
    78 READLINKAT E;
    79 NEWFSTATAT E;
    80 FSTAT E;
    81 SYNC A;
    82 FSYNC A;
    83 FDATASYNC A;
    84 SYNC_FILE_RANGE A;
    85 TIMERFD_CREATE A;
    86 TIMERFD_SETTIME A;
    87 TIMERFD_GETTIME A;
    88 UTIMENSAT E;
    89 ACCT E;
    90 CAPGET E;
    91 CAPSET E;
    92 PERSONALITY A;
    93 EXIT A;
    94 EXIT_GROUP A;
    95 WAITID A;
    96 SET_TID_ADDRESS A;
    97 UNSHARE E;
    98 FUTEX A;
    99 SET_ROBUST_LIST A;
    100 GET_ROBUST_LIST A;
    101 NANOSLEEP A;
    102 GETITIMER A;
    103 SETITIMER A;
    104 KEXEC_LOAD E;
    105 INIT_MODULE E;
    106 DELETE_MODULE E;
    107 TIMER_CREATE A;
    108 TIMER_GETTIME A;
    109 TIMER_GETOVERRUN A;
    110 TIMER_SETTIME A;
    111 TIMER_DELETE A;
    112 CLOCK_SETTIME A;
    113 CLOCK_GETTIME A;
    114 CLOCK_GETRES A;
    115 CLOCK_NANOSLEEP A;
    116 SYSLOG A;
    117 PTRACE A;
    118 SCHED_SETPARAM A;
    119 SCHED_SETSCHEDULER A;
    120 SCHED_GETSCHEDULER A;
    121 SCHED_GETPARAM A;
    122 SCHED_SETAFFINITY A;
    123 SCHED_GETAFFINITY A;
    124 SCHED_YIELD A;
    125 SCHED_GET_PRIORITY_MAX A;
    126 SCHED_GET_PRIORITY_MIN A;
    127 SCHED_RR_GET_INTERVAL A;
    128 RESTART_SYSCALL A;
    129 KILL A;
    130 TKILL A;
    131 TGKILL A;
    132 SIGALTSTACK A;
    133 RT_SIGSUSPEND A;
    134 RT_SIGACTION E;
    135 RT_SIGPROCMASK E;
    136 RT_SIGPENDING A;
    137 RT_SIGTIMEDWAIT A;
    138 RT_SIGQUEUEINFO A;
    139 RT_SIGRETURN A;
    140 SETPRIORITY A;
    141 GETPRIORITY A;
    142 REBOOT E;
    143 SETREGID E;
    144 SETGID E;
    145 SETREUID E;
    146 SETUID E;
    147 SETRESUID E;
    148 GETRESUID E;
    149 SETRESGID E;
    150 GETRESGID E;
    151 SETFSUID E;
    152 SETFSGID E;
    153 TIMES A;
    154 SETPGID A;
    155 GETPGID A;
    156 GETSID A;
    157 SETSID A;
    158 GETGROUPS E;
    159 SETGROUPS E;
    160 UNAME A;
    161 SETHOSTNAME E;
    162 SETDOMAINNAME E;
    163 GETRLIMIT E;
    164 SETRLIMIT E;
    165 GETRUSAGE A;
    166 UMASK A;
    167 PRCTL E;
    168 GETCPU A;
    169 GETTIMEOFDAY A;
    170 SETTIMEOFDAY A;
    171 ADJTIMEX A;
    172 GETPID A;
    173 GETPPID A;
    174 GETUID E;
    175 GETEUID E;
    176 GETGID E;
    177 GETEGID E;
    178 GETTID A;
    179 SYSINFO A;
    180 MQ_OPEN A;
    181 MQ_UNLINK A;
    182 MQ_TIMEDSEND A;
    183 MQ_TIMEDRECEIVE A;
    184 MQ_NOTIFY A;
    185 MQ_GETSETATTR A;
    186 MSGGET A;
    187 MSGCTL A;
    188 MSGRCV A;
    189 MSGSND A;
    190 SEMGET A;
    191 SEMCTL A;
    192 SEMTIMEDOP A;
    193 SEMOP A;
    194 SHMGET A;
    195 SHMCTL A;
    196 SHMAT A;
    197 SHMDT A;
    198 SOCKET Class::Cond(Cond::SocketNotAudit);
    199 SOCKETPAIR A;
    200 BIND E;
    201 LISTEN A;
    202 ACCEPT A;
    203 CONNECT E;
    204 GETSOCKNAME A;
    205 GETPEERNAME A;
    206 SENDTO Class::Cond(Cond::SendtoConnected);
    207 RECVFROM A;
    208 SETSOCKOPT A;
    209 GETSOCKOPT A;
    210 SHUTDOWN A;
    211 SENDMSG A;
    212 RECVMSG A;
    213 READAHEAD A;
    214 BRK A;
    215 MUNMAP A;
    216 MREMAP A;
    217 ADD_KEY A;
    218 REQUEST_KEY A;
    219 KEYCTL A;
    220 CLONE Class::Cond(Cond::CloneThread);
    221 EXECVE E;
    222 MMAP Class::Cond(Cond::MmapPlainAnonymous);
    223 FADVISE64 A;
    224 SWAPON E;
    225 SWAPOFF E;
    226 MPROTECT A;
    227 MSYNC A;
    228 MLOCK A;
    229 MUNLOCK A;
    230 MLOCKALL A;
    231 MUNLOCKALL A;
    232 MINCORE A;
    233 MADVISE A;
    234 REMAP_FILE_PAGES A;
    235 MBIND A;
    236 GET_MEMPOLICY A;
    237 SET_MEMPOLICY A;
    238 MIGRATE_PAGES A;
    239 MOVE_PAGES A;
    240 RT_TGSIGQUEUEINFO A;
    241 PERF_EVENT_OPEN A;
    242 ACCEPT4 A;
    243 RECVMMSG A;
    260 WAIT4 A;
    261 PRLIMIT64 E;
    262 FANOTIFY_INIT A;
    263 FANOTIFY_MARK E;
    264 NAME_TO_HANDLE_AT E;
    265 OPEN_BY_HANDLE_AT E;
    266 CLOCK_ADJTIME A;
    267 SYNCFS A;
    268 SETNS E;
    269 SENDMMSG A;
    270 PROCESS_VM_READV A;
    271 PROCESS_VM_WRITEV A;
    272 KCMP A;
    273 FINIT_MODULE E;
    274 SCHED_SETATTR A;
    275 SCHED_GETATTR A;
    276 RENAMEAT2 E;
    277 SECCOMP E;
    278 GETRANDOM A;
    279 MEMFD_CREATE A;
    280 BPF A;
    281 EXECVEAT E;
    282 USERFAULTFD A;
    283 MEMBARRIER A;
    284 MLOCK2 A;
    285 COPY_FILE_RANGE A;
    286 PREADV2 A;
    287 PWRITEV2 A;
    288 PKEY_MPROTECT A;
    289 PKEY_ALLOC A;
    290 PKEY_FREE A;
    291 STATX E;
    292 IO_PGETEVENTS A;
    293 RSEQ A;
    294 KEXEC_FILE_LOAD E;
    424 PIDFD_SEND_SIGNAL A;
    425 IO_URING_SETUP Class::Errno(ENOSYS);
    426 IO_URING_ENTER Class::Errno(ENOSYS);
    427 IO_URING_REGISTER Class::Errno(ENOSYS);
    428 OPEN_TREE E;
    429 MOVE_MOUNT E;
    430 FSOPEN E;
    431 FSCONFIG E;
    432 FSMOUNT E;
    433 FSPICK E;
    434 PIDFD_OPEN A;
    435 CLONE3 E;
    436 CLOSE_RANGE E;
    437 OPENAT2 E;
    438 PIDFD_GETFD A;
    439 FACCESSAT2 E;
    440 PROCESS_MADVISE A;
    441 EPOLL_PWAIT2 A;
    442 MOUNT_SETATTR E;
    443 QUOTACTL_FD E;
    444 LANDLOCK_CREATE_RULESET Class::Errno(ENOSYS);
    445 LANDLOCK_ADD_RULE Class::Errno(ENOSYS);
    446 LANDLOCK_RESTRICT_SELF Class::Errno(ENOSYS);
    447 MEMFD_SECRET A;
    448 PROCESS_MRELEASE A;
    449 FUTEX_WAITV A;
    450 SET_MEMPOLICY_HOME_NODE A;
    451 CACHESTAT A;
    452 FCHMODAT2 E;
    453 MAP_SHADOW_STACK A;
    454 FUTEX_WAKE A;
    455 FUTEX_WAIT A;
    456 FUTEX_REQUEUE A;
    457 STATMOUNT E;
    458 LISTMOUNT E;
    459 LSM_GET_SELF_ATTR E;
    460 LSM_SET_SELF_ATTR E;
    461 LSM_LIST_MODULES E;
}

/// Calls the filter tests before anything else, most frequent first. Only
/// the order of evaluation depends on this list, never the outcome, and
/// only calls that are always direct may appear in it.
pub const HOT: &[u32] = &[nr::FUTEX, nr::READ, nr::WRITE, nr::EPOLL_PWAIT, nr::PPOLL, nr::RECVFROM];

/// Class of system call `number`; unknown numbers belong to the engine.
pub fn class_of(number: u32) -> Class {
    match TABLE.binary_search_by_key(&number, |entry| entry.0) {
        Ok(index) => TABLE[index].1,
        Err(_) => Class::Engine,
    }
}

/// Reference routing decision for a call issued by guest code.
///
/// The seccomp program built by [`crate::bpf`] must agree with this function
/// for every input; the tests enforce it.
pub fn decide(number: u32, args: &[u64; 6]) -> Action {
    match class_of(number) {
        Class::Allow => Action::Allow,
        Class::Engine => Action::Trap,
        Class::Errno(errno) => Action::Errno(errno),
        Class::FdArg(index) => {
            // Descriptor arguments are C ints: only the low half is defined.
            let fd = args[index as usize] as u32;
            if (FD_ISLAND_FIRST..=FD_ISLAND_LAST).contains(&fd) {
                Action::Trap
            } else {
                Action::Allow
            }
        }
        Class::Cond(Cond::MmapPlainAnonymous) => {
            let (prot, flags) = (args[2] as u32 as u64, args[3] as u32 as u64);
            if prot & PROT_EXEC == 0 && flags & MAP_FIXED == 0 && flags & MAP_ANONYMOUS != 0 {
                Action::Allow
            } else {
                Action::Trap
            }
        }
        Class::Cond(Cond::CloneThread) => {
            let both = CLONE_VM | CLONE_THREAD;
            if args[0] as u32 as u64 & both == both {
                Action::Allow
            } else {
                Action::Trap
            }
        }
        Class::Cond(Cond::SendtoConnected) => {
            if args[4] == 0 {
                Action::Allow
            } else {
                Action::Trap
            }
        }
        Class::Cond(Cond::SocketNotAudit) => {
            // Domain and protocol are C ints: only the low halves count.
            if args[0] as u32 as u64 == AF_NETLINK && args[2] as u32 as u64 == NETLINK_AUDIT {
                Action::Errno(EPROTONOSUPPORT)
            } else {
                Action::Allow
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn table_is_sorted_and_unique() {
        for pair in NAMED.windows(2) {
            assert!(pair[0].0 < pair[1].0, "{} then {}", pair[0].1, pair[1].1);
        }
    }

    #[test]
    fn hot_list_is_unique_and_always_direct() {
        for (index, number) in HOT.iter().enumerate() {
            assert!(!HOT[..index].contains(number), "duplicate hot entry {number}");
            assert_eq!(class_of(*number), Class::Allow, "hot entry {number}");
        }
    }

    /// The numbers are written by hand, so compare them with the kernel
    /// header of the build machine when it is installed.
    #[test]
    fn numbers_match_the_kernel_header() {
        let Ok(header) = std::fs::read_to_string("/usr/include/asm-generic/unistd.h") else {
            eprintln!("kernel header not installed; skipped");
            return;
        };
        let mut known = std::collections::HashMap::new();
        for line in header.lines() {
            let mut words = line.split_whitespace();
            if words.next() != Some("#define") {
                continue;
            }
            let (Some(name), Some(value)) = (words.next(), words.next()) else { continue };
            let Ok(number) = value.parse::<u32>() else { continue };
            let name = name.trim_start_matches("__NR3264_").trim_start_matches("__NR_");
            known.insert(name.to_string(), number);
        }
        assert!(known.len() > 250, "header was not parsed");
        let mut checked = 0;
        for (number, name, _) in NAMED {
            let lower = name.to_lowercase();
            let lookup = if lower == "newfstatat" { "fstatat" } else { lower.as_str() };
            if let Some(expected) = known.get(lookup) {
                assert_eq!(expected, number, "{name}");
                checked += 1;
            }
        }
        assert!(checked > 250, "only {checked} names matched");
    }

    #[test]
    fn routing_examples() {
        let none = [0u64; 6];
        assert_eq!(decide(nr::READ, &none), Action::Allow);
        assert_eq!(decide(nr::OPENAT, &none), Action::Trap);
        assert_eq!(decide(9999, &none), Action::Trap);
        assert_eq!(decide(nr::IO_URING_SETUP, &none), Action::Errno(ENOSYS));
        assert_eq!(decide(nr::CLOSE, &[3, 0, 0, 0, 0, 0]), Action::Allow);
        assert_eq!(decide(nr::CLOSE, &[FD_ISLAND_FIRST as u64, 0, 0, 0, 0, 0]), Action::Trap);
        assert_eq!(decide(nr::CLOSE, &[FD_ISLAND_LAST as u64, 0, 0, 0, 0, 0]), Action::Trap);
        assert_eq!(decide(nr::CLOSE, &[FD_ISLAND_LAST as u64 + 1, 0, 0, 0, 0, 0]), Action::Allow);
        assert_eq!(decide(nr::CLOSE, &[u64::MAX, 0, 0, 0, 0, 0]), Action::Allow);
        assert_eq!(decide(nr::DUP3, &[3, FD_ISLAND_FIRST as u64 + 1, 0, 0, 0, 0]), Action::Trap);
        let anon = MAP_PRIVATE | MAP_ANONYMOUS;
        assert_eq!(decide(nr::MMAP, &[0, 4096, 3, anon, u64::MAX, 0]), Action::Allow);
        assert_eq!(decide(nr::MMAP, &[0, 4096, 3, anon | MAP_FIXED, 0, 0]), Action::Trap);
        assert_eq!(decide(nr::MMAP, &[0, 4096, 7, anon, 0, 0]), Action::Trap);
        assert_eq!(decide(nr::MMAP, &[0, 4096, 1, MAP_PRIVATE, 3, 0]), Action::Trap);
        assert_eq!(decide(nr::CLONE, &[CLONE_VM | CLONE_THREAD | 0x800, 0, 0, 0, 0, 0]), Action::Allow);
        assert_eq!(decide(nr::CLONE, &[17, 0, 0, 0, 0, 0]), Action::Trap);
        assert_eq!(decide(nr::SENDTO, &[3, 0, 0, 0, 0, 0]), Action::Allow);
        assert_eq!(decide(nr::SENDTO, &[3, 0, 0, 0, 0x1000, 16]), Action::Trap);
    }
}
