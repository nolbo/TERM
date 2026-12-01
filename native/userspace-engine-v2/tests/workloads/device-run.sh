# Runs the install and work phases under the product PRoot and under ue2 on
# separate copies of the same seed rootfs, alternating the order. Results:
# times.txt (real/user/sys per phase and engine) and out-*.txt (outputs).
D=$(cd "$(dirname "$0")" && pwd)
cd "$D"
ACC="PROOT_STAT_ENTRY=1 PROOT_STAT_KERNEL=1 PROOT_PATH_KERNEL=1 PROOT_MUTATION_ENTRY=1 PROOT_RENAME_LOCAL=1 PROOT_FSTAT_ENTRY=1 PROOT_FASTSTAT=2 PROOT_FASTFD=1 PROOT_FASTCLOSE=1 PROOT_FASTPATH=1 PROOT_TCGETS_DIRECT=1 PROOT_ID_ENTRY=1"
GUEST="LD_PRELOAD=/usr/local/lib/terminal-faststat.so PROOT_FASTCLOSE=1 PROOT_FASTFD=1 PROOT_FASTOPEN=1 PROOT_FASTCREATE=1 PROOT_FASTUNLINK=1 PROOT_FASTSTAT_PATH=0 PROOT_FASTSTAT_SHARED=1 PROOT_STDIO_BUFFER=1"
export PROOT_TMP_DIR=$D/ptmp PROOT_LOADER=$D/proot-loader
mkdir -p ptmp
# LINKS=emulated compares the configurations used where Android refuses
# hard links: PRoot's link2symlink and the engine's link store.
LINKS=${LINKS:-native}
run() { # engine phase
    root=$D/root-$1
    case $1 in
    proot)
        l2s=""; [ "$LINKS" = emulated ] && l2s=--link2symlink
        env $ACC ./proot $l2s -0 -r $root -b /dev -b /proc -b /sys -b $D/libproot-faststat.so:/usr/local/lib/terminal-faststat.so \
            -b $D/workloads:/w -w /root /usr/bin/env -i $GUEST /bin/sh /w/$2.sh ;;
    ue2)
        store=""; [ "$LINKS" = emulated ] && store="--link-store $D/links-ue2 --emulate-links"
        ./ue2 --rootfs $root $store --bind /dev:/dev --bind /proc:/proc --bind /sys:/sys --bind $D/workloads:/w --cwd /root -- \
            /usr/bin/env -i /bin/sh /w/$2.sh ;;
    esac
}
measure() { # label engine phase
    echo "== $1" >> times.txt
    { time -p run $2 $3 > out-$1.txt 2>&1; } 2>> times.txt
    echo "status $?" >> times.txt
}
rm -f times.txt done.txt
echo "links $LINKS" > times.txt
for engine in proot ue2; do
    rm -rf root-$engine links-$engine && mkdir root-$engine links-$engine && tar -C root-$engine -xf seed.tar
    mkdir -p root-$engine/usr/local/lib && : > root-$engine/usr/local/lib/terminal-faststat.so
done
measure install-proot proot install
measure install-ue2 ue2 install
for round in 1 2 3; do
    if [ $((round % 2)) = 1 ]; then order="proot ue2"; else order="ue2 proot"; fi
    for engine in $order; do measure work$round-$engine $engine work; done
done
echo finished > done.txt
