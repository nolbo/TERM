//! Validation of ARM64 ELF images before they are mapped.
//!
//! Parsing works on bounded copies of the header and the program header
//! table. Nothing here touches the mapped file, and a parsed image is only a
//! plan: the loader still has to place it.

use crate::errno::ENOEXEC;

pub const EHDR_LEN: usize = 64;
pub const PHDR_LEN: usize = 56;
pub const MAX_PHDRS: usize = 64;
pub const MAX_LOADS: usize = 16;

pub const PF_X: u32 = 1;
pub const PF_W: u32 = 2;
pub const PF_R: u32 = 4;

const PT_LOAD: u32 = 1;
const PT_INTERP: u32 = 3;
const PT_PHDR: u32 = 6;
const PT_GNU_STACK: u32 = 0x6474_e551;
const ET_EXEC: u16 = 2;
const ET_DYN: u16 = 3;
const EM_AARCH64: u16 = 183;

fn u16_at(bytes: &[u8], at: usize) -> u16 {
    u16::from_le_bytes([bytes[at], bytes[at + 1]])
}
fn u32_at(bytes: &[u8], at: usize) -> u32 {
    u32::from_le_bytes([bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]])
}
fn u64_at(bytes: &[u8], at: usize) -> u64 {
    let mut word = [0u8; 8];
    word.copy_from_slice(&bytes[at..at + 8]);
    u64::from_le_bytes(word)
}

/// The fields of the ELF header the loader needs.
#[derive(Clone, Copy, Debug)]
pub struct Header {
    /// Position independent (`ET_DYN`) rather than fixed (`ET_EXEC`).
    pub pie: bool,
    pub entry: u64,
    pub phoff: u64,
    pub phnum: usize,
}

impl Header {
    /// Bytes of the program header table.
    pub fn phdrs_len(&self) -> usize {
        self.phnum * PHDR_LEN
    }
}

pub fn parse_header(bytes: &[u8]) -> Result<Header, i32> {
    if bytes.len() < EHDR_LEN || &bytes[..4] != b"\x7fELF" {
        return Err(ENOEXEC);
    }
    // 64-bit, little endian, current version.
    if bytes[4] != 2 || bytes[5] != 1 || bytes[6] != 1 {
        return Err(ENOEXEC);
    }
    let kind = u16_at(bytes, 16);
    if u16_at(bytes, 18) != EM_AARCH64 || (kind != ET_EXEC && kind != ET_DYN) {
        return Err(ENOEXEC);
    }
    let phnum = u16_at(bytes, 56) as usize;
    if u16_at(bytes, 54) as usize != PHDR_LEN || phnum == 0 || phnum > MAX_PHDRS {
        return Err(ENOEXEC);
    }
    Ok(Header { pie: kind == ET_DYN, entry: u64_at(bytes, 24), phoff: u64_at(bytes, 32), phnum })
}

/// One loadable segment.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Load {
    pub vaddr: u64,
    pub offset: u64,
    pub filesz: u64,
    pub memsz: u64,
    pub flags: u32,
}

/// A validated image layout, addresses relative to the link base.
#[derive(Clone, Copy, Debug)]
pub struct Image {
    pub header: Header,
    pub loads: [Load; MAX_LOADS],
    pub nloads: usize,
    /// File offset and length (terminator included) of the interpreter path.
    pub interp: Option<(u64, usize)>,
    /// Link address of the program header table inside the image.
    pub phdr_vaddr: u64,
    /// Lowest and one past the highest link address of any segment.
    pub lo: u64,
    pub hi: u64,
    /// Largest segment alignment requested.
    pub align: u64,
    pub exec_stack: bool,
}

impl Image {
    pub fn loads(&self) -> &[Load] {
        &self.loads[..self.nloads]
    }
}

