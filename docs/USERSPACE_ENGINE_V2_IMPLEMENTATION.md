# Userspace Linux 엔진 v2 구현 현황

2026-12-01. [설계](USERSPACE_ENGINE_V2_DESIGN.md)의 실제 구현·검증·측정을 기록한다.
설치된 Environment의 엔진은 바뀌지 않는다(새 Environment의 기본 엔진은 §9). 이 작업은
`work/userspace-engine`과 별개이며 그쪽 코드는 재사용하지 않았다.

**현재 위치:** 엔진 단독으로 제품의 세 배포판 설치 스크립트를 끝까지 실행하며, 같은
기기에서 측정한 실제 작업에서 가속 PRoot보다 빠르고 CPU·메모리를 덜 쓴다(§4).
hardlink가 거부되는 저장소용 에뮬레이션과 소유권·mode·장치 노드 저장(M3)도 있다. 제품
연결에 필요한 엔진 쪽 기능(공유 폴더, 세션 감독, mount point 생성, APK payload 도구)은
갖췄다. 제품 Kotlin/Gradle 연결(M5 1단계)은 Environment별 선택으로 들어갔고, redroid에서
플래그 APK의 실제 앱 화면으로 Debian 설치·세션·패키지 설치·종료까지 확인했다(§9.1). 남은 것은
enforcing 실기기 확인(P0), 코드 연결(P 경로, 추가 성능)이다. link store는 제품에 연결해 하드링크를 거부하는
일반(루팅하지 않은) 휴대폰에서도 ue2 Environment를 만든다(§9). 새 Userspace Linux
Environment의 기본 엔진은 4 KiB page 기기에서 ue2, 그 밖의 page 크기에서 PRoot다(§9).

## 1. 코드와 실행

```text
native/userspace-engine-v2/
  crates/ue2-core/     순수 로직(no_std, 할당 없음, syscall 없음). cargo test 대상
    syscalls.rs  arm64 syscall 표와 분류     bpf.rs      세션 필터 생성기
    path.rs      기준 경로 해석기            dircache.rs 디렉터리 캐시 장부
    elf.rs       ELF 검증                    state.rs    설정·handoff 코덱
    creds.rs     자격 증명·capability 전이   links.rs    에뮬레이션 hardlink 표현
    meta.rs      소유권·mode 기록 형식        procfs.rs / shebang.rs
  crates/ue2-engine/   엔진 실행 파일 `ue2`(static-PIE, libc 없음)
    arch.rs   진입·vestibule gate·SIGSYS 진입·guest 메모리 접근 asm
    main.rs   자기 재배치와 모드 판별      launch.rs 세션 시작·필터·--kill-on-exit
    loader.rs 게스트 image 적재            exec.rs   guest execve 준비와 commit
    signal.rs trap 처리, guest handler wrapper, 시그널 지연과 fault 복구
    calls.rs  syscall 처리기               fs.rs     host 경로 해석과 fast path
    links.rs  hardlink 에뮬레이션          meta.rs   소유권·mode·장치 노드 저장
    pool.rs   호출 단위 engine stack
    shared.rs 세션 공유 page               user.rs   fault-safe guest 메모리 접근
  tests/run.sh             빌드·산출물 검사·게스트 행동 스위트
  tests/bench.sh           커널 대비 마이크로 벤치마크
  tests/device-bundle.sh   기기용 PRoot 대비 마이크로 벤치마크 묶음
  tests/workloads/         실제 배포판 설치·개발 작업과 기기 비교 실행기
tools/rootless/prepare-engine-v2.py   APK용 payload(strip한 `ue2`, `ue2-runtime.json`) 생성·APK 검증
```

```sh
cd native/userspace-engine-v2
cargo test -p ue2-core
tests/run.sh
target/release/ue2 --rootfs DIR [--bind HOST:GUEST]... [--share HOST:GUEST]... [--cwd DIR] \
    [--link-store DIR [--emulate-links]] [--supervise | --kill-on-exit] [--debug] -- PROGRAM [ARG]...
target/release/ue2 --version
```

- `--share`: 공유 폴더(다른 Environment·앱과 함께 쓰는 저장소). 그 안에서는 소유권 기록과
  hardlink 에뮬레이션을 하지 않고 host 의미를 그대로 쓴다. chown은 root에게만 성공으로 보이고
  chmod는 실제 권한을, `link`는 실제 hardlink를 쓴다. 장치 노드 생성은 `EPERM`이다.
- `--supervise`: PRoot처럼 세션의 마지막 프로세스가 끝날 때까지 기다리고 프로그램의 종료
  상태로 끝난다. HUP/INT/QUIT/TERM을 세션의 자식에게 전달한다. `--kill-on-exit`은 프로그램이
  끝나면 남은 프로세스를 죽인다(유지보수 명령용). 자식 목록은
  `/proc/self/task/*/children`에서, 그 파일이 없는 커널에서는 모든 프로세스의 부모 필드에서 찾는다.
- `--cwd`로 들어갈 수 없으면 경고 후 `/`에서 시작한다.
- 게스트 경로가 없는 bind는 시작할 때 rootfs에 mount point(원본에 맞춰 디렉터리 또는 빈
  파일, 필요한 상위 디렉터리 포함)를 만든다. 다른 bind 안쪽 경로는 건드리지 않는다.
- bind 원본 경로에는 `:`가 들어갈 수 있다(마지막 `:`가 구분자). 게스트 경로에는 들어갈 수 없다.

외부 Cargo 의존성은 없다. `ue2`는 같은 파일이 launcher이자 loader이며, 호스트 Linux와
Android(redroid)에서 같은 바이너리가 그대로 실행된다. strip 후 약 233 KiB(239,088바이트)다.

## 2. 구현된 것

| 영역 | 동작 | 포함하지 않는 것 |
| --- | --- | --- |
| 진입 | 세션당 필터 1개, 고정 vestibule gate, SIGSYS 포괄 경로(T), 필터 직행(K) | 코드 연결(P 경로) |
| 필터 | 번호 이진 탐색, 항상-직행 leaf는 번호만 읽음(커널 캐시 대상), FD 섬·mmap·clone·sendto 인자 조건 | 게스트 seccomp 해석 |
| loader | static-PIE 자기 재배치, 커널 stack·auxv 재사용, ET_EXEC/ET_DYN + PT_INTERP, 커널식 comm | 실행 가능 stack, 16 KiB host에서 page를 공유하는 4 KiB 구간(거부) |
| exec | commit 전 검증(권한·shebang 4단계·ELF·interpreter), 봉인 handoff, 실제 `execveat`, 실패 원자성 | `fexecve`/`AT_EMPTY_PATH` exec |
| 프로세스 | fork, vfork(child는 자기 engine stack에서 시작, 여러 스레드의 동시 vfork, child 전용 자격 증명·시그널 상태), 새 stack clone/clone3, 스레드 생성도 엔진을 거침(I36), `CLONE_CLEAR_SIGHAND` | |
| 시그널 | guest handler wrapper(커널이 준 레지스터를 그대로 복원해 진입)와 shadow action(`SA_RESETHAND` 포함), trap 중 비동기 시그널 차단, 멈출 수 있는 호출만 guest 시그널을 받아 EINTR/재시작, SIGSYS 보호, exec 간 mask·무시 상태 | |
| fault | guest 포인터는 fault-safe 루틴으로만 접근해 `EFAULT`, guest SIGSEGV handler 정상 동작 | |
| 경로 | 기준 해석기(root 탈출 불가, bind, procfs link), 디렉터리 FD 캐시, 낙관적 NOFOLLOW, 세 종류 무효화, procfs link handle | symlink 결과 캐시, chroot(무동작만) |
| 신원 | 자격 증명 전이, capability(keepcaps, capset, exec 규칙), fake-root 소유권 표시, exec의 Linux 규칙 전체(set-user-ID·set-group-ID, 파일 capability, root 규칙, `no_new_privs` 아래의 강등, `AT_SECURE`), 게스트 자체의 `no_new_privs` 플래그(`prctl`과 `/proc/<pid>/status`), 게스트가 저장하는 `security.capability`(쓰기·chown이면 사라지고 시간·mode 변경에는 남음), ambient·bounding 집합(I34), 스레드별 `no_new_privs`(I36), 다른 프로세스의 `capget` | |
| 메타데이터(M3) | chown/chmod/비root 생성자/mode가 소유자를 막는 디렉터리/문자·블록 장치 `mknod`를 `user.ue2.m` xattr 기록으로 저장, stat·statx에 반영, 게스트 xattr 호출에서는 숨김 | 기록 없는 파일의 비root 소유, 실제 장치 접근 |
| root 의미 | `CAP_DAC_OVERRIDE`/`CAP_FOWNER`가 있으면 권한 비트에 막힌 open·access·chmod·utime·보안 xattr를 root처럼 허용, 디렉터리는 소유자 rwx 유지 | |
| 권한 검사(I37) | capability가 없는 게스트의 DAC를 게스트 관점의 소유자·mode로: 경로가 지나는 모든 디렉터리의 검색, open의 읽기·쓰기(`O_TRUNC`), 생성·삭제·rename·link·mkdir·mknod·symlink의 부모 쓰기, sticky 디렉터리, exec의 실행 비트, `access`(실제 id, `AT_EACCESS`), truncate, chdir/fchdir, `utimensat`(명시 시각은 소유자), user xattr, inotify | FIFO·소켓·장치·host 소유 파일과 공유 폴더(host 의미), 보호된 hardlink(`protected_hardlinks`), AF_UNIX 소켓 파일의 권한 |
| hardlink | host가 거부하면(또는 강제 시) link store로 에뮬레이션, stub 판별 비용 0. 기존 이름이 공유 폴더·단일 파일 bind·rootfs와 디렉터리 bind 밖이거나 새 이름이 공유 폴더이면 에뮬레이션하지 않고 host 결과를 그대로 돌려준다(`fs::owned`) | 연결된 파일의 fd에서 `fstat` nlink(1로 보임) |
| FD | 960~1023 섬과 placeholder, `close_range` 분할, NOFILE 한도 가상화 | 한도 강제 |
| 소켓 | AF_UNIX `bind`/`connect`/`sendto` 경로 변환, 108바이트 초과는 `/proc/self/fd/<dir>/<name>` | `sendmsg` 주소, 이름 역변환 |
| 수명 | subreaper supervisor(polling 없음): `--supervise`는 모든 자손을 기다림, `--kill-on-exit`은 프로그램 종료 시 정리 | |
| 공유 폴더 | `--share` 안에서는 host 의미 그대로(기록·에뮬레이션 없음) | |

