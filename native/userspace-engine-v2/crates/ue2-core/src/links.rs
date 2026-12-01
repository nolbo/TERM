//! The representation of emulated hard links.
//!
//! Where the host refuses `link(2)`, a file with several names keeps its
//! data in a link store outside the guest's view:
//!
//! ```text
//! <store>/<object>/data     the file itself
//! <store>/<object>/<slot>/  one empty directory per name
//! ```
//!
//! Each guest name is a *stub*: an empty regular file with mode `01000`
//! (sticky, no permissions) whose size is the object number and whose
//! modification time is its slot. Every field the engine needs is in the
//! result of the `stat` it performs anyway, so recognising a stub costs
//! nothing, and a stub refuses to be opened, which sends the engine to its
//! slow path before any data could be read from it. The number of names is
//! the link count of the object directory minus two. No extended
//! attributes and no host hard links are needed.

pub const STUB_MODE: u32 = 0o1000;
const S_IFMT: u32 = 0o170000;
const S_IFREG: u32 = 0o100000;

/// Whether a file with this `st_mode` is a stub.
pub fn is_stub(mode: u32) -> bool {
    mode & S_IFMT == S_IFREG && mode & 0o7777 == STUB_MODE
}

/// What a stub refers to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Stub {
    pub object: u64,
    pub slot: u64,
}

impl Stub {
    /// From the size and modification time of a stub.
    pub fn from_stat(size: i64, mtime: i64) -> Option<Self> {
        (size > 0 && mtime >= 0).then_some(Self { object: size as u64, slot: mtime as u64 })
    }
}

/// Writes `<object>` (lower-case hex), then `/` and `leaf` when given, as a
/// NUL-terminated name relative to the store. Returns the length.
pub fn name(object: u64, leaf: Option<&[u8]>, out: &mut [u8; 64]) -> usize {
    let mut digits = [0u8; 16];
    let mut at = digits.len();
    let mut rest = object;
    loop {
        at -= 1;
        digits[at] = b"0123456789abcdef"[(rest & 15) as usize];
        rest >>= 4;
        if rest == 0 {
            break;
        }
    }
    let mut len = digits.len() - at;
    out[..len].copy_from_slice(&digits[at..]);
    if let Some(leaf) = leaf {
        out[len] = b'/';
        out[len + 1..len + 1 + leaf.len()].copy_from_slice(leaf);
        len += 1 + leaf.len();
    }
    out[len] = 0;
    len
}

/// Writes a slot number as a leaf name.
pub fn slot_leaf(slot: u64, out: &mut [u8; 20]) -> usize {
    let mut digits = [0u8; 20];
    let mut at = digits.len();
    let mut rest = slot;
    loop {
        at -= 1;
        digits[at] = b'0' + (rest % 10) as u8;
        rest /= 10;
        if rest == 0 {
            break;
        }
    }
    let len = digits.len() - at;
    out[..len].copy_from_slice(&digits[at..]);
    len
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stubs_are_recognised_by_mode_alone() {
        assert!(is_stub(S_IFREG | 0o1000));
        assert!(!is_stub(S_IFREG | 0o1644));
        assert!(!is_stub(S_IFREG));
        assert!(!is_stub(0o040000 | 0o1000));
        assert!(!is_stub(0o120000 | 0o1000));
    }

    #[test]
    fn names_are_relative_to_the_store() {
        let mut out = [0u8; 64];
        let len = name(0x2a, Some(b"data"), &mut out);
        assert_eq!(&out[..len + 1], b"2a/data\0");
        let len = name(0, None, &mut out);
        assert_eq!(&out[..len], b"0");
        let mut leaf = [0u8; 20];
        let len = slot_leaf(1234, &mut leaf);
        assert_eq!(&leaf[..len], b"1234");
        assert_eq!(Stub::from_stat(0, 3), None);
        assert_eq!(Stub::from_stat(77, 3), Some(Stub { object: 77, slot: 3 }));
    }
}
