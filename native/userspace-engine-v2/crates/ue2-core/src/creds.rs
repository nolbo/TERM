//! Virtual credentials of a guest process.
//!
//! The Android UID never changes. These values are what the guest observes
//! through the identity system calls, with the transition rules of Linux:
//! privilege is a capability, and capabilities follow user id changes as
//! described in capabilities(7).

use crate::errno::{EINVAL, EPERM};

/// Value meaning "leave unchanged" in the `setre*`/`setres*` calls.
pub const KEEP: u32 = u32::MAX;

pub const MAX_GROUPS: usize = 32;

pub const CAP_CHOWN: u32 = 0;
pub const CAP_DAC_OVERRIDE: u32 = 1;
pub const CAP_DAC_READ_SEARCH: u32 = 2;
pub const CAP_FOWNER: u32 = 3;
pub const CAP_FSETID: u32 = 4;
pub const CAP_SETGID: u32 = 6;
pub const CAP_SETUID: u32 = 7;
pub const CAP_LINUX_IMMUTABLE: u32 = 9;
pub const CAP_MKNOD: u32 = 27;
pub const CAP_SYS_ADMIN: u32 = 21;
pub const CAP_MAC_OVERRIDE: u32 = 32;
pub const CAP_LAST_CAP: u32 = 40;

/// Every capability the kernel knows.
pub const CAP_ALL: u64 = (1u64 << (CAP_LAST_CAP + 1)) - 1;

const fn cap(bit: u32) -> u64 {
    1u64 << bit
}

/// Capabilities that follow the file-system user id.
const CAP_FS_MASK: u64 = cap(CAP_CHOWN)
    | cap(CAP_DAC_OVERRIDE)
    | cap(CAP_DAC_READ_SEARCH)
    | cap(CAP_FOWNER)
    | cap(CAP_FSETID)
    | cap(CAP_LINUX_IMMUTABLE)
    | cap(CAP_MKNOD)
    | cap(CAP_MAC_OVERRIDE);

/// A capability set split in two words, so that the structure has no
/// padding and can be copied as bytes.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct CapSet {
    lo: u32,
    hi: u32,
}

impl CapSet {
    pub const fn new(bits: u64) -> Self {
        Self { lo: bits as u32, hi: (bits >> 32) as u32 }
    }
    pub const fn bits(self) -> u64 {
        self.lo as u64 | (self.hi as u64) << 32
    }
}

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Creds {
    pub ruid: u32,
    pub euid: u32,
    pub suid: u32,
    pub fsuid: u32,
    pub rgid: u32,
    pub egid: u32,
    pub sgid: u32,
    pub fsgid: u32,
    pub ngroups: u32,
    pub groups: [u32; MAX_GROUPS],
    pub permitted: CapSet,
    pub effective: CapSet,
    pub inheritable: CapSet,
    /// `PR_SET_KEEPCAPS`; cleared by exec.
    pub keepcaps: u32,
}

impl Creds {
    /// The superuser, which is how a session starts.
    pub const fn root() -> Self {
        Self {
            ruid: 0,
            euid: 0,
            suid: 0,
            fsuid: 0,
            rgid: 0,
            egid: 0,
            sgid: 0,
            fsgid: 0,
            ngroups: 1,
            groups: [0; MAX_GROUPS],
            permitted: CapSet::new(CAP_ALL),
            effective: CapSet::new(CAP_ALL),
            inheritable: CapSet::new(0),
            keepcaps: 0,
        }
    }

    pub fn capable(&self, capability: u32) -> bool {
        self.effective.bits() & cap(capability) != 0
    }

    /// Applies the capability consequences of a change of user ids, given
    /// the ids before the change.
    fn uid_changed(&mut self, old: [u32; 4]) {
        let [ruid, euid, suid, fsuid] = old;
        let mut permitted = self.permitted.bits();
        let mut effective = self.effective.bits();
        let had_root = ruid == 0 || euid == 0 || suid == 0;
        if had_root && self.ruid != 0 && self.euid != 0 && self.suid != 0 && self.keepcaps == 0 {
            permitted = 0;
            effective = 0;
        }
        if euid == 0 && self.euid != 0 {
            effective = 0;
        }
        if euid != 0 && self.euid == 0 {
            effective = permitted;
        }
        if fsuid == 0 && self.fsuid != 0 {
            effective &= !CAP_FS_MASK;
        }
        if fsuid != 0 && self.fsuid == 0 {
            effective |= permitted & CAP_FS_MASK;
        }
        self.permitted = CapSet::new(permitted);
        self.effective = CapSet::new(effective);
    }

