# Userspace Linux 엔진 v2 구현 현황

2026-12-01. [설계](USERSPACE_ENGINE_V2_DESIGN.md)의 실제 구현·검증·측정을 기록한다.
제품의 현재 엔진과 설치된 Environment는 바뀌지 않았다. 이 작업은
`work/userspace-engine`과 별개이며 그쪽 코드는 재사용하지 않았다.

**현재 위치:** 설계의 M1(수직 최소 구현)이 호스트 ARM64 Linux와 redroid에서 동작하고,
M4의 일부(필터 트리, 디렉터리 FD 캐시)가 들어갔다. P0(enforcing 실기기 probe)는
수행하지 못했다. 코드 연결(P 경로), 메타데이터 저장, hardlink 에뮬레이션, 제품 연결은
아직 없다. 따라서 **기본 엔진으로 쓸 수 있는 상태가 아니다.**

## 1. 코드와 실행

```text
native/userspace-engine-v2/
  crates/ue2-core/     순수 로직(no_std, 할당 없음, syscall 없음). cargo test 대상
    syscalls.rs  arm64 syscall 표와 분류     bpf.rs      세션 필터 생성기
    path.rs      기준 경로 해석기            dircache.rs 디렉터리 캐시 장부
    elf.rs       ELF 검증                    state.rs    설정·handoff 코덱
    creds.rs     가상 자격 증명 전이         procfs.rs / shebang.rs
  crates/ue2-engine/   엔진 실행 파일 `ue2`(static-PIE, libc 없음)
    arch.rs   진입·vestibule gate·SIGSYS 진입 asm     main.rs   자기 재배치와 모드 판별
    launch.rs 세션 시작과 필터 설치                   loader.rs 게스트 image 적재
    exec.rs   guest execve 준비와 commit              signal.rs trap 처리와 clone child frame
    calls.rs  syscall 처리기                           fs.rs     host 경로 해석과 fast path
    pool.rs   호출 단위 engine stack                   shared.rs 세션 공유 page
  tests/run.sh    빌드·산출물 검사·게스트 행동 스위트
  tests/bench.sh  커널 대비 마이크로 벤치마크
```

```sh
cd native/userspace-engine-v2
cargo test -p ue2-core            # 순수 로직 단위 시험
tests/run.sh                      # 엔진 빌드 + 게스트 스위트
target/release/ue2 --rootfs DIR [--bind HOST:GUEST]... [--cwd DIR] [--debug] -- PROGRAM [ARG]...
```

외부 Cargo 의존성은 없다. `ue2`는 같은 파일이 launcher이자 loader이며, 호스트 Linux와
Android(redroid)에서 같은 바이너리가 그대로 실행된다.

## 2. 구현된 것

| 영역 | 동작 | 포함하지 않는 것 |
| --- | --- | --- |
| 진입 | 세션당 필터 1개, 고정 vestibule gate, SIGSYS 포괄 경로(T), 필터 직행(K) | 코드 연결(P 경로)과 캐시 파일 |
| 필터 | 번호 이진 탐색, 항상-직행 leaf는 번호만 읽음, FD 섬·mmap·clone·sendto 인자 조건 | 게스트 seccomp 해석 |
| loader | static-PIE 자기 재배치, 커널 stack·auxv 재사용, ET_EXEC/ET_DYN + PT_INTERP, comm 설정 | 실행 가능 stack, 16 KiB host에서 page를 공유하는 4 KiB 구간(거부) |
| exec | commit 전 검증(권한·shebang 4단계·ELF·interpreter), 봉인 handoff, 실제 `execveat`, 실패 원자성 | `fexecve`/`AT_EMPTY_PATH` exec, 가상 setuid |
| 프로세스 | fork, vfork(공유 stack, frame 보관·복원), 새 stack clone/clone3(준비된 frame + `rt_sigreturn`), 스레드 직행, `CLONE_CLEAR_SIGHAND` | vfork child의 자격 증명·umask overlay |
| 시그널 | SIGSYS 보호(mask·sa_mask), 게스트 mask를 trap frame에서 에뮬레이션, exec 간 mask 전달, 게스트 SIGSYS shadow | handler wrapper(지연·되감기), fault fixup |
| 경로 | 기준 해석기(root 탈출 불가, bind, procfs link), 디렉터리 FD 캐시, 낙관적 NOFOLLOW, 세 종류 무효화 | symlink 결과 캐시, chroot(무동작만), exec를 넘는 캐시 상속 |
| 신원 | 가상 자격 증명 전이, 고정 fake-root 소유권 표시 | 저장되는 소유권·mode, DAC 검사 |
| FD | 960~1023 섬과 placeholder, `close_range` 분할, NOFILE 한도 가상화 | 한도 강제 |
| 소켓 | AF_UNIX `bind`/`connect`/`sendto` 경로 변환 | 108바이트 초과 경로, `sendmsg` 주소, 이름 역변환 |