## 3. 검증

### 3.1 행동 스위트

`tests/run.sh`는 산출물과 행동을 검사한다. 각 군은 먼저 **bubblewrap으로 같은 시험
루트를 만든 커널 실행**에서 돌린다. 커널에서 실패하는 검사는 엔진 결손이 아니라 틀린
검사다. root의 권한 무시(DAC override)는 이 호스트의 AppArmor가 비특권 user namespace의
capability를 막아 커널로 재현할 수 없으므로 엔진 전용 군(`identity`)에 둔다.

| 검사 | 결과(호스트 Ubuntu 24.04 aarch64, 커널 7.0, 4 KiB) |
| --- | --- |
| `cargo test -p ue2-core` | 55개 통과. syscall 번호를 커널 헤더와 대조, 필터를 기준 판정 함수와 대조, capability 전이 |
| 산출물 | static-PIE, `svc` 명령 정확히 2개, 미해결 심볼 0, relative 외 재배치 0, PT_INTERP 없음, RWX 구간 없음 |
| 행동 스위트 | **59군 통과**: 커널 기준 11군, 동적·정적 glibc 게스트 각 16군, 강제 hardlink 에뮬레이션 6군, raw syscall, launcher 검사 9개(`--kill-on-exit`, `--version`, `--supervise`, `--cwd` 대체, mount point 생성, 공유 폴더 3개), 시험 후 link store 비어 있음 |
| `/proc` 부모 검색 대체 경로 | children 목록을 쓰지 않도록 임시로 바꾼 빌드에서 `--supervise`·`--kill-on-exit` 검사 통과(커밋하지 않음). 파싱은 ue2-core 단위 시험 |
| payload 도구 | `prepare-engine-v2.py --output`이 strip한 엔진과 SHA-256을 만들고, strip한 엔진으로 `files`·`exec` 군 통과, 모의 APK의 `lib/arm64-v8a/libue2.so` 검증 통과 |

군: `paths`, `files`, `procfs`, `identity`, `descriptors`, `processes`, `exec`, `signals`,
`interrupts`(FIFO open의 EINTR/재시작, 기본 동작 종료, EFAULT, guest SIGSEGV handler,
`SA_RESETHAND`, 시그널 폭주, alternate stack에서 trap 중 시그널 폭주와 레지스터 보존),
`sockets`(긴 경로 포함), `memory`, `names`, `hardlinks`, `ownership`(chown/chmod 기록,
비root 생성자, mode 0 디렉터리, 장치 노드, setuid 해제, xattr 숨김), `vestibule`,
`budget`(호출당 host syscall 수). `identity`는 set-id 프로그램의 exec(일반 사용자가 root 소유
set-user-ID 프로그램 실행, 다른 소유자·그룹, script의 비트 무시, 그룹 실행 권한 없는 set-group-ID,
`no_new_privs` 뒤의 exec), `/proc/<pid>/status`의 `NoNewPrivs`(자신, 스레드, 다른 프로세스, fork·exec 상속,
읽기 전용, 가장 낮은 번호, `fstat`·procfs 링크가 원래 파일), 파일 capability(설정·조회·목록·삭제, 오류 errno,
revision 3 변환, 일반 사용자의 exec, 쓰기·chown에 사라짐, 시간·mode 변경에 유지), ambient `prctl`의 범위 검사,
status의 `Uid`·`Gid`·`Groups`·`Cap*`·`SigIgn`·`SigCgt`(자신과 다른 프로세스), 다른 프로세스의 `capget`, ambient 집합의 exec 유지,
bounding 집합(삭제, exec, `CAP_SETPCAP` 없는 삭제 거부), 스레드별 `NoNewPrivs`(설정 시 다른 스레드는 0, 새 스레드는 만든 스레드를 따름),
플래그를 켠 프로세스 520개 동시도 본다. `ownership`은 일반 사용자의 권한 검사(자기·그룹·기타 class, 루트 디렉터리에 생성·삭제,
sticky `/tmp`, 루트가 먼저 캐시한 닫힌 디렉터리의 검색, `access`의 실제 id, 실행 비트, `utimensat`, user xattr, truncate,
rename, 자기 FIFO)도 본다.

`tests/pty_session.py`는 PTY로 대화형 bash를 띄워 창 크기 변경과 SIGWINCH, Ctrl-C,
Ctrl-Z/bg/jobs/kill, here-doc, tty 판별, 입력을 확인한다. 엔진과 커널(bubblewrap)의 결과가
같다.

### 3.3 Go toolchain

Debian rootfs에 `golang-go`(1.24)를 설치해 엔진 안에서 `go build`와 실행을 반복했다.
`tests/fixtures/gostress`는 비동기 선점(SIGURG), 16개 스레드의 동시 파일 작업, 병렬
subprocess(vfork), TCP loopback, 시그널 전달을 섞는다. 빈 캐시에서의 빌드 6회와 실행이
모두 성공했고 출력은 커널과 같다(빌드 시간 7.3–7.6 s, 커널 6.4–6.7 s).

이 과정에서 세 결함을 찾아 고쳤다(I19–I21): Rust에서 guest handler를 부르며 Go가 x28에
두는 goroutine 포인터를 깨뜨린 것, vfork child가 부모가 아직 쓰는 engine stack frame을
덮은 것, alternate stack 맨 위의 trap frame을 trap 중 도착한 다른 시그널의 frame이 덮은
것. 세 번째는 `interrupts` 군의 alternate stack 시험이 재현한다(수정 전 엔진에서 실패 확인).

### 3.2 실제 배포판

제품 카탈로그의 rootfs(SHA-256 일치)와 제품의 설치 스크립트를 그대로 엔진에서 실행했다.

| 배포판 | 스크립트 | 결과 |
| --- | --- | --- |
| Debian trixie | `packages-debian.sh` required/important/standard | 성공. 230개 설정 |
| Ubuntu 24.04 | `packages-debian.sh ubuntu-minimal ubuntu-standard` | 성공. 295개 설정 |
| Arch Linux ARM | `packages-arch.sh base` (`pacman -Syu`, keyring 포함) | 성공. 140개 갱신 |

남은 경고는 모두 엔진 밖의 원인이다. Arch의 `systemd-hwdb update` 실패는 bubblewrap
커널 실행에서도 똑같이 나고, apparmor_parser는 정책 적재 권한이 없다는 예상된 메시지,
systemd의 chroot 검사 메시지는 PID 1의 root를 읽을 수 없는 앱 환경 그대로다.

실행 중 찾아 고친 호환성 결손: setpriv의 keepcaps 순서(capability 모델), gpg-agent의 긴
소켓 경로, dpkg가 mode 0으로 만든 디렉터리와 읽기 전용 파일을 root로 다시 여는 fsync 단계,
`/dev`·`/sys` 노드 chmod, `O_PATH` handle로 procfs link를 읽는 apparmor_parser, 커널과
다른 프로세스 이름(comm).

### 3.4 언어 런타임

`tests/workloads/runtimes.sh`: Node.js 20(파일 200개, child process, worker thread 4개,
HTTP 서버·클라이언트), npm 9 패키지 설치, Python venv와 pip 설치. 엔진과 커널의 출력이
같다(엔진 5.1–5.6 s, 커널 4.8 s, 네트워크 포함). 최종 엔진으로 Ubuntu와 Arch 설치 스크립트도
다시 통과했다.

## 4. 측정

수치는 단일 기기·단일 실행 묶음이며 제품 성능 보장이 아니다. 실제 휴대폰, enforcing,
zygote 필터 아래의 값은 없다.

### 4.1 실제 작업, 가속 PRoot 대비(redroid)

Android 15 redroid(호스트와 같은 커널, ext4), shell UID, `/data/local/tmp`. PRoot는 제품의
`rootless-runtime-20260920-emulated.3` 바이너리와 제품이 쓰는 host·guest 가속 설정 전부
(faststat preload 포함)다. 같은 seed rootfs(Debian trixie, 패키지는 apt 캐시에 미리 받아 둠)의
사본에서 돈다. `tests/workloads/device-run.sh`로 재현한다.

- 설치: 오프라인 `apt-get install`로 325개 패키지(dpkg와 maintainer script)
- 개발 작업: 파일 3,000개 생성, git init/add/commit/status×5/diff/log, grep -r, find, tar 왕복,
  compileall, Python import ×10, gcc `make -j4`(17개 파일), 정리. 출력 checksum 비교

hardlink가 되는 저장소(제품의 `NATIVE` 형식):

| 작업 | PRoot 실행 시간 | PRoot CPU(user+sys) | v2 실행 시간 | v2 CPU | 출력 |
| --- | ---: | ---: | ---: | ---: | --- |
| 설치 | 100.9 s | 91.8 s | 52.0 s | 48.0 s | 동일(325) |
| 개발 작업(3회) | 8.3–9.0 s | 11.2–11.5 s | 4.1–4.7 s | 6.6–6.9 s | 3회 모두 동일 |
| 설치(최종 엔진 재측정) | 102.8 s | 95.4 s | 54.5 s | 49.8 s | 동일(325) |
| 개발 작업(최종 엔진, 3회) | 8.4–8.6 s | 11.4–11.5 s | 4.1–4.4 s | 6.6–7.0 s | 3회 모두 동일 |

hardlink가 거부되는 저장소의 구성(PRoot `--link2symlink`, v2 `--link-store`·`--emulate-links`):

| 작업 | PRoot 실행 시간 | PRoot CPU | v2 실행 시간 | v2 CPU | 결과 |
| --- | ---: | ---: | ---: | ---: | --- |
| 설치 | 105.2 s | 99.1 s | 53.3 s | 50.0 s | 둘 다 성공(325) |
| 개발 작업(3회) | 11.3–12.4 s | 14.2–15.1 s | 4.7–5.1 s | 7.0–7.2 s | **PRoot 3회 모두 실패**, v2 성공 |

PRoot link2symlink는 작업의 모든 기능 단계는 같은 출력을 냈지만 마지막 `rm -rf`에서 git
객체 271개를 `Operation not permitted`로 지우지 못해 종료 코드 1로 끝났다. git은 객체를
임시 파일로 쓰고 link한 뒤 임시 이름을 지우는데, 이 경로가 link2symlink에서 깨진다.

### 4.2 메모리(redroid)

