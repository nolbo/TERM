# A developer workload: many small files, git, search, archives, Python
# imports and a parallel C build. Prints a checksum of everything it saw,
# which must be the same under every engine.
set -eu
export PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LC_ALL=C.UTF-8
rm -rf /tmp/w /tmp/x /tmp/w.tar && mkdir -p /tmp/w && cd /tmp/w
python3 - <<'P'
import os
for d in range(100):
    os.makedirs(f"pkg{d}/sub", exist_ok=True)
    for f in range(15):
        with open(f"pkg{d}/m{f}.py", "w") as out:
            out.write(f"VALUE = {d * 100 + f}\n" + "def f(x):\n    return x + VALUE\n" * 3)
        with open(f"pkg{d}/sub/n{f}.txt", "w") as out:
            out.write(("needle\n" if (d + f) % 7 == 0 else "hay\n") * 20)
for i in range(16):
    with open(f"c{i}.c", "w") as out:
        out.write("#include <stdio.h>\n#include <stdlib.h>\n#include <string.h>\n" + "".join(f"int f{i}_{k}(int x) {{ return x * {k} + {i}; }}\n" for k in range(200)))
with open("main.c", "w") as out:
    out.write("int main(void) { return 0; }\n")
with open("Makefile", "w") as out:
    out.write("OBJS := $(patsubst %.c,%.o,$(wildcard *.c))\nprog: $(OBJS)\n\tgcc -o $@ $^\n%.o: %.c\n\tgcc -O1 -c -o $@ $<\n")
P
git init -q . && git config user.email a@b.c && git config user.name t
git add -A && git commit -qm init
for i in 1 2 3 4 5; do git status --short; done | wc -l
echo change >> pkg3/m1.py && git diff --stat | tail -1 && git commit -qam second && git log --oneline | wc -l
grep -rl needle . | sort | md5sum
find . -name '*.py' | wc -l
tar cf /tmp/w.tar --exclude=.git . && mkdir /tmp/x && tar xf /tmp/w.tar -C /tmp/x && diff -r /tmp/x/pkg50 pkg50 && echo tar-ok
python3 -c "import compileall, sys; sys.exit(0 if compileall.compile_dir('.', quiet=1) else 1)"
for i in $(seq 10); do python3 -c 'import json, asyncio, email.parser, http.client, xml.etree.ElementTree, sqlite3, unittest, argparse, subprocess, decimal'; done
make -j4 -s prog && ./prog && echo build-ok
ls -R | wc -l
cd / && rm -rf /tmp/w /tmp/x /tmp/w.tar
