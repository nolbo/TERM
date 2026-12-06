//! Session configuration and the per-exec handoff, as stored in memory files.
//!
//! The configuration is written once by the launcher and mapped read-only by
//! every process of the session. The handoff carries the process state the
//! kernel does not preserve across the exec of the loader.

use crate::creds::Creds;
use crate::errno::{E2BIG, EINVAL};
use crate::path::{Bind, PATH_MAX};

pub const MAX_BINDS: usize = 32;
pub const CONFIG_MAX: usize = 64 * 1024;

const CONFIG_MAGIC: &[u8; 8] = b"UE2CFG\x00\x02";
const CONFIG_HEADER: usize = 16;

/// Prints engine diagnostics on standard error.
pub const FLAG_DEBUG: u32 = 1;
/// The session has a link store on `LINK_STORE_FD`: hard links the host
/// refuses are emulated there.
pub const FLAG_LINK_STORE: u32 = 2;
/// Emulate every hard link, even where the host allows them (for tests).
pub const FLAG_FORCE_LINK_EMULATION: u32 = 4;

fn put<'a>(out: &'a mut [u8], at: &mut usize, bytes: &[u8]) -> Result<(), i32> {
    let end = at.checked_add(bytes.len() + 1).ok_or(E2BIG)?;
    if end > out.len() {
        return Err(E2BIG);
    }
    out[*at..end - 1].copy_from_slice(bytes);
    out[end - 1] = 0;
    *at = end;
    Ok(())
}

fn is_clean_absolute(path: &[u8]) -> bool {
    path.first() == Some(&b'/')
        && !path.contains(&0)
        && (path.len() == 1 || path.last() != Some(&b'/'))
        && !path.windows(2).any(|pair| pair == b"//")
        && !path.split(|byte| *byte == b'/').any(|part| part == b"." || part == b"..")
}

/// Serialises a configuration. Paths must be absolute and already clean,
/// because every later comparison is a plain byte comparison.
pub fn encode_config(flags: u32, root: &[u8], binds: &[Bind], out: &mut [u8]) -> Result<usize, i32> {
    if binds.len() > MAX_BINDS || out.len() < CONFIG_HEADER {
        return Err(E2BIG);
    }
    if !is_clean_absolute(root) || binds.iter().any(|b| !is_clean_absolute(b.guest) || !is_clean_absolute(b.host)) {
        return Err(EINVAL);
    }
    out[..8].copy_from_slice(CONFIG_MAGIC);
    out[8..12].copy_from_slice(&flags.to_le_bytes());
    out[12..16].copy_from_slice(&(binds.len() as u32).to_le_bytes());
    let mut at = CONFIG_HEADER;
    put(out, &mut at, root)?;
    for bind in binds {
        put(out, &mut at, bind.guest)?;
        put(out, &mut at, bind.host)?;
        put(out, &mut at, if bind.share { b"s" } else { b"" })?;
    }
    Ok(at)
}

/// A decoded configuration borrowing from the mapped blob.
pub struct Config<'a> {
    pub flags: u32,
    pub root: &'a [u8],
    binds: [Bind<'a>; MAX_BINDS],
    nbinds: usize,
}

impl<'a> Config<'a> {
    pub fn binds(&self) -> &[Bind<'a>] {
        &self.binds[..self.nbinds]
    }
}

fn take<'a>(blob: &'a [u8], at: &mut usize) -> Result<&'a [u8], i32> {
    let rest = blob.get(*at..).ok_or(EINVAL)?;
    let len = rest.iter().position(|byte| *byte == 0).ok_or(EINVAL)?;
    *at += len + 1;
    Ok(&rest[..len])
}

