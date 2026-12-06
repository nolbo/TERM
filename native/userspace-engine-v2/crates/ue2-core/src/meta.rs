//! Ownership, permissions and device numbers the host cannot hold.
//!
//! Every file of a session belongs to one Android user, and root is not
//! bound by permission bits while that user is. What the guest sets beyond
//! that is kept on the inode itself, in one extended attribute, and only
//! where it differs from the default:
//!
//! * default: owned by 0:0, and the host mode is the guest mode (for a
//!   directory, a guest mode that already grants its owner rwx);
//! * otherwise the record holds owner, group, full mode and device number,
//!   and the host mode carries the sticky bit as a *marker*.
//!
//! A `stat` result without the sticky bit is therefore final as it is: the
//! common case costs nothing. Directories that are genuinely sticky (`/tmp`)
//! are looked up and simply have no record. A marked regular file always
//! keeps owner read and write permission on the host: the kernel requires
//! write permission to change a user attribute, and a marked file can then
//! never look like a link stub (mode exactly `01000`, see `links`).
//!
//! A record follows the inode through renames and hard links, and the file
//! system makes it as durable and atomic as the inode. Symbolic links cannot
//! carry user attributes; they always show as root's.

pub const NAME: &[u8] = b"user.ue2.m\0";
/// Attribute names reserved for the engine and hidden from the guest.
pub const RESERVED_PREFIX: &[u8] = b"user.ue2.";
pub const MARK: u32 = 0o1000;

pub const S_IFMT: u32 = 0o170000;
pub const S_IFDIR: u32 = 0o040000;
pub const S_IFREG: u32 = 0o100000;
pub const S_IFCHR: u32 = 0o020000;
pub const S_IFBLK: u32 = 0o060000;
pub const S_ISUID: u32 = 0o4000;
pub const S_ISGID: u32 = 0o2000;
pub const S_IXGRP: u32 = 0o010;

const OWNER_DIR: u32 = 0o700;
const MAGIC: [u8; 4] = *b"UE2M";
pub const RECORD_LEN: usize = 24;

/// The guest's view of a file's metadata.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Meta {
    pub uid: u32,
    pub gid: u32,
    /// Full `st_mode`: file type and permission bits.
    pub mode: u32,
    pub rdev: u64,
}

impl Meta {
    pub fn encode(&self) -> [u8; RECORD_LEN] {
        let mut out = [0u8; RECORD_LEN];
        out[..4].copy_from_slice(&MAGIC);
        out[4..8].copy_from_slice(&self.uid.to_le_bytes());
        out[8..12].copy_from_slice(&self.gid.to_le_bytes());
        out[12..16].copy_from_slice(&self.mode.to_le_bytes());
        out[16..24].copy_from_slice(&self.rdev.to_le_bytes());
        out
    }

    pub fn decode(bytes: &[u8]) -> Option<Self> {
        if bytes.len() != RECORD_LEN || bytes[..4] != MAGIC {
            return None;
        }
        let word = |at: usize| u32::from_le_bytes([bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]]);
        let mut rdev = [0u8; 8];
        rdev.copy_from_slice(&bytes[16..24]);
        Some(Self { uid: word(4), gid: word(8), mode: word(12), rdev: u64::from_le_bytes(rdev) })
    }

    pub fn kind(&self) -> u32 {
        self.mode & S_IFMT
    }

    /// A device node emulated by a regular file.
    pub fn is_device(&self) -> bool {
        matches!(self.kind(), S_IFCHR | S_IFBLK)
    }
}

/// What to put on the host for `meta`, given the type of the host inode:
/// the host permission bits, and whether a record is needed.
pub fn host_form(host_kind: u32, meta: &Meta) -> (u32, bool) {
    let guest = meta.mode & 0o7777;
    match host_kind {
        S_IFDIR => {
            let real = guest | OWNER_DIR;
            let record = meta.uid != 0 || meta.gid != 0 || guest & OWNER_DIR != OWNER_DIR;
            (if record { real | MARK } else { real }, record)
        }
        S_IFREG => {
            // A regular file whose permissions are exactly the sticky bit
            // would read as a link stub: record it instead.
            let record = meta.uid != 0 || meta.gid != 0 || meta.is_device() || guest == MARK;
            (if record { guest | MARK | 0o600 } else { guest }, record)
        }
        // Other host inodes (FIFOs, sockets) can carry neither a marker
        // that means anything nor a user attribute: show them as they are.
        _ => (guest, false),
    }
}

