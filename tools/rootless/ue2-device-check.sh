#!/bin/bash
# Userspace engine (ue2) device check, run inside a TERM Userspace Linux terminal session.
#
#   bash ue2-device-check.sh [--quick]
#
# Run it once in a "Userspace Linux (ue2)" session and once in a plain "Userspace Linux"
# (PRoot) session of the same distribution, on the phone itself. It needs no ADB and no
# root. The report is printed and saved to ~/ue2-device-report.txt; send both reports back.
#
# What it records (design docs/USERSPACE_ENGINE_V2_DESIGN.md §13, P0 list):
#   device facts (kernel, page size, address bits, SELinux domain, inherited seccomp),
#   system calls the engine relies on, xattr and sticky bit storage, exec mappings,
#   /proc/<pid>/fd reads, BTI/PAC binaries, a blocked SIGSYS, the per-call cost of
#   common system calls, the session's memory, and the compatibility checks.
# --quick skips the package installation step.
set -u
report=~/ue2-device-report.txt
exec > >(tee "$report") 2>&1
quick=${1:-}
pass=0 fail=0
check() { # name, command...
    local name=$1 out
    shift
    if out=$("$@" 2>&1); then echo "PASS $name"; pass=$((pass + 1))
    else echo "FAIL $name: $(printf '%s' "$out" | tail -3 | tr '\n' ' ')"; fail=$((fail + 1)); fi
}
perl_ok() { command -v perl >/dev/null && perl -MPOSIX -e 1 2>/dev/null; }

echo "== ue2 device check $(date -u +%Y-%m-%dT%H:%M:%SZ)"
# The engine process is the nearest ancestor that is ue2's supervisor or PRoot's tracer.
ppid_of() { sed 's/.*) //' /proc/$1/stat 2>/dev/null | cut -d' ' -f2; }
engine_pid=$$ engine=
while [ -n "$engine_pid" ] && [ "$engine_pid" -gt 1 ]; do
    case $(cat /proc/$engine_pid/comm 2>/dev/null) in
        libue2.so|ue2) engine=ue2; break ;;
        libproot.so|proot) engine=proot; break ;;
    esac
    engine_pid=$(ppid_of $engine_pid)
done
[ -n "$engine" ] || engine=unknown
. /etc/os-release 2>/dev/null
echo "engine: $engine (pid $engine_pid)   distro: ${PRETTY_NAME:-?}"
echo "kernel: $(uname -r)   machine: $(uname -m)   page size: $(getconf PAGESIZE)"
echo "highest user address: $(awk '{split($1,a,"-"); print a[2]}' /proc/self/maps | sort | tail -1)"
echo "selinux domain: $(tr -d '\0' < /proc/self/attr/current 2>/dev/null || echo unreadable)"
echo "selinux enforce: $(cat /sys/fs/selinux/enforce 2>/dev/null || echo unreadable-from-app)"
grep -E '^(Seccomp|Seccomp_filters|NoNewPrivs):' /proc/self/status | tr '\t' ' '
echo "cpu features: $(grep -m1 -i '^Features' /proc/cpuinfo | grep -oE '\b(bti|paca|pacg|sve|mte)\b' | tr '\n' ' ')"

echo "== P0 items"
if perl_ok; then
    # (1) system calls the engine depends on, and what the inherited filter does with them.
    check renameat2-exchange perl -e '
        open F,">/tmp/p0a"; close F; open F,">/tmp/p0b"; close F;
        my ($a, $b) = ("/tmp/p0a", "/tmp/p0b");
        my $r = syscall(276, -100, $a, -100, $b, 2); $r == 0 or die "renameat2: $!"'
    check memfd_create perl -e 'my $n = "p0"; my $fd = syscall(279, $n, 1); $fd >= 0 or die "memfd_create: $!"'
    # Android denies apps the audit netlink socket; shadow's groupadd aborts unless the
    # error says the kernel has no audit (EPROTONOSUPPORT and friends).
    check audit-socket-unsupported perl -e '
        socket(my $s, 16, 3, 9) and die "audit socket opened";
        $!{EPROTONOSUPPORT} || $!{EINVAL} || $!{EAFNOSUPPORT} or die "audit socket: $!"'
    check prctl-get-seccomp perl -e 'my $r = syscall(167, 21, 0, 0, 0, 0); print "mode $r\n"; $r >= 0 or die "$!"'
    # (3) user.* extended attributes and the sticky bit on a regular file.
    check user-xattr perl -e '
        open F,">/tmp/p0x"; close F;
        my ($p, $n, $v) = ("/tmp/p0x", "user.ue2check", "v");
        syscall(5, $p, $n, $v, 1, 0) == 0 or die "setxattr: $!"'
    check sticky-regular-file sh -c 'touch /tmp/p0s && chmod 1644 /tmp/p0s && [ "$(stat -c %a /tmp/p0s)" = 1644 ]'
    # (9) a guest that blocks SIGSYS must still be served.
    check blocked-sigsys perl -MPOSIX -e '
        sigprocmask(SIG_BLOCK, POSIX::SigSet->new(SIGSYS)) or die; system("true") == 0 or die "exec failed"'
