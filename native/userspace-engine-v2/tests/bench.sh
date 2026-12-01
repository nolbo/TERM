#!/usr/bin/env bash
# Runs the micro-benchmarks under the real kernel (in a bubblewrap sandbox
# over the same test root) and as a guest of the engine, side by side.
#
#   tests/bench.sh [scale]
#
# These numbers locate costs; they are not a product performance claim.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
workspace=$(dirname "$here")
export PATH="$HOME/.cargo/bin:$PATH"
work=$(mktemp -d "${TMPDIR:-/tmp}/ue2-bench.XXXXXX")
trap 'rm -rf "$work"' EXIT
root=$work/root

(cd "$workspace" && cargo build --release -p ue2-engine 2>&1 | grep -E '^error' -A 8) || true
engine=$workspace/target/release/ue2
mkdir -p "$root"/{etc,tmp,proc,dev,sys,usr,t,links}
gcc -O2 -static -o "$root/t/bench" "$here/fixtures/bench.c"
printf 'inside\n' > "$root/etc/target"
ln -sfn usr/lib "$root/lib"
ln -sfn /etc/target "$root/links/absolute"

scale=${1:-1}
bwrap --bind "$root" / --ro-bind /usr /usr --proc /proc --dev /dev --chdir / /t/bench "$scale" > "$work/kernel"
"$engine" --rootfs "$root" --bind /usr:/usr --bind /proc:/proc --bind /dev:/dev --bind /sys:/sys -- /t/bench "$scale" > "$work/engine"

printf '%-16s %12s %12s %8s\n' operation kernel-ns engine-ns ratio
join <(sort "$work/kernel") <(sort "$work/engine") | awk '{ printf "%-16s %12d %12d %8.2f\n", $1, $2, $3, $3 / $2 }' \
    | sort -k4 -n
