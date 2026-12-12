"""Runtime and distribution marks traced from their original artwork into TERM-weight outlines.

The marks are not redrawn: each one keeps the geometry of its source vector in runtime_sources/
(the original Android robot, the Userspace Linux penguin, the Debian swirl, the Ubuntu Circle of
Friends and the Arch peak). Solid areas become 1.5-unit outlines of their own edges; parts that are
too thin to outline (the Android base bar, Ubuntu's arcs, the Debian swirl) become one stroke along
their centre line,
and small solid details (eyes, the penguin's beak) stay filled. See runtime-logos-NOTICE.txt.

build(g) returns name -> (strokes, dots) on the 24 grid; the generator writes them as ic_runtime_<name>.
"""
import math
import re
from pathlib import Path


def smooth_closed(path, step=0.12, sigma=0.5, keep=5):
    """Smooth a closed outline: resample evenly, apply a periodic Gaussian, refit as a Catmull-Rom curve."""
    from term_icon_library import flatten
    pts = flatten(path)
    if pts[0] != pts[-1]:
        pts.append(pts[0])
    seg = [math.hypot(b[0] - a[0], b[1] - a[1]) for a, b in zip(pts, pts[1:])]
    total = sum(seg)
    n = int(total / step)
    even, i, acc = [], 0, 0.0
    for k in range(n):
        target = k * total / n
        while acc + seg[i] < target:
            acc += seg[i]
            i += 1
        t = (target - acc) / seg[i] if seg[i] else 0
        even.append((pts[i][0] + (pts[i + 1][0] - pts[i][0]) * t, pts[i][1] + (pts[i + 1][1] - pts[i][1]) * t))
    sd = sigma / (total / n)
    half = int(3 * sd)
    w = [math.exp(-0.5 * (j / sd) ** 2) for j in range(-half, half + 1)]
    ws = sum(w)
    sm = [(sum(w[j + half] * even[(k + j) % n][0] for j in range(-half, half + 1)) / ws,
           sum(w[j + half] * even[(k + j) % n][1] for j in range(-half, half + 1)) / ws) for k in range(n)]
    q = sm[::keep]
    m = len(q)
    out = f"M{_f(q[0][0])},{_f(q[0][1])}"
    for k in range(m):
        p0, p1, p2, p3 = q[k - 1], q[k], q[(k + 1) % m], q[(k + 2) % m]
        c1 = (p1[0] + (p2[0] - p0[0]) / 6, p1[1] + (p2[1] - p0[1]) / 6)
        c2 = (p2[0] - (p3[0] - p1[0]) / 6, p2[1] - (p3[1] - p1[1]) / 6)
        out += f"C{_f(c1[0])},{_f(c1[1])} {_f(c2[0])},{_f(c2[1])} {_f(p2[0])},{_f(p2[1])}"
    return out + "Z"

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


def _resample(points, step, closed):
    q = points + ([points[0]] if closed else [])
    seg = [math.dist(a, b) for a, b in zip(q, q[1:])]
    total = sum(seg)
    n = max(2, int(total / step))
    out, i, acc = [], 0, 0.0
    for k in range(n + (0 if closed else 1)):
        t = min(k * total / n, total - 1e-9)
        while acc + seg[i] < t:
            acc += seg[i]
            i += 1
        u = (t - acc) / seg[i] if seg[i] else 0
        out.append((q[i][0] + (q[i + 1][0] - q[i][0]) * u, q[i][1] + (q[i + 1][1] - q[i][1]) * u))
    return out


def _gauss(points, sigma):
    h = int(3 * sigma)
    w = [math.exp(-0.5 * (k / sigma) ** 2) for k in range(-h, h + 1)]
    out = []
    for i in range(len(points)):
        sx = sy = ws = 0.0
        for k in range(-h, h + 1):
            j = min(max(i + k, 0), len(points) - 1)
            sx += w[k + h] * points[j][0]
            sy += w[k + h] * points[j][1]
            ws += w[k + h]
        out.append((sx / ws, sy / ws))
    return out


