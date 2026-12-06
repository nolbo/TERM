//! A small cache of guest directories that are known to be real.
//!
//! A key is a directory path exactly as a guest wrote it. An entry says:
//! "this path names a directory, and the descriptor in my slot is that
//! directory". With it a call on `<dir>/<name>` becomes one host call on
//! `(descriptor, name)`, with no component walked by the engine and only
//! one by the kernel.
//!
//! Three kinds of event anywhere in the session can make an entry wrong,
//! and the session counts each (see [`Epoch`]):
//!
//! * a directory was renamed: any entry may now name something else, so
//!   everything is forgotten;
//! * a symbolic link was removed or replaced: only entries whose key runs
//!   through a link are forgotten;
//! * a directory was removed: an entry may hold a dead directory. A dead
//!   directory answers every lookup with "no such file", so an entry is
//!   only checked when a call through it reports exactly that.
//!
//! This module holds the bookkeeping; the engine owns the descriptors, one
//! per slot.

use crate::abi::DIR_CACHE_SLOTS;

/// Longest directory path worth caching.
pub const KEY_MAX: usize = 191;

/// The directory has bind entries directly below it, so a name must be
/// compared with them before the cached descriptor may be used.
pub const HAS_BINDS: u8 = 1;
/// The key is not the canonical name of the directory: some component of
/// it is a symbolic link.
pub const VIA_LINK: u8 = 2;

/// The session's name-space event counters, as read at one moment.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Epoch {
    pub renames: u64,
    pub links: u64,
    pub removals: u64,
}

#[derive(Clone, Copy)]
struct Entry {
    len: u8,
    flags: u8,
    /// Value of the cache clock when the entry was last used.
    used: u32,
    links: u64,
    /// Removal count at which the directory was last known to be alive.
    removals: u64,
    /// Whether anyone may search every directory on the key: 0 unknown,
    /// 1 yes, 2 no, as of the permission generation `searchable_at`.
    searchable: u8,
    searchable_at: u64,
    key: [u8; KEY_MAX],
}

pub struct DirCache {
    renames: u64,
    clock: u32,
    entries: [Entry; DIR_CACHE_SLOTS],
}

/// A cache hit.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Hit {
    pub slot: usize,
    pub flags: u8,
    /// No directory has been removed since this one was known alive. When
    /// unset, a "no such file" result through the entry must be confirmed.
    pub alive: bool,
}

impl Default for DirCache {
    fn default() -> Self {
        Self::new()
    }
}

impl DirCache {
    pub const fn new() -> Self {
        let empty = Entry { len: 0, flags: 0, used: 0, links: 0, removals: 0, searchable: 0, searchable_at: 0, key: [0; KEY_MAX] };
        Self { renames: 0, clock: 0, entries: [empty; DIR_CACHE_SLOTS] }
    }

    fn sync(&mut self, epoch: Epoch) {
        if self.renames != epoch.renames {
            self.renames = epoch.renames;
            self.clear();
        }
    }

    /// Looks up a directory path as of `epoch`.
    pub fn lookup(&mut self, epoch: Epoch, dir: &[u8]) -> Option<Hit> {
        self.sync(epoch);
        if dir.is_empty() || dir.len() > KEY_MAX {
            return None;
        }
        self.clock = self.clock.wrapping_add(1);
        let clock = self.clock;
        for (slot, entry) in self.entries.iter_mut().enumerate() {
            if entry.len as usize == dir.len() && &entry.key[..dir.len()] == dir {
                if entry.flags & VIA_LINK != 0 && entry.links != epoch.links {
                    entry.len = 0;
                    return None;
                }
                entry.used = clock;
                return Some(Hit { slot, flags: entry.flags, alive: entry.removals == epoch.removals });
            }
        }
        None
    }

