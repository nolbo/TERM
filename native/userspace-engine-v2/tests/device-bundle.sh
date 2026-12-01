#!/usr/bin/env bash
# Builds a bundle for comparing the engine with the product's PRoot on an
# Android device or redroid, where that PRoot (a Bionic executable) can run.
#
#   tests/device-bundle.sh PROOT_DIR OUTPUT.tar
#
# PROOT_DIR holds `proot`, `proot-loader` and `libproot-faststat.so` of the
# product runtime, for example android-runtime/build/verifiedRootless.
# Push the tar to the device, extract it in /data/local/tmp and run
# `sh ue2/run.sh`; results appear as ue2/*.txt, one line per operation with
# nanoseconds per call. The bundle contains a small glibc test root taken
# from this host, so the host must be ARM64 with glibc.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
workspace=$(dirname "$here")
proot_dir=$(cd "$1" && pwd)
output=$2
export PATH="$HOME/.cargo/bin:$PATH"
(cd "$workspace" && cargo build --release -p ue2-engine 2>&1 | grep -E '^error' -A 8) || true

work=$(mktemp -d "${TMPDIR:-/tmp}/ue2-bundle.XXXXXX")
trap 'rm -rf "$work"' EXIT
bundle=$work/ue2
root=$bundle/root
mkdir -p "$root"/{etc,tmp,proc,dev,sys,t,links,usr/bin,usr/lib/aarch64-linux-gnu,usr/local/lib} "$bundle/ptmp"
gcc -O2 -static -o "$root/t/bench" "$here/fixtures/bench.c"
gcc -O2 -o "$root/t/bench-dyn" "$here/fixtures/bench.c"
printf 'inside\n' > "$root/etc/target"
ln -sfn usr/lib "$root/lib"
ln -sfn usr/bin "$root/bin"
ln -sfn /etc/target "$root/links/absolute"
cp /usr/lib/aarch64-linux-gnu/libc.so.6 /usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1 "$root/usr/lib/aarch64-linux-gnu/"
ln -sfn aarch64-linux-gnu/ld-linux-aarch64.so.1 "$root/usr/lib/ld-linux-aarch64.so.1"
cp /usr/bin/env "$root/usr/bin/"
: > "$root/usr/local/lib/terminal-faststat.so"
cp "$workspace/target/release/ue2" "$bundle/ue2"
strip "$bundle/ue2"
cp "$proot_dir/proot" "$proot_dir/proot-loader" "$proot_dir/libproot-faststat.so" "$bundle/"

# The PRoot settings mirror RootlessAccelerationProfile in the product.
cat > "$bundle/run.sh" <<'RUN'
D=$(cd "$(dirname "$0")" && pwd)
cd "$D"
ACC="PROOT_STAT_ENTRY=1 PROOT_STAT_KERNEL=1 PROOT_PATH_KERNEL=1 PROOT_MUTATION_ENTRY=1 PROOT_RENAME_LOCAL=1 PROOT_FSTAT_ENTRY=1 PROOT_FASTSTAT=2 PROOT_FASTFD=1 PROOT_FASTCLOSE=1 PROOT_FASTPATH=1 PROOT_TCGETS_DIRECT=1 PROOT_ID_ENTRY=1"
GUEST="LD_PRELOAD=/usr/local/lib/terminal-faststat.so PROOT_FASTCLOSE=1 PROOT_FASTFD=1 PROOT_FASTOPEN=1 PROOT_FASTCREATE=1 PROOT_FASTUNLINK=1 PROOT_FASTSTAT_PATH=0 PROOT_FASTSTAT_SHARED=1 PROOT_STDIO_BUFFER=1"
E="./ue2 --rootfs $D/root --bind /proc:/proc --bind /dev:/dev --bind /sys:/sys --"
P="./proot -0 -r $D/root -b /dev -b /proc -b /sys -w /"
export PROOT_TMP_DIR=$D/ptmp PROOT_LOADER=$D/proot-loader
rm -f done.txt
$E /t/bench > engine-static.txt 2>&1
$E /t/bench-dyn > engine-dynamic.txt 2>&1
$P /t/bench > proot-plain-static.txt 2>&1
env $ACC $P /t/bench > proot-accel-static.txt 2>&1
env $ACC $P -b $D/libproot-faststat.so:/usr/local/lib/terminal-faststat.so /usr/bin/env -i $GUEST /t/bench-dyn > proot-accel-dynamic.txt 2>&1
echo finished > done.txt
RUN
tar -C "$work" -cf "$output" ue2
echo "wrote $output"
