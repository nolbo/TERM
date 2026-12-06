//! The memory every process of a session shares.
//!
//! Its first page counts the events that can change what a directory path
//! resolves to. Caches in all processes compare against the counters on
//! every use, so one process renaming a directory is seen by the others at
//! their next lookup.
//!
//! After it comes a table with one record per session process: the guest's
//! identity, capabilities, signal dispositions the kernel cannot show, and
//! "no new privileges" flag. A process keeps its own record current, so
//! that any other can show it in `/proc/<pid>/status` and `capget` (see
//! `procview`). A process that scribbles on this memory can only cause
//! needless forgetting, stale caches or a wrong status display.

use core::sync::atomic::{fence, AtomicPtr, AtomicU32, AtomicU64, Ordering};
use ue2_core::abi::*;
use ue2_core::creds::MAX_GROUPS;
use ue2_core::dircache::Epoch;
use ue2_core::errno::ESRCH;
use ue2_core::syscalls::nr;

use crate::log::{fatal, Arg};
use crate::state::{self, session, Mutable, NNP_THREADS};
use crate::sys::{self, sys};

#[repr(C)]
struct Page {
    /// Directories renamed: any directory path may mean something else.
    renames: AtomicU64,
    /// Symbolic links removed or replaced: paths through links may differ.
    links: AtomicU64,
    /// Directories removed: a held directory may be dead.
    removals: AtomicU64,
    /// Device number of the engine's status snapshots; 0 before the first.
    snapshot_dev: AtomicU64,
    /// Changes of a directory's guest owner, group or mode: what the guest
    /// may search may differ.
    directory_meta: AtomicU64,
    /// Writes of ownership records anywhere in the session.
    record_writes: AtomicU64,
}

const HEADER_LEN: usize = 4096;
const _: () = assert!(core::mem::size_of::<Page>() <= HEADER_LEN);
/// Session processes alive at once that can be shown in guest terms.
pub const PROCESS_SLOTS: usize = 4096;
const RECORD_WORDS: usize = 80;
const RECORDS_AT: usize = HEADER_LEN;
/// Pages are given memory only when first written, so an idle table costs
/// nothing and a busy one about 4 KiB per 12 processes.
const SHARED_LEN: usize = RECORDS_AT + PROCESS_SLOTS * RECORD_WORDS * 4;

// Words of a record. Word 0 is a sequence number, odd while it is written;
// word 1 the process id it belongs to, 0 when free. A new process touches
// one page of this memory: the one its record is on.
const W_SEQ: usize = 0;
const W_KEY: usize = 1;
const W_UIDS: usize = 2;
const W_GIDS: usize = 6;
const W_NGROUPS: usize = 10;
const W_GROUPS: usize = 11;
const W_CAPS: usize = W_GROUPS + MAX_GROUPS;
const W_SIGNALS: usize = W_CAPS + 10;
const W_NNP_ALL: usize = W_SIGNALS + 6;
const W_NNP_THREADS: usize = W_NNP_ALL + 1;
const _: () = assert!(W_NNP_THREADS + NNP_THREADS <= RECORD_WORDS);

static BASE: AtomicPtr<u8> = AtomicPtr::new(core::ptr::null_mut());

const MFD_CLOEXEC: usize = 1;

fn shared_len() -> usize {
    let page = session().page;
    (SHARED_LEN + page - 1) & !(page - 1)
}

/// Creates the shared memory of a new session on `SHARED_FD`.
pub fn create() {
    let made = (|| -> Result<(), i32> {
        let memory = sys!(nr::MEMFD_CREATE, b"ue2-shared\0".as_ptr(), MFD_CLOEXEC)? as i32;
        sys!(nr::FTRUNCATE, memory, shared_len())?;
        sys::dup3(memory, SHARED_FD)?;
        sys::close(memory);
        Ok(())
    })();
    if let Err(errno) = made {
        fatal(&[Arg::S(b"cannot create the shared session memory: errno "), Arg::D(errno as i64)]);
    }
}

/// Maps the session's shared memory into this process.
pub fn map() {
    match sys::mmap(0, shared_len(), PROT_READ | PROT_WRITE, MAP_SHARED, SHARED_FD, 0) {
        Ok(addr) => BASE.store(addr as *mut u8, Ordering::Release),
        Err(errno) => fatal(&[Arg::S(b"cannot map the shared session memory: errno "), Arg::D(errno as i64)]),
    }
}

fn base() -> *mut u8 {
    BASE.load(Ordering::Acquire)
}

fn page() -> &'static Page {
    // SAFETY: mapped during start-up, before any path is resolved, and
    // never unmapped.
    unsafe { &*(base() as *const Page) }
}

