//! File capabilities (`security.capability`) as the guest sees them.
//!
//! An Android application cannot set that attribute, so the engine keeps
//! the guest's value in an attribute of its own, `user.ue2.c`, together
//! with the modification time and size the file had when the value was
//! stored. Linux drops a file's capabilities when the file is written; a
//! write goes straight to the kernel without the engine, but it changes
//! the modification time or the size, so a value whose fingerprint no
//! longer matches is treated as dropped.

/// The attribute the guest names.
pub const XATTR_NAME: &[u8] = b"security.capability";
/// The engine's attribute holding it.
pub const RECORD_NAME: &[u8] = b"user.ue2.c\0";

const REVISION_MASK: u32 = 0xff00_0000;
const REVISION_1: u32 = 0x0100_0000;
const REVISION_2: u32 = 0x0200_0000;
const REVISION_3: u32 = 0x0300_0000;
const FLAG_EFFECTIVE: u32 = 0x0000_0001;
const V1_LEN: usize = 12;
const V2_LEN: usize = 20;
const V3_LEN: usize = 24;
/// Longest value the guest can store.
pub const VALUE_MAX: usize = V3_LEN;

const MAGIC: [u8; 4] = *b"UE2C";
const HEADER_LEN: usize = 24;
/// Longest record.
pub const RECORD_MAX: usize = HEADER_LEN + VALUE_MAX;

/// What a program file grants through its capabilities.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FileCaps {
    pub permitted: u64,
    pub inheritable: u64,
    pub effective: bool,
}

fn word(bytes: &[u8], at: usize) -> u32 {
    u32::from_le_bytes([bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]])
}

/// Checks a value the guest sets, as `setxattr(2)` does, and returns the
/// form Linux stores and reports back: a revision 3 value whose root user
/// is root itself becomes revision 2.
pub fn normalize(value: &[u8], out: &mut [u8; VALUE_MAX]) -> Result<usize, i32> {
    let einval = crate::errno::EINVAL;
    let len = value.len();
    if len < 4 {
        return Err(einval);
    }
    let revision = word(value, 0) & REVISION_MASK;
    let valid = (len == V2_LEN && revision == REVISION_2) || (len == V3_LEN && revision == REVISION_3);
    if !valid {
        return Err(einval);
    }
    out[..len].copy_from_slice(value);
    if len == V3_LEN && word(value, 20) == 0 {
        let magic = REVISION_2 | (word(value, 0) & FLAG_EFFECTIVE);
        out[..4].copy_from_slice(&magic.to_le_bytes());
        return Ok(V2_LEN);
    }
    Ok(len)
}

/// What an exec takes from a stored value. A revision 3 value counts only
/// when its root user is root; any other belongs to a user name space the
/// guest is not in.
pub fn for_exec(value: &[u8]) -> Option<FileCaps> {
    if value.len() < 4 {
        return None;
    }
    let magic = word(value, 0);
    let (words, ok) = match (magic & REVISION_MASK, value.len()) {
        (REVISION_1, V1_LEN) => (1, true),
        (REVISION_2, V2_LEN) => (2, true),
        (REVISION_3, V3_LEN) => (2, word(value, 20) == 0),
        _ => (0, false),
    };
    if !ok {
        return None;
    }
    let (mut permitted, mut inheritable) = (0u64, 0u64);
    for index in 0..words {
        permitted |= (word(value, 4 + 8 * index) as u64) << (32 * index);
        inheritable |= (word(value, 8 + 8 * index) as u64) << (32 * index);
    }
    Some(FileCaps {
        permitted: permitted & crate::creds::CAP_ALL,
        inheritable: inheritable & crate::creds::CAP_ALL,
        effective: magic & FLAG_EFFECTIVE != 0,
    })
}

/// The modification time and size a stored value belongs to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Fingerprint {
    pub mtime_sec: i64,
    pub mtime_nsec: u32,
    pub size: i64,
}

/// The engine's record: a fingerprint and the value.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Record {
    pub fingerprint: Fingerprint,
    len: usize,
    value: [u8; VALUE_MAX],
}

impl Record {
    pub fn new(fingerprint: Fingerprint, value: &[u8]) -> Self {
        let mut stored = [0u8; VALUE_MAX];
        let len = value.len().min(VALUE_MAX);
        stored[..len].copy_from_slice(&value[..len]);
        Self { fingerprint, len, value: stored }
    }

    pub fn value(&self) -> &[u8] {
        &self.value[..self.len]
    }

    /// Whether the value still applies to a file with this fingerprint.
    pub fn applies_to(&self, fingerprint: Fingerprint) -> bool {
        self.fingerprint == fingerprint
    }