def band_centreline_points(path):
    """Centre line of a closed, band-shaped outline (a brush stroke): find the band's two folded
    tips, walk both sides together and take the midpoints, lightly smoothed."""
    from term_icon_library import flatten
    pts = flatten(path)
    if pts[0] == pts[-1]:
        pts = pts[:-1]
    e = _resample(pts, 0.1, True)
    n, fold = len(e), 30
    width = [math.dist(e[i - fold], e[(i + fold) % n]) for i in range(n)]
    tips = []
    for i in sorted(range(n), key=lambda i: width[i]):
        if all(min(abs(i - t), n - abs(i - t)) > n // 5 for t in tips):
            tips.append(i)
        if len(tips) == 2:
            break
    t1, t2 = sorted(tips)
    side_a = _resample(e[t1:t2 + 1], 0.05, False)
    side_b = _resample((e[t2:] + e[:t1 + 1])[::-1], 0.05, False)
    centre, j = [], 0
    for a in side_a:
        best, bd = j, float("inf")
        for jj in range(j, min(len(side_b), j + 200)):
            d = math.dist(a, side_b[jj])
            if d < bd:
                best, bd = jj, d
        j = best
        centre.append(((a[0] + side_b[j][0]) / 2, (a[1] + side_b[j][1]) / 2))
    return _gauss(centre, 22)[::10]


def _catmull_rom(q):
    out = f"M{_f(q[0][0])},{_f(q[0][1])}"
    for k in range(len(q) - 1):
        p0, p1, p2 = q[max(k - 1, 0)], q[k], q[k + 1]
        p3 = q[min(k + 2, len(q) - 1)]
        c1 = (p1[0] + (p2[0] - p0[0]) / 6, p1[1] + (p2[1] - p0[1]) / 6)
        c2 = (p2[0] - (p3[0] - p1[0]) / 6, p2[1] - (p3[1] - p1[1]) / 6)
        out += f"C{_f(c1[0])},{_f(c1[1])} {_f(c2[0])},{_f(c2[1])} {_f(p2[0])},{_f(p2[1])}"
    return out


def smooth_spiral(points):
    """Refit a spiral-shaped centre line as r(θ) = a + bθ + cθ² + dθ³ about the centre that fits best,
    so the curve keeps the original's turns and proportions with no hand-drawn wobble."""
    def solve(cx, cy):
        theta, acc, prev = [], 0.0, None
        for x, y in points:
            ang = math.atan2(y - cy, x - cx)
            if prev is not None:
                d = (ang - prev + math.pi) % (2 * math.pi) - math.pi
                acc += d
            prev = ang
            theta.append(acc)
        r = [math.hypot(x - cx, y - cy) for x, y in points]
        X = [[1, t, t * t, t ** 3] for t in theta]
        M = [[sum(row[i] * row[j] for row in X) for j in range(4)] + [sum(X[k][i] * r[k] for k in range(len(X)))]
             for i in range(4)]
        for i in range(4):
            piv = max(range(i, 4), key=lambda q: abs(M[q][i]))
            M[i], M[piv] = M[piv], M[i]
            for q in range(4):
                if q != i:
                    f = M[q][i] / M[i][i]
                    M[q] = [M[q][j] - f * M[i][j] for j in range(5)]
        coef = [M[i][4] / M[i][i] for i in range(4)]
        err = sum((r[k] - sum(c * v for c, v in zip(coef, X[k]))) ** 2 for k in range(len(X)))
        return err, coef, theta[-1], math.atan2(points[0][1] - cy, points[0][0] - cx)
    xs, ys = [p[0] for p in points], [p[1] for p in points]
    best = None
    for i in range(31):
        for j in range(31):
            cx = min(xs) + (max(xs) - min(xs)) * (0.2 + 0.6 * i / 30)
            cy = min(ys) + (max(ys) - min(ys)) * (0.2 + 0.6 * j / 30)
            fit = solve(cx, cy)
            if best is None or fit[0] < best[0][0]:
                best = (fit, cx, cy)
    (err, coef, t_end, a0), cx, cy = best
    n = max(8, int(abs(t_end) / math.radians(8)))
    rr = lambda t: coef[0] + coef[1] * t + coef[2] * t * t + coef[3] * t ** 3
    q = [(cx + rr(t_end * k / n) * math.cos(a0 + t_end * k / n), cy + rr(t_end * k / n) * math.sin(a0 + t_end * k / n))
         for k in range(n + 1)]
    return _catmull_rom(q)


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

    # Debian: the swirl's centre line (the logo's tiny satellite fragments are dropped).
    swirl = max(_paths("debian"), key=len)
    # The swirl is a brush stroke, so it is drawn as one TERM line along the original band's centre,
    # refitted as a smooth spiral so the line has none of the hand-drawn wobble.
    debian = smooth_closed(absolute(swirl, 0.2, 16.4795 * 0.2, 5.7775 * 0.2))
    marks["debian"] = ([smooth_spiral(band_centreline_points(debian))], [])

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
