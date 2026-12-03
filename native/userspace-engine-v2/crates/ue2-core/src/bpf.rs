//! Builder for the one seccomp filter a session installs.
//!
//! Shape of the program:
//!
//! 1. foreign architecture: kill;
//! 2. a handful of very frequent, always-direct calls: allow;
//! 3. a binary search over the call number, ending in one leaf per run of
//!    numbers that are treated alike.
//!
//! A leaf for calls that are always direct returns "allow" having looked at
//! nothing but the architecture and the number. Kernels that cache such
//! decisions per call number (5.11 and later) then skip the program for
//! those calls entirely. Every other leaf first admits the engine itself,
//! recognised by the address of the gate, and only then routes the call.

use crate::abi::*;
use crate::syscalls::{Class, Cond, HOT, TABLE};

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
const JA: u16 = 0x05;
const JEQ: u16 = 0x15;
const JGT: u16 = 0x25;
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

/// Upper bound on the program length (the kernel accepts 4096).
pub const MAX_INSNS: usize = 2048;
const MAX_RANGES: usize = 512;

/// A run of call numbers starting at `first` that share one treatment.
#[derive(Clone, Copy, PartialEq)]
struct Range {
    first: u32,
    class: Class,
}

/// A finished filter program.
pub struct Program {
    insns: [Insn; MAX_INSNS],
    len: usize,
    vestibule_offset: u64,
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

    /// Allows the call when it was issued by the gate. Falls through with
    /// the accumulator clobbered otherwise.
    fn admit_engine(&mut self) {
        self.ld(OFF_IP_LO);
        self.push(JEQ, 0, 3, GATE_RETURN_PC as u32);
        self.ld(OFF_IP_HI);
        self.push(JEQ, 0, 1, (GATE_RETURN_PC >> 32) as u32);
        self.ret(RET_ALLOW);
    }

    /// Allows the one mapping a fresh image may request before its
    /// vestibule exists; falls through on any difference.
    fn admit_bootstrap(&mut self) {
        let signature: [(u32, u32); 8] = [
            (arg_lo(0), VESTIBULE_ADDR as u32),
            (arg_hi(0), (VESTIBULE_ADDR >> 32) as u32),
            (arg_lo(1), VESTIBULE_LEN as u32),
            (arg_lo(2), (PROT_READ | PROT_EXEC) as u32),
            (arg_lo(3), (MAP_PRIVATE | MAP_FIXED_NOREPLACE) as u32),
            (arg_lo(4), LOADER_FD as u32),
            (arg_lo(5), self.vestibule_offset as u32),
            (arg_hi(5), (self.vestibule_offset >> 32) as u32),
        ];
        for (index, (offset, value)) in signature.iter().enumerate() {
            let remaining = signature.len() - index - 1;
            self.ld(*offset);
            self.push(JEQ, 0, (2 * remaining + 1) as u8, *value);
        }
        self.ret(RET_ALLOW);
    }

    fn leaf(&mut self, class: Class) {
        match class {
            Class::Allow => return self.ret(RET_ALLOW),
            Class::Engine => {
                self.admit_engine();
                self.ret(RET_TRAP);
            }
            Class::Errno(errno) => {
                self.admit_engine();
                self.ret(RET_ERRNO | errno as u32);
            }
            Class::FdArg(arg) => {
                self.admit_engine();
                self.ld(arg_lo(arg as u32));
                self.push(JGE, 0, 2, FD_ISLAND_FIRST);
                self.push(JGT, 1, 0, FD_ISLAND_LAST);
                self.ret(RET_TRAP);
                self.ret(RET_ALLOW);
            }
            Class::Cond(Cond::MmapPlainAnonymous) => {
                self.admit_engine();
                self.admit_bootstrap();
                self.ld(arg_lo(2));
                self.push(JSET, 3, 0, PROT_EXEC as u32);
                self.ld(arg_lo(3));
                self.push(JSET, 1, 0, MAP_FIXED as u32);
                self.push(JSET, 1, 0, MAP_ANONYMOUS as u32);
                self.ret(RET_TRAP);
                self.ret(RET_ALLOW);
            }
            Class::Cond(Cond::CloneThread) => {
                let both = (CLONE_VM | CLONE_THREAD) as u32;
                self.admit_engine();
                self.ld(arg_lo(0));
                self.push(AND, 0, 0, both);
                self.push(JEQ, 1, 0, both);
                self.ret(RET_TRAP);
                self.ret(RET_ALLOW);
            }
            Class::Cond(Cond::SocketNotAudit) => {
                self.ld(arg_lo(0));
                self.push(JEQ, 0, 3, crate::syscalls::AF_NETLINK as u32);
                self.ld(arg_lo(2));
                self.push(JEQ, 0, 1, crate::syscalls::NETLINK_AUDIT as u32);
                self.ret(RET_ERRNO | crate::errno::EPROTONOSUPPORT as u32);
                self.ret(RET_ALLOW);
            }
            Class::Cond(Cond::SendtoConnected) => {
                self.admit_engine();
                self.ld(arg_lo(4));
                self.push(JEQ, 0, 2, 0);
                self.ld(arg_hi(4));
                self.push(JEQ, 1, 0, 0);
                self.ret(RET_TRAP);
                self.ret(RET_ALLOW);
            }
        }
    }