    fn uids(&self) -> [u32; 4] {
        [self.ruid, self.euid, self.suid, self.fsuid]
    }

    pub fn setuid(&mut self, uid: u32) -> Result<(), i32> {
        let old = self.uids();
        if self.capable(CAP_SETUID) {
            self.ruid = uid;
            self.suid = uid;
        } else if uid != self.ruid && uid != self.suid {
            return Err(EPERM);
        }
        self.euid = uid;
        self.fsuid = uid;
        self.uid_changed(old);
        Ok(())
    }

    pub fn setgid(&mut self, gid: u32) -> Result<(), i32> {
        if self.capable(CAP_SETGID) {
            self.rgid = gid;
            self.sgid = gid;
        } else if gid != self.rgid && gid != self.sgid {
            return Err(EPERM);
        }
        self.egid = gid;
        self.fsgid = gid;
        Ok(())
    }

    pub fn setresuid(&mut self, ruid: u32, euid: u32, suid: u32) -> Result<(), i32> {
        let old = self.uids();
        let current = [self.ruid, self.euid, self.suid];
        let allowed = |id: u32| id == KEEP || current.contains(&id);
        if !self.capable(CAP_SETUID) && !(allowed(ruid) && allowed(euid) && allowed(suid)) {
            return Err(EPERM);
        }
        if ruid != KEEP {
            self.ruid = ruid;
        }
        if euid != KEEP {
            self.euid = euid;
        }
        if suid != KEEP {
            self.suid = suid;
        }
        self.fsuid = self.euid;
        self.uid_changed(old);
        Ok(())
    }

    pub fn setresgid(&mut self, rgid: u32, egid: u32, sgid: u32) -> Result<(), i32> {
        let current = [self.rgid, self.egid, self.sgid];
        let allowed = |id: u32| id == KEEP || current.contains(&id);
        if !self.capable(CAP_SETGID) && !(allowed(rgid) && allowed(egid) && allowed(sgid)) {
            return Err(EPERM);
        }
        if rgid != KEEP {
            self.rgid = rgid;
        }
        if egid != KEEP {
            self.egid = egid;
        }
        if sgid != KEEP {
            self.sgid = sgid;
        }
        self.fsgid = self.egid;
        Ok(())
    }

    pub fn setreuid(&mut self, ruid: u32, euid: u32) -> Result<(), i32> {
        let old = self.uids();
        let old_ruid = self.ruid;
        if !self.capable(CAP_SETUID) {
            if ruid != KEEP && ruid != self.ruid && ruid != self.euid {
                return Err(EPERM);
            }
            if euid != KEEP && euid != self.ruid && euid != self.euid && euid != self.suid {
                return Err(EPERM);
            }
        }
        if ruid != KEEP {
            self.ruid = ruid;
        }
        if euid != KEEP {
            self.euid = euid;
        }
        if ruid != KEEP || (euid != KEEP && euid != old_ruid) {
            self.suid = self.euid;
        }
        self.fsuid = self.euid;
        self.uid_changed(old);
        Ok(())
    }

    pub fn setregid(&mut self, rgid: u32, egid: u32) -> Result<(), i32> {
        let old_rgid = self.rgid;
        if !self.capable(CAP_SETGID) {
            if rgid != KEEP && rgid != self.rgid && rgid != self.egid {
                return Err(EPERM);
            }
            if egid != KEEP && egid != self.rgid && egid != self.egid && egid != self.sgid {
                return Err(EPERM);
            }
        }
        if rgid != KEEP {
            self.rgid = rgid;
        }
        if egid != KEEP {
            self.egid = egid;
        }
        if rgid != KEEP || (egid != KEEP && egid != old_rgid) {
            self.sgid = self.egid;
        }
        self.fsgid = self.egid;
        Ok(())
    }

