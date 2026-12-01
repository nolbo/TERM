# Userspace engine v2

An in-process replacement for the ptrace-based engine behind Userspace Linux:
guest system calls are routed by one seccomp filter and handled in the calling
thread, with no tracer and no helper process.

- Design: [`docs/USERSPACE_ENGINE_V2_DESIGN.md`](../../docs/USERSPACE_ENGINE_V2_DESIGN.md)
- Status, measurements and decisions: [`docs/USERSPACE_ENGINE_V2_IMPLEMENTATION.md`](../../docs/USERSPACE_ENGINE_V2_IMPLEMENTATION.md)

This is independent of `native/userspace-engine` and shares no code with it.
It is not wired into the product.

```sh
cargo test -p ue2-core     # pure logic
tests/run.sh               # build the engine and run the guest suite (ARM64 Linux host)
tests/bench.sh             # micro-benchmarks against the real kernel
```

`tests/run.sh` uses bubblewrap, when it can create a sandbox, to validate each
check against a real chroot before holding the engine to it.