/// Validates the program header table against a file of `file_size` bytes.
pub fn parse_phdrs(header: &Header, phdrs: &[u8], file_size: u64) -> Result<Image, i32> {
    if phdrs.len() < header.phdrs_len() {
        return Err(ENOEXEC);
    }
    let mut image = Image {
        header: *header,
        loads: [Load::default(); MAX_LOADS],
        nloads: 0,
        interp: None,
        phdr_vaddr: 0,
        lo: u64::MAX,
        hi: 0,
        align: 4096,
        exec_stack: false,
    };
    let mut phdr_vaddr = None;
    for index in 0..header.phnum {
        let at = index * PHDR_LEN;
        let kind = u32_at(phdrs, at);
        let flags = u32_at(phdrs, at + 4);
        let offset = u64_at(phdrs, at + 8);
        let vaddr = u64_at(phdrs, at + 16);
        let filesz = u64_at(phdrs, at + 32);
        let memsz = u64_at(phdrs, at + 40);
        let align = u64_at(phdrs, at + 48);
        match kind {
            PT_LOAD => {
                if memsz == 0 {
                    continue;
                }
                let file_end = offset.checked_add(filesz).ok_or(ENOEXEC)?;
                let mem_end = vaddr.checked_add(memsz).ok_or(ENOEXEC)?;
                if filesz > memsz || file_end > file_size || mem_end > 1 << 47 {
                    return Err(ENOEXEC);
                }
                // The kernel maps whole pages, so the file offset and the
                // address must agree within the smallest supported page.
                if (vaddr ^ offset) & 4095 != 0 {
                    return Err(ENOEXEC);
                }
                if image.nloads == MAX_LOADS || vaddr < image.hi {
                    return Err(ENOEXEC);
                }
                if align > 1 && align.is_power_of_two() {
                    image.align = image.align.max(align);
                }
                image.loads[image.nloads] = Load { vaddr, offset, filesz, memsz, flags };
                image.nloads += 1;
                image.lo = image.lo.min(vaddr);
                image.hi = mem_end;
            }
            PT_INTERP => {
                let end = offset.checked_add(filesz).ok_or(ENOEXEC)?;
                if filesz < 2 || filesz > 4096 || end > file_size {
                    return Err(ENOEXEC);
                }
                image.interp = Some((offset, filesz as usize));
            }
            PT_PHDR => phdr_vaddr = Some(vaddr),
            PT_GNU_STACK => image.exec_stack = flags & PF_X != 0,
            _ => {}
        }
    }
    if image.nloads == 0 {
        return Err(ENOEXEC);
    }
    let table_end = header.phoff + header.phdrs_len() as u64;
    image.phdr_vaddr = match phdr_vaddr {
        Some(vaddr) => vaddr,
        None => image
            .loads()
            .iter()
            .find(|load| load.offset <= header.phoff && table_end <= load.offset + load.filesz)
            .map(|load| load.vaddr + (header.phoff - load.offset))
            .ok_or(ENOEXEC)?,
    };
    if !image.loads().iter().any(|load| {
        load.flags & PF_X != 0 && header.entry >= load.vaddr && header.entry < load.vaddr + load.memsz
    }) {
        return Err(ENOEXEC);
    }
    Ok(image)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn header(kind: u16, phnum: u16) -> Vec<u8> {
        let mut bytes = vec![0u8; EHDR_LEN];
        bytes[..7].copy_from_slice(b"\x7fELF\x02\x01\x01");
        bytes[16..18].copy_from_slice(&kind.to_le_bytes());
        bytes[18..20].copy_from_slice(&EM_AARCH64.to_le_bytes());
        bytes[24..32].copy_from_slice(&0x1040u64.to_le_bytes());
        bytes[32..40].copy_from_slice(&64u64.to_le_bytes());
        bytes[54..56].copy_from_slice(&(PHDR_LEN as u16).to_le_bytes());
        bytes[56..58].copy_from_slice(&phnum.to_le_bytes());
        bytes
    }

    fn phdr(kind: u32, flags: u32, offset: u64, vaddr: u64, filesz: u64, memsz: u64) -> Vec<u8> {
        let mut bytes = vec![0u8; PHDR_LEN];
        bytes[0..4].copy_from_slice(&kind.to_le_bytes());
        bytes[4..8].copy_from_slice(&flags.to_le_bytes());
        bytes[8..16].copy_from_slice(&offset.to_le_bytes());
        bytes[16..24].copy_from_slice(&vaddr.to_le_bytes());
        bytes[32..40].copy_from_slice(&filesz.to_le_bytes());
        bytes[40..48].copy_from_slice(&memsz.to_le_bytes());
        bytes[48..56].copy_from_slice(&0x10000u64.to_le_bytes());
        bytes
    }

    fn image(phdrs: &[Vec<u8>]) -> Result<Image, i32> {
        let header = parse_header(&header(ET_DYN, phdrs.len() as u16))?;
        parse_phdrs(&header, &phdrs.concat(), 0x30000)
    }

    #[test]
    fn accepts_a_typical_dynamic_image() {
        let image = image(&[
            phdr(PT_LOAD, PF_R | PF_X, 0, 0, 0x2000, 0x2000),
            phdr(PT_LOAD, PF_R | PF_W, 0x1fd00, 0x2fd00, 0x300, 0x900),
            phdr(PT_INTERP, PF_R, 0x238, 0x238, 27, 27),
            phdr(PT_GNU_STACK, PF_R | PF_W, 0, 0, 0, 0),
        ])
        .unwrap();
        assert!(image.header.pie);
        assert_eq!(image.nloads, 2);
        assert_eq!((image.lo, image.hi, image.align), (0, 0x30600, 0x10000));
        assert_eq!(image.interp, Some((0x238, 27)));
        assert_eq!(image.phdr_vaddr, 64);
        assert!(!image.exec_stack);
    }

    #[test]
    fn rejects_foreign_or_malformed_files() {
        assert_eq!(parse_header(b"#!/bin/sh\n").unwrap_err(), ENOEXEC);
        let mut wrong_machine = header(ET_DYN, 1);
        wrong_machine[18] = 62;
        assert_eq!(parse_header(&wrong_machine).unwrap_err(), ENOEXEC);
        assert_eq!(parse_header(&header(1, 1)).unwrap_err(), ENOEXEC);
        assert_eq!(parse_header(&header(ET_DYN, 0)).unwrap_err(), ENOEXEC);
        assert_eq!(parse_header(&header(ET_DYN, 65)).unwrap_err(), ENOEXEC);
    }

    #[test]
    fn rejects_inconsistent_segments() {
        let text = phdr(PT_LOAD, PF_R | PF_X, 0, 0, 0x2000, 0x2000);
        // File contents beyond the end of the file.
        assert!(image(&[phdr(PT_LOAD, PF_R | PF_X, 0x2f000, 0, 0x2000, 0x2000)]).is_err());
        // More file bytes than memory.
        assert!(image(&[phdr(PT_LOAD, PF_R | PF_X, 0, 0, 0x2000, 0x1000)]).is_err());
        // Address and offset disagree within a page.
        assert!(image(&[text.clone(), phdr(PT_LOAD, PF_R, 0x2100, 0x12000, 0x100, 0x100)]).is_err());
        // Overlapping or unordered segments.
        assert!(image(&[text.clone(), phdr(PT_LOAD, PF_R, 0x1000, 0x1000, 0x100, 0x100)]).is_err());
        // Entry point outside executable memory.
        assert!(image(&[phdr(PT_LOAD, PF_R, 0, 0, 0x2000, 0x2000)]).is_err());
        // No loadable segment at all.
        assert!(image(&[phdr(PT_GNU_STACK, PF_R, 0, 0, 0, 0)]).is_err());
    }
}