## 3. 검증

`tests/run.sh`는 산출물과 행동을 검사한다. 행동 스위트의 각 군은 먼저 **bubblewrap으로
같은 시험 루트를 실제 chroot처럼 만든 커널 실행**에서 돌린다. 커널에서 실패하는 검사는
엔진 결손이 아니라 틀린 검사이므로, 엔진에만 의미가 있는 군(신원, FD 섬, vestibule,
예산)을 빼면 모든 기대값이 실제 커널로 확인된 것이다.

| 검사 | 결과(호스트 Ubuntu 24.04 aarch64, 커널 7.0, 4 KiB) |
| --- | --- |
| `cargo test -p ue2-core` | 43개 통과. syscall 번호를 커널 헤더와 대조, 필터를 기준 판정 함수와 10만 건 이상 대조 |
| 산출물 | static-PIE, `svc` 명령 정확히 2개, 미해결 심볼 0, relative 외 재배치 0, PT_INTERP 없음, RWX 구간 없음 |
| 행동 스위트 | 36군 통과: 커널 기준 9군, 동적 glibc 게스트 13군, 정적 glibc 게스트 13군, libc 없는 raw syscall 1군 |
| 혼합 작업 | gcc 컴파일·실행, `make -j4`, git init/add/commit/status, tar 왕복 + `diff -r`, find, Python(파일 200개, subprocess, sqlite), perl의 출력이 커널 실행과 **완전히 동일** |
| redroid(Android 15, 같은 커널) | 같은 `ue2` 바이너리로 정적·동적 벤치마크 실행 통과. SELinux Disabled·seccomp 0이므로 제품 조건 통과가 아님 |

행동 스위트의 군: 경로 격리(`paths`), 파일 조작(`files`), procfs(`procfs`), 신원
(`identity`), FD 섬(`descriptors`), 프로세스·스레드(`processes`), exec(`exec`), 시그널
(`signals`), UNIX 소켓(`sockets`), 메모리(`memory`), 이름공간 변화(`names`),
vestibule(`vestibule`), 호출당 host syscall(`budget`).

스위트가 찾아낸 결함과 수정: vfork child는 게스트 stack이 아니라 engine stack에서
시작해야 한다(C 라이브러리의 vfork는 현재 SP를 child stack으로 넘긴다).
`clone3`의 `CLONE_CLEAR_SIGHAND`는 엔진의 SIGSYS handler까지 지운다(glibc
`posix_spawn`이 사용). 중첩 script의 argv는 앞 단계의 문자열을 가리키므로 끝까지
살아 있어야 한다.

## 4. 측정

수치는 비용의 위치를 찾기 위한 것이며 제품 성능 보장이 아니다. 3회 중 최솟값,
단일 실행이다. 실제 휴대폰, enforcing, zygote 필터 아래의 값은 없다.

### 4.1 가속 PRoot 대비(redroid, 같은 커널·같은 파일)

Android 15 redroid, shell UID, `/data/local/tmp`. PRoot는 제품의
`rootless-runtime-20260920-emulated.3` 바이너리이고, "가속"은 제품이 쓰는 host 환경
변수 전부, "가속+preload"는 여기에 guest의 faststat preload와 guest 환경 변수를 더한
구성이다(동적 glibc 프로그램에만 적용 가능). 단위는 호출당 ns.

| 연산 | v2 정적 | v2 동적 | PRoot 기본(정적) | PRoot 가속(정적) | PRoot 가속+preload(동적) |
| --- | ---: | ---: | ---: | ---: | ---: |
| getppid | 193 | 195 | 193 | 343 | 335 |
| read 1바이트 | 255 | 256 | 255 | 406 | 396 |
| fstat | 2,221 | 2,235 | 27,091 | 30,990 | 32,570 |
| stat(짧은 경로) | 2,657 | 2,667 | 41,866 | 25,319 | 8,095 |
| stat(깊은 경로) | 2,733 | 2,744 | 46,704 | 27,393 | 8,245 |
| stat(cwd 상대) | 2,594 | 2,606 | 42,143 | 25,281 | 8,123 |
| stat(없는 파일) | 2,402 | 2,407 | 36,173 | 44,446 | 57,957 |
| lstat(symlink) | 2,686 | 2,698 | 42,336 | 53,142 | 67,419 |
| stat(절대 symlink 경유) | 7,799 | 7,856 | 50,386 | 45,739 | 60,162 |
| access | 3,237 | 3,262 | 24,009 | 28,526 | 29,663 |
| open+close | 3,739 | 3,774 | 43,822 | 49,273 | 11,659 |
| fork+wait | 229,388 | 267,807 | 265,911 | 224,170 | 304,726 |
| vfork+exec+wait | 614,892 | 820,294 | 1,103,667 | 1,097,743 | 1,609,979 |