fn record(slot: usize) -> &'static [AtomicU32; RECORD_WORDS] {
    // SAFETY: as for `page`; `slot` is below PROCESS_SLOTS.
    unsafe { &*(base().add(RECORDS_AT + slot * RECORD_WORDS * 4) as *const [AtomicU32; RECORD_WORDS]) }
}

/// The session's name-space event counters right now. The counters start
/// above zero so that a cache created at zero begins empty.
pub fn epoch() -> Epoch {
    let page = page();
    Epoch {
        renames: page.renames.load(Ordering::Acquire) + 1,
        links: page.links.load(Ordering::Acquire) + 1,
        removals: page.removals.load(Ordering::Acquire) + 1,
    }
}

pub fn directory_renamed() {
    page().renames.fetch_add(1, Ordering::AcqRel);
}

pub fn link_changed() {
    page().links.fetch_add(1, Ordering::AcqRel);
}

pub fn directory_removed() {
    page().removals.fetch_add(1, Ordering::AcqRel);
}

pub fn record_written() {
    page().record_writes.fetch_add(1, Ordering::AcqRel);
}

pub fn record_writes() -> u64 {
    page().record_writes.load(Ordering::Acquire)
}

pub fn directory_meta_changed() {
    page().directory_meta.fetch_add(1, Ordering::AcqRel);
}

/// The counters that decide whether what is known about directories'
/// permissions still holds: renames, removals and changes of ownership
/// or mode.
pub fn dac_epoch() -> [u64; 3] {
    let page = page();
    [page.renames.load(Ordering::Acquire), page.removals.load(Ordering::Acquire), page.directory_meta.load(Ordering::Acquire) + 1]
}

/// One number that changes whenever a directory is renamed or its
/// ownership or mode changes: what is known about the permissions of a
/// directory held open stays true otherwise (one that is removed is
/// dropped from the caches that hold it).
pub fn dac_generation() -> u64 {
    let page = page();
    page.renames.load(Ordering::Acquire).wrapping_add(page.directory_meta.load(Ordering::Acquire)).wrapping_add(1)
}

pub fn snapshot_dev() -> u64 {
    page().snapshot_dev.load(Ordering::Acquire)
}

pub fn set_snapshot_dev(dev: u64) {
    let _ = page().snapshot_dev.compare_exchange(0, dev, Ordering::AcqRel, Ordering::Acquire);
}

// --- the process table ------------------------------------------------------

/// What one process's record holds.
#[derive(Clone, Copy)]
pub struct ProcessView {
    pub uids: [u32; 4],
    pub gids: [u32; 4],
    pub ngroups: usize,
    pub groups: [u32; MAX_GROUPS],
    /// Inheritable, permitted, effective, bounding, ambient.
    pub caps: [u64; 5],
    /// Signals whose disposition the kernel cannot show, and which of
    /// them the guest ignores and catches (see `signal::guest_dispositions`).
    pub signals: [u64; 3],
    pub nnp_all: bool,
    pub nnp_threads: [i32; NNP_THREADS],
}

impl ProcessView {
    pub fn of(state: &Mutable) -> Self {
        let creds = &state.creds;
        let groups = creds.groups();
        let mut listed = [0u32; MAX_GROUPS];
        listed[..groups.len()].copy_from_slice(groups);
        Self {
            uids: [creds.ruid, creds.euid, creds.suid, creds.fsuid],
            gids: [creds.rgid, creds.egid, creds.sgid, creds.fsgid],
            ngroups: groups.len(),
            groups: listed,
            caps: [creds.inheritable.bits(), creds.permitted.bits(), creds.effective.bits(), creds.bounding.bits(), creds.ambient.bits()],
            signals: crate::signal::guest_dispositions(state.sigsys.handler),
            nnp_all: state.nnp_all,
            nnp_threads: state.nnp_threads,
        }
    }

    pub fn groups(&self) -> &[u32] {
        &self.groups[..self.ngroups]
    }

    pub fn no_new_privs(&self, tid: i32) -> bool {
        self.nnp_all || self.nnp_threads.contains(&tid)
    }

    fn encode(&self) -> [u32; RECORD_WORDS] {
        let mut words = [0u32; RECORD_WORDS];
        words[W_UIDS..W_UIDS + 4].copy_from_slice(&self.uids);
        words[W_GIDS..W_GIDS + 4].copy_from_slice(&self.gids);
        words[W_NGROUPS] = self.ngroups as u32;
        words[W_GROUPS..W_GROUPS + MAX_GROUPS].copy_from_slice(&self.groups);
        for (index, value) in self.caps.iter().chain(self.signals.iter()).enumerate() {
            words[W_CAPS + 2 * index] = *value as u32;
            words[W_CAPS + 2 * index + 1] = (*value >> 32) as u32;
        }
        words[W_NNP_ALL] = self.nnp_all as u32;
        for (index, tid) in self.nnp_threads.iter().enumerate() {
            words[W_NNP_THREADS + index] = *tid as u32;
        }
        words
    }