/// The host form of `meta` for a file that keeps a record whatever the
/// record holds, because something else depends on the marker (stored
/// file capabilities, see `caps`).
pub fn host_form_recorded(host_kind: u32, meta: &Meta) -> u32 {
    let guest = meta.mode & 0o7777;
    match host_kind {
        S_IFDIR => guest | OWNER_DIR | MARK,
        S_IFREG => guest | MARK | 0o600,
        _ => guest,
    }
}

/// Whether a host `st_mode` may have a record.
pub fn marked(host_mode: u32) -> bool {
    host_mode & MARK != 0 && matches!(host_mode & S_IFMT, S_IFDIR | S_IFREG) && !crate::links::is_stub(host_mode)
}

/// The mode the guest sees for a host inode without a record.
pub fn plain_mode(host_mode: u32) -> u32 {
    host_mode
}

/// The mode the guest sees for a host inode with a record.
pub fn recorded_mode(host_mode: u32, meta: &Meta) -> u32 {
    let kind = if meta.is_device() { meta.kind() } else { host_mode & S_IFMT };
    kind | (meta.mode & 0o7777)
}

/// The user and group ids a program file with the guest-visible `meta`
/// confers on the process that executes it. Like Linux, the set-group-ID
/// bit counts only on a group-executable file; without group execute it
/// marks mandatory locking.
pub fn set_ids(meta: &Meta) -> (Option<u32>, Option<u32>) {
    if meta.mode & S_IFMT != S_IFREG {
        return (None, None);
    }
    let uid = (meta.mode & S_ISUID != 0).then_some(meta.uid);
    let gid = (meta.mode & (S_ISGID | S_IXGRP) == (S_ISGID | S_IXGRP)).then_some(meta.gid);
    (uid, gid)
}

/// The mode after a change of owner: the set-user-ID bit, and the
/// set-group-ID bit of a group-executable file, are cleared, as by Linux for
/// every caller.
pub fn mode_after_chown(mode: u32) -> u32 {
    if mode & S_IFMT != S_IFREG {
        return mode;
    }
    let mut mode = mode & !S_ISUID;
    if mode & S_IXGRP != 0 {
        mode &= !S_ISGID;
    }
    mode
}

/// Whether an extended attribute name is reserved for the engine.
pub fn is_reserved(name: &[u8]) -> bool {
    name.starts_with(RESERVED_PREFIX)
}

/// Removes the reserved names from a `listxattr` result in place and
/// returns the new length.
pub fn filter_list(list: &mut [u8]) -> usize {
    let mut read = 0;
    let mut write = 0;
    while read < list.len() {
        let end = list[read..].iter().position(|byte| *byte == 0).map_or(list.len(), |at| read + at + 1);
        if !is_reserved(&list[read..end]) {
            list.copy_within(read..end, write);
            write += end - read;
        }
        read = end;
    }
    write
}

#[cfg(test)]
mod tests {
    use super::*;

    fn meta(uid: u32, gid: u32, mode: u32) -> Meta {
        Meta { uid, gid, mode, rdev: 0 }
    }

    #[test]
    fn set_id_bits_confer_the_owner_and_group() {
        assert_eq!(set_ids(&meta(0, 0, S_IFREG | 0o4755)), (Some(0), None));
        assert_eq!(set_ids(&meta(7, 42, S_IFREG | 0o6755)), (Some(7), Some(42)));
        assert_eq!(set_ids(&meta(0, 42, S_IFREG | 0o2755)), (None, Some(42)));
        // Without group execute the bit means mandatory locking.
        assert_eq!(set_ids(&meta(0, 42, S_IFREG | 0o2745)), (None, None));
        assert_eq!(set_ids(&meta(0, 0, S_IFREG | 0o755)), (None, None));
        // On a directory the bits mean something else.
        assert_eq!(set_ids(&meta(0, 42, S_IFDIR | 0o2775)), (None, None));
    }