else
    echo "SKIP perl-based checks (perl with POSIX is missing)"
fi
# (2)(6) programs and shared libraries mapped from app storage, exec under the engine.
check exec-dynamic sh -c '/bin/true && ldd /bin/ls >/dev/null'
# (7) reading /proc/<pid>/fd links of the same user.
check proc-fd-links sh -c 'ls -l /proc/$$/fd >/dev/null && readlink /proc/self/fd/0 >/dev/null'
# (8) distribution binaries built with branch protection.
check bti-pac-binaries sh -c '/bin/ls / >/dev/null && /usr/bin/env true'
# Signals delivered while system calls are in flight.
check signal-storm sh -c 'n=0; trap "n=\$((n+1))" USR1; for i in $(seq 200); do kill -USR1 $$; done; [ $n -ge 1 ]'

echo "== installation time (recorded by the app; latest entry)"
timing=/var/lib/terminal-environment/install-timing
if [ -f "$timing" ]; then
    awk '/^#/ { entry = $0 "\n"; network = 0; next }
         { entry = entry $0 "\n" }
         /^(DOWNLOAD|PACKAGE_INDEX|PACKAGE_DOWNLOAD) / { network += $2 }
         /^TOTAL / { total = $2; last = entry; net = network }
         END { printf "%s", last; printf "network-bound %.1f s, other %.1f s\n", net, total - net }' "$timing"
else
    echo "no timing recorded (installed by an app version without it)"
fi

echo "== memory (PSS, kB)"
# The root file system the engine runs, from its command line (-r for PRoot, --rootfs for ue2).
engine_rootfs=$(tr '\0' '\n' < /proc/$engine_pid/cmdline 2>/dev/null | awk 'take { print; exit } $0 == "-r" || $0 == "--rootfs" { take = 1 }')
# Other engine processes serving the same Environment outside this session, such as
# accelerated PRoot's NSS cache (a PRoot process running nscd); ue2 has none.
helpers=
for pid in $(ls /proc | grep -E '^[0-9]+$'); do
    [ "$pid" = "$engine_pid" ] && continue
    case $(cat /proc/$pid/comm 2>/dev/null) in libue2.so|ue2|libproot.so|proot) ;; *) continue ;; esac
    [ -n "$engine_rootfs" ] && tr '\0' '\n' < /proc/$pid/cmdline 2>/dev/null | grep -qxF "$engine_rootfs" || continue
    # Not the session itself (an engine process inside it, such as a nested launch).
    p=$pid inside=0
    while [ "$p" -gt 1 ] 2>/dev/null; do [ "$p" = "$engine_pid" ] && { inside=1; break; }; p=$(ppid_of $p); [ -n "$p" ] || break; done
    [ $inside = 0 ] && helpers="$helpers $pid"