    /// Returns the previous value, as the system call does. It never fails.
    pub fn setfsuid(&mut self, uid: u32) -> u32 {
        let old = self.uids();
        let previous = self.fsuid;
        if self.capable(CAP_SETUID) || [self.ruid, self.euid, self.suid, self.fsuid].contains(&uid) {
            self.fsuid = uid;
            self.uid_changed(old);
        }
        previous
    }

    pub fn setfsgid(&mut self, gid: u32) -> u32 {
        let previous = self.fsgid;
        if self.capable(CAP_SETGID) || [self.rgid, self.egid, self.sgid, self.fsgid].contains(&gid) {
            self.fsgid = gid;
        }
        previous
    }

    pub fn setgroups(&mut self, groups: &[u32]) -> Result<(), i32> {
        if !self.capable(CAP_SETGID) {
            return Err(EPERM);
        }
        if groups.len() > MAX_GROUPS {
            return Err(EINVAL);
        }
        self.groups[..groups.len()].copy_from_slice(groups);
        self.ngroups = groups.len() as u32;
        Ok(())
    }

    pub fn groups(&self) -> &[u32] {
        &self.groups[..self.ngroups as usize]
    }

    /// `capset` on the calling thread: sets may only shrink, except that
    /// the inheritable set may take any permitted capability.
    pub fn capset(&mut self, effective: u64, permitted: u64, inheritable: u64) -> Result<(), i32> {
        let old_permitted = self.permitted.bits();
        if (effective | permitted | inheritable) & !CAP_ALL != 0 {
            return Err(EPERM);
        }
        if permitted & !old_permitted != 0 || effective & !permitted != 0 {
            return Err(EPERM);
        }
        if inheritable & !(self.inheritable.bits() | old_permitted) != 0 {
            return Err(EPERM);
        }
        self.effective = CapSet::new(effective);
        self.permitted = CapSet::new(permitted);
        self.inheritable = CapSet::new(inheritable);
        Ok(())
    }

    /// Takes on the ids a program file confers through its set-user-ID and
    /// set-group-ID bits. Applied to the credentials an exec hands over,
    /// before [`Creds::exec`] derives the saved ids and the capabilities.
    pub fn set_ids(&mut self, uid: Option<u32>, gid: Option<u32>) {
        if let Some(uid) = uid {
            self.euid = uid;
            self.fsuid = uid;
        }
        if let Some(gid) = gid {
            self.egid = gid;
            self.fsgid = gid;
        }
    }

    /// Whether a program starting with these credentials runs in secure
    /// execution mode (`AT_SECURE`): it was given ids its caller lacks.
    pub fn secure(&self) -> bool {
        self.euid != self.ruid || self.egid != self.rgid
    }

