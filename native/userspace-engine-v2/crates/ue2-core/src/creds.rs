//! Virtual credentials of a guest process.
//!
//! The Android UID never changes. These values are what the guest observes
//! through the identity system calls, with the transition rules of Linux
//! where the superuser is whoever has effective user id 0.

use crate::errno::{EINVAL, EPERM};

/// Value meaning "leave unchanged" in the `setre*`/`setres*` calls.
pub const KEEP: u32 = u32::MAX;

pub const MAX_GROUPS: usize = 32;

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
}

impl Creds {
    /// The superuser, which is how a session starts.
    pub const fn root() -> Self {
        Self { ruid: 0, euid: 0, suid: 0, fsuid: 0, rgid: 0, egid: 0, sgid: 0, fsgid: 0, ngroups: 1, groups: [0; MAX_GROUPS] }
    }

    fn privileged(&self) -> bool {
        self.euid == 0
    }

    pub fn setuid(&mut self, uid: u32) -> Result<(), i32> {
        if self.privileged() {
            self.ruid = uid;
            self.suid = uid;
        } else if uid != self.ruid && uid != self.suid {
            return Err(EPERM);
        }
        self.euid = uid;
        self.fsuid = uid;
        Ok(())
    }

    pub fn setgid(&mut self, gid: u32) -> Result<(), i32> {
        if self.privileged() {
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
        let current = [self.ruid, self.euid, self.suid];
        let allowed = |id: u32| id == KEEP || current.contains(&id);
        if !self.privileged() && !(allowed(ruid) && allowed(euid) && allowed(suid)) {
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
        Ok(())
    }

    pub fn setresgid(&mut self, rgid: u32, egid: u32, sgid: u32) -> Result<(), i32> {
        let current = [self.rgid, self.egid, self.sgid];
        let allowed = |id: u32| id == KEEP || current.contains(&id);
        if !self.privileged() && !(allowed(rgid) && allowed(egid) && allowed(sgid)) {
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
        let old_ruid = self.ruid;
        if !self.privileged() {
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
        Ok(())
    }

    pub fn setregid(&mut self, rgid: u32, egid: u32) -> Result<(), i32> {
        let old_rgid = self.rgid;
        if !self.privileged() {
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
        let old = self.fsuid;
        if self.privileged() || [self.ruid, self.euid, self.suid, self.fsuid].contains(&uid) {
            self.fsuid = uid;
        }
        old
    }

    pub fn setfsgid(&mut self, gid: u32) -> u32 {
        let old = self.fsgid;
        if self.privileged() || [self.rgid, self.egid, self.sgid, self.fsgid].contains(&gid) {
            self.fsgid = gid;
        }
        old
    }

    pub fn setgroups(&mut self, groups: &[u32]) -> Result<(), i32> {
        if !self.privileged() {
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
