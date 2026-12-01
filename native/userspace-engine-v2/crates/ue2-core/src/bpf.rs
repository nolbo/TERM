//! Builder for the one seccomp filter a session installs.
//!
//! Shape of the program:
//!
//! 1. foreign architecture: kill;
//! 2. the call comes from the gate: allow (this is the engine itself);
//! 3. the exact vestibule mapping a fresh image performs first: allow;
//! 4. per-call routing from [`crate::syscalls::TABLE`], hot calls first;
//! 5. everything else: trap, which delivers SIGSYS to the engine.
//!
//! Blocks that inspect arguments always end in a return, so the accumulator
//! still holds the call number whenever a later test runs.

use crate::abi::*;
use crate::syscalls::{nr, Class, Cond, HOT, TABLE};

/// One classic BPF instruction (`struct sock_filter`).
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Insn {
    pub code: u16,
    pub jt: u8,
    pub jf: u8,
    pub k: u32,
}

pub const RET_KILL_PROCESS: u32 = 0x8000_0000;
pub const RET_TRAP: u32 = 0x0003_0000;
pub const RET_ERRNO: u32 = 0x0005_0000;
pub const RET_ALLOW: u32 = 0x7fff_0000;

const LD_ABS: u16 = 0x20;
const JEQ: u16 = 0x15;
const JGE: u16 = 0x35;
const JSET: u16 = 0x45;
const AND: u16 = 0x54;
const RET: u16 = 0x06;

// Offsets inside `struct seccomp_data` on a little-endian machine.
const OFF_NR: u32 = 0;
const OFF_ARCH: u32 = 4;
const OFF_IP_LO: u32 = 8;
const OFF_IP_HI: u32 = 12;
const fn arg_lo(index: u32) -> u32 {
    16 + 8 * index
}
const fn arg_hi(index: u32) -> u32 {
    20 + 8 * index
}

/// Upper bound on the program length; the table needs well under half.
pub const MAX_INSNS: usize = 1024;

/// A finished filter program.
pub struct Program {
    insns: [Insn; MAX_INSNS],
    len: usize,
}

impl Program {
    pub fn as_slice(&self) -> &[Insn] {
        &self.insns[..self.len]
    }

    fn push(&mut self, code: u16, jt: u8, jf: u8, k: u32) {
        self.insns[self.len] = Insn { code, jt, jf, k };
        self.len += 1;
    }

    fn ld(&mut self, offset: u32) {
        self.push(LD_ABS, 0, 0, offset);
    }

    fn ret(&mut self, value: u32) {
        self.push(RET, 0, 0, value);
    }

    /// `if nr == number { return value }`
    fn ret_if(&mut self, number: u32, value: u32) {
        self.push(JEQ, 0, 1, number);
        self.ret(value);
    }

    fn fd_below_base(&mut self, number: u32, arg: u32) {
        self.push(JEQ, 0, 4, number);
        self.ld(arg_lo(arg));
        self.push(JGE, 0, 1, FD_BASE);
        self.ret(RET_TRAP);
        self.ret(RET_ALLOW);
    }

    fn cond(&mut self, number: u32, cond: Cond) {
        match cond {
            Cond::MmapPlainAnonymous => {
                self.push(JEQ, 0, 7, number);
                self.ld(arg_lo(2));
                self.push(JSET, 3, 0, PROT_EXEC as u32);
                self.ld(arg_lo(3));
                self.push(JSET, 1, 0, MAP_FIXED as u32);
                self.push(JSET, 1, 0, MAP_ANONYMOUS as u32);
                self.ret(RET_TRAP);
                self.ret(RET_ALLOW);
            }
            Cond::CloneThread => {
                let both = (CLONE_VM | CLONE_THREAD) as u32;
                self.push(JEQ, 0, 5, number);
                self.ld(arg_lo(0));
                self.push(AND, 0, 0, both);
                self.push(JEQ, 1, 0, both);
                self.ret(RET_TRAP);
                self.ret(RET_ALLOW);
            }
            Cond::SendtoConnected => {
                self.push(JEQ, 0, 6, number);
                self.ld(arg_lo(4));
                self.push(JEQ, 0, 2, 0);
                self.ld(arg_hi(4));
                self.push(JEQ, 1, 0, 0);
                self.ret(RET_TRAP);
                self.ret(RET_ALLOW);
            }
        }
    }