같은 명령(`sh -c 'bash -c "python3 -c sleep & sleep; wait"'`)의 세션 전체 PSS, 2회:

| 엔진 | 프로세스 | 전체 PSS | 엔진 몫 |
| --- | --- | ---: | --- |
| PRoot | proot, sh, bash, python3, sleep | 11,011 / 11,018 KiB | tracer 1,120 KiB |
| v2 | sh, bash, python3, sleep | 10,335 / 10,323 KiB | 프로세스당 약 0.1 MiB |
| PRoot(최종 재측정) | 위와 같음 | 11,026 / 11,015 KiB | tracer 1,135 KiB |
| v2(최종 엔진) | 위와 같음 | 10,363 / 10,371 KiB | 프로세스당 약 0.1 MiB |

v2는 상주 프로세스가 없고, 엔진 몫은 각 프로세스의 private dirty 약 90 KiB다.

### 4.3 커널 대비(호스트)

같은 rootfs의 개발 작업을 bubblewrap(커널)과 v2로 3회씩 실행: 커널 3.2–3.3 s(CPU
5.5 s), v2 4.1–4.3 s(CPU 6.6–6.8 s), 출력 동일. 이 작업에서 v2는 약 19.7만 번 trap했다
(stat 7.2만, open 4만, fstat 2.9만, readlink 1.7만, unlink 1.2만). trap 하나의 신호
왕복은 약 1.3 µs이므로, 코드 연결(P 경로)로 줄일 수 있는 몫은 이 작업에서 약 6%다.

마이크로 벤치마크(`tests/bench.sh`, 호출당 ns):

| 연산 | 커널 | v2 | | 연산 | 커널 | v2 |
| --- | ---: | ---: | --- | --- | ---: | ---: |
| read | 236 | 254 | | stat(짧은 경로) | 1,291 | 2,861 |
| getppid | 170 | 193 | | stat(깊은 경로) | 1,703 | 2,812 |
| fstat | 973 | 2,250 | | open+close | 1,610 | 4,479 |
| fork+wait | 160,965 | 251,301 | | vfork+exec+wait | 404,748 | 649,731 |

open+close에는 시그널 창(mask 변경 2회, I13)이 포함된다.

redroid에서 같은 연산의 가속 PRoot(동적, preload)는 stat 8,095, open+close 11,659,
fstat 32,570, vfork+exec+wait 1,609,979 ns였다(이전 기록).

## 5. 설계 대비 결정 기록