    #[test]
    fn records_round_trip() {
        let original = Meta { uid: 1000, gid: 100, mode: S_IFCHR | 0o620, rdev: (4 << 8) | 1 };
        assert_eq!(Meta::decode(&original.encode()), Some(original));
        assert_eq!(Meta::decode(&[0u8; RECORD_LEN]), None);
        assert_eq!(Meta::decode(&original.encode()[..20]), None);
    }

    #[test]
    fn defaults_need_no_record() {
        assert_eq!(host_form(S_IFREG, &meta(0, 0, S_IFREG | 0o644)), (0o644, false));
        assert_eq!(host_form(S_IFREG, &meta(0, 0, S_IFREG | 0o444)), (0o444, false));
        assert_eq!(host_form(S_IFREG, &meta(0, 0, S_IFREG | 0o4755)), (0o4755, false));
        assert_eq!(host_form(S_IFDIR, &meta(0, 0, S_IFDIR | 0o755)), (0o755, false));
        assert_eq!(host_form(S_IFDIR, &meta(0, 0, S_IFDIR | 0o1777)), (0o1777, false));
    }

    #[test]
    fn other_owners_and_closed_directories_are_recorded() {
        assert_eq!(host_form(S_IFREG, &meta(1000, 1000, S_IFREG | 0o600)), (0o1600, true));
        assert_eq!(host_form(S_IFREG, &meta(0, 5, S_IFREG | 0o000)), (0o1600, true));
        assert_eq!(host_form(S_IFREG, &meta(0, 5, S_IFREG | 0o444)), (0o1644, true));
        assert_eq!(host_form(S_IFDIR, &meta(0, 0, S_IFDIR | 0o000)), (0o1700, true));
        assert_eq!(host_form(S_IFDIR, &meta(1000, 1000, S_IFDIR | 0o755)), (0o1755, true));
        // A file whose permissions are the sticky bit alone is recorded, so
        // that it does not look like a link stub.
        let (real, record) = host_form(S_IFREG, &meta(0, 0, S_IFREG | MARK));
        assert!(record && !crate::links::is_stub(S_IFREG | real));
        let device = Meta { uid: 0, gid: 0, mode: S_IFCHR | 0o666, rdev: 0x103 };
        assert_eq!(host_form(S_IFREG, &device), (0o1666, true));
        assert_eq!(host_form(S_IFREG, &Meta { mode: S_IFCHR | 0o600, ..device }), (0o1600, true));
    }

    #[test]
    fn markers_are_read_from_the_host_mode() {
        assert!(!marked(S_IFREG | 0o644));
        assert!(marked(S_IFREG | 0o1600));
        assert!(marked(S_IFDIR | 0o1777));
        assert!(!marked(S_IFREG | 0o1000), "a link stub is not a marker");
        assert!(!marked(0o010000 | 0o1644), "a FIFO cannot carry a record");
        let device = Meta { uid: 0, gid: 0, mode: S_IFCHR | 0o666, rdev: 0x103 };
        assert_eq!(recorded_mode(S_IFREG | 0o1666, &device), S_IFCHR | 0o666);
        assert_eq!(recorded_mode(S_IFDIR | 0o1700, &meta(0, 0, S_IFDIR)), S_IFDIR);
    }

    #[test]
    fn chown_clears_set_id_bits_of_regular_files() {
        assert_eq!(mode_after_chown(S_IFREG | 0o6755), S_IFREG | 0o755);
        assert_eq!(mode_after_chown(S_IFREG | 0o2645), S_IFREG | 0o2645);
        assert_eq!(mode_after_chown(S_IFDIR | 0o2775), S_IFDIR | 0o2775);
    }

    #[test]
    fn reserved_names_are_hidden_from_lists() {
        let mut list = *b"user.a\0user.ue2.m\0security.selinux\0";
        let len = filter_list(&mut list);
        assert_eq!(&list[..len], b"user.a\0security.selinux\0");
        let mut only = *b"user.ue2.m\0";
        assert_eq!(filter_list(&mut only), 0);
    }
}