    fn decode(words: &[u32; RECORD_WORDS]) -> Self {
        let long = |at: usize| words[at] as u64 | (words[at + 1] as u64) << 32;
        let mut view = Self {
            uids: [0; 4],
            gids: [0; 4],
            ngroups: (words[W_NGROUPS] as usize).min(MAX_GROUPS),
            groups: [0; MAX_GROUPS],
            caps: [0; 5],
            signals: [0; 3],
            nnp_all: words[W_NNP_ALL] != 0,
            nnp_threads: [0; NNP_THREADS],
        };
        view.uids.copy_from_slice(&words[W_UIDS..W_UIDS + 4]);
        view.gids.copy_from_slice(&words[W_GIDS..W_GIDS + 4]);
        view.groups.copy_from_slice(&words[W_GROUPS..W_GROUPS + MAX_GROUPS]);
        for index in 0..5 {
            view.caps[index] = long(W_CAPS + 2 * index);
        }
        for index in 0..3 {
            view.signals[index] = long(W_SIGNALS + 2 * index);
        }
        for (index, tid) in view.nnp_threads.iter_mut().enumerate() {
            *tid = words[W_NNP_THREADS + index] as i32;
        }
        view
    }
}

/// Slots a process id may occupy: from its own number on, open addressing.
/// Process ids are handed out in order, so the records in use stay close.
const PROBE: usize = 32;

fn probe(pid: i32) -> impl Iterator<Item = usize> {
    let start = pid as u32 as usize % PROCESS_SLOTS;
    (0..PROBE).map(move |step| (start + step) % PROCESS_SLOTS)
}

fn key(slot: usize) -> &'static AtomicU32 {
    &record(slot)[W_KEY]
}

fn slot_of(pid: i32) -> Option<usize> {
    probe(pid).find(|slot| key(*slot).load(Ordering::Acquire) == pid as u32)
}

fn take_slot(pid: i32) -> Option<usize> {
    if let Some(slot) = probe(pid).find(|slot| key(*slot).compare_exchange(0, pid as u32, Ordering::AcqRel, Ordering::Acquire).is_ok()) {
        return Some(slot);
    }
    // All taken: one of a process that is gone is free again.
    probe(pid).find(|slot| {
        let held = key(*slot).load(Ordering::Acquire);
        held != 0
            && sys!(nr::KILL, held, 0) == Err(ESRCH)
            && key(*slot).compare_exchange(held, pid as u32, Ordering::AcqRel, Ordering::Acquire).is_ok()
    })
}

/// Brings this process's record up to date, taking one (the one a process
/// before it left under the same id, or a free one) if it has none: in
/// every new process and image, and after every change of what it holds.
pub fn publish() {
    let pid = sys::getpid();
    let Some(slot) = slot_of(pid).or_else(|| take_slot(pid)) else { return };
    // Writers of one record are serialized by the state lock.
    state::with(|state| write(record(slot), state));
}

/// `publish` in a process that has just been forked: it has one thread,
/// so the state needs no lock, and taking it would copy the lock's page.
pub fn publish_alone() {
    let pid = sys::getpid();
    let Some(slot) = slot_of(pid).or_else(|| take_slot(pid)) else { return };
    // SAFETY: no other thread exists to change the state meanwhile.
    write(record(slot), unsafe { state::unlocked() });
}

fn write(record: &[AtomicU32; RECORD_WORDS], state: &Mutable) {
    let words = ProcessView::of(state).encode();
    let seq = record[W_SEQ].load(Ordering::Relaxed);
    record[W_SEQ].store(seq | 1, Ordering::Relaxed);
    fence(Ordering::Release);
    for (word, value) in record.iter().zip(words.iter()).skip(W_UIDS) {
        word.store(*value, Ordering::Relaxed);
    }
    record[W_SEQ].store((seq | 1) + 1, Ordering::Release);
}

/// The record of session process `pid`, if it has one.
pub fn process(pid: i32) -> Option<ProcessView> {
    let record = record(slot_of(pid)?);
    for _ in 0..64 {
        let seq = record[W_SEQ].load(Ordering::Acquire);
        if seq & 1 != 0 {
            core::hint::spin_loop();
            continue;
        }
        let mut words = [0u32; RECORD_WORDS];
        for (value, word) in words.iter_mut().zip(record.iter()) {
            *value = word.load(Ordering::Relaxed);
        }
        fence(Ordering::Acquire);
        if record[W_SEQ].load(Ordering::Relaxed) == seq && seq != 0 && words[W_KEY] == pid as u32 {
            return Some(ProcessView::decode(&words));
        }
    }
    None
}