| # | 결정 | 근거 |
| --- | --- | --- |
| I01 | 엔진 FD를 최상단이 아니라 **960~1023의 섬**에 둔다 | 최상단 배치는 fork마다 32768칸 FD 테이블 복사로 약 +100 µs(실측) |
| I02 | 필터의 gate 주소 검사를 **직행이 아닌 leaf 안**에 둔다 | 번호만으로 결정되는 판정이어야 커널이 캐시한다. getppid +187 ns → +22 ns |
| I03 | read/write 계열은 FD 값과 무관하게 직행, 섬 검사는 close/fcntl/ioctl/dup3만 | 엔진에 가상 FD가 없다 |
| I04 | `mprotect`는 항상 직행 | JIT의 고빈도 호출이고 엔진이 할 일이 없다 |
| I05 | 섬의 빈 칸을 placeholder로 채운다 | 커널이 섬 번호를 게스트에 내주면 게스트가 자기 FD를 닫지 못한다 |
| I06 | launcher/loader 구분은 첫 vestibule mmap의 `EBADF` | placeholder 때문에 handoff 칸이 항상 열려 있다 |
| I07 | 캐시 무효화를 세 사건으로 나누고 디렉터리 삭제는 `ENOENT` 때만 확인 | mkdir/rmdir 반복이 round당 host 호출 7회 → 2회 |
| I08 | vfork child는 engine stack에서 시작 | glibc vfork는 현재 SP를 child stack 인자로 넘긴다 |
| I09 | 새 stack의 clone child는 vestibule에서 engine hook 실행 후 `rt_sigreturn` | `CLONE_CLEAR_SIGHAND` 뒤 handler 재설치 |
| I10 | exec의 `execveat`는 engine stack 반납 후 signal stack에서, 모든 시그널을 막고 수행 | vfork child가 stack 칸을 쥔 채 떠나지 않게, 새 image의 loader가 mask를 복원하기 전에 전달되지 않게 |
| I11 | session ABI 상수는 빌드 시 상수 | 필터가 exec 전에 알아야 하는 값 |
| I12 | target은 hard-float `aarch64-unknown-linux-gnu` | softfloat target 없음. T 경로는 커널이 FP 상태를 보존한다. P 경로 구현 시 재결정 |
| I13 | **설계 §7의 "엔진 구간 지연·되감기"를 창(window) 방식으로 구현**: trap 동안 비동기 시그널은 막고, 멈출 수 있는 호출(대기 가능한 open, connect, sendto)만 guest mask로 열어 둔다. 그 사이 도착한 시그널은 wrapper가 다시 넣고 호출을 EINTR로 끝내며, handler의 `SA_RESTART`에 따라 guest 명령에서 재시작한다 | 처음에는 trap 전체를 열어 두었으나 I21의 frame 손상이 생겼다. 창은 open 한 번에 host 호출 2회(약 0.65 µs)를 더한다 |
| I14 | guest 메모리는 asm 복사 루틴으로만 접근하고, 그 범위의 fault를 `EFAULT`로 바꾼다 | SIGSEGV/SIGBUS는 항상 wrapper로 등록 |
| I15 | 권한 판정은 euid가 아니라 capability로 | setpriv(man-db)가 keepcaps 후 uid를 먼저 바꾼다 |
| I16 | root 의미는 실패한 경우에만 처리한다(EACCES/EPERM 뒤 재시도) | 일반 경로 비용 0. 디렉터리만 실제 mode에 소유자 rwx를 유지 |
| I17 | **hardlink 에뮬레이션은 설계 §9.3의 xattr 대신 stub의 size·mtime과 slot 디렉터리**로 | xattr·host hardlink가 필요 없다. stub 판별은 이미 받은 stat의 mode로, 비용 0. slot 디렉터리 수가 원자적 link 수 |
| I18 | vfork child는 자격 증명·SIGSYS 상태를 복사본에서 바꾸고, 디렉터리·cwd 캐시를 쓰지 않는다. thread id로 추적한다 | 부모와 메모리는 공유하지만 FD 표는 다르다. Go는 여러 스레드에서 동시에 vfork한다 |
| I19 | guest handler는 asm 발판으로 진입한다. 판단은 Rust가 하고, 모든 일반 레지스터를 커널이 준 값으로 되돌려 분기한다 | Go는 handler에서 x28(goroutine)을 읽는다 |
| I20 | vfork child는 자기 engine stack slot에서 준비된 frame으로 시작해 `rt_sigreturn`으로 guest에 돌아간다. 부모가 재개 후 slot을 반납한다 | child가 부모의 engine frame 위로 돌아오며 덮어썼다 |
| I22 | **소유권·mode는 `user.ue2.m` xattr(24바이트)에 기록하고 sticky 비트를 표지로 쓴다.** 표지가 없는 파일은 xattr를 읽지 않는다. 기록된 일반 파일의 host 권한은 `guest|01000|0600`, 디렉터리는 항상 `|0700` | stat 경로 비용 0. sticky는 일반 파일에서 의미가 없다. user xattr 변경에는 쓰기 권한이 필요하다(dpkg는 mode 0으로 만든 뒤 fchown) |
| I23 | 공유 폴더 판정은 host 경로 접두사로, 메타데이터를 바꾸는 호출과 link에서만 한다 | 읽기 경로 비용 0. 공유 폴더에 기록을 남기면 다른 앱·Environment가 이상한 mode를 본다 |
| I24 | `--supervise`의 자식 검색은 `children` 목록, 없으면 `/proc/*/stat` 부모 필드 | `CONFIG_PROC_CHILDREN`이 없는 커널이 있다 |
| I25 | launcher는 `--rootfs`와 모든 bind 원본을 O_PATH로 열어 커널이 붙이는 이름(`/proc/self/fd` link)으로 바꾼 뒤 설정에 기록한다 | 엔진은 커널이 돌려주는 경로(getcwd, procfs link)를 접두사로 게스트 경로에 되돌린다. Android 앱의 data isolation에서는 `/data/user/0/<app>`이 `/data/data/<app>` mount로 보이므로, 제품 경로의 첫 설치에서 dpkg(systemd 설정)가 getcwd·`/etc/machine-id` 실패로 멈췄다(redroid 앱 실행에서 발견) |
| I26 | supervised 세션(`--supervise`/`--kill-on-exit`)은 모든 신호를 기본 동작·차단 없음으로 시작하고, 앱은 유예 뒤 supervisor의 자손 전체를 죽인 다음 supervisor를 죽인다 | Android 앱은 SIGHUP을 무시하고 일부 신호를 막아 두며 guest가 이를 물려받아 hangup이 배경 작업에 닿지 않았다. PRoot는 tracer가 죽으면 모든 tracee가 끝나 이 차이가 드러나지 않았다(redroid 앱 실행에서 발견) |
| I27 | 로더는 프로그램으로 들어가기 직전에 slot 작업 메모리를 `MADV_DONTNEED`로 반납한다 | 로더는 별도 stack이 아니라 커널이 준 초기 stack에서 돌고 slot의 작업 메모리만 쓴다. exec마다 채운 그 페이지가 프로세스 수명 내내 남았다. 비용은 exec당 `madvise` 1회 |
| I28 | 엔진은 위치 독립 실행 파일(static-PIE)로 유지하고 고정 주소 링크는 하지 않는다 | 고정 주소 링크는 엔진 코드의 ASLR을 없애고, 주소 충돌 보호와 APK 검사·적재 방식 변경을 요구한다. 같은 메모리 이득은 I29로 얻었다 |
| I29 | 시스템 호출 표는 번호와 분류만 갖고 이름은 시험 전용 표에 둔다 | 재배치 447개 중 440개가 이름 포인터였고, 자기 재배치가 모든 프로세스에서 그 4쪽을 써서 사본을 만들었다. 표를 읽기 전용 데이터로 옮겨 재배치 130개, 재배치 데이터 2.9 KB(쓰기가 일어나는 `.data`와 같은 쪽)로 줄였다. 프로세스당 약 12 kB |
| I30 | 필터는 `socket(AF_NETLINK, *, NETLINK_AUDIT)`만 `EPROTONOSUPPORT`로 답하고 나머지 `socket`은 그대로 커널로 보낸다 | 실기기(enforcing)에서 Android 정책이 앱의 audit netlink 소켓을 `EACCES`로 막고, shadow의 `groupadd`·`useradd`는 그 오류에 "Cannot open audit interface"로 중단한다. Ubuntu의 `libibverbs1` 설정(`groupadd rdma`)이 사용자 휴대폰에서 실패했다. 커널에 audit이 없을 때의 오류로 답하면 그대로 진행한다. redroid는 SELinux가 꺼져 있어 드러나지 않았다 |
| I31 | **set-user-ID·set-group-ID 비트는 exec에서 가상 자격 증명에 적용하고, `PR_SET/GET_NO_NEW_PRIVS`는 게스트 자신의 플래그로 답한다.** 비트는 마지막에 적재되는 프로그램의 게스트 관점 소유자·mode에서 읽는다(script의 비트는 무시, set-group-ID는 그룹 실행 권한이 있을 때만). 세션 사용자의 파일만 대상이며 공유 폴더(`--share`)는 `nosuid`로 본다. 게스트가 `no_new_privs`를 켰으면 적용하지 않고 exec 뒤에도 유지한다. effective id가 real id와 달라지면 `AT_SECURE`를 1로 준다 | 일반 사용자의 `sudo`가 "The \"no new privileges\" flag is set"으로 실패했다(사용자 보고). 비트가 적용되지 않아 sudo의 effective uid가 0이 아니었고, sudo는 그 이유로 엔진이 필터를 설치하려고 켠 실제 플래그를 가리켰다. 실제 Android UID와 권한은 바뀌지 않는다. 다른 방법: 플래그만 0으로 답하기(sudo가 `nosuid` 오류로 바뀔 뿐 동작하지 않음) |
| I32 | **`/proc/<pid>/status`는 게스트의 `NoNewPrivs`가 실제 값과 다를 때 사본(이름이 `ue2-proc:<경로>`인 읽기 전용 memfd)으로 연다.** 엔진은 그 사본을 원래 파일로 보이게 답한다: procfs 링크는 원래 경로, `fstat`·빈 경로의 `fstatat`/`statx`는 원래 파일의 값. open과 같은 가장 낮은 fd 번호를 쓴다. 다른 프로세스는 실행 파일이 엔진인지로 세션 프로세스를 가리고, 값은 세션 공유 메모리의 프로세스 표(I35)에서 찾는다. 사본은 엔진 안에서 만들어지므로 호출한 스레드 자신의 파일이면 `SigBlk`를 trap frame의 게스트 mask로 고친다. 2026-12-06부터 `Uid`·`Gid`·`Groups`·`Cap*`·`SigIgn`·`SigCgt`도 게스트 관점으로 고치며, 세션 프로세스의 status는 사실상 항상 사본이다 | 세션 필터 설치에 필요한 실제 플래그는 끌 수 없고 read는 엔진을 거치지 않는다. 다른 방법: 읽기 fd 범위를 필터로 trap(모든 read가 커널 필터 cache에서 빠짐), user namespace로 필터를 설치해 실제 플래그를 피하기(Android 앱에서 쓸 수 없다고 보고 채택하지 않음, 측정하지 않음). 대가: open 시점 사본 |
| I33 | **파일 capability는 `user.ue2.c`(지문 24바이트 + 값)에 저장하고, 그런 파일은 항상 메타데이터 표지를 단다.** 지문은 저장 시점의 mtime·크기이며 어긋나면 없는 것으로 본다(Linux는 쓰기·truncate에서 지운다). chown은 지우고(디렉터리 제외), `utimensat`은 지문을 새 시각으로 옮긴다. 디렉터리의 capability는 지문과 무관하다(시각·크기가 항목에 따라 바뀐다). 백업은 `ue2-guest-view-2` 형식으로 담는다(BACKUP_RESTORE.md). exec·chown은 표지가 있는 파일만 xattr를 읽는다. `user.ue2.m` 형식(24바이트, Kotlin 백업이 정확히 읽음)은 바꾸지 않았다. exec 규칙은 커널의 `cap_bprm_creds_from_file`을 따르고, 호스트(Linux 7.0)에서 sudo로 실제 파일 capability를 걸어 비교했다 | 앱은 `CAP_SETFCAP`이 없어 실제 `security.capability`를 쓸 수 없고, 이전에는 `setcap`이 성공처럼 보이고 아무것도 남지 않았다. 다른 방법: open-for-write에서 지우기(대부분의 쓰기용 open에 xattr 조회 1회가 더해지고, 쓰지 않는 열기에서도 지워 Linux와 다름) |
| I34 | **bounding·ambient 집합을 자격 증명에 둔다.** capset(`CAP_SETPCAP`, bounding 밖의 inheritable 거부, ambient는 permitted∩inheritable로 줄어듦), uid 전이(root를 모두 버리면 keepcaps와 무관하게 ambient 비움), exec(파일 capability나 id 변경이 ambient를 지우고, ambient는 일반 프로그램에서 permitted·effective로 유지), `PR_CAPBSET_READ/DROP`, `PR_CAP_AMBIENT`를 커널 규칙대로 처리한다. securebits는 모델링하지 않는다 | 이전에는 bounding은 항상 전체, ambient는 늘 비어 있다고 답했다 |
| I35 | **세션 공유 메모리에 프로세스당 기록(4,096칸)을 두고, 각 프로세스가 자기 기록을 고친다.** 게스트 자격 증명, capability 다섯 집합, 커널이 보여 줄 수 없는 시그널 처리(감싼 시그널과 SIGSYS), 스레드별 `no_new_privs`를 담는다. 칸은 pid에서 시작하는 open addressing(32칸 탐색)이고, 다른 기록은 seqlock으로 읽는다. 새 프로세스·image·자격 증명·capability·sigaction·플래그 변경 때 쓴다. 갓 fork된 child는 lock 없이 쓴다(lock page의 copy-on-write를 피함). 칸이 차면 죽은 프로세스(`kill(pid, 0)`이 `ESRCH`)의 칸을 다시 쓴다 | status·`capget`이 다른 프로세스를 게스트 관점으로 보여 준다. 기록 크기는 320바이트, 쓰는 page만 메모리를 쓴다(12개당 4 KiB, 최대 약 1.3 MiB). 대가: fork·exec마다 공유 page 하나의 첫 접근(이 호스트에서 fork +약 12 µs, 약 4%) |
| I36 | **`no_new_privs`를 스레드 단위로 두고, 모든 clone을 엔진으로 보낸다.** 한 스레드만 있으면 프로세스 전체에, 아니면 그 스레드에만 둔다(16개 넘으면 전체). 새 스레드는 만든 스레드의 값을 따른다. clone child의 시작 frame은 새 stack pointer 아래 512바이트를 비워 둔다 | glibc 스레드(clone3)는 이미 엔진을 거쳤고, 이번에 musl·Go의 clone 스레드도 거친다. Go의 clone은 새 stack pointer 바로 아래에 네 word를 두고 child가 읽어 frame이 덮으면 죽었다(Go 스트레스 fixture로 발견·확인) |
| I37 | **capability가 없는 게스트에게 게스트 관점의 DAC를 적용한다(`ue2_core::dac`, 커널 `generic_permission`·`check_sticky`, ACL 없음).** 검색 권한은 해석기가 각 조회 전에 묻고(`Host::may_search`), 경로별 디렉터리 관점은 프로세스 캐시(32칸, 이름·삭제·디렉터리 소유권·mode 변경 세대로 무효화)에 둔다. 빠른 경로는 모든 구성 요소를 누구나 검색할 수 있는 캐시 디렉터리(항목에 기억), 누구나 검색하는 cwd, `fstat`으로 확인한 dirfd에서만 쓴다. 검사 대상은 세션의 일반 파일·디렉터리뿐이다. root 세션은 capability로 바로 통과해 host 호출이 늘지 않는다(`budget` 군). 최근 읽은 소유권 기록은 inode별로 캐시하고 세션의 기록 쓰기 횟수로 무효화한다 | 앱 사용자가 모든 파일을 소유하므로 일반 게스트 사용자가 root의 파일을 쓸 수 있었다. FIFO·소켓은 기록을 담을 수 없어 root 소유로 보이므로 검사하면 만든 사용자도 못 연다(make jobserver로 발견). 공유 폴더에 적용하면 `/sdcard`가 일반 사용자에게 읽기 전용이 된다. 대가: 일반 사용자 세션의 open·변경 호출에 조회 1회(개발 작업 기준 실행 시간 +약 4.5%) |
| I21 | trap frame은 alternate stack 위에 있을 때 창을 여는 동안 보관했다가 되돌린다. vfork 동안에도 보관한다 | 엔진은 자기 stack에서 돌므로 커널은 중첩된 시그널 frame을 altstack 맨 위, 즉 trap frame 자리에 놓는다 |

## 6. 알려진 결손과 차이

- **P0 미수행.** enforcing SELinux, zygote 상속 필터, 앱 UID, 16 KiB page, 실제 휴대폰에서
  확인한 것이 없다. 상속 필터가 엔진 호출을 막으면 그 호출은 `ENOSYS`가 된다(재귀 방지).
- **제품 연결은 Environment별이다.** `engine = "ue2"`로 만든 Environment만 ue2로 실행한다(§9). 모든
  APK에 엔진이 들어가며, 새 Userspace Linux Environment의 기본 엔진은 4 KiB page 기기에서 ue2(새로
  설치한 앱의 기본 Debian·Ubuntu·Arch 포함), 그 밖의 기기에서 PRoot다. 그 밖의 기기에서는 실험실을 켠
  뒤 "Userspace Linux (ue2)"를 고를 때만 ue2로 만들어진다. 기존 Environment는 바뀌지 않는다. 기기 검증은 redroid(SELinux 비활성)에서만 했다.
- **에뮬레이션된 hardlink의 fd에서 `fstat` nlink는 1로 보인다.** stat/lstat/statx는 정확하다.
  getdents의 `d_ino`는 stub의 inode다.