pub fn decode_config(blob: &[u8]) -> Result<Config<'_>, i32> {
    if blob.len() < CONFIG_HEADER || &blob[..8] != CONFIG_MAGIC {
        return Err(EINVAL);
    }
    let flags = u32::from_le_bytes([blob[8], blob[9], blob[10], blob[11]]);
    let nbinds = u32::from_le_bytes([blob[12], blob[13], blob[14], blob[15]]) as usize;
    if nbinds > MAX_BINDS {
        return Err(EINVAL);
    }
    let mut at = CONFIG_HEADER;
    let root = take(blob, &mut at)?;
    let mut binds = [Bind::new(b"", b""); MAX_BINDS];
    for bind in binds.iter_mut().take(nbinds) {
        let guest = take(blob, &mut at)?;
        let host = take(blob, &mut at)?;
        let share = match take(blob, &mut at)? {
            b"" => false,
            b"s" => true,
            _ => return Err(EINVAL),
        };
        *bind = Bind { guest, host, share };
    }
    if !is_clean_absolute(root) || binds[..nbinds].iter().any(|b| !is_clean_absolute(b.guest) || !is_clean_absolute(b.host)) {
        return Err(EINVAL);
    }
    Ok(Config { flags, root, binds, nbinds })
}

const HANDOFF_MAGIC: u64 = u64::from_le_bytes(*b"UE2HAND\x01");

/// The guest image has a program interpreter open on `INTERP_FD`.
pub const HANDOFF_HAS_INTERP: u32 = 1;
/// The guest set its "no new privileges" flag, which exec keeps.
pub const HANDOFF_NO_NEW_PRIVS: u32 = 2;
/// The program runs in secure execution mode (`AT_SECURE`).
pub const HANDOFF_SECURE: u32 = 4;

/// Marks an absent descriptor-limit override.
pub const NO_LIMIT_OVERRIDE: [u64; 2] = [u64::MAX; 2];

/// State handed from an exec'ing image to the loader that replaces it.
///
/// The fields are ordered so that the layout has no padding: the value is
/// written to and read from a file as plain bytes.
#[repr(C)]
#[derive(Clone)]
pub struct Handoff {
    magic: u64,
    /// Signal mask to restore once the guest image is in place.
    pub sigmask: u64,
    /// The descriptor limit the guest set, when the engine could not apply
    /// it to the real process (see the engine's `prlimit` handling).
    pub nofile: [u64; 2],
    /// Signals the engine keeps its own handler for (SIGSYS, SIGSEGV,
    /// SIGBUS) that the guest had set to be ignored: exec keeps them so.
    pub ignored: u64,
    pub flags: u32,
    exe_len: u32,
    pub creds: Creds,
    /// Process name: the last component of the path the program was
    /// executed by, as the kernel would name it.
    comm: [u8; 16],
    exe: [u8; PATH_MAX],
}

const _: () = assert!(core::mem::size_of::<Handoff>() == 8 + 8 + 16 + 8 + 4 + 4 + core::mem::size_of::<Creds>() + 16 + PATH_MAX);
const _: () = assert!(core::mem::size_of::<Creds>() % 8 == 0 && core::mem::align_of::<Handoff>() == 8);

impl Handoff {
    pub const fn new(creds: Creds, sigmask: u64) -> Self {
        Self { magic: HANDOFF_MAGIC, sigmask, nofile: NO_LIMIT_OVERRIDE, ignored: 0, flags: 0, exe_len: 0, creds, comm: [0; 16], exe: [0; PATH_MAX] }
    }

    /// An all-zero value for use as a read buffer; not valid until filled.
    pub const fn zeroed() -> Self {
        let mut handoff = Self::new(Creds::root(), 0);
        handoff.magic = 0;
        handoff
    }

    pub fn set_exe(&mut self, guest_path: &[u8]) -> Result<(), i32> {
        if guest_path.len() >= PATH_MAX {
            return Err(E2BIG);
        }
        self.exe[..guest_path.len()].copy_from_slice(guest_path);
        self.exe[guest_path.len()] = 0;
        self.exe_len = guest_path.len() as u32;
        Ok(())
    }