    /// Chooses the slot for a new entry: an empty one, else the least
    /// recently used. The caller places the directory's descriptor in that
    /// slot and then calls [`DirCache::commit`]; until then the slot is
    /// empty, so a failure in between leaves the cache consistent.
    pub fn reserve(&mut self, epoch: Epoch) -> usize {
        self.sync(epoch);
        let mut victim = 0;
        for (slot, entry) in self.entries.iter().enumerate() {
            if entry.len == 0 {
                victim = slot;
                break;
            }
            if entry.used < self.entries[victim].used {
                victim = slot;
            }
        }
        self.entries[victim].len = 0;
        victim
    }

    /// Records that `slot` holds directory `dir`, resolved and seen alive
    /// at `epoch`. Dropped when a rename has happened since.
    pub fn commit(&mut self, epoch: Epoch, slot: usize, dir: &[u8], flags: u8) {
        if self.renames != epoch.renames || dir.is_empty() || dir.len() > KEY_MAX {
            return;
        }
        self.clock = self.clock.wrapping_add(1);
        let entry = &mut self.entries[slot];
        entry.key[..dir.len()].copy_from_slice(dir);
        entry.len = dir.len() as u8;
        entry.flags = flags;
        entry.used = self.clock;
        entry.links = epoch.links;
        entry.removals = epoch.removals;
        entry.searchable = 0;
    }

    /// Whether anyone may search every directory of the entry in `slot`,
    /// if known for the permission generation `generation`.
    pub fn searchable(&self, slot: usize, generation: u64) -> Option<bool> {
        let entry = &self.entries[slot];
        (entry.searchable != 0 && entry.searchable_at == generation).then_some(entry.searchable == 1)
    }

    pub fn set_searchable(&mut self, slot: usize, generation: u64, value: bool) {
        let entry = &mut self.entries[slot];
        entry.searchable = if value { 1 } else { 2 };
        entry.searchable_at = generation;
    }

    /// Records that the directory in `slot` was seen alive when the removal
    /// count stood at `removals`.
    pub fn confirm(&mut self, slot: usize, removals: u64) {
        self.entries[slot].removals = removals;
    }

    /// Drops the entry in `slot`.
    pub fn forget(&mut self, slot: usize) {
        self.entries[slot].len = 0;
    }

    /// Forgets everything.
    pub fn clear(&mut self) {
        for entry in &mut self.entries {
            entry.len = 0;
        }
    }
}

/// Splits a path a guest wrote into the directory part and the final name,
/// when the path is plain enough to be used as a cache key: absolute, no
/// empty, `.` or `..` component, and no trailing slash.
pub fn split_plain(path: &[u8]) -> Option<(&[u8], &[u8])> {
    if path.first() != Some(&b'/') || path.len() < 2 {
        return None;
    }
    let mut start = 1;
    let mut last = 0;
    for index in 1..=path.len() {
        if index == path.len() || path[index] == b'/' {
            let part = &path[start..index];
            if part.is_empty() || part == b"." || part == b".." {
                return None;
            }
            if index < path.len() {
                last = index;
            }
            start = index + 1;
        }
    }
    let dir = if last == 0 { &path[..1] } else { &path[..last] };
    Some((dir, &path[last + 1..]))
}

/// Whether `name` is usable on its own with a directory descriptor: one
/// component that is not `..`.
pub fn is_plain_name(name: &[u8]) -> bool {
    !name.is_empty() && name != b".." && !name.contains(&b'/')
}

#[cfg(test)]
mod tests {
    use super::*;

    const START: Epoch = Epoch { renames: 1, links: 1, removals: 1 };

    fn cached(cache: &mut DirCache, epoch: Epoch, dir: &[u8], flags: u8) -> usize {
        let slot = cache.reserve(epoch);
        cache.commit(epoch, slot, dir, flags);
        slot
    }

    #[test]
    fn plain_paths_split_into_directory_and_name() {
        assert_eq!(split_plain(b"/etc/passwd"), Some((&b"/etc"[..], &b"passwd"[..])));
        assert_eq!(split_plain(b"/etc"), Some((&b"/"[..], &b"etc"[..])));
        assert_eq!(split_plain(b"/usr/lib/x/y.so"), Some((&b"/usr/lib/x"[..], &b"y.so"[..])));
        for path in ["", "/", "etc/passwd", "/etc/", "/etc//passwd", "/etc/./passwd", "/etc/../passwd", "/..", "/.", "//etc"] {
            assert_eq!(split_plain(path.as_bytes()), None, "{path}");
        }
        assert!(is_plain_name(b"file.txt") && is_plain_name(b".") && is_plain_name(b"..."));
        assert!(!is_plain_name(b"") && !is_plain_name(b"..") && !is_plain_name(b"a/b"));
    }