- **권한 검사는 세션의 일반 파일·디렉터리에만 게스트 관점으로 적용한다(I37).** FIFO·소켓·장치, host가
  소유한 파일(`/dev`·`/proc` bind 등), 공유 폴더는 실제 Android 권한을 따른다. `protected_hardlinks`와 AF_UNIX
  소켓 파일의 쓰기 권한은 검사하지 않는다. 다른 프로세스가 지우고 같은 이름으로 다시 만든 디렉터리의 검색
  권한은, 소유권·mode 변경이나 rename이 없으면 이 프로세스의 캐시가 바뀌기 전 값을 쓸 수 있다.
  기록이 없는 파일은 host mode 그대로 root 소유로 보이므로, 앱이 만들어 bind하는 파일은 Linux와 같은 mode여야
  한다: `/etc/resolv.conf`는 0644, `/dev/shm`은 1777. 앱의 umask(077)로 만든 0600 resolv.conf 때문에 1.8.0에서
  `_apt`가 이름을 풀지 못해 apt 저장소 목록 갱신이 실패했다(1.8.0 이후 수정).
- **기록은 xattr를 지원하는 저장소에서만 남는다.** 지원하지 않으면 chown은 root에게 성공으로만
  보이고 표시는 root 소유 그대로다.
- **guest의 ptrace 디버거**는 trap마다 SIGSYS 정지를 본다(gdb는 `handle SIGSYS nostop noprint pass`).
- **handler가 있는 시그널은 trap 동안 기다린다.** 창이 없는 엔진 호출(예: 아주 느린 원격
  파일시스템의 stat)은 그 시그널로 중단되지 않는다. 기본 동작 시그널도 같다.
- **게스트가 연 `/proc/<pid>/status`는 open 시점의 사본이다(I32).** 같은 fd로 처음부터 다시 읽어도 값이
  바뀌지 않는다. 다른 스레드의 `SigBlk`는 커널 값이라, 그 스레드가 trap 중이면 엔진의 mask가 보인다.
  다른 프로세스의 기록은 세션 프로세스 4,096개까지 둔다(I35). 넘치거나 기록 전이면 그 프로세스는 커널 값으로
  보인다. vfork child의 `SigIgn`·`SigCgt`는 부모의 처리로 보인다.
- **파일 capability가 사라지는 시점은 쓰기 자체가 아니라 mtime·크기의 변화로 판정한다(I33).** 같은 시각
  단위 안에서 크기를 바꾸지 않는 쓰기는 capability를 남긴다. 세션 사용자 소유가 아닌 host 파일과 공유
  폴더(`nosuid`로 봄)의 set-id 비트와 capability는 exec에 적용하지 않고, 그런 파일의 `security.capability`
  호출은 커널로 보낸다.
- **securebits는 모델링하지 않는다.** `PR_GET/SET_SECUREBITS`는 커널로 가고(keepcaps만 따로 둔다),
  `SECBIT_NOROOT`·`SECBIT_NO_CAP_AMBIENT_RAISE` 같은 규칙은 적용하지 않는다.
- **게스트 seccomp, 실제 chroot, `sendmsg` 주소 변환**은 미구현이다.
- **PRoot 형식(`EMULATED`/`LEGACY_EMULATED`) Environment는 열 수 없다.** 변환 도구가 필요하다.

## 7. 다음 단계

1. 제품 연결 나머지(M5 2단계): 16 KiB page 실기기에서 ue2 검증(P0와 함께, link store 형식 포함),
   `native-hardlinks-1` ue2 Environment를 구 앱이 열지 않게 하는 별도 표지. 4 KiB 기기의 기본 ue2와
   새 설치의 기본 Environment는 연결했다. 연결 현황은 §9.
2. P0: enforcing 실기기에서 `tools/rootless/ue2-device-check.sh`를 ue2 세션과 PRoot 세션에서 한 번씩 실행해 보고서를
   비교한다(ADB 없이 앱 터미널에서 실행). 기기 정보(SELinux 도메인, 상속 seccomp 필터 수, page 크기, 주소 폭, CPU
   기능), P0 목록의 시스템 호출·xattr·sticky·exec 매핑·`/proc/<pid>/fd`·BTI/PAC·SIGSYS 차단, 호출 비용, 세션 메모리,
   호환성 항목을 기록한다. redroid에서는 ue2 22/22, 가속 PRoot 20/22(소유권 두 항목)였다. 설치 시간은 앱이
   설치·보완이 끝날 때 단계별로 rootfs의 `/var/lib/terminal-environment/install-timing`에 남기고(엔진 이름 포함,
   `RootlessInstallTimeline`), 스크립트가 마지막 기록을 네트워크 단계(이미지·패키지 내려받기, 목록 갱신)와 나머지로 나눠
   보여 준다. redroid의 새 ue2 Debian 설치는 합계 75.1 s, 네트워크 8.1 s, 나머지 67.0 s였다.
3. P 경로(코드 연결): trap 1.3 µs 제거. FP 상태 처리 결정(I12)이 선행한다.

## 8. 검증 환경과 도구

- Android MCP: redroid에 엔진·제품 PRoot·seed rootfs를 push하고 shell로 실행해 같은 기기에서
  비교했다. replicant의 shell은 메타문자를 막아 device 목록 확인에만 썼다.
- context7, codex_apps: 사용하지 않았다. 외부 라이브러리 의존이 없고 커널 UAPI는 설치된
  헤더로 확인했다.
- 엔진 단독 작업(M1-M4)에서는 제품 코드를 수정하지 않아 canonical Gradle 검증을 적용하지 않았다.
  M5 1단계 연결 뒤의 Gradle 검증은 §9 참고.
- rustfmt가 없어 자동 format 검사는 실행하지 않았다.
- `-C target-feature=-outline-atomics`는 rustc가 경고를 내지만 효과가 있다(outline atomics 심볼 0개).

## 9. 제품 연결 현황

