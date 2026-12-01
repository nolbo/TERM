/* A program with no C library: every system call is a bare `svc`. It reads
 * /etc/target through the guest name space and copies it to standard output. */
    .text
    .globl _start
_start:
    mov     x0, #-100               /* AT_FDCWD */
    adr     x1, path
    mov     x2, #0                  /* O_RDONLY */
    mov     x8, #56                 /* openat */
    svc     #0
    tbnz    x0, #63, fail
    mov     x19, x0
    sub     sp, sp, #64
    mov     x1, sp
    mov     x2, #64
    mov     x8, #63                 /* read */
    svc     #0
    tbnz    x0, #63, fail
    mov     x2, x0
    mov     x0, #1
    mov     x1, sp
    mov     x8, #64                 /* write */
    svc     #0
    mov     x0, x19
    mov     x8, #57                 /* close */
    svc     #0
    mov     x8, #174                /* getuid: answered by the engine */
    svc     #0
    mov     x8, #93                 /* exit(getuid()) */
    svc     #0
fail:
    mov     x0, #111
    mov     x8, #93
    svc     #0
path:
    .asciz  "/links/absolute"