    /// Records the process name for a program executed by `path`.
    pub fn set_comm(&mut self, path: &[u8]) {
        let name = path.rsplit(|byte| *byte == b'/').next().unwrap_or(path);
        let len = name.len().min(15);
        self.comm = [0; 16];
        self.comm[..len].copy_from_slice(&name[..len]);
    }

    /// The process name, NUL-terminated.
    pub fn comm(&self) -> &[u8; 16] {
        &self.comm
    }

    /// Canonical guest path of the executable.
    pub fn exe(&self) -> &[u8] {
        &self.exe[..self.exe_len as usize]
    }

    pub fn as_bytes(&self) -> &[u8] {
        // SAFETY: `Handoff` is `repr(C)`, made only of integers and byte
        // arrays, and has no padding (checked at compile time above).
        unsafe { core::slice::from_raw_parts(self as *const Self as *const u8, core::mem::size_of::<Self>()) }
    }

    pub fn as_bytes_mut(&mut self) -> &mut [u8] {
        // SAFETY: as above; every bit pattern is a valid value of the fields.
        unsafe { core::slice::from_raw_parts_mut(self as *mut Self as *mut u8, core::mem::size_of::<Self>()) }
    }

    /// Whether a buffer filled from the handoff file holds a usable value.
    pub fn is_valid(&self) -> bool {
        self.magic == HANDOFF_MAGIC
            && (self.exe_len as usize) < PATH_MAX
            && self.creds.ngroups as usize <= crate::creds::MAX_GROUPS
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn configuration_round_trips() {
        let binds = [Bind::new(b"/proc", b"/proc"), Bind { share: true, ..Bind::new(b"/sdcard", b"/storage/emulated/0") }];
        let mut blob = [0u8; 256];
        let len = encode_config(FLAG_DEBUG, b"/data/rootfs", &binds, &mut blob).unwrap();
        let config = decode_config(&blob[..len]).unwrap();
        assert_eq!(config.flags, FLAG_DEBUG);
        assert_eq!(config.root, b"/data/rootfs");
        assert_eq!(config.binds().len(), 2);
        assert_eq!(config.binds()[1].guest, b"/sdcard");
        assert_eq!(config.binds()[1].host, b"/storage/emulated/0");
        assert!(config.binds()[1].share && !config.binds()[0].share);
    }

    #[test]
    fn configuration_rejects_unclean_paths_and_damage() {
        let mut blob = [0u8; 256];
        for root in ["relative", "/a/", "/a//b", "/a/./b", "/a/../b"] {
            assert_eq!(encode_config(0, root.as_bytes(), &[], &mut blob), Err(EINVAL), "{root}");
        }
        assert_eq!(encode_config(0, b"/", &[], &mut blob), Ok(18));
        let len = encode_config(0, b"/r", &[Bind::new(b"/g", b"/h")], &mut blob).unwrap();
        assert!(decode_config(&blob[..len - 1]).is_err());
        blob[0] = b'X';
        assert!(decode_config(&blob[..len]).is_err());
        assert_eq!(encode_config(0, b"/r", &[], &mut [0u8; 17]), Err(E2BIG));
    }

    #[test]
    fn handoff_survives_a_byte_copy() {
        let mut creds = Creds::root();
        creds.setresuid(1000, 1000, 0).unwrap();
        let mut handoff = Handoff::new(creds, 0x4000);
        handoff.flags = HANDOFF_HAS_INTERP;
        handoff.set_exe(b"/usr/bin/python3.11").unwrap();
        let mut copy = Handoff::zeroed();
        assert!(!copy.is_valid());
        copy.as_bytes_mut().copy_from_slice(handoff.as_bytes());
        assert!(copy.is_valid());
        assert_eq!(copy.exe(), b"/usr/bin/python3.11");
        assert_eq!((copy.flags, copy.sigmask, copy.creds.ruid, copy.creds.suid), (HANDOFF_HAS_INTERP, 0x4000, 1000, 0));
        assert_eq!(core::mem::size_of::<Handoff>() % 8, 0);
    }
}