2026-12-01, M5 1단계. 기존 Environment의 동작은 바뀌지 않는다. 모든 빌드가 검토된 엔진을 포함하고,
엔진은 Environment를 만들 때 한 번 기록한다. 2026-12-03부터 새 Environment의 기본 엔진은 기기
page 크기로 정한다: 4 KiB page 기기는 ue2(PRoot는 "Userspace Linux (PRoot)"로 고름), 그 밖의 page
크기는 지금처럼 PRoot이고 실험실(설정 → 실험실 → ue2 엔진 사용, 기본 꺼짐)을 켠 사용자만 ue2를 고른다.
사용자용 문서는 [RUNTIMES.md](RUNTIMES.md#userspace-engine-v2)에 있다. 2026-12-02에 link store(I17)를 연결해,
하드링크를 거부하는 저장소에서도 ue2 Environment를 `ue2-link-store-1` 형식으로 설치한다(아래 표의
link store·host 판독·설치·수명주기 행).

| 영역 | 연결 | 위치 |
| --- | --- | --- |
| 빌드 | 저장소에 커밋한 검토된 payload(`android-runtime/src/main/rootless/ue2/ue2`, `ue2-runtime.json`)를 항상 `lib/arm64-v8a/libue2.so`로 넣는다. `rootlessEngineV2Payload`(절대 경로)는 다른 디렉터리로 바꿀 때만 쓴다. 어느 쪽이든 저장소에 고정한 SHA-256(`android-runtime/rootless-engine-v2.sha256`)과 ARM64 ET_DYN, `PT_INTERP` 없음, LOAD 16 KiB 정렬을 검사한다. `keepDebugSymbols`로 바이트를 보존하고 `.gitattributes`에서 binary로 지정한다 | `android-runtime/build.gradle`, `android-app/build.gradle`, `.gitattributes` |
| BuildConfig | `ROOTLESS_ENGINE_V2_SHA256`(모든 빌드가 ue2를 담으므로 포함 여부 플래그 `ROOTLESS_ENGINE_V2`는 제거했다). 빌드 기본 엔진 속성(`rootlessEngineV2Default`)과 `ROOTLESS_ENGINE_V2_DEFAULT`, `RootlessEngine.forNewEnvironment`는 제거했다 | 같은 곳 |
| 정책 | 새 Userspace Linux Environment의 기본 엔진은 `RootlessEnginePolicy.defaultEngine(pageSize, ue2Included)`: `sysconf(_SC_PAGESIZE)`가 정확히 4096이고 빌드에 ue2가 있으면 `ue2`, 아니면 PRoot(null). page 크기를 읽지 못하면(JVM 시험) PRoot. 기기 값은 `deviceDefaultEngine`으로 한 번 읽는다. 이미 있는 Environment에는 쓰지 않는다 | `rootless/RootlessEnginePolicy.kt` |
| 선택 | `EnvironmentRuntimeMetadata.engine`(`"ue2"` 또는 없음). 값이 있을 때만 JSON에 쓴다. ROOTLESS만 가질 수 있고 모르는 값은 거부한다. 프로필 편집의 "새 실행환경"에서 "Userspace Linux"는 기기 기본 엔진으로 만든다. 4 KiB 기기는 "Userspace Linux (PRoot)"를 바로 뒤에 항상 보이고(PRoot로 기록), 실험실의 ue2 행과 행이 없는 실험실 카테고리(설정 홈·검색)를 숨긴다. 그 밖의 기기는 실험실의 "ue2 엔진 사용"(앱 설정 `labs-ue2-engine`, 기본 꺼짐)을 켜고 빌드에 엔진이 있을 때 "Userspace Linux (ue2)"를 바로 뒤에 보인다. 실험실을 끄면 선택지가 사라지지만 이미 고른 저장 전 초안은 사용자가 바꿀 때까지 유지한다. 초안은 기기 기본 엔진에서 시작하고 화면 재생성 뒤에도 유지한다. 이전·PRoot 백업의 복원, legacy 저장소, 기존 설치의 기본 `env-Debian`/`env-Ubuntu`/`env-Arch`는 PRoot다. ue2 백업의 복원은 실험실 스위치와 관계없이 ue2다 | `session/Environment.kt`, `rootless/RootlessEngine.kt`, `NewEnvironmentRuntime`, `LabsSettings`, `ProfileEditActivity`, `SettingsSearch`, `SettingsActivity`, `SettingsDetailActivity` |
| 첫 실행 기본 | 내장 Debian/Ubuntu/Arch 프로필은 원래 legacy 저장소(배포판별 PRoot backend, ue2 불가)를 쓴다. `EnvironmentRegistry`는 내장 Userspace Linux 프로필을 가진 첫 manifest transaction에서 한 번 결정하고 `builtInRootlessEnvironmentsDecided`를 기록한다. 그때 Environment·프로필 override·저장소(디스크의 legacy 디렉터리 포함)·삭제 기록·legacy 이전·진행 중 복원이 하나도 없고 기기 기본이 ue2일 때만, 프로필마다 UUID 저장소의 ue2 Environment(`env-Debian` 등, 내부 저장소 접근 켬: legacy 기본값과 같음)를 만들고 연결만(`builtInEnvironments`: 프로필 id → runtime·Environment·저장소 id) 기록한다. 내장 프로필 자체는 저장하지 않아 셸 등 기본값은 계속 동적이다. 연결된 Environment 기록이 없으면 legacy 기본으로 돌아간다. 기존 설치는 바뀌지 않는다 | `session/EnvironmentRegistry.kt`, `session/StorageRegistry.kt` |
| 표시 | 런타임 이름은 공통 매핑이 기기 기본 엔진과 비교해 정한다: 기본 엔진은 "Userspace Linux", 다른 엔진은 표시를 붙인다(4 KiB 기기의 PRoot는 "Userspace Linux (PRoot)", 그 밖의 기기의 ue2는 "Userspace Linux (ue2)"). 실행환경 목록·상세, 프로필 편집, 새 세션 프로필 목록에 쓴다 | `ui/RuntimeLabels.kt` |
| 엔진 모델 | `RootlessEngine { Proot(proot, loader), Ue2(executable) }`를 backend·설치 명령·세션 controller·launch spec에 전달한다. ue2가 없는 빌드의 ue2 Environment는 설치 불가·설정 필요로 보고하며 PRoot로 대체하지 않는다. legacy backend는 engine이 없는 Environment만 받는다 | `RootlessDebianBackend`, `RootlessEnvironmentSetup`, `RootlessSessionController`, `VmRuntimeService` |
| launch | 공통 계획(bind 순서, 게스트 cwd, `env -i` 꼬리)을 엔진별로 렌더링한다. PRoot 출력은 바이트 단위로 같다. ue2: `--rootfs`, `--bind`/`--share`(공유 폴더·`/sdcard`), `--cwd`, `--supervise`, `--`. 유지보수 명령은 index 1의 `--kill-on-exit`. PRoot 가속·NSS cache·`nscd`·`PROOT_*` 없음 | `buildRootlessLaunchSpec`, `ue2BindOptions` |
| link store | 저장 형식 `ue2-link-store-1`(`LaunchFormat.UE2_LINK_STORE`)의 Environment는 모든 ue2 실행(설치 단계·세션)에 `--link-store <environment root>/ue2-links`를 준다. 저장소는 0700, rootfs의 형제이며 어떤 bind에도 들어가지 않는다. `native-hardlinks-1`은 저장소 없이 실행한다. PRoot는 이 형식을 거부하고 이 값을 모르는 구 앱은 알 수 없는 표지로 거부한다. 디버그 빌드에서만 시스템 속성 `debug.term.ue2.emulate_links=1`이면 새 ue2 Environment를 이 형식으로 설치하고 저장소에 `.emulate-links`를 남겨 모든 실행에 `--emulate-links`를 더한다(에뮬레이터 시험용, 릴리스 빌드는 읽지 않음) | `RootlessStorageFormat`, `Ue2LinkStore`, `buildRootlessLaunchSpec` |
| host 판독 | rootfs 파일을 host에서 읽는 코드(rootfs·환경 검증의 실행 가능 검사, `resolveRootlessFile`/`readRootlessFile`, 터미널 그래픽 파일 전송, 저장 공간 측정)는 stub(일반 파일, mode `01000`, 크기 > 0)을 알아보고 `<store>/<object 16진수>/data`를 읽는다. Kotlin은 stub과 저장소를 만들거나 바꾸지 않는다 | `Ue2LinkStore.hostFile`, `GraphicsMediaResolver`, `StorageRegistry` |
| 사전 조건 | `NATIVE` 또는 `UE2_LINK_STORE` 저장 형식만, 정규화된 절대 경로, 게스트 경로에 `:` 없음, bind+share 32개 이하, PRoot 실험 옵션 거부. 모두 명시적 오류이며 잘라내지 않는다 | 같은 곳 |
| 수명 | 종료 요청은 SIGHUP·SIGTERM(supervisor가 세션에 전달) → 최대 2초 → SIGKILL | `RootlessSessionController.terminate/close` |
| 설치 | 내려받기 전에 하드링크를 시험해 유지되면 `NATIVE`(압축 해제 뒤 기존 preferred `NATIVE` 경로로 다시 확인), 거부되면 `UE2_LINK_STORE`를 고른다. 복원 데이터 표지가 있으면 그것이 우선이며 ue2가 열 수 없는 값은 내려받기 전에 거부한다. link store 설치에서는 압축 해제 전에 저장소를 만들고, 추출기가 tar hardlink를 직접 만들지 않고 검증·정렬만 한 뒤 디렉터리 mode 복원 전에 엔진 명령 하나(`ue2 --rootfs <staging> --link-store <store> --kill-on-exit -- /bin/sh -c '…ln -- target link…'`, 게스트 경로 쌍 목록 `/.terminal-hardlinks`, 끝나면 삭제)로 만든다. 실패하면 설치가 실패하고, 게시되지 않은 시도의 저장소는 지운다 | `RootlessBootstrapper`, `RootlessArchiveExtractor`, `Ue2LinkStore.applyHardLinks` |
| 수명주기 | 이미지 제거는 저장소도 지운다. 홈을 남기는 제거와 손상된 rootfs의 재설치(저장소 삭제)는 먼저 홈의 stub을 저장소의 데이터를 담은 일반 파일로 되돌린다(옆에 쓰고 이름을 바꿔 덮음, 같은 객체의 이름들은 별도 사본이 됨). git처럼 link(2)로 파일을 저장하는 프로그램이 홈에 stub을 만들기 때문이다(redroid 앱 검증에서 발견). stub의 데이터가 없을 때만 아무것도 지우기 전에 거부한다. 홈 밖에서 stub이 생길 수 있는 유일한 비공유 bind인 `tmp/graphics-shm`(`/dev/shm`)은 저장소와 함께 지운다. 저장소는 홈·`graphics-shm` 다음에 마지막으로 지워 중단된 제거가 저장소를 남기게 한다. 객체 번호는 재사용되는 host inode 번호이므로, 새 link store 설치는 내려받기 전에 홈에 이전 저장소의 stub이 남아 있으면 거부하고 `graphics-shm`은 비운다. 저장소만 남은 경우는 재설치 정리에서 지운다. 네이티브 하드링크 이전은 이 형식을 거부한다 | `removeRootlessImage`, `cleanupIncompleteRootlessInstall`, `RootlessNativeMigration` |
| 백업 | 게스트 관점으로 기록한다: manifest `version` 2, `engine` `"ue2"`, `storageFormat` `ue2-guest-view-1`(구 앱은 버전에서 거부). 기록(`user.ue2.m`, 표식이 있을 때만 `getxattr`, `ENODATA` 외 오류는 백업 실패)이나 엔진 `meta::view`와 같은 기본 관점, stub은 객체 데이터로 읽고, 객체·inode 하나의 이름들은 본문 하나와 hardlink 레코드로 쓴다. 기본 관점과 다른 항목만 앞에 guest 레코드(type 5)를 둔다. rootfs 저장 형식 표지는 넣지 않는다. 데이터 백업은 홈에 기록·하드링크가 있으면 거부한다. 복원은 항상 새 ue2 Environment를 만들고(ue2 없는 빌드는 거부, PRoot로 복원하지 않음) Kotlin은 일반 파일만 풀며, 새 설치처럼 형식을 고른 뒤 홈을 `/root`에 bind한 엔진 명령 하나(`/.terminal-ue2-restore` 목록: `ln`, `mknod`, `chown -h`, `chmod` 순)로 적용하고 게스트 관점을 다시 읽어 확인한다. 실패하면 게시되지 않은 staging을 지운다. 자세한 형식은 [BACKUP_RESTORE.md](BACKUP_RESTORE.md#userspace-engine-v2-ue2-environments) | `Ue2GuestMetadata.kt`(`Ue2GuestView`, `Ue2RestorePlan`, `Ue2RestoreSupport`), `TermBackupArchive`, `BackupManifest`, `EnvironmentRestore`, `EnvironmentBackupJobs` |
| 진단 | 엔진 상세에 "Userspace 엔진 v2(ue2)" 행: 포함 여부, 실행 가능 여부, 고정 SHA-256 | `RootlessEngineInfo`, `DiagnosticsScreens` |

엔진을 갱신하고 APK를 확인하기:

```sh
python3 tools/rootless/prepare-engine-v2.py --output android-runtime/src/main/rootless/ue2
# ue2-runtime.json의 sha256을 android-runtime/rootless-engine-v2.sha256에 쓴다(검토 후 함께 커밋)
./gradlew :android-app:assembleDebug
python3 tools/rootless/prepare-engine-v2.py --verify-apk android-app/build/outputs/apk/debug/android-app-debug.apk \
    --description android-runtime/src/main/rootless/ue2/ue2-runtime.json
```

다른 payload로 시험할 때만 `-ProotlessEngineV2Payload=/abs/dir`를 준다. 새 Environment의 기본 엔진은
빌드가 아니라 기기 page 크기로 정한다(위 정책 행).

검증(1단계 당시, 속성으로 넣던 시기): `:android-runtime:testDebugUnitTest`를 속성 없이·있게 각각 통과했다(`RootlessUe2LaunchSpecTest`,
`EnvironmentEngineTest`, ue2 설치 명령, 허용 목록, 진단 JSON 포함). `:android-app:assembleDebug`도
두 구성 모두 성공했고, 플래그 APK의 `libue2.so` SHA-256이 pin과 같다.

### 9.1 redroid 앱 검증

Android 15 redroid(SELinux 비활성, 호스트 커널 공유)에 플래그 APK를 별도 패키지
(`dev.terminal.app.debug.ue2probe`, 저장소 밖 Gradle init script로 applicationId만 바꿈)로 설치하고
실제 앱 화면을 adb 입력으로 조작했다.

| 단계 | 결과 |
| --- | --- |
| 설치 | `nativeLibraryDir/libue2.so`가 pin과 같은 SHA-256이고 실행된다(`--version`) |
| Environment 생성 | 프로필 편집의 "새 실행 환경"(Userspace Linux, Debian)이 registry에 `"engine":"ue2"`로 기록됨. 기본 `env-Debian` 등은 legacy 저장소라 PRoot |
| 설치 | 앱이 `libue2.so --kill-on-exit --rootfs … -- /usr/bin/env -i …`로 설치 단계를 실행. 첫 시도는 dpkg의 systemd 설정에서 실패(getcwd, `/etc/machine-id`) → I25로 수정 후 재시도에서 설치 완료 |
| 세션 | `libue2.so … --cwd /root --supervise -- /usr/bin/env -i … /bin/bash -l`, 프롬프트 `root@localhost:~#`. 터미널 입력으로 실행한 점검: `id -u` 0, `/proc/self/exe`·cwd가 guest 경로, Debian 13.8, hardlink 수 2, `useradd`·`chown alice` 유지, `apt-get install cowsay` 후 실행, python3 |
| 종료 | 처음에는 배경 작업(`sleep &`, `nohup sleep &`)이 init에 입양되어 남았다. 원인은 앱 프로세스가 SIGHUP을 무시하고 일부 신호를 막아 둔 상태를 guest가 물려받은 것. 세션 시작 시 신호 상태 초기화(엔진)와 유예 뒤 세션 트리 전체 종료(`Ue2SessionTree`)로 고쳤고, 재확인에서 일반 배경 작업은 hangup으로, `nohup` 작업은 유예 뒤 종료되어 약 2.1초 뒤 세션 프로세스가 하나도 남지 않았다 |

출하 구성(가속 PRoot payload + `rootlessStdioBuffer=true` + ue2)으로 만든 같은 APK에서 같은 네트워크로
Debian을 새로 설치해 비교했다(각 1회, 내려받기 포함, Install 누름부터 세션 프롬프트까지).
두 payload의 APK 검증(`prepare-release-runtime.py --verify-apk`, `prepare-engine-v2.py --verify-apk`)과
그 구성의 `:android-runtime:testDebugUnitTest`도 통과했다.

| 항목 | 가속 PRoot(기본 `env-Debian`) | ue2(`env-Debian (3)`) |
| --- | --- | --- |
| 앱 경로 설치 시간(첫 비교) | 127 s | 80 s |
| 앱 경로 설치 시간(반복, 번갈아 3회씩: 새 프로필의 "새 실행환경", 같은 출하 구성 APK에서 ue2 기본값만 다름) | 127, 134, 126 s → 중앙값 127 s | 79, 79, 85 s → 중앙값 79 s |
| 대화형 세션 PSS | tracer 1,022 kB + bash 4,560 kB + NSS 캐시 PRoot 1,083 kB = 6.67 MB | supervisor 216 kB + bash 5,920 kB = 6.14 MB |

bash PSS 차이(5.9 대 4.6 MB)의 대부분은 엔진 비용이 아니라 공유 계산이다. PRoot 실행환경에서는 libc·locale 파일을
다른 프로세스와 나눠 써 PSS가 절반으로 잡히고, 새 ue2 실행환경에서는 bash 혼자 써 전부 잡힌다. smaps로 나눈 엔진 자체의
프로세스당 비용은 `libue2.so` 244 kB RSS(프로세스 간 공유되는 코드, 이 bash의 PSS 134 kB)와 엔진 익명 메모리 약 128 kB이며,
PRoot는 대신 세션마다 tracer(약 1 MB)와 실행환경마다 NSS 캐시 프로세스(약 1 MB)를 둔다. 프로세스가
많은 세션의 비교는 §4.2다.

**같은 rootfs에서 엔진만 바꾼 메모리(앱 UID, `run-as`, 한 번에 한 엔진, 2회 반복 ±10 kB).** PSS 합계:

| 세션 | ue2 | PRoot |
| --- | --- | --- |
| bash + sleep 1개 | 3,472–3,496 kB(엔진 프로세스 없음) | 4,116–4,128 kB(tracer 약 1,025 kB 포함) |
| bash + sleep 21개 | 6,629 kB(로더 작업 메모리 반납 전 6,885–6,901 kB) | 6,134–6,151 kB |

ue2는 프로세스마다 엔진 메모리(엔진 데이터의 재배치 페이지·엔진 stack slot·신호 stack, 약 100 kB 중 PRoot보다 약
55 kB 많음)를 갖고, PRoot는 세션마다 tracer 약 1 MB를 갖는다. 그래서 프로세스 약 10개 이하인 세션은 ue2가,
그보다 많은 세션은 PRoot가 메모리를 덜 쓴다. 로더가 exec마다 채우는 slot 작업 메모리를 프로그램 진입 전에 반납해
프로세스당 약 12 kB를 줄였다(I27). 남은 차이를 더 줄이려면 경로 버퍼 구조나 재배치 방식을 바꿔야 한다.

**제품 실행 구성 그대로의 메모리.** 앱의 실제 세션(가속 PRoot Debian (7), ue2 Debian (8))에서 명령줄과 환경을 그대로
가져와 셸만 작업으로 바꿔 실행했다(같은 실행환경, 2회씩, ±10 kB).

| 세션 | ue2 | 가속 PRoot(faststat preload, NSS 캐시 제외) |
| --- | --- | --- |
| bash + sleep 1개 | 2,800–2,808 kB | 3,103–3,112 kB |
| bash + sleep 21개 | 6,866–6,870 kB | 6,665–6,687 kB |
| 위 두 줄 이후: 로더 작업 메모리 반납(I27) 엔진, 1개 / 21개 | 2,656–2,660 / 6,576–6,586 kB | 3,231–3,233 / 6,686–6,699 kB |
| 재배치 제거(I29) 엔진, 21개(별도 파일로 실행해 코드 공유 없이 약 130 kB 불리함) | 6,453–6,481 kB | 같음 |

현재 엔진(I27·I29)은 프로세스 2개와 22개 모두 가속 PRoot보다 적게 쓴다(NSS 캐시 제외). 첫 두 줄은 그 전 엔진의 값이다.
가속 PRoot도 프로세스마다 preload 메모리를 가지므로 그 전 엔진의 프로세스당 차이는 약 25 kB였다. 가속 PRoot는 이와 별도로 실행환경마다
NSS 캐시 PRoot 프로세스(약 1 MB)를 띄우므로, 그것까지 넣으면 같은 실행환경의 프로세스가 약 50개를 넘을 때까지 ue2가 덜 쓴다.
`sleep` 한 개의 private dirty는 ue2 172 kB, 가속 PRoot 120 kB이며, ue2 쪽은 slot 32 kB, 엔진 데이터 24 kB(재배치되는
`.data.rel.ro` 4쪽이 대부분), 작은 익명 영역이다. 재배치 페이지의 대부분은 시스템 호출 표의 이름 포인터였고, 이를 표에서 빼 위치 독립과 ASLR을 유지한 채 없앴다(I29).

**호환성(앱 터미널 세션 안에서 같은 점검 스크립트, 14항목).** 패키지 관리자로 gcc·make·git·curl·perl·python 설치,
pthread C 프로그램 빌드·실행(make), git commit, TLS(curl), python(sqlite3·ssl·subprocess), perl, 신원(`id`·
`/proc/self/exe`·cwd), `useradd`+`su`, 사용자에게 `chown` 후 유지, tar의 소유권 보존, hardlink, symlink, `ps -e`,
파이프·신호.

| 실행환경 | 결과 |
| --- | --- |
| ue2 Debian 13(새 실행환경) | 14/14 |
| ue2 Ubuntu 24.04 LTS(앱에서 설치 150 s) | 14/14 |
| ue2 Arch Linux ARM(앱에서 설치 143 s) | 14/14 |
| 가속 PRoot Debian 13(같은 경로로 만든 새 실행환경) | 12/14: `chown` 후 소유자 유지와 tar 소유권 보존 실패(PRoot의 fake root는 소유권을 저장하지 않음) |

redroid는 enforcing SELinux도, zygote의 seccomp 필터도 없으므로 P0를 대신하지 않는다.

### 9.2 실기기 결과(P0 일부)

2026-12-02, 사용자 휴대폰: Android 16 커널 `6.12.69-android16-6`(4 KiB page), 앱 도메인
`u:r:untrusted_app_34:s0:…`, `Seccomp_filters: 2`(zygote 필터 + 엔진 필터), CPU `sve paca pacg bti`. 출하 구성 디버그
APK(가속 PRoot + ue2)를 설치해 Ubuntu 24.04 실행환경 두 개(PRoot, ue2)에서 `ue2-device-check.sh`를 실행했다.

| 항목 | ue2 | 가속 PRoot |
| --- | --- | --- |
| P0 항목 11개(시스템 호출·감사 소켓·xattr·sticky·SIGSYS 차단·앱 저장소 exec·`/proc/<pid>/fd`·BTI/PAC·신호) | 11/11 | 11/11 |
| 호환성 12항목 | 12/12 | 10/12(chown 유지, tar 소유권) |
| 세션 PSS, 프로세스 4개 / 24개(NSS 캐시 PRoot 제외) | 4,555 / 8,131 kB | 4,509 / 7,982 kB |
| 설치(앱 기록, ue2만) | 155.4 s(네트워크 60.8 s, 나머지 94.6 s) | 기록 없음(이전 APK로 설치) |
| 호출 비용 | 측정 안 됨(스크립트가 패키지 설치 전에 perl `Time::HiRes`를 썼음, 순서 수정) | stat 55.5 µs, open+close 161 µs, fork+exec 3.2 ms |

- 이 기기에서 처음 드러난 결함: Android 정책이 앱의 audit netlink 소켓을 막아 Ubuntu `libibverbs1` 설정의 `groupadd`가
  중단됐다(I30으로 수정, 위 결과는 수정 후).
**2차 실행(같은 기기, 새로 설치한 Ubuntu 실행환경 두 개, 스크립트 순서 수정 후).**

| 항목 | ue2 | 가속 PRoot |
| --- | --- | --- |
| 설치 전체(앱 기록) | 155.4 s | 273.5 s |
| 설치 중 네트워크 제외 | 94.6 s | 229.1 s |
| 패키지 설치 / 업그레이드 단계 | 34.2 s / 26.6 s | 103.0 s / 80.9 s |
| 압축 해제(앱이 수행, 엔진 무관) | 27.1 s | 28.8 s |
| getppid / stat / open+close | 0.40 / 3.62 / 11.72 µs | 0.60 / 59.82 / 174.41 µs |
| fork+wait / fork+exec | 0.56 / 1.52 ms | 0.87 / 4.34 ms |
| 세션 PSS, 프로세스 4개 / 24개 | 4,582 / 8,136 kB | 5,545 / 8,804 kB |
| 호환성 | 23/23 | 21/23(chown 유지, tar 소유권) |

실기기에서 ue2는 네트워크를 뺀 설치가 2.4배, 패키지 단계가 3배, 경로 호출이 약 15배, fork+exec가 2.9배 빠르고,
호환성 항목이 2개 더 많다. 세션 메모리는 1차 실행에서 ue2가 1–2% 많았고 2차에서는 8–17% 적어, 같거나 적다고 본다.
이 PRoot 실행환경에는 세션 밖 보조 프로세스(NSS 캐시)가 없었다.

**백업·복원 왕복(redroid 앱, 2026-12-03).** ue2 Debian 실행환경에 다른 사용자 소유 파일(rootfs와 홈), setuid, mode 0
디렉터리·파일, 이름 3개의 hardlink 묶음, 절대·비정규 symlink 대상, 문자 장치(1:3)를 만들고 앱 화면에서 전체 백업(148 MB)
→ 새 실행환경으로 복원했다. 게스트에서 본 `stat`·`readlink`·내용 해시 목록(24줄)이 원본과 같았다. 이 과정에서 백업
이름의 역슬래시를 거부하던 기존 검사(systemd의 `system-systemd\x2dcryptsetup.slice` 같은 이름이 있는 전체 백업은
PRoot도 복원 실패)를 고쳤다.

**16 KiB page 메모리 추정(redroid, 2026-12-03, 실기기 없음).** `tools/rootless/page16-estimate.py`는 같은 사용자 프로세스의
`/proc/<pid>/pagemap`(4 KiB마다 present·exclusive 비트)을 16 KiB 창으로 묶어, 창 안의 4 KiB 하나라도 있으면 그 16 KiB가
올라오고, 하나라도 exclusive면 16 KiB가 private 사본이 된다고 보고 계산한다(공유 부분은 smaps의 공유 비율 유지).
제품 실행 구성 replay(ue2 Debian (8), 가속 PRoot Debian (7))를 두 대상과 파일을 공유하지 않는 세 번째 rootfs(Ubuntu)의
분석기로 각 2회 측정했다(±20 kB 일치). 분석기를 대상과 같은 rootfs에서 돌리면 bash·libc 페이지가 공유되어 그쪽 엔진이
유리해지므로 피했다.

| 세션 PSS | ue2 4 KiB(측정) → 16 KiB(추정) | 가속 PRoot 4 KiB → 16 KiB |
| --- | --- | --- |
| bash + sleep 1개 + 엔진 | 3,942 → 4,536 kB | 4,966 → 6,318 kB |
| bash + sleep 21개 + 엔진 | 7,142 → 12,053 kB | 7,669 → 12,816 kB |
| 프로세스 하나(sleep)당 | 246 → 463 kB(×1.9) | 205 → 392 kB(×1.9) |
| 엔진 프로세스(supervisor / tracer) | 160 → 256 kB | 1,220–1,550 → 2,120–2,500 kB |

16 KiB에서도 두 엔진의 프로세스당 메모리는 같은 비율(약 1.9배)로 늘고, PRoot의 tracer는 더 커진다. ue2는 2개
세션에서 28%, 22개 세션에서 6% 적을 것으로 추정되며(4 KiB에서는 21%, 7%), 이 측정 조건에서 두 엔진이 같아지는 지점은
4 KiB와 16 KiB 모두 프로세스 약 30–35개다(가속 PRoot의 실행환경별 NSS 캐시는 제외). 실제 16 KiB 커널은 매핑 배치가 달라
값은 추정이며, 동작 여부는 이 방법으로 확인할 수 없다.

**4 KiB 기본 전환 검증(redroid 앱, 2026-12-03).** 앱 데이터를 지운 새 설치(page 4096)에서 첫 실행의 기본 `env-Debian`·
`env-Ubuntu`·`env-Arch`가 UUID 저장소의 ue2 Environment로 만들어졌고, 새 세션 목록에는 표시 없는 "Userspace Linux"로
보였다. 설정 홈에 실험실이 없었고, 런타임 선택지는 Android Native·Userspace Linux·Userspace Linux (PRoot)였다. 기본
Debian 프로필을 설치(앱 기록 79.1 s)하자 세션이 `libue2.so`로 실행됐다.

**기본 엔진 결정(2026-12-02, 사용자).** 실기기 결과를 보고 ue2는 실험실 옵션으로 유지한다. 기본 전환 전에 ue2 실행환경의
백업·복원(소유권 기록과 링크 저장소 포함)과 다른 기기(특히 16 KiB page 기기)에서의 같은 점검을 마친다.

**기본 엔진 결정(2026-12-03, 사용자): 4 KiB page 기기에서 ue2 기본.**

- 문제와 상태: 4 KiB page 실기기에서 ue2가 설치·경로 호출·fork+exec가 더 빠르고 호환성 항목이 더 많았으며, 세션 메모리는
  같거나 적었다(§9.2). 백업·복원 왕복도 확인했다. 16 KiB page 기기는 메모리 추정만 있고 실기기 동작은 확인하지 않았다.
- 결정: 새 Userspace Linux Environment의 기본 엔진은 4 KiB page 기기에서 ue2, 그 밖의 page 크기에서 PRoot다. 4 KiB
  기기의 새 설치는 내장 Debian/Ubuntu/Arch 프로필도 ue2 Environment로 시작한다. PRoot는 4 KiB 기기에서도
  "Userspace Linux (PRoot)"로 계속 고를 수 있고, 16 KiB 기기는 실험실에서 ue2를 고른다.
- 대안: (1) 모든 기기 ue2 기본: 16 KiB 실기기 미확인이라 보류. (2) 실험실 유지: 측정된 이점을 기본 사용자에게 주지 못한다.
  (3) 기존 기본 Environment 전환: 설치된 rootfs·홈을 옮기거나 다시 설치해야 하고 엔진 불변 원칙과 어긋나 하지 않는다.
  (4) 첫 실행 기본 Environment를 legacy 저장소에 ue2로 기록: legacy 경로는 배포판별 PRoot backend·legacy 작업공간·이전
  로직이 가정하는 곳이라 대신 사용자가 만든 Environment와 같은 UUID 저장소에 만들고 내장 프로필에 연결만 한다.
- 제한: 결정은 한 번이고 이미 있는 설치(기존 기본 Environment 포함)는 PRoot 그대로다. legacy 호환 진입점(`createSession`
  runtime 직접 요청)은 여전히 legacy 저장소를 쓴다. 16 KiB page 실기기 확인은 남았다.
- 호환성: 구 앱은 `builtInEnvironments`를 몰라 내장 프로필을 legacy 저장소로 보고 새 legacy Environment를 만든다. ue2
  Environment는 그대로 남지만 `native-hardlinks-1` 형식이면 구 앱이 PRoot로 열 수 있다(아래 구 앱 downgrade).

- 1차 실행 메모리는 세션만 보면 ue2가 1–2% 많았다. 가속 PRoot는 실행환경마다 세션 밖에 NSS 캐시(PRoot 프로세스와 `nscd`)를
  띄우며, redroid 앱 세션에서 2개 프로세스 2,594 kB였다. 점검 스크립트는 이제 같은 rootfs를 쓰는 세션 밖 엔진 프로세스와
  그 자손을 "환경 보조 프로세스"로 따로 합산한다.
- P0 중 상속 필터가 막는 호출의 전체 목록(1)과 K/P/T 단위 비용(4), 16 KiB page 기기(5)는 남았다.

남은 제한:

- **구 앱 downgrade.** `native-hardlinks-1` ue2 Environment는 별도 저장 표지가 없어 `engine`을
  모르는 구 앱이 PRoot로 연다(기록된 소유권은 보이지 않음). 구 앱이 registry를 다시 쓰면 필드가
  사라진다. `ue2-link-store-1` Environment는 구 앱이 표지를 거부해 열지 않는다.
- **link store는 기기에서 아직 확인하지 않았다.** 하드링크를 거부하는 실기기(P0)와 디버그 스위치를
  켠 에뮬레이터의 설치·세션 검증은 별도로 해야 한다. 단위 시험은 stub 판별, 형식 선택, 실행 인자,
  추출기의 hardlink 넘김, 목록·명령 생성, 제거 경로를 다룬다.
- **공유 파일은 옮기지 않는다.** 기존 이름이 공유 폴더(`--share`), 단일 파일 bind(`/etc/resolv.conf`,
  USB client), rootfs와 디렉터리 bind 밖에 있으면 강제 모드에서도 에뮬레이션하지 않는다. 그런 파일을
  저장소로 옮기면 다른 Environment·앱이 stub만 보게 되고 이 Environment를 지울 때 데이터가 사라지기
  때문이다. 휴대폰에서는 host가 거부하므로 `ln /mnt/<공유>/f ~/f`는 `EACCES`로 실패한다(`tests/run.sh`).
- **공유 폴더로 옮긴 stub.** 공유 폴더 안에서는 에뮬레이션하지 않지만, 게스트가 rootfs의 stub을
  같은 파일 시스템의 공유 폴더로 `rename`하면 stub이 그대로 옮겨진다. 그 데이터는 이
  Environment의 저장소에 있어 다른 런타임은 읽지 못한다(앱의 공유 폴더 복사는 권한 오류로
  실패한다).
- **에뮬레이션된 hardlink의 fd `fstat` nlink는 1**(§6), getdents의 `d_ino`는 stub의 inode다.
- **종료.** supervisor에 SIGKILL이 가면 주 자식만 끝나고 입양된 daemon은 남을 수 있다. 그래서
  SIGHUP과 SIGTERM을 먼저 보낸다(대화형 bash는 SIGTERM을 무시하고 SIGHUP으로 끝난다).
  supervisor는 신호를 막아 둔 채 `rt_sigtimedwait`로 하나씩 받으므로 연달아 보낸 신호도 모두
  전달된다(`tests/run.sh`의 연속 신호 검사).
  `--supervise`는 모든 자손을 기다리므로 `nohup` daemon이 남은 세션은 2초 뒤 끝나며, 그때
  supervisor의 자손 전체를 죽인 뒤 supervisor를 죽인다(PRoot의 exit-kill과 같은 결과, §9.1).
- **CI.** CI는 ue2를 소스에서 빌드하지 않는다. 저장소에 커밋한 검토된 payload(pin 검증)를 모든
  빌드가 그대로 넣는다.
