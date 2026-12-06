//! Process-wide engine state.
//!
//! `Session` is written while the process is still single threaded and is
//! read-only afterwards. `Mutable` is guarded by a lock that is only ever
//! taken inside the engine, where asynchronous signals are blocked.

use core::cell::UnsafeCell;
use core::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use ue2_core::abi::*;
use ue2_core::creds::Creds;
use ue2_core::path::{Bind, Namespace, PathBuf};
use ue2_core::state::{decode_config, FLAG_DEBUG, MAX_BINDS};

use crate::log::{fatal, Arg};
use crate::sys::{self, SigAction, Stat};

pub struct Global<T>(UnsafeCell<T>);

// SAFETY: access follows the rules stated on each static below.
unsafe impl<T> Sync for Global<T> {}

impl<T> Global<T> {
    pub const fn new(value: T) -> Self {
        Self(UnsafeCell::new(value))
    }
    pub fn get(&self) -> *mut T {
        self.0.get()
    }
}

pub struct Session {
    pub root: &'static [u8],
    pub binds: [Bind<'static>; MAX_BINDS],
    pub nbinds: usize,
    pub flags: u32,
    /// Host page size.
    pub page: usize,
    /// The Android (host) identity of the process.
    pub real_uid: u32,
    pub real_gid: u32,
    /// File offset of the vestibule inside the engine executable.
    pub vestibule_offset: u64,
    /// Canonical guest path of the running program; empty in the launcher.
    pub exe: PathBuf,
}

static SESSION: Global<Session> = Global::new(Session {
    root: b"/",
    binds: [Bind::new(b"", b""); MAX_BINDS],
    nbinds: 0,
    flags: 0,
    page: 4096,
    real_uid: 0,
    real_gid: 0,
    vestibule_offset: 0,
    exe: PathBuf::new(),
});

pub fn session() -> &'static Session {
    // SAFETY: mutated only through `session_mut` during start-up.
    unsafe { &*SESSION.get() }
}

/// # Safety
///
/// Only during single-threaded start-up, with no `session()` borrow alive.
pub unsafe fn session_mut() -> &'static mut Session {
    &mut *SESSION.get()
}

pub fn ns() -> Namespace<'static> {
    let session = session();
    Namespace { root: session.root, binds: &session.binds[..session.nbinds] }
}

pub fn debug() -> bool {
    session().flags & FLAG_DEBUG != 0
}

/// Maps the sealed session configuration and adopts it.
///
/// # Safety
///
/// Start-up only; see `session_mut`.
pub unsafe fn load_config() {
    let mut stat = Stat::default();
    if sys::fstat(CONFIG_FD, &mut stat).is_err() || stat.size <= 0 {
        fatal(&[Arg::S(b"session configuration is missing")]);
    }
    let len = stat.size as usize;
    let Ok(addr) = sys::mmap(0, len, PROT_READ, MAP_PRIVATE, CONFIG_FD, 0) else {
        fatal(&[Arg::S(b"cannot map the session configuration")]);
    };
    // The mapping lives as long as the process image.
    let blob: &'static [u8] = core::slice::from_raw_parts(addr as *const u8, len);
    let Ok(config) = decode_config(blob) else {
        fatal(&[Arg::S(b"session configuration is damaged")]);
    };
    let session = session_mut();
    session.root = config.root;
    session.flags = config.flags;
    session.nbinds = config.binds().len();
    session.binds[..session.nbinds].copy_from_slice(config.binds());
}

pub struct Mutable {
    pub creds: Creds,
    /// What the guest registered for SIGSYS; the kernel keeps the engine's.
    pub sigsys: SigAction,
    /// The descriptor limit the guest believes it set, when the real one
    /// had to stay high enough for the engine's descriptors.
    pub nofile: Option<[u64; 2]>,
    /// The guest's "no new privileges" flag, which Linux keeps per thread:
    /// set for every thread, or for the threads listed. The real flag is
    /// always set, because the session filter was installed without
    /// privilege.
    pub nnp_all: bool,
    pub nnp_threads: [i32; NNP_THREADS],
}

/// Threads that can have "no new privileges" while others do not; past
/// that every thread gets it.
pub const NNP_THREADS: usize = 16;

impl Mutable {
    /// Whether thread `tid` of this process gave up new privileges.
    pub fn no_new_privs(&self, tid: i32) -> bool {
        self.nnp_all || self.nnp_threads.contains(&tid)
    }

    /// `PR_SET_NO_NEW_PRIVS` by thread `tid`; `alone` when it is the only
    /// thread of the process.
    pub fn set_no_new_privs(&mut self, tid: i32, alone: bool) {
        if alone {
            self.only_thread(true);
        } else if !self.no_new_privs(tid) {
            match self.nnp_threads.iter_mut().find(|slot| **slot == 0) {
                Some(slot) => *slot = tid,
                None => self.only_thread(true),
            }
        }
    }

