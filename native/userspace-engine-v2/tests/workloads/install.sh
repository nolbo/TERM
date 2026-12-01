# Offline package installation from a pre-filled apt cache: the work dpkg
# and its maintainer scripts do, without network time.
set -eu
export PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LC_ALL=C.UTF-8 DEBIAN_FRONTEND=noninteractive
apt-get -qq -y --no-download --install-recommends -o Dpkg::Options::=--force-confold \
    -o Dpkg::Use-Pty=0 install '?priority(required)' '?priority(important)' '?priority(standard)' \
    git python3 gcc make > /tmp/install.log 2>&1 || { tail -20 /tmp/install.log; exit 1; }
dpkg -l | grep -c '^ii'
