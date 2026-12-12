"""Runtime and distribution marks traced from their original artwork into TERM-weight outlines.

The marks are not redrawn: each one keeps the geometry of its source vector in runtime_sources/
(the original Android robot, the Userspace Linux penguin, the Debian swirl, the Ubuntu Circle of
Friends and the Arch peak). Solid areas become 1.5-unit outlines of their own edges; parts that are
too thin to outline (the Android base bar, Ubuntu's arcs) become one stroke along their centre line,
and small solid details (eyes, the penguin's beak) stay filled. See runtime-logos-NOTICE.txt.

build(g) returns name -> (strokes, dots) on the 24 grid; the generator writes them as ic_runtime_<name>.
"""
import math
import re
from pathlib import Path

SOURCES = Path(__file__).with_name("runtime_sources")


def _paths(name):
    return re.findall(r'android:pathData="([^"]+)"', (SOURCES / f"ic_runtime_{name}.xml").read_text())


def absolute(d, s=1.0, tx=0.0, ty=0.0):
    """Rewrite any path (relative commands, H/V/S/T shorthands) as absolute M/L/C/Q/A/Z under x' = s*x+tx."""
    tokens = re.findall(r"[A-Za-z]|-?\d*\.?\d+(?:e-?\d+)?", d)
    i, cmd, x, y, sx, sy, lc, lq, out = 0, "", 0.0, 0.0, 0.0, 0.0, None, None, []

    def num():
        nonlocal i
        i += 1
        return float(tokens[i - 1])

    def P(a, b):
        return f"{_f(s * a + tx)},{_f(s * b + ty)}"

    while i < len(tokens):
        if tokens[i].isalpha():
            cmd = tokens[i]
            i += 1
        rel, C = cmd.islower(), cmd.upper()
        ox, oy = (x, y) if rel else (0.0, 0.0)
        if C == "Z":
            out.append("Z")
            x, y, lc, lq = sx, sy, None, None
            continue
        if C == "M":
            x, y = ox + num(), oy + num()
            sx, sy = x, y
            out.append("M" + P(x, y))
            cmd, lc, lq = ("l" if rel else "L"), None, None
            continue
        if C == "L":
            x, y = ox + num(), oy + num()
            out.append("L" + P(x, y)); lc = lq = None
        elif C == "H":
            x = ox + num()
            out.append("L" + P(x, y)); lc = lq = None
        elif C == "V":
            y = oy + num()
            out.append("L" + P(x, y)); lc = lq = None
        elif C in "CS":
            if C == "C":
                x1, y1 = ox + num(), oy + num()
            else:
                x1, y1 = (2 * x - lc[0], 2 * y - lc[1]) if lc else (x, y)
            x2, y2, x3, y3 = ox + num(), oy + num(), ox + num(), oy + num()
            out.append(f"C{P(x1, y1)} {P(x2, y2)} {P(x3, y3)}")
            lc, lq, x, y = (x2, y2), None, x3, y3
        elif C in "QT":
            if C == "Q":
                x1, y1 = ox + num(), oy + num()
            else:
                x1, y1 = (2 * x - lq[0], 2 * y - lq[1]) if lq else (x, y)
            x2, y2 = ox + num(), oy + num()
            out.append(f"Q{P(x1, y1)} {P(x2, y2)}")
            lq, lc, x, y = (x1, y1), None, x2, y2
        elif C == "A":
            rx, ry, rot, la, sw = num(), num(), num(), int(num()), int(num())
            x2, y2 = ox + num(), oy + num()
            out.append(f"A{_f(rx * s)},{_f(ry * s)} {_f(rot)} {la} {sw} {P(x2, y2)}")
            x, y, lc, lq = x2, y2, None, None
    return "".join(out)


def _f(v):
    t = f"{v:.3f}".rstrip("0").rstrip(".")
    return "0" if t in ("-0", "") else t


def _subpaths(d):
    return re.findall(r"[Mm][^Mm]*", d)


def build(g):
    from term_icon_library import clip_out, translate

    circle, arc = g.circle, g.arc
    marks = {}

    # Android: the head's outline, eyes filled, antennae ending on the outline, the base bar as one line.
    head = _subpaths(_paths("native")[1])[0]
    marks["native"] = ([head, "M5.8,4.9L7.45,7.25", "M18.2,4.9L16.55,7.25", "M6,19H18"],
                       [circle(8, 11.5, 1.15), circle(16, 11.5, 1.15)])

    # Userspace Linux: the head silhouette and the face traced; eyes and beak filled. The face is
    # drawn 6 % smaller about its centre so its outline keeps clear of the silhouette's.
    body, details = _paths("rootless_group")
    outer, face = _subpaths(body)
    k, fc = 0.94, (12.0, 13.4)
    face = absolute(face, k, fc[0] * (1 - k), fc[1] * (1 - k))
    eyes_beak = [absolute(p, k, fc[0] * (1 - k), fc[1] * (1 - k)) for p in _subpaths(details)]
    marks["rootless_group"] = ([absolute(outer), face], [p if p.endswith("Z") else p + "Z" for p in eyes_beak])

    # Debian: the swirl's own outline (the logo's tiny satellite fragments are dropped).
    swirl = max(_paths("debian"), key=len)
    marks["debian"] = ([absolute(swirl, 0.2, 16.4795 * 0.2, 5.7775 * 0.2)], [])

    # Ubuntu: the three heads traced as rings; the arcs between them follow the ring through the
    # heads' centres and stop clear of each head's ring.
    s = 24 / 840
    tx, ty = 36.29666, 50.842895
    heads = [((x + tx) * s, (y + ty) * s) for x, y in ((109.02696, 348.09412), (563.08369, 109.02698), (538.52046, 629.28723))]
    (ax, ay), (bx, by), (cx_, cy_) = heads
    d = 2 * (ax * (by - cy_) + bx * (cy_ - ay) + cx_ * (ay - by))
    ux = ((ax ** 2 + ay ** 2) * (by - cy_) + (bx ** 2 + by ** 2) * (cy_ - ay) + (cx_ ** 2 + cy_ ** 2) * (ay - by)) / d
    uy = ((ax ** 2 + ay ** 2) * (cx_ - bx) + (bx ** 2 + by ** 2) * (ax - cx_) + (cx_ ** 2 + cy_ ** 2) * (bx - ax)) / d
    ring = math.hypot(ax - ux, ay - uy)
    # The original keeps ~1.4 between a head and its arcs; outlining the head eats into that, so the
    # arcs stop a full stroke-and-gap clear of the head's ring instead.
    head_r = 109.027 * s
    clearance = head_r + 0.75 + 1.25 + 0.75
    ring_arcs = []
    angles = sorted(math.degrees(math.atan2(hy - uy, hx - ux)) for hx, hy in heads)
    for i, a0 in enumerate(angles):
        a1 = angles[(i + 1) % 3] + (360 if i == 2 else 0)
        piece = [arc(ux, uy, ring, a0, a1 - a0)]
        for hx, hy in heads:
            piece = [q for p in piece for q in clip_out(p, hx, hy, clearance)]
        ring_arcs += piece
    marks["ubuntu"] = ([circle(hx, hy, head_r) for hx, hy in heads] + ring_arcs, [])

    # Arch: the peak's outline, notch included.
    marks["arch"] = ([absolute(_paths("arch")[0])], [])
    return marks
