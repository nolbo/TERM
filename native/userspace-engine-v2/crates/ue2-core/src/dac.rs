//! Discretionary access control on the guest's ownership and modes.
//!
//! Every file of a session belongs to one Android user, so the kernel
//! would let any guest user do whatever that user may. The engine applies
//! Linux's rules to what the guest sees instead (`generic_permission` and
//! `check_sticky`, without ACLs): a class by user, then group, then other,
//! overridden only by the capabilities the kernel lets override it.

use crate::creds::{Creds, CAP_DAC_OVERRIDE, CAP_DAC_READ_SEARCH, CAP_FOWNER};

pub const MAY_EXEC: u32 = 1;
pub const MAY_WRITE: u32 = 2;
pub const MAY_READ: u32 = 4;

const S_IFMT: u32 = 0o170000;
const S_IFDIR: u32 = 0o040000;
const S_ISVTX: u32 = 0o1000;
const S_IXUGO: u32 = 0o111;

/// Who is asking: the ids and capabilities a permission check uses.
#[derive(Clone, Copy)]
pub struct Who<'a> {
    pub fsuid: u32,
    pub fsgid: u32,
    pub groups: &'a [u32],
    pub caps: u64,
}

impl<'a> Who<'a> {
    /// The caller as most system calls see it.
    pub fn effective(creds: &'a Creds) -> Self {
        Self { fsuid: creds.fsuid, fsgid: creds.fsgid, groups: creds.groups(), caps: creds.effective.bits() }
    }

    /// The caller as `access(2)` sees it: the real ids, and root's
    /// permitted capabilities only for a real root.
    pub fn real(creds: &'a Creds) -> Self {
        Self {
            fsuid: creds.ruid,
            fsgid: creds.rgid,
            groups: creds.groups(),
            caps: if creds.ruid == 0 { creds.permitted.bits() } else { 0 },
        }
    }

    fn capable(&self, capability: u32) -> bool {
        self.caps & (1 << capability) != 0
    }

    /// Whether no permission bit can ever stop this caller from searching
    /// or reading a directory; the engine then skips the checks.
    pub fn searches_everything(&self) -> bool {
        self.capable(CAP_DAC_READ_SEARCH) || self.capable(CAP_DAC_OVERRIDE)
    }

    /// Whether no permission bit can stop this caller from reading or
    /// writing a file.
    pub fn overrides(&self) -> bool {
        self.capable(CAP_DAC_OVERRIDE)
    }

    fn in_group(&self, gid: u32) -> bool {
        self.fsgid == gid || self.groups.contains(&gid)
    }
}

/// Whether `who` may access, as `want` (`MAY_*` bits), a file the guest
/// sees as owned by `uid:gid` with the full `mode`.
pub fn permits(who: &Who, uid: u32, gid: u32, mode: u32, want: u32) -> bool {
    let want = want & (MAY_READ | MAY_WRITE | MAY_EXEC);
    let class = if who.fsuid == uid {
        mode >> 6
    } else if who.in_group(gid) {
        mode >> 3
    } else {
        mode
    } & 7;
    if want & !class == 0 {
        return true;
    }
    if mode & S_IFMT == S_IFDIR {
        // Directories: read and search by DAC_READ_SEARCH, anything by
        // DAC_OVERRIDE.
        return (want & MAY_WRITE == 0 && who.capable(CAP_DAC_READ_SEARCH)) || who.capable(CAP_DAC_OVERRIDE);
    }
    if want == MAY_READ && who.capable(CAP_DAC_READ_SEARCH) {
        return true;
    }
    // Executing needs at least one execute bit, whoever asks.
    (want & MAY_EXEC == 0 || mode & S_IXUGO != 0) && who.capable(CAP_DAC_OVERRIDE)
}

/// Whether `who` may remove or rename away an entry owned by `file_uid`
/// from a directory owned by `dir_uid` with `dir_mode`: in a sticky
/// directory only the owner of either, or a holder of CAP_FOWNER, may.
pub fn sticky_permits(who: &Who, dir_uid: u32, dir_mode: u32, file_uid: u32) -> bool {
    dir_mode & S_ISVTX == 0 || who.fsuid == file_uid || who.fsuid == dir_uid || who.capable(CAP_FOWNER)
}

