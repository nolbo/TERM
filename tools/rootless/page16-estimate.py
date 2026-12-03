#!/usr/bin/env python3
"""Estimate what processes would use with 16 KiB pages from their 4 KiB page maps.

    pg16.py PID...

For every mapping, pagemap gives per 4 KiB page whether it is present and whether it is
mapped exclusively (by this process only). A 16 KiB kernel backs a whole 16 KiB page as soon
as any part of it is touched, and copies the whole page when any part is written privately.
So a 16 KiB-aligned window counts as present if any of its 4 KiB pages is, and as private if
any of them is exclusive. Shared parts keep the sharing ratio smaps reports for the mapping.
Prints, per process and in total, PSS and USS (private) at 4 KiB (measured) and 16 KiB
(estimated), in kB.
"""
import re
import struct
import sys

PAGE = 4096
BIG = 16384


def smaps_pss(pid):
    """PSS and private bytes per mapping start, from smaps."""
    out = {}
    start = None
    with open(f"/proc/{pid}/smaps") as f:
        for line in f:
            m = re.match(r"^([0-9a-f]+)-[0-9a-f]+ ", line)
            if m:
                start = int(m.group(1), 16)
                out[start] = [0, 0]
            elif line.startswith("Pss:"):
                out[start][0] = int(line.split()[1]) * 1024
            elif line.startswith(("Private_Clean:", "Private_Dirty:")):
                out[start][1] += int(line.split()[1]) * 1024
    return out


def process(pid):
    maps = []
    with open(f"/proc/{pid}/maps") as f:
        for line in f:
            a, b = (int(x, 16) for x in line.split()[0].split("-"))
            maps.append((a, b))
    pss = smaps_pss(pid)
    totals = dict(pss4=0, uss4=0, pss16=0.0, uss16=0)
    with open(f"/proc/{pid}/pagemap", "rb") as pm:
        for a, b in maps:
            if b - a > (1 << 30):
                continue  # reservations; nothing resident there worth counting
            pm.seek(a // PAGE * 8)
            raw = pm.read((b - a) // PAGE * 8)
            entries = struct.unpack(f"{len(raw) // 8}Q", raw)
            present = [bool(e >> 63 & 1) for e in entries]
            exclusive = [bool(e >> 63 & 1 and e >> 56 & 1) for e in entries]
            p4 = sum(present)
            x4 = sum(exclusive)
            # 16 KiB windows by virtual address.
            windows = {}
            for i, (p, x) in enumerate(zip(present, exclusive)):
                if p:
                    w = (a + i * PAGE) // BIG
                    windows[w] = windows.get(w, False) or x
            p16 = len(windows)
            x16 = sum(1 for v in windows.values() if v)
            vma_pss, vma_private = pss.get(a, (0, 0))
            shared4 = (p4 - x4) * PAGE
            shared16 = (p16 - x16) * BIG
            shared_pss4 = max(vma_pss - vma_private, 0)
            ratio = shared_pss4 / shared4 if shared4 else 0.0
            totals["pss4"] += vma_pss
            totals["uss4"] += vma_private
            totals["uss16"] += x16 * BIG
            totals["pss16"] += x16 * BIG + shared16 * ratio
    return totals


def comm(pid):
    with open(f"/proc/{pid}/comm") as f:
        return f.read().strip()


grand = dict(pss4=0, uss4=0, pss16=0.0, uss16=0)
names = {}
for pid in sys.argv[1:]:
    try:
        t = process(pid)
    except OSError as error:
        print(f"{pid}: {error}", file=sys.stderr)
        continue
    name = comm(pid)
    agg = names.setdefault(name, dict(n=0, pss4=0, uss4=0, pss16=0.0, uss16=0))
    agg["n"] += 1
    for k in grand:
        grand[k] += t[k]
        agg[k] += t[k]
for name, a in sorted(names.items()):
    print(f"{name:12} x{a['n']:<3} PSS {a['pss4']/1024:8.0f} -> {a['pss16']/1024:8.0f} kB   "
          f"USS {a['uss4']/1024:8.0f} -> {a['uss16']/1024:8.0f} kB")
print(f"{'TOTAL':12} {len(sys.argv) - 1:<4} PSS {grand['pss4']/1024:8.0f} -> {grand['pss16']/1024:8.0f} kB   "
      f"USS {grand['uss4']/1024:8.0f} -> {grand['uss16']/1024:8.0f} kB")