    fn route(&mut self, number: u32, class: Class) {
        match class {
            Class::Allow => self.ret_if(number, RET_ALLOW),
            Class::Engine => self.ret_if(number, RET_TRAP),
            Class::Errno(errno) => self.ret_if(number, RET_ERRNO | errno as u32),
            Class::FdArg(arg) => self.fd_below_base(number, arg as u32),
            Class::Cond(cond) => self.cond(number, cond),
        }
    }
}

/// Builds the session filter.
///
/// `vestibule_offset` is the file offset of the vestibule inside the engine
/// executable; it is part of the bootstrap mapping signature.
pub fn build(vestibule_offset: u64) -> Program {
    let mut p = Program { insns: [Insn::default(); MAX_INSNS], len: 0 };

    p.ld(OFF_ARCH);
    p.push(JEQ, 1, 0, AUDIT_ARCH_AARCH64);
    p.ret(RET_KILL_PROCESS);

    p.ld(OFF_IP_LO);
    p.push(JEQ, 0, 3, GATE_RETURN_PC as u32);
    p.ld(OFF_IP_HI);
    p.push(JEQ, 0, 1, (GATE_RETURN_PC >> 32) as u32);
    p.ret(RET_ALLOW);

    // The bootstrap mapping. Each failed comparison jumps to the reload of
    // the call number that follows the block.
    let signature: [(u32, u32); 8] = [
        (arg_lo(0), VESTIBULE_ADDR as u32),
        (arg_hi(0), (VESTIBULE_ADDR >> 32) as u32),
        (arg_lo(1), VESTIBULE_LEN as u32),
        (arg_lo(2), (PROT_READ | PROT_EXEC) as u32),
        (arg_lo(3), (MAP_PRIVATE | MAP_FIXED_NOREPLACE) as u32),
        (arg_lo(4), LOADER_FD as u32),
        (arg_lo(5), vestibule_offset as u32),
        (arg_hi(5), (vestibule_offset >> 32) as u32),
    ];
    p.ld(OFF_NR);
    p.push(JEQ, 0, (2 * signature.len() + 1) as u8, nr::MMAP);
    for (index, (offset, value)) in signature.iter().enumerate() {
        let remaining = signature.len() - index - 1;
        p.ld(*offset);
        p.push(JEQ, 0, (2 * remaining + 1) as u8, *value);
    }
    p.ret(RET_ALLOW);
    p.ld(OFF_NR);

    for number in HOT {
        p.route(*number, crate::syscalls::class_of(*number));
    }
    for (number, _, class) in TABLE {
        // Engine calls fall through to the default; listing them would only
        // lengthen the path of every later test.
        if !HOT.contains(number) && *class != Class::Engine {
            p.route(*number, *class);
        }
    }
    p.ret(RET_TRAP);
    p
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::syscalls::{decide, Action};

    /// Minimal classic BPF evaluator for the instructions the builder emits.
    fn run(program: &[Insn], data: &[u8; 64]) -> u32 {
        let mut acc = 0u32;
        let mut pc = 0usize;
        loop {
            let insn = program[pc];
            pc += 1;
            match insn.code {
                LD_ABS => {
                    let at = insn.k as usize;
                    acc = u32::from_le_bytes(data[at..at + 4].try_into().unwrap());
                }
                AND => acc &= insn.k,
                RET => return insn.k,
                JEQ | JGE | JSET => {
                    let taken = match insn.code {
                        JEQ => acc == insn.k,
                        JGE => acc >= insn.k,
                        _ => acc & insn.k != 0,
                    };
                    pc += if taken { insn.jt } else { insn.jf } as usize;
                }
                other => panic!("unexpected opcode {other:#x}"),
            }
        }
    }

    fn data(arch: u32, number: u32, ip: u64, args: &[u64; 6]) -> [u8; 64] {
        let mut bytes = [0u8; 64];
        bytes[0..4].copy_from_slice(&number.to_le_bytes());
        bytes[4..8].copy_from_slice(&arch.to_le_bytes());
        bytes[8..16].copy_from_slice(&ip.to_le_bytes());
        for (index, arg) in args.iter().enumerate() {
            bytes[16 + 8 * index..24 + 8 * index].copy_from_slice(&arg.to_le_bytes());
        }
        bytes
    }

    fn filter(number: u32, ip: u64, args: &[u64; 6]) -> Action {
        let program = build(0x2_0000);
        match run(program.as_slice(), &data(AUDIT_ARCH_AARCH64, number, ip, args)) {
            RET_ALLOW => Action::Allow,
            RET_TRAP => Action::Trap,
            RET_KILL_PROCESS => Action::Kill,
            value if value & 0xffff_0000 == RET_ERRNO => Action::Errno((value & 0xffff) as i32),
            value => panic!("unexpected return {value:#x}"),
        }
    }

    const GUEST_PC: u64 = 0x5555_0000_1234;

    #[test]
    fn every_jump_stays_inside_the_program() {
        let program = build(0);
        let insns = program.as_slice();
        assert!(insns.len() < MAX_INSNS / 2, "{} instructions", insns.len());
        for (index, insn) in insns.iter().enumerate() {
            if matches!(insn.code, JEQ | JGE | JSET) {
                assert!(index + 1 + (insn.jt as usize) < insns.len());
                assert!(index + 1 + (insn.jf as usize) < insns.len());
            }
        }
        assert_eq!(insns.last().unwrap().code, RET);
    }

    #[test]
    fn foreign_architecture_is_killed() {
        let program = build(0);
        let bytes = data(0x4000_0028, nr::READ, GUEST_PC, &[0; 6]);
        assert_eq!(run(program.as_slice(), &bytes), RET_KILL_PROCESS);
    }

    #[test]
    fn the_gate_may_issue_anything() {
        for number in [nr::OPENAT, nr::EXECVE, nr::IO_URING_SETUP, 9999] {
            assert_eq!(filter(number, GATE_RETURN_PC, &[u64::MAX; 6]), Action::Allow);
        }
        assert_eq!(filter(nr::OPENAT, GATE_RETURN_PC + 4, &[0; 6]), Action::Trap);
        assert_eq!(filter(nr::OPENAT, GATE_RETURN_PC | 1 << 40, &[0; 6]), Action::Trap);
    }

    #[test]
    fn only_the_exact_bootstrap_mapping_passes() {
        let exact = [
            VESTIBULE_ADDR,
            VESTIBULE_LEN,
            PROT_READ | PROT_EXEC,
            MAP_PRIVATE | MAP_FIXED_NOREPLACE,
            LOADER_FD as u64,
            0x2_0000,
        ];
        assert_eq!(filter(nr::MMAP, GUEST_PC, &exact), Action::Allow);
        for index in 0..6 {
            let mut wrong = exact;
            wrong[index] ^= 0x1000;
            assert_eq!(filter(nr::MMAP, GUEST_PC, &wrong), Action::Trap, "argument {index}");
        }
        let mut high_address = exact;
        high_address[0] |= 1 << 40;
        assert_eq!(filter(nr::MMAP, GUEST_PC, &high_address), Action::Trap);
    }

    #[test]
    fn program_agrees_with_the_reference_decision() {
        let samples: [u64; 9] = [
            0,
            1,
            3,
            (FD_BASE - 1) as u64,
            FD_BASE as u64,
            u32::MAX as u64,
            u64::MAX,
            CLONE_VM | CLONE_THREAD,
            MAP_PRIVATE | MAP_ANONYMOUS,
        ];
        let numbers = TABLE.iter().map(|entry| entry.0).chain([244, 300, 423, 462, 1000]);
        let mut compared = 0;
        for number in numbers {
            for a in samples {
                for b in samples {
                    for args in [[a, b, 0, 0, 0, 0], [b, 0, a, b, a, 0], [a, a, b, a, 0, b]] {
                        assert_eq!(
                            filter(number, GUEST_PC, &args),
                            decide(number, &args),
                            "nr {number} args {args:x?}"
                        );
                        compared += 1;
                    }
                }
            }
        }
        assert!(compared > 50_000);
    }
}