    /// Writes the record to `out` and returns its length.
    pub fn encode(&self, out: &mut [u8; RECORD_MAX]) -> usize {
        out[..4].copy_from_slice(&MAGIC);
        out[4..8].copy_from_slice(&self.fingerprint.mtime_nsec.to_le_bytes());
        out[8..16].copy_from_slice(&self.fingerprint.mtime_sec.to_le_bytes());
        out[16..24].copy_from_slice(&self.fingerprint.size.to_le_bytes());
        out[HEADER_LEN..HEADER_LEN + self.len].copy_from_slice(self.value());
        HEADER_LEN + self.len
    }

    pub fn decode(bytes: &[u8]) -> Option<Self> {
        if bytes.len() <= HEADER_LEN || bytes.len() > RECORD_MAX || bytes[..4] != MAGIC {
            return None;
        }
        let long = |at: usize| {
            let mut raw = [0u8; 8];
            raw.copy_from_slice(&bytes[at..at + 8]);
            i64::from_le_bytes(raw)
        };
        let fingerprint = Fingerprint { mtime_nsec: word(bytes, 4), mtime_sec: long(8), size: long(16) };
        Some(Self::new(fingerprint, &bytes[HEADER_LEN..]))
    }
}

/// Whether a guest attribute name is the file capability attribute.
pub fn is_capability_name(name: &[u8]) -> bool {
    name == XATTR_NAME
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v2(permitted: u32, inheritable: u32, effective: bool) -> Vec<u8> {
        let mut value = Vec::new();
        value.extend_from_slice(&(REVISION_2 | effective as u32).to_le_bytes());
        for word in [permitted, inheritable, 0, 0] {
            value.extend_from_slice(&word.to_le_bytes());
        }
        value
    }

    #[test]
    fn values_are_checked_and_normalized_like_setxattr() {
        let mut out = [0u8; VALUE_MAX];
        let value = v2(1 << 13, 0, true);
        assert_eq!(normalize(&value, &mut out), Ok(V2_LEN));
        assert_eq!(&out[..V2_LEN], &value[..]);
        // Revision 3 with root as its root user reads back as revision 2.
        let mut v3 = value.clone();
        v3[3] = 0x03;
        v3.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(normalize(&v3, &mut out), Ok(V2_LEN));
        assert_eq!(&out[..V2_LEN], &value[..]);
        // Another root user is kept as it is.
        let len = v3.len();
        v3[len - 4] = 7;
        assert_eq!(normalize(&v3, &mut out), Ok(V3_LEN));
        // Revision 1, wrong lengths and garbage are refused.
        let mut v1 = value[..V1_LEN].to_vec();
        v1[3] = 0x01;
        for bad in [&v1[..], &value[..19], &[0u8; 20][..], &[1, 2][..]] {
            assert_eq!(normalize(bad, &mut out), Err(crate::errno::EINVAL));
        }
    }

    #[test]
    fn exec_reads_every_revision_it_may_meet() {
        let caps = for_exec(&v2(0x82, 0x2, true)).unwrap();
        assert_eq!(caps, FileCaps { permitted: 0x82, inheritable: 0x2, effective: true });
        let mut high = v2(0, 0, false);
        high[12..16].copy_from_slice(&1u32.to_le_bytes());
        assert_eq!(for_exec(&high).unwrap().permitted, 1 << 32);
        let mut v1 = v2(0x80, 0, false)[..V1_LEN].to_vec();
        v1[3] = 0x01;
        assert_eq!(for_exec(&v1).unwrap().permitted, 0x80);
        let mut foreign = v2(0x80, 0, false);
        foreign[3] = 0x03;
        foreign.extend_from_slice(&1000u32.to_le_bytes());
        assert_eq!(for_exec(&foreign), None);
        assert_eq!(for_exec(b"junk"), None);
    }

    #[test]
    fn records_round_trip_and_follow_the_file() {
        let fingerprint = Fingerprint { mtime_sec: 1_700_000_000, mtime_nsec: 5, size: 4096 };
        let record = Record::new(fingerprint, &v2(1, 0, true));
        let mut bytes = [0u8; RECORD_MAX];
        let len = record.encode(&mut bytes);
        let back = Record::decode(&bytes[..len]).unwrap();
        assert_eq!(back, record);
        assert!(back.applies_to(fingerprint));
        assert!(!back.applies_to(Fingerprint { size: 4097, ..fingerprint }));
        assert!(!back.applies_to(Fingerprint { mtime_nsec: 6, ..fingerprint }));
        assert_eq!(Record::decode(&bytes[..HEADER_LEN]), None);
        assert_eq!(Record::decode(b"UE2Mxxxxxxxxxxxxxxxxxxxxxxxxxxxx"), None);
    }
}