done
mem() { # label, roots...: PSS of the roots and all their descendants
    local label=$1 total=0 n=0 pid
    shift
    for pid in $(ls /proc | grep -E '^[0-9]+$'); do
        local p=$pid up=0 root
        while [ "$p" -gt 1 ] 2>/dev/null; do
            for root in "$@"; do [ "$p" = "$root" ] && up=1; done
            [ $up = 1 ] && break
            p=$(ppid_of $p)
            [ -n "$p" ] || break
        done
        [ $up = 1 ] || continue
        local pss=$(awk '/^Pss:/{print $2}' /proc/$pid/smaps_rollup 2>/dev/null)
        [ -n "$pss" ] && { total=$((total + pss)); n=$((n + 1)); }
    done
    echo "$label: $n processes, $total kB"
}
mem "idle session" $engine_pid
mem "environment helpers outside the session" $helpers
mem "idle session + helpers" $engine_pid $helpers
extra=
for i in $(seq 20); do sleep 30 & extra="$extra $!"; done
sleep 2
mem "with 20 extra processes" $engine_pid
mem "with 20 extra processes + helpers" $engine_pid $helpers
# Only these: a bare wait would also wait for the tee writing the report.
kill $extra 2>/dev/null; wait $extra 2>/dev/null

echo "== compatibility"
if [ "$quick" != --quick ]; then
    if command -v apt-get >/dev/null; then
        check packages env DEBIAN_FRONTEND=noninteractive apt-get install -y -q gcc make git curl perl python3 tar procps
    elif command -v pacman >/dev/null; then
        check packages pacman -Sy --noconfirm --needed gcc make git curl perl python tar procps-ng
    fi
fi
cat > /tmp/t.c <<'C'
#include <pthread.h>
#include <stdio.h>
static void *run(void *a) { return a; }
int main(void) { pthread_t t; void *r; pthread_create(&t, 0, run, (void *)42); pthread_join(t, &r); printf("%ld\n", (long)r); return 0; }
C
check compile-and-run sh -c 'cd /tmp && printf "t: t.c\n\tcc -O2 -pthread -o t t.c\n" > Makefile && make -s t && [ "$(./t)" = 42 ]'
check git sh -c 'rm -rf /tmp/repo && git init -q /tmp/repo && cd /tmp/repo && echo hi > f && git add f && git -c user.email=a@b -c user.name=n commit -qm init'
check tls-network curl -fsSI https://deb.debian.org/
check python3 python3 -c 'import sqlite3, ssl, subprocess; subprocess.check_call(["true"])'
check identity sh -c '[ "$(id -u)" = 0 ] && [ "$(readlink /proc/self/cwd)" = "$(pwd -P)" ]'
check user-and-su sh -c 'id ue2check >/dev/null 2>&1 || useradd -m ue2check; [ "$(su ue2check -c "id -un")" = ue2check ]'
check chown-kept sh -c 'touch /tmp/o && chown ue2check:ue2check /tmp/o && [ "$(stat -c %U /tmp/o)" = ue2check ]'
check tar-ownership sh -c 'cd /tmp && tar -cpf o.tar o && rm o && tar -xpf o.tar && [ "$(stat -c %U o)" = ue2check ]'
check hardlink sh -c 'echo a > /tmp/h1 && ln -f /tmp/h1 /tmp/h2 && [ "$(stat -c %h /tmp/h1)" = 2 ]'
check symlink sh -c 'ln -sfn /etc/hostname /tmp/s && [ "$(readlink /tmp/s)" = /etc/hostname ]'
check pipes sh -c '[ "$(yes | head -1000 | wc -l)" = 1000 ]'

echo "== system call cost (lower is better; after the package step, which installs perl's Time::HiRes)"
if perl_ok && perl -MTime::HiRes -e 1 2>/dev/null; then
    perl -MPOSIX -MTime::HiRes=time -e '
        sub bench { my ($name, $n, $code) = @_; my $t = time; $code->() for 1..$n; printf "%-14s %7.2f us\n", $name, (time - $t) / $n * 1e6 }
        bench("getppid", 200000, sub { getppid() });
        bench("stat", 100000, sub { my @s = stat("/usr/bin/env") });
        bench("open+close", 50000, sub { open(my $f, "<", "/etc/hostname"); close($f) });
        bench("fork+wait", 300, sub { my $p = fork(); if (!$p) { POSIX::_exit(0) } waitpid($p, 0) });
        bench("fork+exec", 200, sub { system("/bin/true") });'
else
    echo "SKIP system call cost (perl Time::HiRes is missing; run without --quick)"
fi

echo "== TOTAL pass=$pass fail=$fail   report: $report"