/// Whether `who` owns a file for the calls that need its owner (setting
/// explicit times, chmod), or holds CAP_FOWNER.
pub fn owns(who: &Who, uid: u32) -> bool {
    who.fsuid == uid || who.capable(CAP_FOWNER)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::creds::CAP_ALL;

    const REG: u32 = 0o100000;
    const DIR: u32 = 0o040000;

    fn user(uid: u32, gid: u32, groups: &[u32]) -> Who<'_> {
        Who { fsuid: uid, fsgid: gid, groups, caps: 0 }
    }

    #[test]
    fn the_class_decides_and_does_not_fall_through() {
        let me = user(1000, 1000, &[27]);
        assert!(permits(&me, 1000, 0, REG | 0o600, MAY_READ | MAY_WRITE));
        assert!(!permits(&me, 0, 0, REG | 0o644, MAY_WRITE));
        assert!(permits(&me, 0, 0, REG | 0o644, MAY_READ));
        assert!(permits(&me, 0, 27, REG | 0o640, MAY_READ));
        assert!(!permits(&me, 0, 42, REG | 0o640, MAY_READ));
        // The owner class applies even where "other" would allow more.
        assert!(!permits(&me, 1000, 0, REG | 0o066, MAY_READ));
        assert!(!permits(&me, 0, 1000, REG | 0o606, MAY_READ));
        assert!(permits(&me, 0, 0, DIR | 0o711, MAY_EXEC));
        assert!(!permits(&me, 0, 0, DIR | 0o700, MAY_EXEC));
    }

    #[test]
    fn capabilities_override_as_in_the_kernel() {
        let root = Who { fsuid: 0, fsgid: 0, groups: &[], caps: CAP_ALL };
        assert!(permits(&root, 1000, 1000, REG, MAY_READ | MAY_WRITE));
        assert!(!permits(&root, 1000, 1000, REG | 0o644, MAY_EXEC));
        assert!(permits(&root, 1000, 1000, REG | 0o100, MAY_EXEC));
        assert!(permits(&root, 1000, 1000, DIR, MAY_EXEC | MAY_WRITE));
        let reader = Who { fsuid: 5, fsgid: 5, groups: &[], caps: 1 << CAP_DAC_READ_SEARCH };
        assert!(permits(&reader, 0, 0, REG, MAY_READ));
        assert!(!permits(&reader, 0, 0, REG, MAY_WRITE));
        assert!(permits(&reader, 0, 0, DIR, MAY_READ | MAY_EXEC));
        assert!(!permits(&reader, 0, 0, DIR, MAY_WRITE | MAY_EXEC));
        assert!(reader.searches_everything() && !reader.overrides());
    }

    #[test]
    fn sticky_directories_protect_other_users_entries() {
        let me = user(1000, 1000, &[]);
        assert!(sticky_permits(&me, 0, DIR | 0o777, 0));
        assert!(!sticky_permits(&me, 0, DIR | 0o1777, 0));
        assert!(sticky_permits(&me, 0, DIR | 0o1777, 1000));
        assert!(sticky_permits(&me, 1000, DIR | 0o1777, 0));
        let fowner = Who { caps: 1 << CAP_FOWNER, ..me };
        assert!(sticky_permits(&fowner, 0, DIR | 0o1777, 0));
        assert!(owns(&me, 1000) && !owns(&me, 0) && owns(&fowner, 0));
    }

    #[test]
    fn access_uses_the_real_ids() {
        let mut creds = Creds::root();
        creds.setresuid(1000, 0, 0).unwrap();
        let real = Who::real(&creds);
        assert_eq!((real.fsuid, real.caps), (1000, 0));
        assert!(Who::effective(&creds).overrides());
        let root = Creds::root();
        assert!(Who::real(&root).overrides());
    }
}
