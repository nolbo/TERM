//! The assembly the engine cannot do without.
//!
//! Exactly two `svc` instructions exist in the whole executable: the gate in
//! the vestibule, which every process maps at a fixed address and which the
//! session filter recognises by that address, and the pre-gate call used
//! before the vestibule exists. The test suite counts them.

use core::arch::global_asm;

global_asm!(
    r#"
    .section .text.ue2_start,"ax",%progbits
    .globl _start
    .hidden _start
    .hidden _DYNAMIC
    .hidden __ehdr_start
    .type _start,%function
_start:
    mov     x29, #0
    mov     x30, #0
    mov     x0, sp
    adrp    x1, _DYNAMIC
    add     x1, x1, :lo12:_DYNAMIC
    adrp    x2, __ehdr_start
    add     x2, x2, :lo12:__ehdr_start
    bl      ue2_entry
    brk     #1
    .size _start, . - _start

    // The vestibule. Position independent, mapped by every process at
    // VESTIBULE_ADDR straight from the executable file.
    //
    //   x8, x0-x5  system call
    //   x9         0 for an ordinary call;
    //              1 for a call a guest signal may interrupt (see signal.rs);
    //              otherwise, for a clone whose child starts on a prepared
    //              signal frame, the address of the engine's child hook.
    //              Such a child has no engine frames to return through: it
    //              runs the hook on its new stack, below the frame, and
    //              resumes the guest with rt_sigreturn.
    .section .ue2.vestibule,"ax",%progbits
    .balign 65536
    .globl ue2_vestibule
    .hidden ue2_vestibule
    .type ue2_vestibule,%function
ue2_vestibule:
    svc     #0
    cmp     x9, #1
    b.hi    1f
    ret
1:  cbnz    x0, 2f
    mov     x0, sp
    blr     x9
    mov     x8, #139
    mov     x9, #0
    b       ue2_vestibule
2:  ret
    .size ue2_vestibule, . - ue2_vestibule
    .balign 65536

    .section .text.ue2_sys,"ax",%progbits

    // isize ue2_gate_syscall(nr, a0, a1, a2, a3, a4, a5, child_hook)
    .globl ue2_gate_syscall
    .hidden ue2_gate_syscall
    .type ue2_gate_syscall,%function
ue2_gate_syscall:
    mov     x8, x0
    mov     x0, x1
    mov     x1, x2
    mov     x2, x3
    mov     x3, x4
    mov     x4, x5
    mov     x5, x6
    mov     x9, x7
    mov     x16, #0x3000000000
    br      x16
    .size ue2_gate_syscall, . - ue2_gate_syscall

    // isize ue2_pregate_syscall(nr, a0, a1, a2, a3, a4, a5)
    // Only for the calls a process makes before its vestibule is mapped.
    .globl ue2_pregate_syscall
    .hidden ue2_pregate_syscall
    .type ue2_pregate_syscall,%function
ue2_pregate_syscall:
    mov     x8, x0
    mov     x0, x1
    mov     x1, x2
    mov     x2, x3
    mov     x3, x4
    mov     x4, x5
    mov     x5, x6
    svc     #0
    ret
    .size ue2_pregate_syscall, . - ue2_pregate_syscall

    // SIGSYS handler. Runs on the stack the kernel chose (the guest stack or
    // its alternate stack) and moves to an engine stack at once. Every
    // asynchronous signal is blocked while it runs (see signal.rs).
    //
    // A signal handler may clobber every register, because rt_sigreturn
    // restores them all, so the callee-saved registers hold our state.
    .globl ue2_sigsys_entry
    .hidden ue2_sigsys_entry
    .type ue2_sigsys_entry,%function
ue2_sigsys_entry:
    mov     x19, sp
    mov     x20, x30
    mov     x21, x1
    mov     x22, x2
    bl      ue2_stack_acquire
    mov     x23, x0
    mov     sp, x0
    mov     x0, x21
    mov     x1, x22
    mov     x2, x23
    bl      ue2_sigsys_dispatch
    mov     sp, x19
    mov     x24, x0
    cmp     x24, #1
    b.eq    1f
    mov     x0, x23
    bl      ue2_stack_release
    cmp     x24, #2
    b.ne    1f
    mov     x0, x21
    mov     x1, x22
    bl      ue2_exec_tail
1:  mov     x30, x20
    ret
    .size ue2_sigsys_entry, . - ue2_sigsys_entry

    // The kernel action of every wrapped guest signal. It keeps the register
    // state the kernel delivered: the decision is made in Rust, then every
    // general register is put back and the guest handler is entered as if
    // the kernel had called it. Go, for one, keeps its goroutine pointer in
    // x28 and reads it in its handler.
    .globl ue2_signal_wrapper
    .hidden ue2_signal_wrapper
    .type ue2_signal_wrapper,%function
ue2_signal_wrapper:
    sub     sp, sp, #256
    stp     x0, x1, [sp, #0]
    stp     x2, x3, [sp, #16]
    stp     x4, x5, [sp, #32]
    stp     x6, x7, [sp, #48]
    stp     x8, x9, [sp, #64]
    stp     x10, x11, [sp, #80]
    stp     x12, x13, [sp, #96]
    stp     x14, x15, [sp, #112]
    stp     x16, x17, [sp, #128]
    stp     x18, x19, [sp, #144]
    stp     x20, x21, [sp, #160]
    stp     x22, x23, [sp, #176]
    stp     x24, x25, [sp, #192]
    stp     x26, x27, [sp, #208]
    stp     x28, x29, [sp, #224]
    str     x30, [sp, #240]
    bl      ue2_signal_decide
    mov     x16, x0
    ldp     x0, x1, [sp, #0]
    ldp     x2, x3, [sp, #16]
    ldp     x4, x5, [sp, #32]
    ldp     x6, x7, [sp, #48]
    ldp     x8, x9, [sp, #64]
    ldp     x10, x11, [sp, #80]
    ldp     x12, x13, [sp, #96]
    ldp     x14, x15, [sp, #112]
    ldr     x17, [sp, #136]
    ldp     x18, x19, [sp, #144]
    ldp     x20, x21, [sp, #160]
    ldp     x22, x23, [sp, #176]
    ldp     x24, x25, [sp, #192]
    ldp     x26, x27, [sp, #208]
    ldp     x28, x29, [sp, #224]
    ldr     x30, [sp, #240]
    add     sp, sp, #256
    cbz     x16, 1f
    br      x16
1:  ret
    .size ue2_signal_wrapper, . - ue2_signal_wrapper

    // void ue2_enter_guest(entry, sp) -- start a freshly loaded image with
    // the register state the kernel gives a new program.
    .globl ue2_enter_guest
    .hidden ue2_enter_guest
    .type ue2_enter_guest,%function
ue2_enter_guest:
    mov     sp, x1
    mov     x16, x0
    msr     fpcr, xzr
    msr     fpsr, xzr
    msr     nzcv, xzr
    mov     x0, #0
    mov     x1, #0
    mov     x2, #0
    mov     x3, #0
    mov     x4, #0
    mov     x5, #0
    mov     x6, #0
    mov     x7, #0
    mov     x8, #0
    mov     x9, #0
    mov     x10, #0
    mov     x11, #0
    mov     x12, #0
    mov     x13, #0
    mov     x14, #0
    mov     x15, #0
    mov     x17, #0
    mov     x18, #0
    mov     x19, #0
    mov     x20, #0
    mov     x21, #0
    mov     x22, #0
    mov     x23, #0
    mov     x24, #0
    mov     x25, #0
    mov     x26, #0
    mov     x27, #0
    mov     x28, #0
    mov     x29, #0
    mov     x30, #0
    br      x16
    .size ue2_enter_guest, . - ue2_enter_guest

    // Access to guest memory. A fault inside these routines is turned into
    // -EFAULT by the signal handler, which moves the program counter to
    // ue2_uaccess_fault; they are leaf functions, so x30 is still the
    // caller's return address there.
    .section .text.ue2_uaccess,"ax",%progbits
    .globl ue2_uaccess_start
    .hidden ue2_uaccess_start
ue2_uaccess_start:

    // isize ue2_copy_user(dst, src, len) -> 0 or -EFAULT
    .globl ue2_copy_user
    .hidden ue2_copy_user
    .type ue2_copy_user,%function
ue2_copy_user:
    cbz     x2, 2f
1:  ldrb    w3, [x1], #1
    strb    w3, [x0], #1
    subs    x2, x2, #1
    b.ne    1b
2:  mov     x0, #0
    ret
    .size ue2_copy_user, . - ue2_copy_user

    // isize ue2_strncpy_user(dst, src, max) -> length before the NUL,
    // max when there is none within max bytes, or -EFAULT
    .globl ue2_strncpy_user
    .hidden ue2_strncpy_user
    .type ue2_strncpy_user,%function
ue2_strncpy_user:
    mov     x4, #0
1:  cmp     x4, x2
    b.hs    2f
    ldrb    w3, [x1, x4]
    strb    w3, [x0, x4]
    cbz     w3, 2f
    add     x4, x4, #1
    b       1b
2:  mov     x0, x4
    ret
    .size ue2_strncpy_user, . - ue2_strncpy_user

    .globl ue2_uaccess_fault
    .hidden ue2_uaccess_fault
ue2_uaccess_fault:
    mov     x0, #-14
    ret

    // The memory routines the compiler expects from a C library.
    .section .text.ue2_mem,"ax",%progbits
    .globl memcpy
    .hidden memcpy
    .type memcpy,%function
memcpy:
    mov     x3, x0
    cmp     x2, #16
    b.lo    2f
1:  ldp     x4, x5, [x1], #16
    stp     x4, x5, [x3], #16
    sub     x2, x2, #16
    cmp     x2, #16
    b.hs    1b
2:  cbz     x2, 4f
3:  ldrb    w4, [x1], #1
    strb    w4, [x3], #1
    subs    x2, x2, #1
    b.ne    3b
4:  ret
    .size memcpy, . - memcpy

    .globl memmove
    .hidden memmove
    .type memmove,%function
memmove:
    sub     x3, x0, x1
    cmp     x3, x2
    b.hs    memcpy
    add     x3, x0, x2
    add     x1, x1, x2
    cbz     x2, 2f
1:  ldrb    w4, [x1, #-1]!
    strb    w4, [x3, #-1]!
    subs    x2, x2, #1
    b.ne    1b
2:  ret
    .size memmove, . - memmove

    .globl memset
    .hidden memset
    .type memset,%function
memset:
    mov     x3, x0
    and     x1, x1, #0xff
    orr     x1, x1, x1, lsl #8
    orr     x1, x1, x1, lsl #16
    orr     x1, x1, x1, lsl #32
    cmp     x2, #16
    b.lo    2f
1:  stp     x1, x1, [x3], #16
    sub     x2, x2, #16
    cmp     x2, #16
    b.hs    1b
2:  cbz     x2, 4f
3:  strb    w1, [x3], #1
    subs    x2, x2, #1
    b.ne    3b
4:  ret
    .size memset, . - memset

    .globl memcmp
    .hidden memcmp
    .globl bcmp
    .hidden bcmp
    .type memcmp,%function
    .type bcmp,%function
memcmp:
bcmp:
    cbz     x2, 2f
1:  ldrb    w3, [x0], #1
    ldrb    w4, [x1], #1
    subs    w3, w3, w4
    b.ne    3f
    subs    x2, x2, #1
    b.ne    1b
2:  mov     w0, #0
    ret
3:  mov     w0, w3
    ret
    .size memcmp, . - memcmp
    .size bcmp, . - bcmp
"#
);

extern "C" {
    pub fn ue2_gate_syscall(nr: usize, a0: usize, a1: usize, a2: usize, a3: usize, a4: usize, a5: usize, child_hook: usize) -> isize;
    pub fn ue2_pregate_syscall(nr: usize, a0: usize, a1: usize, a2: usize, a3: usize, a4: usize, a5: usize) -> isize;
    pub fn ue2_vestibule();
    pub fn ue2_sigsys_entry();
    pub fn ue2_signal_wrapper();
    pub fn ue2_enter_guest(entry: usize, sp: usize) -> !;
    pub fn ue2_copy_user(dst: *mut u8, src: *const u8, len: usize) -> isize;
    pub fn ue2_strncpy_user(dst: *mut u8, src: *const u8, max: usize) -> isize;
    pub static ue2_uaccess_start: u8;
    pub static ue2_uaccess_fault: u8;
}