읽는 법: 제품의 가장 빠른 구성(가속+preload, 동적)과 비교해 stat·open은 약 3배,
없는 파일·symlink·fstat·access는 9~25배, exec는 약 2배 빠르다. preload를 쓸 수 없는
정적 프로그램에서는 경로 연산이 10~20배 빠르다. fork는 비슷하다. 대표 전체 작업
(패키지 설치, 대형 저장소)의 비교는 아직 없다.

### 4.2 커널 대비(호스트)

같은 시험 루트를 bubblewrap으로 실행한 커널 값과의 비교다. "커널+필터"는
모든 것을 허용하는 한 줄짜리 seccomp 필터를 건 실행으로, Android 앱처럼 필터가 항상
있는 환경의 기준이다.

| 연산 | 커널 | 커널+필터 | v2 | 배율(커널 대비) |
| --- | ---: | ---: | ---: | ---: |
| read | 236 | 258 | 255 | 1.08 |
| getppid | 171 | 192 | 194 | 1.13 |
| fstat | 963 | 995 | 2,238 | 2.3 |
| stat(짧은 경로) | 1,267 | 1,302 | 2,701 | 2.1 |
| stat(깊은 경로) | 1,674 | 1,701 | 2,762 | 1.65 |
| open+close | 1,589 | 1,678 | 3,780 | 2.4 |
| stat(없는 파일) | 400 | 425 | 2,426 | 6.1 |
| access | 435 | 478 | 3,282 | 7.5 |
| stat(절대 symlink 경유) | 1,399 | 1,462 | 6,967 | 5.0 |
| fork+wait | 167,504 | 161,187 | 229,447 | 1.37 |
| vfork+exec+wait | 387,847 | 404,348 | 635,828 | 1.64 |

- **직행 호출**은 "필터가 있는 것" 이상의 비용이 없다(+20 ns).
- **엔진 계층 호출**은 host syscall 1회 + SIGSYS 왕복 약 1.3 µs다. 지금 남은 비용의
  대부분이 이 trap이며, 설계의 P 경로(코드 연결)가 제거하려는 부분이다.
- **없는 파일과 access**의 배율이 큰 것은 커널의 음성 조회가 0.4 µs로 워낙 싸서
  trap 비용이 그대로 드러나기 때문이다.
- **fork**의 추가 비용(약 60 µs)은 engine stack·trap frame·엔진 데이터 page의
  copy-on-write fault(반복당 약 10회 추가)에서 온다.
- **exec**의 추가 비용(vfork+exec+wait 반복당 CPU 334 → 569 µs)도 page fault가
  함께 늘어난다(반복당 20.6 → 47.6회). 새 image마다 엔진의 재배치된 데이터 page,
  작업 버퍼, engine stack을 처음 만지기 때문이다. 재배치 없는 배치와 작업 버퍼
  압축이 줄일 수 있는 후보이며 아직 원인별로 나눠 재지 않았다.

기기 비교는 `tests/device-bundle.sh`가 만드는 묶음으로 재현한다(§4.1의 PRoot 설정 포함).

### 4.3 메모리

동적 glibc `grep` 한 프로세스, 호스트: 엔진으로 인한 `Private_Dirty` 증가 **88 KiB**
(156 → 244 KiB, 설계 예산 128 KiB 이내), RSS 증가 296 KiB(엔진 text 공유분 포함).
상주 프로세스·스레드는 없다. 실행 파일은 strip 후 약 220 KiB이며 그중 128 KiB는
vestibule을 64 KiB 경계에 두기 위한 정렬 공간이다.

## 5. 설계 대비 결정 기록