    #[test]
    fn a_directory_rename_forgets_everything() {
        let mut cache = DirCache::new();
        assert_eq!(cache.lookup(START, b"/etc"), None);
        let slot = cached(&mut cache, START, b"/etc", HAS_BINDS);
        assert_eq!(cache.lookup(START, b"/etc"), Some(Hit { slot, flags: HAS_BINDS, alive: true }));
        assert_eq!(cache.lookup(START, b"/et"), None);
        assert_eq!(cache.lookup(START, b"/etc/x"), None);
        assert_eq!(cache.lookup(Epoch { renames: 2, ..START }, b"/etc"), None);
        assert_eq!(cache.lookup(START, b"/etc"), None);
    }

    #[test]
    fn a_link_change_forgets_only_entries_through_links() {
        let mut cache = DirCache::new();
        let plain = cached(&mut cache, START, b"/usr/bin", 0);
        cached(&mut cache, START, b"/bin", VIA_LINK);
        let later = Epoch { links: 2, ..START };
        assert_eq!(cache.lookup(later, b"/usr/bin"), Some(Hit { slot: plain, flags: 0, alive: true }));
        assert_eq!(cache.lookup(later, b"/bin"), None);
        assert_eq!(cache.lookup(START, b"/bin"), None);
    }

    #[test]
    fn a_removal_marks_entries_unconfirmed_until_seen_alive() {
        let mut cache = DirCache::new();
        let slot = cached(&mut cache, START, b"/tmp/a", 0);
        let later = Epoch { removals: 5, ..START };
        assert_eq!(cache.lookup(later, b"/tmp/a"), Some(Hit { slot, flags: 0, alive: false }));
        cache.confirm(slot, 5);
        assert_eq!(cache.lookup(later, b"/tmp/a"), Some(Hit { slot, flags: 0, alive: true }));
        cache.forget(slot);
        assert_eq!(cache.lookup(later, b"/tmp/a"), None);
    }

    #[test]
    fn a_commit_after_a_rename_is_dropped() {
        let mut cache = DirCache::new();
        let slot = cache.reserve(START);
        let later = Epoch { renames: 2, ..START };
        assert_eq!(cache.lookup(later, b"/x"), None);
        cache.commit(START, slot, b"/etc", 0);
        assert_eq!(cache.lookup(later, b"/etc"), None);
    }

    #[test]
    fn the_least_recently_used_entry_is_replaced() {
        let mut cache = DirCache::new();
        let name = |index: usize| format!("/dir{index}").into_bytes();
        for index in 0..DIR_CACHE_SLOTS {
            assert_eq!(cached(&mut cache, START, &name(index), 0), index);
        }
        // Touch everything except entry 5.
        for index in (0..DIR_CACHE_SLOTS).filter(|index| *index != 5) {
            assert!(cache.lookup(START, &name(index)).is_some());
        }
        let slot = cache.reserve(START);
        assert_eq!(slot, 5);
        assert_eq!(cache.lookup(START, &name(5)), None);
        cache.commit(START, slot, b"/new", 0);
        assert_eq!(cache.lookup(START, b"/new"), Some(Hit { slot: 5, flags: 0, alive: true }));
        assert!(cache.lookup(START, &name(4)).is_some());
        cache.clear();
        assert_eq!(cache.lookup(START, b"/new"), None);
    }

    #[test]
    fn overlong_directories_are_not_cached() {
        let mut cache = DirCache::new();
        let long = vec![b'a'; KEY_MAX + 1];
        cached(&mut cache, START, &long, 0);
        assert_eq!(cache.lookup(START, &long), None);
    }
}
