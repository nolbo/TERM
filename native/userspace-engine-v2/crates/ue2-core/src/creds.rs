//! Virtual credentials of a guest process.
//!
//! The Android UID never changes. These values are what the guest observes
//! through the identity system calls, with the transition rules of Linux:
//! privilege is a capability, and capabilities follow user id changes as
//! described in capabilities(7).

use crate::caps::FileCaps;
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
pub const CAP_SETPCAP: u32 = 8;
pub const CAP_LINUX_IMMUTABLE: u32 = 9;
pub const CAP_MKNOD: u32 = 27;
pub const CAP_SYS_ADMIN: u32 = 21;
pub const CAP_SETFCAP: u32 = 31;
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
    /// The bounding set: what exec may ever grant.
    pub bounding: CapSet,
    /// The ambient set: what exec keeps for a program without file
    /// capabilities. Always within permitted and inheritable.
    pub ambient: CapSet,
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
            bounding: CapSet::new(CAP_ALL),
            ambient: CapSet::new(0),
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
        if had_root && self.ruid != 0 && self.euid != 0 && self.suid != 0 {
            if self.keepcaps == 0 {
                permitted = 0;
                effective = 0;
            }
            self.ambient = CapSet::new(0);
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
        // Bits past the last capability are dropped, as by the kernel.
        let (effective, permitted, inheritable) = (effective & CAP_ALL, permitted & CAP_ALL, inheritable & CAP_ALL);
        let old_permitted = self.permitted.bits();
        let old_inheritable = self.inheritable.bits();
        if inheritable & !(old_inheritable | old_permitted) != 0 && !self.capable(CAP_SETPCAP) {
            return Err(EPERM);
        }
        if inheritable & !(old_inheritable | self.bounding.bits()) != 0 {
            return Err(EPERM);
        }
        if permitted & !old_permitted != 0 || effective & !permitted != 0 {
            return Err(EPERM);
        }
        self.effective = CapSet::new(effective);
        self.permitted = CapSet::new(permitted);
        self.inheritable = CapSet::new(inheritable);
        self.ambient = CapSet::new(self.ambient.bits() & permitted & inheritable);
        Ok(())
    }

    /// `PR_CAPBSET_DROP`.
    pub fn drop_bounding(&mut self, capability: u32) -> Result<(), i32> {
        if !self.capable(CAP_SETPCAP) {
            return Err(EPERM);
        }
        if capability > CAP_LAST_CAP {
            return Err(EINVAL);
        }
        self.bounding = CapSet::new(self.bounding.bits() & !cap(capability));
        Ok(())
    }

    /// `PR_CAP_AMBIENT_RAISE` and `PR_CAP_AMBIENT_LOWER`.
    pub fn set_ambient(&mut self, capability: u32, raise: bool) -> Result<(), i32> {
        if capability > CAP_LAST_CAP {
            return Err(EINVAL);
        }
        let bit = cap(capability);
        if raise {
            if self.permitted.bits() & self.inheritable.bits() & bit == 0 {
                return Err(EPERM);
            }
            self.ambient = CapSet::new(self.ambient.bits() | bit);
        } else {
            self.ambient = CapSet::new(self.ambient.bits() & !bit);
        }
        Ok(())
    }

    fn in_group(&self, gid: u32) -> bool {
        gid == self.fsgid || self.groups().contains(&gid)
    }

    /// Credentials after an exec of `program`, by the rules of execve(2)
    /// and capabilities(7). Returns whether the
    /// program runs in secure execution mode (`AT_SECURE`).
    pub fn exec(&mut self, program: &Program, no_new_privs: bool) -> bool {
        let old = *self;
        // Without new privileges the set-id bits are not looked at.
        if !no_new_privs {
            if let Some(uid) = program.set_uid {
                self.euid = uid;
            }
            if let Some(gid) = program.set_gid {
                self.egid = gid;
            }
        }
        let bounding = old.bounding.bits();
        let has_file_caps = program.caps.is_some();
        let (mut permitted, mut effective) = match program.caps {
            Some(caps) => ((caps.permitted & bounding) | (caps.inheritable & old.inheritable.bits()), caps.effective),
            None => (0, false),
        };
        // Root: everything, unless a set-user-ID-root file with
        // capabilities is run by someone else, whose capabilities then
        // come from the file alone.
        let set_uid_root = self.ruid != 0 && self.euid == 0;
        if !(has_file_caps && set_uid_root) {
            if self.euid == 0 || self.ruid == 0 {
                permitted = bounding | old.inheritable.bits();
            }
            if self.euid == 0 {
                effective = true;
            }
        }
        let gained = permitted & !old.permitted.bits() != 0;
        let id_changed = self.euid != old.euid || !old.in_group(self.egid);
        if (id_changed || gained) && no_new_privs {
            self.euid = self.ruid;
            self.egid = self.rgid;
            permitted &= old.permitted.bits();
        }
        self.suid = self.euid;
        self.fsuid = self.euid;
        self.sgid = self.egid;
        self.fsgid = self.egid;
        // File capabilities or a change of ids cancel the ambient set.
        let ambient = if has_file_caps || id_changed { 0 } else { old.ambient.bits() };
        permitted |= ambient;
        self.permitted = CapSet::new(permitted);
        self.effective = CapSet::new(if effective { permitted } else { ambient });
        self.ambient = CapSet::new(ambient);
        self.keepcaps = 0;
        id_changed || self.euid != old.ruid || self.egid != old.rgid || (self.ruid != 0 && (effective || permitted & !ambient != 0))
    }
}

