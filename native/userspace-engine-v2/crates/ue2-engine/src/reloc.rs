//! Self-relocation of the static position-independent executable.

/// One entry of the dynamic section.
#[repr(C)]
pub struct Dyn {
    tag: u64,
    value: u64,
}

const DT_NULL: u64 = 0;
const DT_RELA: u64 = 7;
const DT_RELASZ: u64 = 8;
const DT_RELR: u64 = 36;
const DT_RELRSZ: u64 = 35;
const R_AARCH64_RELATIVE: u64 = 1027;

/// Applies the relative relocations of the engine image loaded at `base`.
///
/// # Safety
///
/// Must run once, before anything that depends on relocated data, with the
/// address of the image's own dynamic section. It must not itself use such
/// data, so it works from its arguments alone and calls nothing.
#[inline(never)]
pub unsafe fn apply(base: usize, mut dynamic: *const Dyn) {
    let (mut rela, mut rela_len, mut relr, mut relr_len) = (0usize, 0usize, 0usize, 0usize);
    while (*dynamic).tag != DT_NULL {
        let value = (*dynamic).value as usize;
        match (*dynamic).tag {
            DT_RELA => rela = base + value,
            DT_RELASZ => rela_len = value,
            DT_RELR => relr = base + value,
            DT_RELRSZ => relr_len = value,
            _ => {}
        }
        dynamic = dynamic.add(1);
    }

    let mut entry = rela as *const [u64; 3];
    let end = (rela + rela_len) as *const [u64; 3];
    while entry < end {
        let [offset, info, addend] = *entry;
        if info & 0xffff_ffff != R_AARCH64_RELATIVE {
            // Nothing can be reported yet; stop where a debugger shows it.
            core::arch::asm!("brk #2", options(noreturn));
        }
        *((base + offset as usize) as *mut usize) = base + addend as usize;
        entry = entry.add(1);
    }

    // Packed relative relocations: an address entry relocates one word and
    // sets the cursor; a bitmap entry relocates up to 63 following words.
    let mut word = relr as *const usize;
    let end = (relr + relr_len) as *const usize;
    let mut cursor = 0 as *mut usize;
    while word < end {
        let entry = *word;
        if entry & 1 == 0 {
            cursor = (base + entry) as *mut usize;
            *cursor += base;
            cursor = cursor.add(1);
        } else {
            let mut bits = entry >> 1;
            let mut slot = cursor;
            while bits != 0 {
                if bits & 1 != 0 {
                    *slot += base;
                }
                bits >>= 1;
                slot = slot.add(1);
            }
            cursor = cursor.add(63);
        }
        word = word.add(1);
    }
}
