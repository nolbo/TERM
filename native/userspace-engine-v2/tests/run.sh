#!/usr/bin/env bash
# Builds the engine and runs the guest behaviour suite on an ARM64 Linux host.
#
#   tests/run.sh [group...]
#
# Every group runs as a guest of the engine, once dynamically and once
# statically linked. Where bubblewrap can create a real chroot-like sandbox
# over the same test root, the group first runs there: a check that fails
# under the real kernel is a wrong check, not an engine defect.
set -u
here=$(cd "$(dirname "$0")" && pwd)
workspace=$(dirname "$here")
export PATH="$HOME/.cargo/bin:$PATH"

work=${UE2_TEST_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/ue2-test.XXXXXX")}
root=$work/root
mkdir -p "$work"
trap '[ -n "${UE2_TEST_DIR:-}" ] || rm -rf "$work"' EXIT

say() { printf '%s\n' "$*"; }
die() { say "error: $*" >&2; exit 2; }

say "== build"
(cd "$workspace" && cargo build --release -p ue2-engine 2>&1 | grep -E '^(error|warning: unused)' -A 8)
engine=$workspace/target/release/ue2
[ -x "$engine" ] || die "engine was not built"

say "== artifact"
artifact_failures=0
expect() { # description, actual, wanted
    if [ "$2" = "$3" ]; then say "ok    $1"; else say "FAIL  $1: got '$2', want '$3'"; artifact_failures=$((artifact_failures + 1)); fi
}
expect "static position-independent executable" "$(file -b "$engine" | grep -c 'static-pie linked')" 1
expect "system call instructions (gate and pre-gate)" "$(objdump -d "$engine" | grep -cE '\ssvc\s')" 2
expect "undefined symbols" "$(nm -u "$engine" | wc -l)" 0
expect "relocation kinds other than relative" "$(readelf -rW "$engine" | awk '$3 ~ /^R_/ && $3 != "R_AARCH64_RELATIVE"' | wc -l)" 0
expect "program interpreter" "$(readelf -lW "$engine" | grep -c INTERP)" 0
expect "writable and executable segments" "$(readelf -lW "$engine" | grep -cE 'LOAD.* RWE ')" 0

say "== fixtures"
fixtures=$here/fixtures
mkdir -p "$root"/{etc,tmp,proc,dev,sys,usr,t,links,root}
cc=${CC:-gcc}
$cc -O1 -Wall -pthread -o "$root/t/suite" "$fixtures/suite.c" || die "cannot build the suite"
$cc -O1 -Wall -pthread -static -o "$root/t/suite-static" "$fixtures/suite.c" 2>/dev/null || die "cannot build the static suite"
$cc -nostdlib -static -o "$root/t/raw" "$fixtures/raw.S" || die "cannot build the raw fixture"
printf 'inside\n' > "$root/etc/target"
printf '#!/t/suite\n' > "$root/t/script"
printf '#!/t/suite fixed arg\n' > "$root/t/script-arg"
printf '#!/t/script\n' > "$root/t/script-nested"
printf '#!/t/nope\n' > "$root/t/script-missing"
printf '#!/t/suite\n' > "$root/t/script-comm"
head -c 4096 /dev/urandom > "$root/t/garbage"
chmod 755 "$root"/t/script* "$root/t/garbage"
ln -sfn usr/bin "$root/bin"
ln -sfn usr/lib "$root/lib"
ln -sfn /etc/target "$root/links/absolute"
ln -sfn ../../../../etc/target "$root/links/climbing"
ln -sfn /etc "$root/links/dir"
ln -sfn absolute "$root/links/chain"
ln -sfn /links/loop "$root/links/loop"
ln -sfn /nowhere "$root/links/dangling"
ln -sfn /tmp/made "$root/links/dangling-tmp"
ln -sfn /t/suite "$root/links/suite"

guest() { # program args...
    timeout -k 5 60 "$engine" --rootfs "$root" --bind /usr:/usr --bind /proc:/proc --bind /dev:/dev --bind /sys:/sys -- "$@"
}
# Every hard link emulated, as on devices that refuse them.
mkdir -p "$work/links"
guest_linked() { # program args...
    UE2_EMULATED_LINKS=1 timeout -k 5 60 "$engine" --rootfs "$root" --bind /usr:/usr --bind /proc:/proc --bind /dev:/dev --bind /sys:/sys \
        --link-store "$work/links" --emulate-links -- "$@"
}
linked_groups=" files exec hardlinks names budget ownership "
have_oracle=0
oracle() {
    timeout -k 5 60 bwrap --die-with-parent --bind "$root" / --ro-bind /usr /usr --proc /proc --dev /dev --uid 0 --gid 0 --cap-add ALL --chdir / "$@"
}
if command -v bwrap >/dev/null && oracle /t/suite exit 0 2>/dev/null; then have_oracle=1; fi
[ $have_oracle = 1 ] || say "note: no usable bubblewrap; checks are not validated against a real chroot"

# Groups that assert engine properties have no meaning under the oracle.
engine_only=" identity descriptors vestibule budget ownership "
all_groups="paths files procfs identity descriptors processes exec signals interrupts sockets memory names hardlinks ownership vestibule budget"
groups=${*:-$all_groups}

say "== suite"
failures=$artifact_failures
total=0
run_group() { # label, command...
    local label=$1 output status
    shift
    output=$("$@" 2>&1)
    status=$?
    total=$((total + 1))
    if [ $status -eq 0 ]; then
        say "ok    $label"
    else
        failures=$((failures + 1))
        say "FAIL  $label (status $status)"
        [ -z "$output" ] || say "$output" | sed 's/^/      /' | head -20
    fi
}
for group in $groups; do
    if [ $have_oracle = 1 ] && [[ $engine_only != *" $group "* ]]; then
        run_group "kernel   $group" oracle /t/suite "$group"
    fi
    run_group "dynamic  $group" guest /t/suite "$group"
    # The static binary execs itself, so its scripts must name it too.
    run_group "static   $group" guest /t/suite-static "$group"
    if [[ $linked_groups == *" $group "* ]]; then
        run_group "linked   $group" guest_linked /t/suite "$group"
    fi
done
# --kill-on-exit: leftovers are reaped and the program's status kept.
total=$((total + 1))
timeout 20 "$engine" --rootfs "$root" --bind /usr:/usr --bind /proc:/proc --bind /dev:/dev --kill-on-exit -- \
    /bin/sh -c '(sleep 4242 &) ; sleep 4243 & exit 7'
status=$?
sleep 0.2
if [ $status = 7 ] && ! pgrep -x -f 'sleep 424[23]' >/dev/null; then
    say "ok    --kill-on-exit reaps the session"
else
    failures=$((failures + 1))
    say "FAIL  --kill-on-exit (status $status, left: $(pgrep -x -f 'sleep 424[23]' | tr '\n' ' '))"
    pkill -x -f 'sleep 424[23]'
fi
check() { # description, then a command that succeeds when the check holds
    local label=$1
    shift
    total=$((total + 1))
    if "$@"; then say "ok    $label"; else failures=$((failures + 1)); say "FAIL  $label"; fi
}
launch() { # engine options... -- program args...
    timeout -k 5 20 "$engine" --rootfs "$root" --bind /usr:/usr --bind /proc:/proc --bind /dev:/dev "$@"
}
check "--version names the engine" eval '"$engine" --version | grep -q "^ue2 "'
# --supervise: the session ends when its last process does, with the
# program's status.
rm -f "$root/tmp/late"
launch --supervise -- /bin/sh -c '(sleep 0.3; echo late > /tmp/late) & exit 5'
status=$?
check "--supervise waits for descendants and keeps the status" test $status = 5 -a -s "$root/tmp/late"
# Two signals sent back to back both reach the program.
rm -f "$root/tmp/signals"
"$engine" --rootfs "$root" --bind /usr:/usr --bind /proc:/proc --bind /dev:/dev --supervise -- \
    /bin/sh -c 'trap "echo TERM >> /tmp/signals" TERM; trap "echo HUP >> /tmp/signals" HUP; sleep 2 & wait; wait' &
supervisor=$!
sleep 0.5
kill -TERM $supervisor; kill -HUP $supervisor
wait $supervisor
check "--supervise forwards signals sent back to back" test "$(sort "$root/tmp/signals" 2>/dev/null | tr '\n' ' ')" = "HUP TERM "
# A root and bind sources named through other paths (as Android's app data
# isolation does) still map the kernel's paths back to guest paths.
ln -sfn "$root" "$work/root-alias"
ln -sfn /usr "$work/usr-alias"
check "a rootfs and binds named through links keep guest paths" eval \
    '[ "$(timeout -k 5 20 "$engine" --rootfs "$work/root-alias" --bind "$work/usr-alias:/usr" --bind /proc:/proc --bind /dev:/dev -- /bin/sh -c "cd /tmp && /bin/pwd && readlink /proc/self/cwd && cd /usr/lib && /bin/pwd" 2>&1 | tr "\n" " ")" = "/tmp /tmp /usr/lib " ]'
# A supervised session starts with default actions and nothing blocked,
# whatever its starter ignored or blocked (an Android app ignores SIGHUP).
check "--supervise starts the session with a fresh signal state" eval \
    '[ "$(bash -c "trap \"\" HUP; exec \"\$0\" --rootfs \"\$1\" --bind /usr:/usr --bind /proc:/proc --bind /dev:/dev --supervise -- /bin/sh -c \"grep -E \\\"^Sig(Ign|Blk)\\\" /proc/self/status\"" "$engine" "$root" | tr -s "\t\n" "  ")" = "SigBlk: 0000000000000000 SigIgn: 0000000000000000 " ]'
# The kernel audit interface reads as unsupported (Android denies it to apps with EACCES,
# which makes shadow's groupadd abort); other netlink sockets are untouched.
check "audit netlink sockets read as unsupported" eval \
    '[ "$(launch -- /usr/bin/python3 -c "
import socket
try:
    socket.socket(16, 3, 9); print(\"opened\")
except OSError as e:
    print(e.errno)
s = socket.socket(16, 3, 0); print(\"route ok\")" 2>&1 | tr "\n" " ")" = "93 route ok " ]'
check "--cwd that cannot be entered starts in /" eval '[ "$(launch --cwd /nowhere -- /bin/pwd 2>/dev/null)" = / ]'
# Mount points are made for binds whose guest path is missing.
mkdir -p "$work/bound" "$work/share"
: > "$work/bound-file"
launch --bind "$work/bound:/mnt/deep/dir" --bind "$work/bound-file:/mnt/file" -- /bin/true
check "bind mount points are created" test -d "$root/mnt/deep/dir" -a -f "$root/mnt/file"
# A shared folder keeps host semantics: no records, real hard links.
: > "$work/share/f"
launch --link-store "$work/links" --emulate-links --share "$work/share:/share" -- /bin/sh -c \
    'chown 1:1 /share/f && chmod 640 /share/f && ln /share/f /share/g && ! mknod /share/dev c 1 3 2>/dev/null && touch /share/new && setpriv --reuid=1000 --regid=1000 --clear-groups touch /share/user'
status=$?
xattrs() { python3 -c 'import os,sys; print(sum(1 for p in sys.argv[1:] for n in os.listxattr(p, follow_symlinks=False) if n.startswith("user.ue2")))' "$@"; }
check "shared folders: calls succeed" test $status = 0
check "shared folders: no records" test "$(xattrs "$work/share/f" "$work/share/new" "$work/share/user")" = 0
check "shared folders: real hard links and modes" test "$(stat -c '%h %a' "$work/share/f")" = "2 640"
# A first name the environment does not own alone is never moved into the
# store, even when emulation is forced: not a shared-folder file, not a
# bound file, and not when the host refuses the link either.
printf 'shared\n' > "$work/share/owned-elsewhere"
printf 'bound\n' > "$work/bound-source"
launch --link-store "$work/links" --emulate-links --share "$work/share:/share" --bind "$work/bound-source:/mnt/bound" -- /bin/sh -c \
    'ln /share/owned-elsewhere /root/from-share; ln /mnt/bound /root/from-bind; rm -f /root/from-share /root/from-bind' 2>/dev/null
sticky() { [ $(( 0$(stat -c %a "$1") & 01000 )) != 0 ]; }
check "links from a shared folder leave its file in place" eval '[ "$(cat "$work/share/owned-elsewhere")" = shared ] && ! sticky "$work/share/owned-elsewhere"'
check "links from a bound file leave the file in place" eval '[ "$(cat "$work/bound-source")" = bound ] && ! sticky "$work/bound-source"'
leftover=$(find "$work/links" -mindepth 1 | wc -l)
total=$((total + 1))
if [ "$leftover" = 0 ]; then say "ok    link store empty after the suite"; else failures=$((failures + 1)); say "FAIL  link store keeps $leftover entries"; fi

total=$((total + 1))
raw_output=$(guest /t/raw 2>&1)
raw_status=$?
if [ "$raw_output" = "inside" ] && [ $raw_status -eq 0 ]; then
    say "ok    raw system calls without a C library"
else
    failures=$((failures + 1))
    say "FAIL  raw system calls (status $raw_status, output '$raw_output')"
fi

say "== $((total - failures + artifact_failures)) of $total groups passed, $artifact_failures artifact failures"
[ $failures -eq 0 ]