/// What a program file confers on the process that executes it.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Program {
    /// The file's owner, when it is set-user-ID.
    pub set_uid: Option<u32>,
    /// The file's group, when it is set-group-ID.
    pub set_gid: Option<u32>,
    pub caps: Option<FileCaps>,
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

    const PLAIN: Program = Program { set_uid: None, set_gid: None, caps: None };

    fn user(uid: u32) -> Creds {
        let mut creds = Creds::root();
        creds.setgid(uid).unwrap();
        creds.setuid(uid).unwrap();
        creds.exec(&PLAIN, false);
        creds
    }

    #[test]
    fn exec_grants_root_everything_and_others_nothing() {
        let mut creds = Creds::root();
        creds.keepcaps = 1;
        creds.capset(0, cap(CAP_SETUID), 0).unwrap();
        assert!(!creds.exec(&PLAIN, false));
        assert_eq!((creds.permitted.bits(), creds.effective.bits(), creds.keepcaps), (CAP_ALL, CAP_ALL, 0));
        creds.setresuid(1000, 1000, 1000).unwrap();
        assert!(!creds.exec(&PLAIN, false));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (0, 0));
        // The file-system ids follow the effective ones.
        let mut creds = Creds::root();
        creds.setfsuid(5);
        creds.exec(&PLAIN, false);
        assert_eq!(creds.fsuid, 0);
    }

    #[test]
    fn a_set_id_program_runs_as_its_owner() {
        // sudo: owned by root, started by an ordinary user.
        let mut creds = user(1000);
        assert!(creds.exec(&Program { set_uid: Some(0), ..PLAIN }, false));
        assert_eq!((creds.ruid, creds.euid, creds.suid, creds.fsuid), (1000, 0, 0, 0));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (CAP_ALL, CAP_ALL));
        creds.setresuid(0, 0, 0).unwrap();
        creds.setresuid(1000, 1000, 1000).unwrap();
        assert_eq!(creds.effective.bits(), 0);

        // Another owner and group, started by root.
        let mut creds = Creds::root();
        assert!(creds.exec(&Program { set_uid: Some(7), set_gid: Some(42), caps: None }, false));
        assert_eq!((creds.ruid, creds.euid, creds.suid, creds.fsuid), (0, 7, 7, 7));
        assert_eq!((creds.rgid, creds.egid, creds.sgid, creds.fsgid), (0, 42, 42, 42));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (CAP_ALL, 0));

        // Without new privileges nothing changes.
        let mut creds = user(1000);
        assert!(!creds.exec(&Program { set_uid: Some(0), ..PLAIN }, true));
        assert_eq!((creds.euid, creds.permitted.bits()), (1000, 0));
    }

    #[test]
    fn file_capabilities_follow_the_kernel_rules() {
        // Measured on Linux 7.0: fP = dac_override|setuid with fE, run by
        // an ordinary user: CapPrm = CapEff = 0x82, AT_SECURE.
        let both = Program { caps: Some(FileCaps { permitted: 0x82, inheritable: 0, effective: true }), ..PLAIN };
        let mut creds = user(1000);
        assert!(creds.exec(&both, false));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (0x82, 0x82));
        assert!(creds.capable(CAP_DAC_OVERRIDE) && creds.euid == 1000);
        // fP = setuid, fI = dac_override, no fE: permitted only, AT_SECURE.
        let quiet = Program { caps: Some(FileCaps { permitted: 0x80, inheritable: 0x2, effective: false }), ..PLAIN };
        let mut creds = user(1000);
        assert!(creds.exec(&quiet, false));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (0x80, 0));
        // fI counts where the process's inheritable set has it.
        let mut creds = user(1000);
        creds.inheritable = CapSet::new(0x2);
        creds.exec(&quiet, false);
        assert_eq!(creds.permitted.bits(), 0x82);
        // Root gets everything whatever the file says.
        let mut creds = Creds::root();
        assert!(!creds.exec(&quiet, false));
        assert_eq!(creds.effective.bits(), CAP_ALL);
        // Set-user-ID root with capabilities, run by a user: the file's.
        let mut creds = user(1000);
        assert!(creds.exec(&Program { set_uid: Some(0), ..both }, false));
        assert_eq!((creds.euid, creds.permitted.bits(), creds.effective.bits()), (0, 0x82, 0x82));
        // Without new privileges no capability is gained, although the
        // effective flag still makes the program secure, as in Linux.
        let mut creds = user(1000);
        assert!(creds.exec(&both, true));
        assert_eq!((creds.permitted.bits(), creds.effective.bits()), (0, 0));
    }

    #[test]
    fn bounding_and_ambient_sets_follow_the_kernel_rules() {
        // A user keeps an ambient capability across exec of plain programs.
        let mut creds = Creds::root();
        creds.capset(CAP_ALL, CAP_ALL, cap(CAP_SETUID)).unwrap();
        creds.keepcaps = 1;
        creds.setresuid(1000, 1000, 1000).unwrap();
        assert_eq!(creds.permitted.bits(), CAP_ALL);
        creds.capset(cap(CAP_SETUID), cap(CAP_SETUID), cap(CAP_SETUID)).unwrap();
        creds.set_ambient(CAP_SETUID, true).unwrap();
        assert_eq!(creds.set_ambient(CAP_CHOWN, true), Err(EPERM));
        assert_eq!(creds.set_ambient(CAP_LAST_CAP + 1, true), Err(EINVAL));
        assert!(!creds.exec(&PLAIN, false));
        assert_eq!((creds.permitted.bits(), creds.effective.bits(), creds.ambient.bits()), (cap(CAP_SETUID), cap(CAP_SETUID), cap(CAP_SETUID)));
        // Dropping it from inheritable drops it from ambient.
        creds.capset(cap(CAP_SETUID), cap(CAP_SETUID), 0).unwrap();
        assert_eq!(creds.ambient.bits(), 0);
        // File capabilities cancel it.
        let mut creds = user(1000);
        creds.inheritable = CapSet::new(cap(CAP_SETUID));
        creds.permitted = CapSet::new(cap(CAP_SETUID));
        creds.set_ambient(CAP_SETUID, true).unwrap();
        let file = Program { caps: Some(FileCaps { permitted: cap(CAP_CHOWN), inheritable: 0, effective: true }), ..PLAIN };
        creds.exec(&file, false);
        assert_eq!((creds.permitted.bits(), creds.ambient.bits()), (cap(CAP_CHOWN), 0));
        // Giving up root clears ambient even with keepcaps.
        let mut creds = Creds::root();
        creds.capset(CAP_ALL, CAP_ALL, cap(CAP_SETUID)).unwrap();
        creds.set_ambient(CAP_SETUID, true).unwrap();
        creds.keepcaps = 1;
        creds.setresuid(7, 7, 7).unwrap();
        assert_eq!(creds.ambient.bits(), 0);

        // The bounding set limits exec and inheritable, and needs CAP_SETPCAP to shrink.
        let mut creds = Creds::root();
        creds.drop_bounding(CAP_CHOWN).unwrap();
        assert!(creds.exec(&PLAIN, false) == false && !creds.capable(CAP_CHOWN));
        assert_eq!(creds.capset(creds.effective.bits(), creds.permitted.bits(), cap(CAP_CHOWN)), Err(EPERM));
        let mut creds = user(1000);
        assert_eq!(creds.drop_bounding(CAP_CHOWN), Err(EPERM));
        // Bits past the last capability are ignored by capset.
        let mut creds = Creds::root();
        assert_eq!(creds.capset(CAP_ALL | 1 << 50, CAP_ALL | 1 << 50, 0), Ok(()));
        assert_eq!(creds.permitted.bits(), CAP_ALL);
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
