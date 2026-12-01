//! Process-wide engine state.
//!
//! `Session` is written while the process is still single threaded and is
//! read-only afterwards. `Mutable` is guarded by a lock that is only ever
//! taken inside the engine, where asynchronous signals are blocked.

use core::cell::UnsafeCell;
use core::sync::atomic::{AtomicBool, Ordering};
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
    binds: [Bind { guest: b"", host: b"" }; MAX_BINDS],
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
}

static MUTABLE: Global<Mutable> =
    Global::new(Mutable { creds: Creds::root(), sigsys: SigAction { handler: 0, flags: 0, restorer: 0, mask: 0 }, nofile: None });
static LOCK: AtomicBool = AtomicBool::new(false);

pub fn lock() {
    while LOCK.compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() {
        core::hint::spin_loop();
    }
}

pub fn unlock() {
    LOCK.store(false, Ordering::Release);
}

/// Runs `f` with exclusive access to the mutable state.
pub fn with<R>(f: impl FnOnce(&mut Mutable) -> R) -> R {
    lock();
    // SAFETY: the lock gives exclusive access for the duration of `f`.
    let result = f(unsafe { &mut *MUTABLE.get() });
    unlock();
    result
}