    /// Capabilities after exec of a file without file capabilities: root
    /// gets everything, anyone else nothing.
    pub fn exec(&mut self) {
        let root = self.euid == 0 || self.ruid == 0;
        let permitted = if root { CAP_ALL } else { 0 };
        self.permitted = CapSet::new(permitted);
        self.effective = CapSet::new(if self.euid == 0 { permitted } else { 0 });
        self.keepcaps = 0;
        self.suid = self.euid;
        self.sgid = self.egid;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn root_can_drop_to_a_user_and_cannot_return() {
        let mut creds = Creds::root();
        creds.setgid(1000).unwrap();
        creds.setuid(1000).unwrap();
        assert_eq!((creds.ruid, creds.euid, creds.suid, creds.fsuid), (1000, 1000, 1000, 1000));
        assert_eq!(creds.setuid(0), Err(EPERM));
        assert_eq!(creds.setresuid(0, KEEP, KEEP), Err(EPERM));
        assert_eq!(creds.setgroups(&[1]), Err(EPERM));
    }

    #[test]
    fn saved_id_allows_switching_back() {
        let mut creds = Creds::root();
        creds.setresuid(1000, 1000, 0).unwrap();
        assert_eq!(creds.setuid(0), Ok(()));
        assert_eq!((creds.ruid, creds.euid, creds.suid), (1000, 0, 0));
    }

    #[test]
    fn setreuid_updates_the_saved_id() {
        let mut creds = Creds::root();
        creds.setreuid(1000, 1000).unwrap();
        assert_eq!((creds.ruid, creds.euid, creds.suid), (1000, 1000, 1000));
        assert_eq!(creds.setreuid(KEEP, 0), Err(EPERM));
    }

    #[test]
    fn keepcaps_lets_a_process_change_groups_after_users() {
        // The order setpriv(1) uses for --reuid --regid --init-groups.
        let mut creds = Creds::root();
        creds.keepcaps = 1;
        creds.setresuid(6, 6, 6).unwrap();
        assert_eq!(creds.permitted.bits(), CAP_ALL);
        assert_eq!(creds.effective.bits(), 0);
        assert_eq!(creds.setresgid(12, 12, 12), Err(EPERM));
        creds.capset(cap(CAP_SETGID), CAP_ALL, 0).unwrap();
        creds.setresgid(12, 12, 12).unwrap();
        creds.setgroups(&[12]).unwrap();
        assert_eq!(creds.setresuid(0, 0, 0), Err(EPERM));
        creds.capset(0, 0, 0).unwrap();
        assert_eq!(creds.capset(cap(CAP_SETGID), cap(CAP_SETGID), 0), Err(EPERM));
    }

    #[test]
    fn capabilities_follow_user_ids() {
        let mut creds = Creds::root();
        creds.setresuid(0, 1000, 0).unwrap();
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (CAP_ALL, 0));
        creds.setresuid(KEEP, 0, KEEP).unwrap();
        assert_eq!(creds.effective.bits(), CAP_ALL);
        creds.setfsuid(1000);
        assert_eq!(creds.effective.bits(), CAP_ALL & !CAP_FS_MASK);
        creds.setfsuid(0);
        assert_eq!(creds.effective.bits(), CAP_ALL);
        creds.setuid(1000).unwrap();
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (0, 0));
    }

    #[test]
    fn exec_grants_root_everything_and_others_nothing() {
        let mut creds = Creds::root();
        creds.keepcaps = 1;
        creds.capset(0, cap(CAP_SETUID), 0).unwrap();
        creds.exec();
        assert_eq!((creds.permitted.bits(), creds.effective.bits(), creds.keepcaps), (CAP_ALL, CAP_ALL, 0));
        creds.setresuid(1000, 1000, 1000).unwrap();
        creds.exec();
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (0, 0));
    }

    #[test]
    fn a_set_id_program_runs_as_its_owner() {
        // sudo: owned by root, started by an ordinary user.
        let mut creds = Creds::root();
        creds.setgid(1000).unwrap();
        creds.setuid(1000).unwrap();
        creds.exec();
        creds.set_ids(Some(0), None);
        assert!(creds.secure());
        creds.exec();
        assert_eq!((creds.ruid, creds.euid, creds.suid, creds.fsuid), (1000, 0, 0, 0));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (CAP_ALL, CAP_ALL));
        // It may then become root altogether, or the user again.
        creds.setresuid(0, 0, 0).unwrap();
        creds.setresuid(1000, 1000, 1000).unwrap();
        assert_eq!(creds.effective.bits(), 0);

        // Owned by another user and group, started by root.
        let mut creds = Creds::root();
        creds.set_ids(Some(7), Some(42));
        creds.exec();
        assert_eq!((creds.ruid, creds.euid, creds.suid, creds.fsuid), (0, 7, 7, 7));
        assert_eq!((creds.rgid, creds.egid, creds.sgid, creds.fsgid), (0, 42, 42, 42));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (CAP_ALL, 0));

        let mut creds = Creds::root();
        creds.set_ids(None, None);
        assert!(!creds.secure());
    }

    #[test]
    fn filesystem_id_follows_and_reports_the_old_value() {
        let mut creds = Creds::root();
        assert_eq!(creds.setfsuid(5), 0);
        assert_eq!(creds.fsuid, 5);
        creds.setresuid(7, 7, 7).unwrap();
        assert_eq!(creds.fsuid, 7);
        assert_eq!(creds.setfsuid(0), 7);
        assert_eq!(creds.fsuid, 7);
    }
}