| # | 결정 | 근거 |
| --- | --- | --- |
| I01 | 엔진 FD를 번호 공간 최상단(31744~)이 아니라 **960~1023의 섬**에 둔다 | 실측: 최상단 배치는 fork/vfork마다 32768칸 FD 테이블 복사로 약 +100 µs. 섬 이동 후 vfork+exit+wait 125 µs → 35 µs(커널 24 µs) |
| I02 | 필터는 gate 주소 검사를 맨 앞이 아니라 **직행이 아닌 leaf 안**에 둔다 | 번호만으로 결정되는 판정이어야 커널이 캐시한다. 선형 필터에서 getppid가 +187 ns였고 트리 + 캐시 가능 형태에서 +22 ns |
| I03 | read/write 계열은 FD 값과 무관하게 직행. 섬 검사는 close/fcntl/ioctl/dup3에만 | 엔진에 가상 FD가 없다. 보호할 것은 닫기·덮어쓰기·cloexec 변경뿐 |
| I04 | `mprotect`는 항상 직행 | JIT의 고빈도 호출이고 엔진이 할 일이 없다 |
| I05 | 섬의 빈 칸을 placeholder로 채운다 | 커널이 섬 번호를 게스트에 내주면 게스트가 자기 FD를 닫지 못한다 |
| I06 | launcher/loader 구분은 handoff FD 존재가 아니라 첫 vestibule mmap의 `EBADF` | placeholder 때문에 handoff 칸이 항상 열려 있다 |
| I07 | 캐시 무효화를 세 사건으로 나누고 디렉터리 삭제는 `ENOENT` 때만 확인 | 단일 세대 계수기에서는 mkdir/rmdir 반복이 round당 host 호출 7회. 분리 후 2회 |
| I08 | vfork child는 engine stack에서 시작하고 게스트 SP는 frame 복원으로 돌아온다 | glibc vfork는 현재 SP를 child stack 인자로 넘긴다 |
| I09 | 새 stack의 clone child는 vestibule에서 engine hook을 호출한 뒤 `rt_sigreturn` | `CLONE_CLEAR_SIGHAND` 뒤 SIGSYS handler 재설치가 필요 |
| I10 | exec의 마지막 `execveat`는 engine stack을 반납한 뒤 signal stack에서 수행 | 주소 공간을 공유하는 child가 stack 칸을 쥔 채 새 image로 가면 부모의 pool이 샌다 |
| I11 | session ABI 상수(vestibule 주소, FD 섬)는 빌드 시 상수 | 필터가 exec 전에 알아야 하는 값. 환경 변수 전달을 피함 |
| I12 | M1의 target은 `aarch64-unknown-linux-gnu`(hard-float) | 설치된 toolchain에 softfloat target이 없다. T 경로는 커널이 FP 상태를 frame에 보존하므로 문제없다. P 경로 구현 시 FP 저장 또는 softfloat target을 결정해야 한다 |

## 6. 알려진 결손

설계에 있으나 아직 없는 것과, 현재 구현의 정확성 한계다.

- **P0 미수행.** enforcing SELinux, zygote 상속 필터, 앱 UID, 16 KiB page, 실기기에서
  아무것도 확인하지 않았다. 설계 §2.2의 가정 행은 여전히 가정이다.
- **엔진 구간의 blocking 호출은 시그널로 중단되지 않는다.** trap handler가 모든
  시그널을 막은 채 실행되므로 FIFO open이나 UNIX connect가 block하면 Ctrl-C가
  듣지 않는다. 직행 호출(read, wait, poll 등)은 영향이 없다. 설계 §7의 wrapper가 해결한다.
- **잘못된 게스트 포인터는 `EFAULT`가 아니라 프로세스 종료**가 된다(null만 `EFAULT`).
- **vfork child가 바꾼 자격 증명·SIGSYS shadow는 부모와 공유된다.**
- **소유권·mode·장치 노드는 저장되지 않는다.** `chown`은 존재 확인 후 성공만 돌려준다.
- **host hardlink가 거부되는 저장소에서 `link`는 그 오류를 그대로 낸다.**
- **게스트 seccomp, 실제 chroot, `sendmsg` 주소 변환, 긴 UNIX 경로**는 미구현이다.
- **PRoot 형식(`EMULATED`/`LEGACY_EMULATED`) Environment는 열 수 없다.**
- **Go 등 raw syscall 프로그램**은 동작하지만(raw 시험 통과) Go toolchain으로 검증하지 않았다.

## 7. 다음 단계

1. 시그널 wrapper와 fault fixup(설계 §7): blocking 호출 중단, `EFAULT`, longjmp 안전성.
2. P 경로(설계 §5): 코드 연결과 캐시 파일. trap 1.3 µs 제거가 목표이며 FP 상태 처리 결정(I12)이 선행한다.
3. 메타데이터와 hardlink(설계 §9.2~9.3), 그 뒤 세 배포판의 패키지 관리자 시험.
4. 실제 배포판 rootfs에서 패키지 설치·대형 저장소 작업의 PRoot 대비 측정.
5. P0 probe APK. enforcing 실기기가 필요하다.

## 8. 검증 환경과 도구

- Android MCP: redroid에 번들 push, shell 실행으로 엔진과 제품 PRoot를 같은 기기에서
  측정했다. replicant의 shell은 메타문자를 막아 device 목록 확인에만 썼다.
- context7, codex_apps: 사용하지 않았다. 외부 라이브러리 의존이 없고 커널 UAPI는
  설치된 헤더로 확인했다.
- 제품 Android/runtime/image 코드를 수정하지 않았으므로 canonical Gradle 검증은
  이번 변경에 적용하지 않았다.
- rustfmt가 설치되어 있지 않아 자동 format 검사는 실행하지 않았다.
- `-C target-feature=-outline-atomics`는 rustc가 "unknown and unstable" 경고를 내지만
  효과가 있다(산출물에 outline atomics 심볼 0개). libc 없는 실행 파일에 필요하다.