    /// A new thread `tid`, which has the flag when its creator had it.
    /// A slot left by an earlier thread with the same id is reused.
    pub fn thread_started(&mut self, tid: i32, inherits: bool) -> bool {
        if self.nnp_all {
            return false;
        }
        let before = self.nnp_threads;
        for slot in self.nnp_threads.iter_mut().filter(|slot| **slot == tid) {
            *slot = 0;
        }
        if inherits {
            self.set_no_new_privs(tid, false);
        }
        before != self.nnp_threads || self.nnp_all
    }

    /// The process has one thread, with the flag `set`: after fork and exec.
    pub fn only_thread(&mut self, set: bool) {
        // Written only when it changes: in a forked child a write copies
        // the page.
        if self.nnp_all != set || self.nnp_threads.iter().any(|tid| *tid != 0) {
            self.nnp_all = set;
            self.nnp_threads = [0; NNP_THREADS];
        }
    }
}

static MUTABLE: Global<Mutable> =
    Global::new(Mutable { creds: Creds::root(), sigsys: SigAction { handler: 0, flags: 0, restorer: 0, mask: 0 }, nofile: None, nnp_all: false, nnp_threads: [0; NNP_THREADS] });
static LOCK: AtomicBool = AtomicBool::new(false);

/// The vfork children running in this memory right now, by thread id.
/// Several threads of one process may vfork at once (Go does). A child
/// shares the parent's memory but not its descriptor table, so it keeps
/// its own credentials and signal state and stays away from the caches
/// that name descriptors.
const MAX_VFORK_CHILDREN: usize = 64;
static VFORK_COUNT: AtomicI32 = AtomicI32::new(0);
static VFORK_TIDS: [AtomicI32; MAX_VFORK_CHILDREN] = [const { AtomicI32::new(0) }; MAX_VFORK_CHILDREN];
static CHILD_MUTABLE: [Global<Mutable>; MAX_VFORK_CHILDREN] = [const {
    Global::new(Mutable { creds: Creds::root(), sigsys: SigAction { handler: 0, flags: 0, restorer: 0, mask: 0 }, nofile: None, nnp_all: false, nnp_threads: [0; NNP_THREADS] })
}; MAX_VFORK_CHILDREN];

pub fn gettid() -> i32 {
    crate::sys::raw(ue2_core::syscalls::nr::GETTID, [0; 6]) as i32
}

/// The slot of the calling thread when it is a vfork child.
fn vfork_slot() -> Option<usize> {
    if VFORK_COUNT.load(Ordering::Acquire) == 0 {
        return None;
    }
    let tid = gettid();
    VFORK_TIDS.iter().position(|slot| slot.load(Ordering::Acquire) == tid)
}

/// Whether the calling thread is a vfork child running in its parent's
/// memory.
pub fn in_vfork_child() -> bool {
    vfork_slot().is_some()
}

/// Called by a new vfork child before it returns to the guest. Returns
/// false when there is no room to give it its own state; it then shares
/// the parent's, as before this was tracked.
pub fn enter_vfork_child() -> bool {
    let tid = gettid();
    for (index, slot) in VFORK_TIDS.iter().enumerate() {
        if slot.compare_exchange(0, -1, Ordering::AcqRel, Ordering::Acquire).is_ok() {
            lock();
            // SAFETY: under the lock; the slot is reserved for this child.
            unsafe { *CHILD_MUTABLE[index].get() = (*MUTABLE.get()).clone_state() };
            unlock();
            slot.store(tid, Ordering::Release);
            VFORK_COUNT.fetch_add(1, Ordering::AcqRel);
            return true;
        }
    }
    false
}

/// Called by the parent when its vfork child `tid` has exec'd or exited.
pub fn leave_vfork_child(tid: i32) {
    for slot in &VFORK_TIDS {
        if slot.compare_exchange(tid, 0, Ordering::AcqRel, Ordering::Acquire).is_ok() {
            VFORK_COUNT.fetch_sub(1, Ordering::AcqRel);
            return;
        }
    }
}

impl Mutable {
    fn clone_state(&self) -> Self {
        Self { creds: self.creds, sigsys: self.sigsys, nofile: self.nofile, nnp_all: self.nnp_all, nnp_threads: self.nnp_threads }
    }
}

pub fn lock() {
    while LOCK.compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() {
        core::hint::spin_loop();
    }
}

pub fn unlock() {
    LOCK.store(false, Ordering::Release);
}

/// The process's state without the lock, for a process that has just been
/// forked and so has one thread.
///
/// # Safety
///
/// No other thread may exist.
pub unsafe fn unlocked() -> &'static Mutable {
    &*MUTABLE.get()
}

/// Runs `f` with exclusive access to the mutable state.
pub fn with<R>(f: impl FnOnce(&mut Mutable) -> R) -> R {
    let state = match vfork_slot() {
        Some(index) => &CHILD_MUTABLE[index],
        None => &MUTABLE,
    };
    lock();
    // SAFETY: the lock gives exclusive access for the duration of `f`.
    let result = f(unsafe { &mut *state.get() });
    unlock();
    result
}