    /// Binary search over `ranges`, with the call number in the accumulator.
    fn search(&mut self, ranges: &[Range]) {
        if ranges.len() == 1 {
            return self.leaf(ranges[0].class);
        }
        let middle = ranges.len() / 2;
        // "Greater or equal" continues with the jump over the lower half;
        // "less" skips that jump. Conditional offsets are only eight bits,
        // the unconditional one is not.
        self.push(JGE, 0, 1, ranges[middle].first);
        let jump = self.len;
        self.push(JA, 0, 0, 0);
        self.search(&ranges[..middle]);
        self.insns[jump].k = (self.len - jump - 1) as u32;
        self.search(&ranges[middle..]);
    }
}

/// Splits the whole number space into runs with one treatment each.
/// Numbers missing from the table belong to the engine.
fn ranges(out: &mut [Range; MAX_RANGES]) -> usize {
    let mut len = 0;
    let mut add = |first: u32, class: Class| {
        // Calls whose leaf depends on the number alone can share a leaf.
        let mergeable = matches!(class, Class::Allow | Class::Engine | Class::Errno(_));
        if len > 0 && mergeable && out[len - 1].class == class {
            return;
        }
        out[len] = Range { first, class };
        len += 1;
    };
    let mut next = 0u32;
    for (number, class) in TABLE {
        if *number > next {
            add(next, Class::Engine);
        }
        add(*number, *class);
        next = number + 1;
    }
    add(next, Class::Engine);
    len
}

/// Builds the session filter.
///
/// `vestibule_offset` is the file offset of the vestibule inside the engine
/// executable; it is part of the bootstrap mapping signature.
pub fn build(vestibule_offset: u64) -> Program {
    let mut program = Program { insns: [Insn::default(); MAX_INSNS], len: 0, vestibule_offset };

    program.ld(OFF_ARCH);
    program.push(JEQ, 1, 0, AUDIT_ARCH_AARCH64);
    program.ret(RET_KILL_PROCESS);

    program.ld(OFF_NR);
    for number in HOT {
        program.push(JEQ, 0, 1, *number);
        program.ret(RET_ALLOW);
    }
    let mut table = [Range { first: 0, class: Class::Engine }; MAX_RANGES];
    let count = ranges(&mut table);
    program.search(&table[..count]);
    program
}

