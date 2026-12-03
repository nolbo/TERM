# Userspace Linux 기반 엔진 v2 설계

작성일: 2026-12-01. 상태: **설계 기준, M1 구현 진행**. 워크트리 `work/userspace-engine-v2`.
실제 구현 범위·측정·설계 대비 변경은 [구현 현황](USERSPACE_ENGINE_V2_IMPLEMENTATION.md)을 따른다.

이 문서는 Userspace Linux(Rootless)의 실행 엔진을 자체 설계·구현하기 위한 독립
설계다. 제품의 현재 엔진(PRoot), 설치된 Environment, 기본 동작은 이 문서로 바뀌지
않는다. 사용자 지시(2026-12-01)에 따라 이 작업은 `work/userspace-engine`과 **별개로**
진행하며 나중에 두 워크트리의 품질과 결과를 비교한다. 그쪽의 코드와 `dev`의 기존
`native/userspace-engine` crate는 재사용하지 않고, 2026-10-28의
[기존 자체 엔진 설계](USERSPACE_ENGINE_DESIGN.md)와 그 워크트리는 수정하지 않는다.
설계상의 차이는 [§15](#15-기존-자체-엔진-설계와의-관계)에 적는다.

수치는 두 종류로 구분한다. **관찰**은 저장소에 기록된 측정이고, **예산**은 설계
추정에서 도출한 채택 조건이다. 예산은 달성된 성능이 아니다. 플랫폼 사실 중 실기기에서
확인하지 않은 것은 **가정**으로 표시하고 [§13 P0](#13-구현-단계와-중단-조건)에서 먼저 검증한다.

## 1. 목표와 범위

| 목표 | 판정 기준 |
| --- | --- |
| 적은 CPU | 변환 목적의 외부 프로세스·스레드·polling 0. 엔진이 개입하지 않는 syscall은 커널 직행 |
| 적은 메모리 | 게스트 프로세스당 엔진 private dirty 예산 128 KiB(4 KiB page) / 320 KiB(16 KiB page). 상주 helper 0 |
| 더 빠른 속도 | 경로·exec·fork 중심 작업에서 가속 PRoot 대비 자릿수 단위 단축([§12](#12-성능-예산과-측정)) |
| 동급 이상의 호환성 | 같은 기기·배포판·입력에서 현재 PRoot가 성공하는 동작의 회귀 0건 + 재현된 PRoot 실패의 해결 사례 |

범위는 기존 Userspace Linux 안의 엔진 교체다. 네 번째 런타임을 만들지 않는다.
ARM64, minSdk 31 / targetSdk 35, Debian·Ubuntu·Arch Linux ARM의 glibc 동적·정적 ELF,
정적 PIE, raw syscall을 쓰는 Go/Rust 프로그램을 1차 대상으로 한다. root·ADB·Shizuku·
커널 모듈·플랫폼 서명·target SDK 하향을 요구하지 않는다. 실제 root 권한, 실제
mount/namespace/cgroup, systemd 부팅, 다른 ISA 실행은 목표가 아니다.

엔진은 보안 sandbox가 아니다. 게스트와 엔진은 같은 주소 공간·같은 Android UID에
있고, 경계는 기존 Android sandbox(UID, SELinux, zygote seccomp)다. 엔진은 상속된
정책을 완화하지 않으며 완화할 수도 없다.

## 2. 관찰된 현재 상태와 제약

### 2.1 제품의 현재 엔진

`RootlessSessionController`는 APK의 PRoot를 `-0 -r <rootfs>`, `/dev`·`/proc`·`/sys`,
`/dev/shm`, `/root`(home), 공유 폴더, `/etc/resolv.conf`, `/sdcard`, USB client 파일
bind와 함께 실행한다. 호스트 hardlink가 안 되는 저장소에서는 `--link2symlink`를 쓰고
설치 명령은 `--kill-on-exit`를 쓴다. SysV IPC 확장과 kernel release 위장은 쓰지 않는다.
이 목록이 v2의 **동등성 기준 표면**이다. 저장 형식은 `RootlessStorageFormat`의
`NATIVE` / `EMULATED` / `LEGACY_EMULATED` 세 가지다.

관찰([ROOTLESS_PERFORMANCE.md](ROOTLESS_PERFORMANCE.md), 2026-09-14, redroid API 35,
가속 PRoot, 중앙값): stat 3,000회 154.6 ms(**약 52 µs/회**), open+close 3,000회
368.9 ms(**약 123 µs/쌍**), `/bin/true` 100회 143.0 ms(**약 1.43 ms/회**). 이 환경은
SELinux unconfined·seccomp 0이므로 실제 휴대폰 수치가 아니며 상대 비교의 출발점으로만 쓴다.

PRoot 구조의 비용은 세 가지다. (1) 변환 대상 syscall마다 게스트가 멈추고 tracer가
깨어나는 왕복, (2) tracer가 원격 메모리를 읽고 쓰는 비용, (3) **단일 tracer 이벤트
루프**가 모든 게스트 프로세스·스레드의 syscall을 직렬화하는 구조. (3)은 `make -j`,
패키지 설치, 병렬 테스트처럼 프로세스가 많은 작업에서 코어 수와 무관한 병목이 된다.

### 2.2 플랫폼 제약

| 제약 | 상태 | 설계 영향 |
| --- | --- | --- |
| app-data 파일의 직접 `execve` 금지(target API 29+) | 확인(문서·현 제품) | guest exec는 APK 소유 loader의 실제 exec로 구현 |
| app-data 파일의 `mmap(PROT_EXEC)` 허용 | 확인(현 PRoot loader가 의존) | rootfs ELF와 엔진 캐시 파일을 파일 기반 실행 매핑으로 사용 |
| 수정한 파일 기반 private mapping의 실행 전환(`execmod`) | **가정: 거부** | 메모리 내 코드 수정 대신 미리 만든 캐시 파일을 매핑([§5](#5-코드-연결patch과-캐시)) |
| 익명 실행 메모리(`execmem`) 허용 | 가정: 허용 | 설계가 의존하지 않음. JIT 게스트만 사용 |
| untrusted app의 호스트 hardlink 거부 | 기기별(현 제품이 probe) | hardlink 에뮬레이션을 기본 조건으로 설계 |
| zygote 상속 seccomp 필터의 차단 동작 | **가정: `RET_TRAP`** | 차단 syscall도 엔진 SIGSYS 경로에서 에뮬레이션 가능. `KILL`이면 해당 syscall은 연결된 지점에서만 지원 |
| seccomp 필터는 exec로 제거되지 않고 중첩 시 누적 | 확인(Linux 계약) | 필터는 세션당 **한 번만** 설치. exec 뒤에도 유효하도록 고정 주소 gate 사용 |
| 차단된 SIGSYS에 대한 seccomp TRAP은 프로세스를 종료 | 확인(Linux `force_sig`) | 게스트가 SIGSYS를 block하지 못하게 mask를 중개([§7](#7-시그널)) |
| app-data 파일시스템의 `user.*` xattr | **가정: 지원**(f2fs/ext4) | 소유권·mode·link 메타데이터 저장소. 미지원이면 [§9.4](#94-xattr를-쓸-수-없는-경우) |
| `openat2`, `close_range`, `faccessat2`, `clone3` | 커널·필터별 | 선택 가속으로만 사용. 필수 경로는 커널 4.14 수준 기능으로 구성 |
| 16 KiB page 기기 | 미검증 | 캐시·overlay 단위는 host page. 배포판 ARM64 ELF의 64 KiB 정렬에 의존 |

### 2.3 이전 자체 엔진 시도에서 관찰된 것

`work/userspace-engine` 워크트리의 구현 현황과 결과 파일에 기록된 값이다. 측정 환경은
aarch64 Linux 호스트와 redroid이며 enforcing 실기기 결과는 없다.

| 관찰 | 값 | v2에 주는 의미 |
| --- | --- | --- |
| 진입 비용(getpid 10,000회, 단일 표본) | 호스트 native 203 ns / SIGSYS TRAP 2,041 ns, redroid 339 ns / 1,828 ns | T 경로는 호출당 약 2 µs. PRoot의 약 52 µs보다 한 자릿수 이상 작다 |
| 게스트 코드 연결 | 구현되지 않음. 모든 게스트 호출이 TRAP | 진입 비용만으로는 결과가 설명되지 않는다 |
| trap당 host syscall | Python 실행에서 진입 928,655회에 host gate 905,931회(SIGSYS 약 2만 회). 경로 stat 32회에 host 호출 1,608회, 읽기 전용 open 32회에 4,584회 | **병목은 진입이 아니라 호출 하나가 유발하는 host syscall 수**다 |
| 대표 작업 | Arch git/rg 10,000 파일에서 PRoot 18.8초 대 120.3초(6.39배 느림). Python 24-child에서 PRoot보다 1.15~1.91배 느림 | 진입 방식이 좋아도 경로·메타데이터 검증 비용이 크면 PRoot에 진다 |
| 메타데이터 저장 | journal + namespace 변경마다 barrier. 실제 APT 한 번이 64 MiB journal을 채움 | 변경 경로에 엔진이 추가하는 동기화·기록이 없어야 한다 |
| 메모리(동시 spawn의 sampled PSS) | PRoot 2,958 KiB 대 5,444 KiB | 프로세스별 색인·replay 상태를 두지 않는다 |

따라서 v2는 진입 계층과 별도로 **엔진 계층 호출당 host syscall 수를 1급 계약**으로
둔다([§12](#12-성능-예산과-측정)). 이 값은 시간 측정 없이 계수만으로 결정적으로 검사할
수 있어 회귀 시험의 기준이 된다.

## 3. 핵심 설계 결정

엔진의 원칙은 **커널을 다시 만들지 않는다**는 것이다. 프로세스·스레드·FD·cwd·umask·
시그널 전달·메모리·파일 데이터는 Android 커널의 객체를 그대로 진실로 삼는다. 엔진은
게스트가 보는 것과 커널이 가진 것이 **다른 지점만** 가상화한다. 그 지점은 네 가지다:
경로 이름공간, 신원·소유권 메타데이터, exec, 소수의 정보 표면(`/proc/self/*` 일부 등).

| # | 결정 | 근거 |
| --- | --- | --- |
| D1 | ptrace·USER_NOTIF·상주 broker 없이 **호출한 스레드 안에서** 처리 | 정지·재개 왕복과 단일 tracer 직렬화 제거 |
| D2 | 진입 3계층: **K**(커널 직행) / **P**(연결된 지점, 신호 없음) / **T**(SIGSYS 포괄) | 대부분의 호출은 비용 0, 변환 호출은 수십 ns, 나머지도 누락 없이 포괄 |
| D3 | 세션당 seccomp 필터 1개: "gate PC에서 온 호출은 허용, 그 외는 번호·인자로 직행 또는 TRAP" | 정적 ELF·Go·JIT·inline asm까지 libc 무관하게 포괄 |
| D4 | **고정 주소 현관(vestibule) 2페이지 + ASLR되는 static-PIE 엔진 본체** | exec를 넘어 필터가 유효. 고정 영역 최소화 |
| D5 | 코드 연결은 메모리 수정이 아니라 **내용 주소 캐시 파일의 overlay 매핑** | `execmod` 불필요, page cache 공유로 프로세스당 private dirty 0 |
| D6 | **스레드별 엔진 상태 없음.** 호출 단위 context를 lock-free pool에서 빌림 | TLS·레지스터 탈취 불필요. 스레드 생성은 커널 직행 |
| D7 | FD 번호는 커널 그대로. 엔진 내부 FD는 **낮은 번호의 작은 섬**(960~1023) | read/write/epoll 직행, SCM_RIGHTS 무변환. 높은 번호는 fork마다 FD 테이블 복사 비용을 키움(실측) |
| D8 | 시그널은 커널이 전달. 엔진은 얇은 wrapper로 **엔진 내부 구간만** 지연·되감기 | frame·altstack·restart 의미를 커널에 맡김 |
| D9 | 경로는 **낙관적 NOFOLLOW + 디렉터리 FD 캐시 + 공유 세대 카운터** | warm 경로에서 추가 syscall 0, 커널 path walk는 오히려 짧아짐 |
| D10 | 메타데이터는 **inode에 붙는 sparse xattr**, 기본값인 파일은 표식 없음 | journal·공유 DB·전역 락 없음. rename/hardlink에 자동 추종 |
| D11 | exec는 APK loader의 실제 `execve` + 봉인된 handoff FD, 커널이 만든 stack 재사용 | PID·thread 정리·CLOEXEC·cmdline·stack 성장을 커널 의미로 보존 |
| D12 | 엔진은 `no_std` Rust + 최소 asm, FP/SIMD 미사용 빌드, syscall 명령은 gate 한 곳 | 진입 시 vector 레지스터 저장 불필요, 필터 계약 단순화 |

## 4. 구조와 syscall 진입

```text
Runtime service / Environment owner / PTY (기존)
  └─ APK launcher ──(필터 1회 설치, self-exec)──▶ loader(static-PIE, ASLR)
        guest 프로세스 주소 공간
        ├─ 고정 vestibule: [RX] gate(svc 1개) + 연결 진입부   [RW] 엔진 base·pool head
        ├─ 엔진 본체(공유 text, 소량 private data)
        ├─ guest ELF / ld.so / DSO (원본 파일 매핑 + 캐시 overlay + stub island)
        └─ 커널이 만든 stack(guest argv/envp 그대로), 커널 brk heap

guest syscall ─┬─ K: seccomp ALLOW ───────────────────────────▶ 커널
               ├─ P: 연결 지점 b → stub → 엔진 dispatcher ─ gate ─▶ 커널
               └─ T: seccomp TRAP → SIGSYS handler → dispatcher ─ gate ─▶ 커널
```

P와 T는 같은 dispatcher와 같은 syscall 의미 구현을 호출한다. 차이는 진입 비용뿐이다.

### 4.1 필터 계약

필터는 launcher가 한 번 설치하고 이후 모든 fork/exec가 상속한다. 내용은 세션 동안
불변이므로 `{gate 주소, FD 섬 범위, 분류 표 버전}`이 세션 ABI가 된다.

```text
if arch != AARCH64                          → KILL_PROCESS
if nr ∈ 소수의 고빈도 항상-직행 호출          → ALLOW
nr에 대한 이진 탐색 → 같은 처리를 받는 번호 구간마다 leaf 하나
  항상 직행 leaf                             → ALLOW        # arch와 nr만 읽음
  그 외 leaf: instruction_pointer == GATE    → ALLOW        # 엔진 자신
              (mmap) bootstrap 서명 일치      → ALLOW        # exec 직후 1회
              인자 조건 판정                  → ALLOW / TRAP / ERRNO
```

번호만으로 결정되는 leaf는 architecture와 번호 외에는 읽지 않는다. 커널 5.11 이후는
이런 판정을 번호별 bitmap으로 캐시하므로 항상-직행 호출은 필터를 실행하지 않는다.
gate 주소 검사를 맨 앞에 두면 모든 호출이 캐시 대상에서 빠지므로 **직행이 아닌 leaf
안에서만** 검사한다. 어떤 호출도 수십 명령 이상을 실행하지 않도록 탐색 깊이를 시험으로
제한한다.

상속된 Android 필터는 별도로 평가되고 더 제한적인 결과가 우선한다. v2 필터는 그 결과를
덮지 않는다. bootstrap 서명은 `addr==VESTIBULE`, `len`, `prot==R|X`,
`flags==MAP_PRIVATE|MAP_FIXED_NOREPLACE`, `fd==LOADER_FD`, 파일 offset이 모두 일치할
때만 허용한다. loader는 exec 직후 이 mmap 하나만 자기 text에서 호출하고 나머지는 전부
gate로 보낸다. 엔진 실행 파일 전체에 `svc` 명령은 gate와 이 pre-gate 두 개뿐이며
시험이 개수를 검사한다.

### 4.2 syscall 분류

| 계층 | 조건 | 대표 syscall |
| --- | --- | --- |
| K 항상 | 엔진 상태와 무관, 의미 동일 | futex, clock_*, nanosleep, sched_*, getpid/gettid, getrandom, brk, madvise, munmap, wait4/waitid, kill/tgkill, pipe2, socket, epoll_*, eventfd2, timerfd_*, sigaltstack, rt_sigsuspend, rt_sigtimedwait, rt_sigreturn, exit, exit_group, setsid/setpgid, rseq |
| K 항상(FD) | 번호만으로 직행 | read/write 계열, pread/pwrite, lseek, fsync, ftruncate, fallocate, flock, getdents64, sendfile/splice, recvmsg/recvfrom, shutdown, getsockopt/setsockopt, epoll_ctl, dup, mprotect |
| K 섬 밖 | 해당 인자의 FD가 엔진 섬 밖 | close, fcntl, ioctl, dup3(새 번호) |
| K 인자 | BPF로 판정 가능 | `mmap`: 익명 ∧ ¬MAP_FIXED ∧ ¬PROT_EXEC · `clone`: CLONE_VM∧CLONE_THREAD · `sendto`: 주소 NULL |
| 엔진(P/T) 경로 | 경로 인자 | openat, newfstatat/statx, readlinkat, faccessat, unlinkat, renameat*, mkdirat, mknodat, symlinkat, linkat, chdir, chroot, utimensat, truncate, *xattr, statfs, inotify_add_watch |
| 엔진 신원·메타 | 가상 상태 | fstat, fchmod*, fchown*, get/set*id, getgroups/setgroups, capget/capset, umask, getcwd, uname, prlimit64(NOFILE) |
| 엔진 수명 | 프로세스 전이 | execve/execveat, fork형 clone, vfork형 clone, clone3, rt_sigaction, rt_sigprocmask, 실행·파일·고정 주소 mmap, close_range, chdir/fchdir |
| 엔진 주소 | 포인터 안의 경로 | bind, connect, 주소 있는 sendto/sendmsg, getsockname/getpeername, 주소 받는 accept4 |
| 정책 | 지원 불가 또는 미정의 | seccomp/prctl(SECCOMP)([§10](#10-가상화-표면과-알려진-차이)), ptrace(통과), mount 계열, io_uring_*(ENOSYS), 알 수 없는 번호(ENOSYS + 계수) |

분류 표는 syscall별 명세(입력 포인터, 상태 소유자, 부작용, 재시작, fork/exec 영향,
Android 제약, 테스트)에서 생성한다. 새 번호를 무조건 직행시키지 않고, 지원 가능한
호출을 일괄 ENOSYS로 처리하는 것을 호환성 완료로 세지 않는다.

`fstat`이 K가 아닌 이유는 가상 소유권·mode 때문이다([§9.2](#92-신원과-메타데이터)).
연결된 libc 지점에서는 실제 fstat 한 번에 수십 ns가 더해질 뿐이다.

읽기·쓰기 계열을 FD 값과 무관하게 직행시키는 것은 엔진에 가상 FD가 없기 때문이다.
게스트가 엔진 FD를 읽어도 해가 없고(설정은 봉인된 memfd), 보호가 필요한 것은 엔진
FD를 **닫거나 덮어쓰거나 close-on-exec로 바꾸는** 호출뿐이다. `mprotect`는 JIT가
자주 호출하고 엔진이 할 일이 없으므로 직행이다.

### 4.3 엔진 FD 섬

엔진 내부 FD(엔진 실행 파일, 설정, handoff, exe slot, 공유 page, 디렉터리 캐시)는
960~1023의 고정 번호에 둔다. 번호가 낮은 이유는 측정 결과다. 커널은 프로세스의 FD
테이블을 **열려 있는 가장 높은 번호**에 맞춰 잡고 fork마다 전체를 복사한다. 엔진 FD를
번호 공간 최상단(31744 이상)에 두었을 때 fork와 vfork가 각각 약 100 µs 느려졌고,
1024 미만으로 옮기자 사라졌다([구현 현황](USERSPACE_ENGINE_V2_IMPLEMENTATION.md)).

- 섬의 쓰지 않는 칸도 placeholder로 열어 둔다. 커널이 섬의 번호를 게스트에 내주지
  않으므로 게스트 FD는 섬을 건너뛰어 흐른다(959 다음은 1024).
- 게스트가 섬의 번호를 명시적으로 요구하는 `close`/`dup3`/`fcntl`/`ioctl`만 TRAP으로
  들어와 EBADF를 받는다. 섬 밖의 FD는 값이 아무리 커도 직행이다.
- `close_range`는 섬을 피해 나눠 실행한다. `/proc/self/fd` 목록에는 섬이 보인다(알려진 차이).
- 실제 `RLIMIT_NOFILE`은 섬 끝보다 낮아지면 다음 exec가 FD를 놓을 수 없다. 게스트가
  더 낮은 한도를 설정하면 값을 기억해 되돌려 보여 주되 실제 한도는 섬 끝 이상으로
  둔다. 이 경우 한도는 강제되지 않는다(알려진 차이).

## 5. 코드 연결(patch)과 캐시

K에 속하지 않는 호출을 SIGSYS 없이 처리하려면 `svc #0`을 엔진으로 가는 분기로
바꿔야 한다. ARM64는 명령 길이가 고정이라 `svc`(4바이트)를 `b stub`(±128 MiB)으로
1:1 치환할 수 있다.

**연결 대상의 검증.** 실행 구간의 4바이트 정렬 위치에서 `svc #0` 인코딩을 찾고,
같은 직선 구간 안에서 바로 앞의 `mov w8/x8, #imm`으로 syscall 번호를 정적으로 확정할
수 있는 지점만 후보로 삼는다. 번호가 K 항상 집합이면 **연결하지 않는다**(원본 그대로
커널 직행). 번호가 엔진 계층이면 연결한다. 번호를 확정할 수 없는 지점(Go의 범용
`Syscall6`, libc `syscall()` 등)은 1차로 연결하지 않고 K/T에 맡긴다. 데이터가 우연히
같은 비트열일 가능성은 선행 명령 조건으로 사실상 제거하고, 증명할 수 없으면 T에 남긴다.

**stub.** 지점마다 island 안의 고정 길이 stub을 둔다. stub은 게스트 stack에
`x16/x17`을 저장하고 고정 주소의 vestibule 진입부로 간접 분기한다. 진입부는 context를
빌려 엔진 stack으로 전환한 뒤 dispatcher를 호출하고, 결과를 `x0`에 넣고 원래
레지스터를 복구해 `b site+4`로 돌아간다. `bl`/`ret`을 쓰지 않으므로 `x30`과 PAC,
BTI landing 요구에 영향이 없다. 게스트 stack 사용은 **48바이트 이하**로 고정한다.
이 전제(SP가 유효하고 아래 48바이트를 쓸 수 있음)가 성립한다고 볼 수 없는 바이너리
부류는 연결하지 않는다. Go 정적 바이너리는 1차에서 이 부류로 둔다.

**캐시 파일.** 연결 결과는 Environment의 엔진 캐시 디렉터리에 파일로 저장한다.
키는 `{device, inode, size, mtime, ctime, 엔진 patch ABI, host page 크기, vestibule 주소}`이고,
내용은 연결된 지점이 있는 page들의 수정본과 stub island다. 로딩 시 원본 ELF를 평소처럼
매핑한 뒤 해당 page만 캐시 파일에서 `MAP_FIXED`로 덮는다. island는 image 바로 아래의
고정 상대 위치에 둔다. 따라서 수정 page와 island는 모두 **위치 독립적이고 파일 기반**이며
같은 ELF를 쓰는 모든 프로세스가 page cache로 공유한다. 디스크의 배포판 ELF는 바꾸지 않는다.

- 메인 ELF와 `PT_INTERP`는 loader가 직접 매핑한다. `ld.so`가 매핑하는 DSO는 파일
  mmap이 엔진 계층이므로 같은 방식으로 overlay한다. `ld.so`의 첫 예약 mmap을 island
  길이만큼 넓혀 고정 상대 위치를 확보한다.
- 캐시 miss는 첫 실행 때 한 번 스캔·기록한다. 캐시 기록 실패, 분기 범위 초과,
  island 확보 실패는 **연결하지 않음**으로 수렴하며 실행은 K/T로 계속된다.
- 캐시는 크기 한도와 LRU 회수를 둔다. 손상·불일치 헤더는 무시하고 재생성한다.
- 익명 JIT 코드와 실행 중 코드 변경은 연결하지 않는다. 거기서 나온 raw syscall은
  K 또는 T로 처리된다.

## 6. 엔진 실행 모델

엔진에는 스레드별 상태가 없다. 필요한 것은 호출이 지속되는 동안의 stack과 저장 영역뿐이다.

- **호출 context.** 2^k 정렬 슬롯(context page + guard + stack)을 lock-free pool에서
  LL/SC로 꺼내고 반납한다. 엔진 stack 위의 어떤 SP에서도 정렬 마스크로 context를
  찾을 수 있으므로 signal handler에서도 TLS나 `gettid` 없이 현재 호출을 식별한다.
  LIFO 재사용이라 동시에 엔진 안에 있는 스레드 수만큼만 resident가 된다.
- **프로세스 상태.** 가상 자격 증명, 가상 root, shadow sigaction 표, image 등록부,
  디렉터리 캐시는 프로세스 전역이다. fork는 COW로 그대로 복제된다.
- **락 규칙.** hot path(open/stat/readlink/access)는 context와 읽기 위주 캐시만 쓴다.
  드문 경로(image 등록, 캐시 파일 생성, 표 갱신)는 owner tid를 가진 futex 락을 쓴다.
  엔진 구간에서는 비동기 시그널이 지연되므로([§7](#7-시그널)) 재진입 deadlock이 없다.
  fork형 clone은 엔진 계층이므로 fork 전후로 락을 정리하고 child에서 pool을 초기화한다.
- **신원이 필요한 드문 경우.** vfork형 child는 부모와 주소 공간을 공유하지만 자격
  증명·umask·시그널 표는 달라질 수 있다. 엔진은 vfork형 child가 살아 있는 동안에만
  `gettid`로 호출자를 식별해 child 전용 overlay를 쓴다. 평상시 hot path에는 이 비용이 없다.
- **스레드.** `CLONE_VM|CLONE_THREAD` clone은 K다. 스레드 생성·종료에 엔진 비용이 없다.
  `clone3`는 인자가 구조체라 엔진 계층이지만 연결된 libc 지점에서 수십 ns로 통과한다.
- **gate를 통한 clone.** child는 gate 안에서 새 SP로 깨어난다. dispatcher frame이 없는
  상태이므로 전용 asm 경로가 저장해 둔 게스트 레지스터를 복구해 지점 직후로 직접 간다.

엔진은 FP/SIMD를 쓰지 않는 target으로 빌드한다. 진입 시 범용 레지스터만 저장하면 되고
커널 syscall과 같은 "x0 외 전부 보존" 계약을 지킨다.

## 7. 시그널

게스트 handler·mask·altstack·`SA_RESTART`·큐잉은 커널이 수행한다. 엔진이 하는 일은
세 가지뿐이다.

1. **SIGSYS 보호.** `rt_sigprocmask`와 `rt_sigaction`의 `sa_mask`에서 SIGSYS를 제거한다.
   게스트가 SIGSYS handler를 등록하면 shadow 표에만 기록하고, seccomp에서 온 SIGSYS는
   엔진이, 그 외 출처의 SIGSYS는 게스트 handler가 받는다.
2. **얇은 wrapper.** 게스트가 handler를 등록하면 커널에는 같은 flag의 엔진 wrapper를
   등록한다. wrapper는 중단된 PC/SP가 게스트 코드이면 인자를 그대로 넘겨 게스트
   handler로 tail-call한다. frame은 커널이 게스트의 stack 또는 altstack에 만든 것을
   그대로 쓰고 `rt_sigreturn`은 K다.
3. **엔진 구간 처리.** 중단 지점이 엔진 안이면 context 상태에 따라 둘 중 하나를 한다.
   - *되감기:* blocking 가능한 마지막 host 호출에서 중단됐고 그 호출이 완료되지 않은
     경우(EINTR 또는 재시작 예정), ucontext를 게스트 지점의 상태로 되돌리고 context를
     반납한 뒤 게스트 handler를 호출한다. handler가 `siglongjmp`로 떠나도 엔진에
     남는 것이 없다. 재시작이면 게스트는 같은 지점을 다시 실행해 엔진에 새로 진입한다.
   - *지연:* 그 외에는 siginfo를 context에 기록하고 ucontext의 mask를 막아 복귀한다.
     dispatcher는 종료 직전에 결과를 게스트 레지스터에 확정하고, 기록된 시그널을
     `rt_tgsigqueueinfo`로 자신에게 다시 보낸 뒤 mask를 복원한다. 이때의 전달은
     되감기와 같은 경로로 게스트 지점 상태에서 일어난다.

SIGSEGV/SIGBUS는 게스트 등록 여부와 무관하게 엔진이 wrapper를 갖는다. 게스트 포인터를
읽는 엔진 함수 범위에서 난 fault는 fixup 표로 `EFAULT`를 반환하고, 그 밖의 fault는
게스트 handler로 넘기거나 기본 동작을 복원해 커널이 실제 종료 처리를 하게 한다.
`SA_RESETHAND`는 지연 전달과 충돌하므로 엔진이 에뮬레이션한다.

SIGSYS handler는 `SA_ONSTACK`으로 등록한다. 게스트가 altstack을 등록한 스레드(Go의
모든 M 포함)에서는 작은 stack 위의 raw syscall도 altstack에서 안전하게 처리된다.
altstack도 없고 stack도 작은 스레드가 연결되지 않은 raw syscall을 하면 일반 시그널과
같은 이유로 실패할 수 있다(알려진 한계, 진단 계수 제공).

**구현(I13, I19–I21):** trap 동안 비동기 시그널은 막는다. 엔진은 자기 stack에서 돌기 때문에,
열어 두면 커널이 중첩된 시그널 frame을 alternate stack 맨 위(즉 trap frame 자리)에 놓는다.
멈출 수 있는 호출만 guest mask로 창을 열고, 그동안 trap frame을 보관한다. 창에서 도착한
시그널은 wrapper가 다시 대기열에 넣고 호출을 EINTR로 끝내며, handler의 `SA_RESTART`에 따라
guest 명령에서 재시작한다. guest handler는 커널이 준 레지스터를 그대로 받는다. 자세한 내용은
구현 현황 §5를 따른다.

이 절은 설계에서 **가장 위험한 부분**이다. 검증용으로 "엔진 구간 전후에 실제
`rt_sigprocmask`로 전부 차단"하는 느리지만 단순한 기준 구현을 빌드 옵션으로 두고
두 구현의 결과를 교차 비교한다.

## 8. exec, loader, 프로세스 표면

게스트 `execve`는 엔진 계층이다. 엔진은 commit 전에 대상을 열고(가상 실행 권한,
shebang 재귀, `PT_INTERP` 존재, ELF 헤더) 실패하면 원래 프로그램에 errno를 돌려준다.
통과하면 봉인한 memfd에 handoff를 쓰고 **게스트 argv·envp 그대로** APK loader를
실제 `execve`한다. commit 이후의 실패는 커널 exec와 같이 프로세스 종료다.

- **handoff.** 예약 FD의 봉인 memfd. 엔진 build id, 자격 증명, 가상 root, cwd의
  게스트 경로, 이미 연 exe/interp FD 번호, `AT_EXECFN`, 가상 setuid 결과, 필터 설치
  여부를 담는다. 세션 불변 설정(bind 표, vestibule 주소, 캐시 위치)은 별도의 읽기 전용
  FD로 상속한다. 환경 변수로 전달하지 않으므로 게스트 env가 오염되지 않는다.
- **stack 재사용.** 커널이 만든 초기 stack에 이미 게스트 argv/envp가 있다. loader는
  auxv의 `AT_PHDR/PHNUM/PHENT/ENTRY/BASE/EXECFN/UID…/SECURE`만 제자리에서 고친다.
  `/proc/<pid>/cmdline`, `[stack]` 표시, stack 자동 성장, `RLIMIT_STACK`이 커널 의미 그대로다.
- **표시 이름.** loader가 `PR_SET_NAME`으로 comm을 게스트 실행 파일 이름으로 맞춘다.
- **`/proc/<pid>/exe`.** 각 프로세스는 예약 FD 한 칸에 게스트 실행 파일의 `O_PATH` FD를
  둔다. 자신의 `/proc/self/exe`는 직접, 다른 프로세스의 `exe`는 그 FD의 링크를 읽어
  게스트 경로로 답한다(`start-stop-daemon --exec` 등). 공유 메모리 등록부가 필요 없다.
- **heap.** `brk`는 K다. 커널이 loader 기준으로 잡은 brk 영역을 그대로 게스트 heap으로 쓴다.
- **매핑.** 구간은 원본 파일의 private mapping이다. 예약은 `PROT_NONE`으로 먼저 하고
  그 안에서만 `MAP_FIXED`를 쓰며, 쓰기와 실행을 동시에 주지 않는다.
- **vfork/posix_spawn.** 커널의 `CLONE_VM|CLONE_VFORK`를 그대로 쓴다. fork로 대체하지 않는다.
- **Bionic 바이너리.** `/system/bin/*`도 인터프리터가 `linker64`인 ELF일 뿐이므로 같은
  loader 경로로 실행한다.

최초 실행도 같은 경로다. launcher는 설정을 읽고 vestibule·handler·필터를 준비한 뒤
handoff와 함께 자기 자신을 exec한다. 로그인 셸의 cmdline이 처음부터 게스트 argv다.

## 9. 경로 이름공간

### 9.1 해석 규칙

게스트 root는 host의 rootfs 디렉터리다. 절대 symlink와 `..`가 root 밖으로 나가지
않도록 엔진이 구성 요소를 해석하되, **대부분의 호출에서 추가 syscall이 없도록** 한다.

- **낙관적 NOFOLLOW.** 마지막 구성 요소를 따라가야 하는 호출도 먼저 NOFOLLOW로
  시도한다. `openat(…|O_NOFOLLOW)`가 성공하거나 `fstatat(…, AT_SYMLINK_NOFOLLOW)`가
  symlink가 아님을 보이면 그 한 번으로 끝난다. symlink일 때만 `readlinkat` 뒤 엔진이
  대상을 게스트 규칙으로 해석해 재시도한다.
- **디렉터리 FD 캐시.** 게스트가 쓴 그대로의 디렉터리 경로 → `O_PATH` FD(섬의 캐시
  칸). 절대 경로는 마지막 `/` 앞부분을 키로 찾고 `*at(dirfd, name)`으로 호출한다.
  커널은 host의 긴 접두부(`/data/user/0/…/rootfs`) 대신 구성 요소 하나만 걷는다.
  miss는 기준 해석기로 디렉터리를 한 번 해석하고 `O_PATH|O_DIRECTORY|O_NOFOLLOW`로
  열어 캐시에 넣는다. 키가 link를 거치는 경로(`/bin` → `usr/bin`)여도 캐시되며
  "link 경유" 표시를 단다.
- **단일 이름 상대 경로.** cwd 기준의 `"name"`처럼 `/`와 `..`이 없는 이름은 그대로
  커널에 넘긴다. 단, 그 디렉터리 바로 아래에 bind가 있거나 procfs 안이면 안 되므로
  cwd의 성격(평범/특수)을 한 번 판정해 기억하고 `chdir`/`fchdir`/vfork 복귀 때
  버린다. 임의의 dirfd는 기억할 수 없어 `/proc/self/fd/N`을 한 번 읽어 판정한다
  (host 호출 2회). `fts`·`find`·`rm -r`의 주된 패턴이 걷기 없이 처리된다.
- **무효화.** Environment마다 공유 page 하나에 세 계수기를 둔다.
  - *디렉터리 rename:* 어떤 경로든 뜻이 바뀔 수 있으므로 모든 프로세스의 캐시를 비운다.
  - *symlink 삭제·교체:* "link 경유" 항목만 버린다.
  - *디렉터리 삭제:* 항목이 죽은 디렉터리를 쥐고 있을 수 있다. 죽은 디렉터리는 모든
    조회에 `ENOENT`를 주므로, 삭제 이후 살아 있음이 확인되지 않은 항목을 통한 호출이
    **`ENOENT`를 낼 때만** `fstat`으로 link 수를 확인한다. 죽었으면 항목을 버리고
    호출을 다시 수행한다. `rm -rf`나 mkdir/rmdir 반복이 캐시를 흔들지 않는다.

  파일 생성·일반 파일 unlink·symlink 생성은 기존 항목을 틀리게 만들 수 없으므로 아무
  계수기도 올리지 않는다. 공유 page가 손상돼도 결과는 불필요한 비움 또는 해당
  프로세스의 일시적 stale이며 다른 상태로 번지지 않는다.
- **symlink 결과 캐시.** 마지막 구성 요소가 link인 반복 조회(`/usr/bin/python3`,
  `lib*.so.N`)를 줄이는 작은 LRU. 아직 구현하지 않았으며 측정 후 결정한다.
- **bind.** 정규 게스트 경로 기준의 작은 정렬 표. 디렉터리 bind는 구성 요소 경계에서,
  파일 bind(`/etc/resolv.conf` 등)는 부모 항목의 표식이 있을 때만 검사한다. 외부에서
  바뀔 수 있는 공유 저장소 아래에는 긍정·부정 캐시를 두지 않는다.
- **역변환.** `getcwd`, `readlink(/proc/self/{cwd,exe,fd/N})`, socket 이름은 host
  접두부를 게스트 접두부로 되돌린다.
- **chroot.** 프로세스별 가상 root를 지원한다. fork/exec로 상속되고 캐시 이름공간을 분리한다.

`openat2(RESOLVE_IN_ROOT)`는 사용 가능한 기기에서 cold 해석을 줄이는 선택 가속으로만
검토한다. bind 경계 처리가 별도로 필요하므로 기본 설계는 의존하지 않는다.

### 9.2 신원과 메타데이터

가상 자격 증명(real/effective/saved/fs uid·gid, groups)은 프로세스 상태이며 fork·exec로
전달된다. set*id 계열은 엔진이 Linux 규칙대로 전이시킨다. 가상 setuid/setgid 비트가
있는 파일의 exec는 effective id를 바꾸고 `AT_SECURE`를 설정한다. 실제 Android UID나
권한은 바뀌지 않는다.

파일 메타데이터는 **기본값이면 아무것도 저장하지 않는다.**

- 기본값: 소유자가 Environment 기본(0:0)이고, 게스트 mode가 실제 mode로 그대로
  표현 가능(파일은 소유자 rw, 디렉터리는 소유자 rwx를 포함하고 setuid/setgid/sticky 없음).
  이때 실제 mode가 곧 게스트 mode다.
- 그 외: 실제 mode에 소유자 최소 권한을 더하고 **실제 sticky 비트를 표식**으로 세운 뒤
  `user.ue2.m` xattr에 `{종류, uid, gid, mode, rdev 또는 link id}`를 저장한다.
- stat 계열은 실제 stat 결과의 표식 비트만 본다. 표식이 없으면 추가 호출 없이 끝난다.
  표식이 있으면 xattr를 한 번 읽는다. 게스트의 xattr 호출에서는 `user.ue2.*`를 숨긴다.
  이전 시도가 쓰는 `user.ue.*` key와는 이름공간을 분리한다.
- 엔진은 게스트가 요청하지 않은 `fsync`/`sync`를 추가하지 않는다. 내구성은 게스트가
  요청한 만큼만 보장하고 xattr의 일관성은 파일시스템 journal에 맡긴다.
- 메타데이터가 inode에 있으므로 rename·hardlink·열린 FD에 자동으로 따라가고,
  원자성과 내구성은 파일시스템이 보장한다. 엔진 전역 락, journal, 공유 DB가 없다.
- 생성 시 표현 불가능한 mode(예: git object의 0444)는 생성 호출에 표식을 포함하고
  xattr 기록 한 번을 더한다. 이를 위해 `umask`는 엔진이 값을 추적한다.

비root 사용자가 주로 쓰는 트리에서 모든 파일이 "기본값 아님"이 되는 것을 막기 위해,
디렉터리 xattr에 **자식 기본 소유자**를 두는 확장을 2차로 둔다. 서로 다른 기본값을
가진 디렉터리 사이의 rename·link 때만 명시적 xattr로 구체화한다. 1차는 전역 기본 0:0이다.

장치 노드는 `mknod`를 메타데이터 stub으로 받고, 잘 알려진 장치(null, zero, full,
random, urandom, tty, ptmx)만 host 장치로 연다. 가상 uid에 대한 DAC 검사(비root가
0600 파일을 못 여는 동작)는 PRoot에 없는 기능이므로 동등성 달성 뒤 선택 기능으로 둔다.

### 9.3 hardlink

host `linkat`이 되는 저장소에서는 그대로 쓴다. 거부되는 저장소에서는 다음과 같이 한다.

- 볼륨(rootfs, home)마다 게스트에 보이지 않는 object 저장소를 형제 디렉터리로 둔다.
- 처음 link될 때 임시 stub을 object 위치에 만든 뒤 `renameat2(RENAME_EXCHANGE)`로
  원본과 맞바꾼다. 원본 inode가 object가 되고 원래 이름은 stub이 되는 전환이 원자적이다.
- stub은 **실제 mode에 권한이 없는 빈 일반 파일**(표식 + xattr의 link id)이다. 일반
  파일이므로 `d_type`이 맞고, 권한이 없으므로 낙관적 open이 `EACCES`로 실패해 추가 검사
  없이 느린 경로로 들어간다. 느린 경로는 object를 연다.
- link 수는 object의 xattr에 두고 object FD의 `flock`으로 갱신한다. 순서는 항상
  "증가 → 이름 생성", "이름 제거 → 감소 → 0이면 object 삭제"다. 중간에 죽으면 수가
  실제보다 **크게** 남으므로 데이터 손실 대신 회수 가능한 누수가 된다.
- `st_ino`는 object의 inode라 모든 이름에서 같다. 마지막 이름 삭제 뒤 열린 FD의 생존은
  커널이 보장한다. 볼륨을 넘는 link는 실제 Linux의 mount 경계처럼 `EXDEV`다.

**구현(I17):** 위의 xattr 방식 대신 stub의 크기(객체 번호)·mtime(slot)과 객체 디렉터리의
slot 하위 디렉터리 수(link 수)로 구현했다. stub mode는 `01000`이다. xattr와 host hardlink가
필요 없고, stub 판별은 이미 받은 stat의 mode로 하므로 일반 파일에 비용이 없다. link store는
guest 밖의 host 디렉터리이며 `--link-store`로 지정한다.

비용은 hardlink된 파일에만 든다. unlink와 덮어쓰는 rename은 대상이 stub인지 알기 위해
`fstatat` 한 번을 더한다.

### 9.4 xattr를 쓸 수 없는 경우

P0에서 `user.*` xattr나 일반 파일의 sticky 비트 설정이 불가능한 지원 대상 기기가
확인되면, 같은 논리 모델(표식 + inode별 레코드)을 볼륨별 inode 색인 파일로 구현하는
대체 저장소를 설계에 추가한다. 이 경우 공유 락과 crash 복구 규칙이 필요해지므로
별도 결정 기록을 남기고, 조용히 메타데이터를 버리는 방식으로 대체하지 않는다.

## 10. 가상화 표면과 알려진 차이

| 표면 | v2 동작 | PRoot 대비 |
| --- | --- | --- |
| `/proc/self/exe`, `cwd`, `root`, `fd/N` | 게스트 경로로 응답. open/exec도 전환 | 동등 이상(`/proc/<pid>/exe` 포함) |
| `/proc/self/maps`, `status`, `mountinfo` | 가공 없이 통과(host 경로·엔진 매핑 노출) | 동등. 가공은 후속 후보 |
| AF_UNIX 경로 | 역변환 가능한 host 경로. 108바이트를 넘으면 `/proc/self/fd/<dir>/name` | 긴 경로에서 개선 |
| 게스트 ptrace(gdb, strace) | 커널 ptrace 그대로. tracer는 SIGSYS와 gate 호출을 본다 | gdb는 가능, strace 출력은 host 관점. PRoot의 ptrace 에뮬레이션과 다름 |
| 게스트 seccomp 필터 | 목표: 실제 "전부 TRAP" 필터를 추가하고 게스트 cBPF를 엔진이 게스트 관점 인자로 해석. 그 전까지는 미지원 커널처럼 오류 반환 | 목표 달성 전에는 PRoot보다 좁음. 성공으로 위장하지 않음 |
| SIGSYS | handler 등록 가능, block 불가 | 차이(문서화) |
| 예약 FD, vestibule 주소 | 게스트가 쓸 수 없음. 고정 주소 mmap은 엔진이 충돌 검사 | 차이(문서화) |
| 스레드별 자격 증명 | 프로세스 단위로 통합 | glibc 사용 프로그램에는 무차이 |
| SysV IPC, io_uring, 실제 mount | 미지원(커널·정책 부재) | 현 제품 구성과 동등 |
| `uname` | 통과. 위장은 설정 시에만 | 동등 |

차이는 진단 Activity의 엔진 정보에 실제 계수(K/P/T 횟수, 연결 실패 사유, 미지원
syscall 번호, 지연 시그널 수)와 함께 노출한다.

## 11. 저장 형식, 기존 Environment, 제품 통합

**형식 호환.** v2의 symlink는 일반 host symlink이고 기본값 파일에는 표식이 없다.
따라서 `NATIVE` 형식의 기존 Environment는 **변환 없이 v2 내용으로 유효**하다. v2가
추가한 표식·xattr는 PRoot가 무시하므로(표시 mode만 달라짐) 같은 Environment를
PRoot로 다시 열 수 있다. `EMULATED`/`LEGACY_EMULATED` 형식은 PRoot의 link 표현을
담고 있으므로 v2가 직접 열지 않는다. 정지한 원본을 읽어 **새 Environment로 복사·변환**
하고 원본은 그대로 둔다. v2에 PRoot link 형식 reader를 넣는 방안은 채택하지 않는다.

엔진 종류와 저장 형식 버전은 Environment 메타데이터에 별도 필드로 기록하고, 살아 있는
Environment의 엔진을 바꾸지 않는다. 실행 실패 후 같은 명령을 PRoot나 AVF에서 몰래
재실행하지 않는다. 백업 형식은 표식·xattr·stub·object를 의미 단위(소유권, mode,
link 그룹)로 기록하는 새 레코드를 추가하고, 이를 모르는 reader는 명시적으로 거부한다.

**제품 연결 지점**은 기존 경계에 한정한다. 터미널 renderer와 세션 UI는 엔진 종류를 알 필요가 없다. 앱 UI는 그 기기의 기본 엔진이 아닌 엔진만 런타임 이름에 표시한다. 새 Environment의 기본 엔진은 page 크기로 정한다(4 KiB page 기기에서 ue2와 "Userspace Linux (PRoot)" 선택지, 그 밖의 기기에서 PRoot와 실험실 스위치로 드러나는 "Userspace Linux (ue2)" 선택지; [구현 현황 §9](USERSPACE_ENGINE_V2_IMPLEMENTATION.md#9-제품-연결-현황)).
(2026-12-01 구현에 맞춰 갱신. 연결 현황은 [구현 현황 §9](USERSPACE_ENGINE_V2_IMPLEMENTATION.md#9-제품-연결-현황).)

- `NativeExecutableLoader`: 고정 APK 실행 이름 `ue2` 하나를 추가한다. 별도 v2 loader는 없다.
  `ue2`가 launcher이자 loader다. artifact 검증은 Gradle이 저장소에 고정한 SHA-256과 ELF 조건으로 한다.
- `RootlessSessionController`: launch adapter만 교체. PTY·attach/detach·terminate·
  서비스 소유권 유지. 설정 manifest FD가 아니라 **argv**(`--rootfs`, `--bind`, `--share`,
  `--cwd`, `--supervise`/`--kill-on-exit`, `--`)로 전달한다. bind 계획·게스트 cwd·`env -i`
  환경은 PRoot와 같은 것을 쓰고, 공유 폴더와 `/sdcard`는 `--share`로 host 의미를 유지한다.
  대화형 세션은 `--supervise`로 마지막 프로세스까지 기다린다.
- `RootlessDebianBackend` / `RootlessEnvironmentSetup`: 설치·복구 명령도 선택된 엔진으로 실행.
  유지보수 명령은 `--kill-on-exit`.
- `RootlessEngineInfo`: 빌드 포함 여부, `libue2.so` 실행 가능 여부, 고정 SHA-256 보고.
- DNS·USB·공유 폴더·백업: 기존 host-selected binding 계약 유지. 백업은 xattr·stub을 그대로
  옮기지 않고 게스트 관점(소유권, mode, 장치 번호, link 그룹)을 manifest 버전 2로 기록하며,
  복원은 엔진 명령 하나로 다시 적용한다([BACKUP_RESTORE.md](BACKUP_RESTORE.md#userspace-engine-v2-ue2-environments)).

hardlink 표현은 위 형식 호환 문단의 xattr 대신 stub과 link store(I17)다. 엔진 종류는
`runtimeMetadata.engine`에 기록한다. v2 Environment는 저장소가 하드링크를 유지하면 `NATIVE`
(`native-hardlinks-1`), 거부하면 `ue2-link-store-1` 형식을 쓴다. 후자는 rootfs의 저장 형식 표지가
곧 형식 버전이며, 구 앱과 PRoot는 이 값을 거부해 열지 않는다. link store는
`<environment root>/ue2-links`이고 모든 v2 실행에 `--link-store`로 전달한다(RUNTIMES.md). `NATIVE`
v2 Environment에는 구 앱이 열지 못하게 하는 별도 표지가 아직 없다.

## 12. 성능 예산과 측정

예산은 설계 추정이며 P0/M4의 실측으로 확정하거나 근거와 함께 수정한다.

| 항목 | 예산 | 근거 |
| --- | --- | --- |
| K 호출 | native + 필터 평가 30 ns 이하 | 추가 BPF 1회 |
| P 진입·복귀 | 80 ns 이하(실제 syscall 제외) | stub + context 대여 + GPR 저장 |
| T 진입·복귀 | 4 µs 이하 | 시그널 전달 + sigreturn |
| warm `stat`/`lstat` | 호출당 2.5 µs 이하, 직접 syscall fixture 대비 1.3배 이하 | 추가 syscall 0, 짧아진 path walk |
| `open`+`close` | 쌍당 5 µs 이하 | 위와 동일 |
| `/bin/true` exec | 0.7 ms 이하 | loader exec + 매핑, ptrace 정지 없음 |
| 병렬 확장 | N개 프로세스의 경로 작업이 코어 수에 비례 | 전역 직렬화 지점 없음 |
| 메모리 | 프로세스당 private dirty 128 KiB(4K) / 320 KiB(16K) 이하, 상주 프로세스·스레드 0 | [§6](#6-엔진-실행-모델) 구성 합산 |
| idle | 엔진 기인 주기 wakeup 0 | 반응형 구조 |

**호출당 host syscall 계약.** 엔진 계층 호출 하나가 gate로 내보내는 syscall 수의 상한이다.
게스트에서 읽을 수 있는 계수기로 검사하며(`budget` 시험군), 초과는 시간 결과와 무관하게
회귀로 취급한다. "현재"는 구현이 시험으로 보장하는 값이다.

| 게스트 호출(warm 캐시) | 설계 상한 | 현재 | 비고 |
| --- | ---: | ---: | --- |
| 직행 호출(read, lseek, getppid …) | 0 | 0 | trap도 없음 |
| `getuid`, `sigprocmask` | 0 | 0 | 엔진 상태에서 응답 |
| `stat`/`lstat`/`fstat`, 기본 메타데이터 | 1 | 1 | 절대·cwd 상대·없는 파일 포함 |
| `open`(일반 파일) | 1 | 3 | 대기 가능한 open은 시그널 창(mask 2회). `O_DIRECTORY`·`O_NONBLOCK`·`O_PATH`·`O_EXCL` 생성은 1 |
| `readlink`, `getcwd`, `mkdir`, `rmdir` | 1 | 1 | |
| `access(F_OK)` | 1 | 1 | |
| `access(R_OK…)` | 1 | 2 | link 여부를 먼저 확인 |
| dirfd 상대 `fstatat` | 1 | 2 | dirfd의 성격을 매번 확인 |
| `unlink` | 2 | 2 | 대상이 link인지 확인 |
| `rename` | 3 | 3 | 옮겨지는 것과 대체되는 것의 종류 확인 |
| 마지막 구성 요소가 symlink인 `stat`/`open` | 1 (miss 3) | 깊이+2 | 결과 캐시 미구현 |
| hardlink된 파일의 `stat` | 4 | — | 에뮬레이션 미구현 |
| 캐시되지 않은 디렉터리 | +1/구성 요소 | 깊이+3 | 해석 + open + dup3 + close |
| `execve` | loader 고정 비용 + 매핑 수 | 측정 필요 | 상태 replay·색인 구성 없음 |

관찰된 PRoot 기준(§2.1)에 비추면 stat·open 예산은 20배 이상, exec 예산은 2배 이상
단축에 해당한다. 이 비율은 redroid 기준에 대한 것이며 실기기에서 다시 잰다.

측정 규칙: native 기준은 같은 기기·파일의 APK 소유 직접 syscall fixture. 최소 10쌍
교대 실행, p95 판단은 엔진당 30회 이상. thermal·주파수·page 크기·정책·payload hash
기록. 모든 자식의 CPU와 PSS 합산. 시간 측정과 계수 수집 실행을 분리. 대표 전체
작업(세 배포판 패키지 설치, 대형 저장소 git/rg, Python import·venv, npm, 빌드)에서
가속 PRoot 대비 중앙값과 p95를 보고하고 필수 작업의 5% 초과 회귀를 허용하지 않는다.

## 13. 구현 단계와 중단 조건

| 단계 | 산출물 | 통과 조건 |
| --- | --- | --- |
| P0 플랫폼 probe | 별도 최소 APK. 아래 목록을 enforcing 실기기 앱 UID에서 측정 | 모순이 없거나 해당 결정의 대안이 확정됨 |
| M1 수직 최소 구현 | launcher·loader·필터·T 경로·무캐시 경로 해석 | 정적 busybox와 glibc 동적 셸이 host ARM64 Linux와 Android에서 동작 |
| M2 프로세스·시그널 | fork/vfork/thread/exec, wrapper·지연·되감기, fault fixup | process/signal 회귀군과 느린 기준 구현의 교차 일치 |
| M3 파일·패키지 | 메타데이터, hardlink, bind, chroot | 세 배포판의 설치·업그레이드·삭제·중단 재시도, crash 주입 |
| M4 비용 | 코드 연결·캐시 파일, 디렉터리 캐시, K 집합 확대 | §12 예산 충족, 호환성 회귀 0 |
| M5 제품 연결 | launch adapter, 설치·세션·백업·진단 | 수명·취소·동시성·필수 workload 통과 |
| M6 기본 교체 | 재현 가능한 artifact, 검증표, 전환 문서 | 지원 기기 행렬과 개선 사례 확인 후 별도 릴리스 절차 |

**P0 목록.** (1) zygote 필터의 차단 동작과 `renameat2`·`memfd_create`·
`rt_tgsigqueueinfo`·xattr·`prctl(SECCOMP)` 허용 여부, (2) app-data 캐시 파일의 실행
매핑과 `execmod` 동작, (3) `user.*` xattr와 일반 파일 sticky 비트, (4) K/P/T 단위 비용과
필터 추가 비용, (5) vestibule 후보 주소의 가용성(39/48비트 VA, 4/16 KiB), (6) 상속 FD와
필터 아래의 static-PIE loader exec, (7) 같은 UID 프로세스의 `/proc/<pid>/fd/<n>` 읽기,
(8) BTI/PAC가 켜진 배포판 바이너리에서의 연결, (9) 차단된 SIGSYS의 종료 동작.

**중단·재설계 조건.** 상속 필터가 필요한 syscall을 `KILL`로 막아 gate에서도 대체
구현이 불가능한 경우, SIGSYS 전달이 Android 정책으로 신뢰할 수 없는 경우, loader exec가
필터·FD 상속 아래에서 성립하지 않는 경우에는 진입 구조를 다시 설계한다. 미해결 상태로
PRoot fallback을 붙여 완료로 처리하지 않는다. redroid나 SELinux disabled 환경의 통과는
개발 피드백이며 P0 통과를 대신하지 않는다.

**검증 자산.** 엔진은 일반 ARM64 Linux에서도 그대로 동작하므로 개발 호스트에서
native·PRoot·v2의 3자 차등 시험을 돌린다. 기준 corpus는 syscall 단위 차등 시험,
busybox testsuite, CPython `test_os`/`test_posix`/`test_signal`/`test_subprocess`,
LTP syscall 부분집합, 기존 `tools/rootless` 회귀·workload다. 통과 집합의 차이를
호환성 지표로 삼는다.

## 14. 대안과 기각 사유

| 대안 | 기각 또는 보류 사유 |
| --- | --- |
| PRoot 계속 개선 | 정지·재개와 단일 tracer 직렬화가 구조에 내재. 2026-09의 내부 최적화는 2~3% 수준(관찰) |
| LD_PRELOAD 단독 | 정적 ELF·내부 심볼·raw syscall 누락. 정확성 경로가 될 수 없음 |
| USER_NOTIF broker | 호출마다 프로세스 간 왕복, 커널 5.0+ 필요, 상주 프로세스 |
| 전체 동적 번역 | 코드 캐시 메모리와 실행 비용이 목표와 반대 |
| 엔진이 FD·task·시그널을 전부 모델링 | 커널과 이중 상태. 공유 메모리·락·복구 비용. K 계층이 성립하지 않음 |
| 메타데이터 DB + journal | 전역 직렬화와 crash 복구 규칙 필요. inode xattr가 같은 보장을 더 싸게 제공 |
| 절대 symlink를 host 경로로 재작성 | 커널 해석은 빨라지나 rootfs 이동·백업·PRoot 복귀와 충돌 |
| 스레드 식별용 TLS 슬롯/레지스터 탈취 | libc 내부 의존 또는 게스트 ABI 침범 |
| 메모리 내 코드 수정 | `execmod` 의존 또는 익명 실행 복사로 프로세스당 private 메모리 증가 |
| 엔진 전체를 고정 주소 ET_EXEC로 | 가능하나 고정 영역이 커지고 주소 선택 여지가 없음. vestibule로 최소화 |

## 15. 기존 자체 엔진 설계와의 관계

2026-10-28 설계와 공유하는 방향은 ptrace 없는 프로세스 내부 처리, 연결 + SIGSYS의
이중 진입, APK bootstrap의 실제 exec, 디스크 ELF 비수정이다. 그 구현은 이후 일반
파일의 이름·link 수를 커널 소유로 옮기고 inode별 xattr를 쓰는 방향으로 수정되었으며
v2의 D10과 같은 방향이다. 아래 표의 "기존 설계"는 `dev`에 있는 설계 문서 기준이다.
v2가 다르게 정한 것은 다음과 같다. 두 워크트리는 독립적으로 진행해 결과를 비교한다.

| 주제 | 기존 설계 | v2 |
| --- | --- | --- |
| 상태 모델 | task/FD/VM/signal 공유 객체를 엔진이 모델링 | 커널 객체가 진실. 엔진은 네 지점만 가상화 |
| 직행 범위 | 검증된 FD에 한해 제한적 직행 | 필터가 번호·인자로 판정하는 K 계층이 기본 |
| 스레드 상태 | 명시 없음(구현에서 결정) | 없음. 호출 단위 context |
| 메타데이터 | Environment별 versioned metadata + transaction/journal | inode xattr, 기본값 무표식 |
| 코드 연결 | RW→RX 전환의 patch transaction | 캐시 파일 overlay(공유, `execmod` 무관) |
| stack·heap | 자체 매핑 | 커널이 만든 stack과 brk 재사용 |
| 기존 Environment | 새 형식으로 복사·변환 | `NATIVE`는 무변환·양방향, 에뮬레이션 형식만 변환 |
| 비용 계약 | 시간·PSS 목표 | 시간·PSS에 더해 호출당 host syscall 상한(§12) |

## 16. 주요 위험과 미해결 항목

- **시그널 지연·되감기의 정확성**(§7). longjmp, 중첩 handler, `SA_RESTART`, 실시간
  시그널 순서를 포함한 전용 시험군과 기준 구현 교차 비교가 통과 조건이다.
- **연결되지 않는 Go 프로그램의 경로 작업 비용.** `go build`처럼 stat/open이 많은
  작업은 T 비용이 누적된다. M4에서 실측 후 Go 전용 연결의 안전 조건을 따로 결정한다.
- **게스트 seccomp와 디버거**(§10)는 PRoot와 동작이 다르다. 동등성 판정에서 별도
  항목으로 추적한다.
- **플랫폼 가정**(§2.2의 가정 행)은 P0 전까지 사실이 아니다.
- **app-data 실행 매핑 정책의 장래 변화**는 현 PRoot 경로와 같은 위험이며 v2가 새로
  만드는 위험이 아니다.
- **구현 위치.** `native/userspace-engine-v2/`에 새로 구현한다. 기존
  `native/userspace-engine` crate와 `work/userspace-engine`의 코드는 재사용하지 않는다.