/// Longest path through `program`, in instructions.
#[cfg(test)]
fn longest_path(program: &[Insn]) -> usize {
    // Jumps only go forward, so one backward pass suffices.
    let mut depth = [0usize; MAX_INSNS];
    for index in (0..program.len()).rev() {
        let insn = program[index];
        let next = |offset: usize| depth.get(index + 1 + offset).copied().unwrap_or(0);
        depth[index] = 1 + match insn.code {
            RET => 0,
            JA => next(insn.k as usize),
            JEQ | JGT | JGE | JSET => next(insn.jt as usize).max(next(insn.jf as usize)),
            _ => next(0),
        };
    }
    depth[0]
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::syscalls::{class_of, decide, nr, Action};

    /// Minimal classic BPF evaluator for the instructions the builder
    /// emits. Also reports whether anything but the number and the
    /// architecture was read, which is what the kernel's cache tests.
    fn run(program: &[Insn], data: &[u8; 64]) -> (u32, bool) {
        let mut acc = 0u32;
        let mut pc = 0usize;
        let mut looked_further = false;
        loop {
            let insn = program[pc];
            pc += 1;
            match insn.code {
                LD_ABS => {
                    let at = insn.k as usize;
                    looked_further |= at >= 8;
                    acc = u32::from_le_bytes(data[at..at + 4].try_into().unwrap());
                }
                AND => acc &= insn.k,
                RET => return (insn.k, looked_further),
                JA => pc += insn.k as usize,
                JEQ | JGT | JGE | JSET => {
                    let taken = match insn.code {
                        JEQ => acc == insn.k,
                        JGT => acc > insn.k,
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

    fn action(value: u32) -> Action {
        match value {
            RET_ALLOW => Action::Allow,
            RET_TRAP => Action::Trap,
            RET_KILL_PROCESS => Action::Kill,
            value if value & 0xffff_0000 == RET_ERRNO => Action::Errno((value & 0xffff) as i32),
            value => panic!("unexpected return {value:#x}"),
        }
    }

    fn filter(program: &Program, number: u32, ip: u64, args: &[u64; 6]) -> Action {
        action(run(program.as_slice(), &data(AUDIT_ARCH_AARCH64, number, ip, args)).0)
    }

    const GUEST_PC: u64 = 0x5555_0000_1234;
    const OFFSET: u64 = 0x2_0000;

    #[test]
    fn every_jump_stays_inside_the_program() {
        let program = build(0);
        let insns = program.as_slice();
        assert!(insns.len() < MAX_INSNS, "{} instructions", insns.len());
        for (index, insn) in insns.iter().enumerate() {
            let targets: &[usize] = match insn.code {
                JA => &[insn.k as usize],
                JEQ | JGT | JGE | JSET => &[insn.jt as usize, insn.jf as usize],
                RET => &[],
                _ => &[0],
            };
            for target in targets {
                assert!(index + 1 + target < insns.len(), "instruction {index}");
            }
        }
    }

    #[test]
    fn no_call_runs_more_than_a_few_dozen_instructions() {
        let program = build(OFFSET);
        let longest = longest_path(program.as_slice());
        assert!(longest <= 64, "longest path is {longest} instructions");
    }

    #[test]
    fn foreign_architecture_is_killed() {
        let program = build(0);
        let bytes = data(0x4000_0028, nr::READ, GUEST_PC, &[0; 6]);
        assert_eq!(run(program.as_slice(), &bytes).0, RET_KILL_PROCESS);
    }

    #[test]
    fn the_gate_may_issue_anything() {
        let program = build(OFFSET);
        for number in [nr::OPENAT, nr::EXECVE, nr::IO_URING_SETUP, nr::MMAP, nr::CLOSE, 9999] {
            assert_eq!(filter(&program, number, GATE_RETURN_PC, &[u64::MAX; 6]), Action::Allow);
        }
        assert_eq!(filter(&program, nr::OPENAT, GATE_RETURN_PC + 4, &[0; 6]), Action::Trap);
        assert_eq!(filter(&program, nr::OPENAT, GATE_RETURN_PC | 1 << 40, &[0; 6]), Action::Trap);
    }

    #[test]
    fn only_the_exact_bootstrap_mapping_passes() {
        let program = build(OFFSET);
        let exact = [
            VESTIBULE_ADDR,
            VESTIBULE_LEN,
            PROT_READ | PROT_EXEC,
            MAP_PRIVATE | MAP_FIXED_NOREPLACE,
            LOADER_FD as u64,
            OFFSET,
        ];
        assert_eq!(filter(&program, nr::MMAP, GUEST_PC, &exact), Action::Allow);
        for index in 0..6 {
            let mut wrong = exact;
            wrong[index] ^= 0x1000;
            assert_eq!(filter(&program, nr::MMAP, GUEST_PC, &wrong), Action::Trap, "argument {index}");
        }
        let mut high_address = exact;
        high_address[0] |= 1 << 40;
        assert_eq!(filter(&program, nr::MMAP, GUEST_PC, &high_address), Action::Trap);
    }

    #[test]
    fn always_direct_calls_are_decided_by_number_alone() {
        let program = build(OFFSET);
        for (number, name, class) in crate::syscalls::NAMED {
            let (value, looked_further) = run(program.as_slice(), &data(AUDIT_ARCH_AARCH64, *number, GUEST_PC, &[0; 6]));
            if *class == Class::Allow {
                assert_eq!(value, RET_ALLOW, "{name}");
                assert!(!looked_further, "{name} is not cacheable by the kernel");
            }
        }
    }

    #[test]
    fn program_agrees_with_the_reference_decision() {
        let program = build(OFFSET);
        let samples: [u64; 14] = [
            crate::syscalls::AF_NETLINK,
            crate::syscalls::NETLINK_AUDIT,
            crate::syscalls::NETLINK_AUDIT | 1 << 32,
            0,
            1,
            3,
            (FD_ISLAND_FIRST - 1) as u64,
            FD_ISLAND_FIRST as u64,
            FD_ISLAND_LAST as u64,
            (FD_ISLAND_LAST + 1) as u64,
            u32::MAX as u64,
            u64::MAX,
            CLONE_VM | CLONE_THREAD,
            MAP_PRIVATE | MAP_ANONYMOUS,
        ];
        let numbers = (0..470).chain([1000, u32::MAX - 1, u32::MAX]);
        let mut compared = 0;
        for number in numbers {
            for a in samples {
                for b in samples {
                    for args in [[a, b, 0, 0, 0, 0], [b, 0, a, b, a, 0], [a, a, b, a, 0, b]] {
                        assert_eq!(filter(&program, number, GUEST_PC, &args), decide(number, &args), "nr {number} args {args:x?}");
                        compared += 1;
                    }
                }
            }
        }
        assert!(compared > 100_000);
        assert_eq!(class_of(nr::READ), Class::Allow);
    }
}
