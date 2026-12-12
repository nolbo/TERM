"""TERM icon library: the user-selectable profile/workspace icons.

Same grammar as the UI set in generate_term_icons.py: 1.5 stroke, round caps and joins, and the three
curvature tokens R_LG/R_MD/R_SM as true radii. On top of that the library follows these rules:

Keylines (stroke centrelines on the 24 grid)
  circle r 8.75 · square 15.5 · landscape frame 16.5 x 14.5 · portrait frame 12.5 x 16.5.
  Every icon's outer extent lands between ~16 and 19.5 and add() centres it on the grid by its
  outer bounds, so a triangle, a circle and a square read as the same size.

Joins and gaps
  Attached parts end exactly on the other part's centreline (on the actual curve of a rounded
  corner, via rounded_tip). Separate parts keep at least ~1.25 of clear space between stroke edges
  (~1 px at 24 dp); nothing is left almost touching.

Composite icons (a glyph inside or on top of another shape)
  - Contained: the glyph is drawn smaller than a stand-alone icon, centred on the container's
    interior (not the grid) and keeps at least ~1.25 clear space from the container on every side.
  - Cut-out: when the glyph cannot fit, the container's outline opens around it with the same
    clear space and the glyph passes through the opening (cloud arrows, a lightning bolt).
  Glyph arrowheads are short (arm ~2.75) so the glyph stays smaller than its container.

build(g) receives the generator module (for its primitives) and returns name -> (strokes, dots, mirrored).
"""
import math
import re


def _f(v):
    s = f"{v:.3f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def translate(path, dx, dy):
    """Shift an absolute path (M L H V C S Q T A Z) by (dx, dy)."""
    if not dx and not dy:
        return path
    out = []
    for cmd, args in re.findall(r"([MLHVCSQTAZ])([^MLHVCSQTAZ]*)", path):
        nums = [float(v) for v in re.findall(r"-?\d*\.?\d+(?:e-?\d+)?", args)]
        if cmd == "H":
            nums = [v + dx for v in nums]
        elif cmd == "V":
            nums = [v + dy for v in nums]
        elif cmd == "A":
            nums = [v + (dx if i % 7 == 5 else dy if i % 7 == 6 else 0) for i, v in enumerate(nums)]
        elif cmd != "Z":
            nums = [v + (dx if i % 2 == 0 else dy) for i, v in enumerate(nums)]
        if cmd == "A":
            groups = [nums[i:i + 7] for i in range(0, len(nums), 7)]
            text = "".join(f"{_f(a)},{_f(b)} {_f(c)} {int(d)} {int(e)} {_f(x)},{_f(y)}" for a, b, c, d, e, x, y in groups)
        else:
            text = ",".join(_f(v) for v in nums)
        out.append(cmd + text)
    return "".join(out)


def flatten(path):
    """Sample an absolute path into points (enough for bounds and centring)."""
    pts, x, y, sx, sy, cx2, cy2 = [], 0.0, 0.0, 0.0, 0.0, 0.0, 0.0
    for cmd, args in re.findall(r"([MLHVCSQTAZ])([^MLHVCSQTAZ]*)", path):
        v = [float(t) for t in re.findall(r"-?\d*\.?\d+(?:e-?\d+)?", args)]
        if cmd == "M":
            x, y = v[0], v[1]; sx, sy = x, y; pts.append((x, y))
            for i in range(2, len(v), 2):
                x, y = v[i], v[i + 1]; pts.append((x, y))
        elif cmd == "L":
            for i in range(0, len(v), 2):
                x, y = v[i], v[i + 1]; pts.append((x, y))
        elif cmd == "H":
            x = v[-1]; pts.append((x, y))
        elif cmd == "V":
            y = v[-1]; pts.append((x, y))
        elif cmd in "CS":
            step = 6 if cmd == "C" else 4
            for i in range(0, len(v), step):
                if cmd == "C":
                    x1, y1, x2, y2, x3, y3 = v[i:i + 6]
                else:
                    x1, y1 = 2 * x - cx2, 2 * y - cy2
                    x2, y2, x3, y3 = v[i:i + 4]
                for k in range(1, 25):
                    t = k / 24; u = 1 - t
                    pts.append((u**3 * x + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t**3 * x3,
                                u**3 * y + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t**3 * y3))
                cx2, cy2, x, y = x2, y2, x3, y3
            continue
        elif cmd == "Q":
            for i in range(0, len(v), 4):
                x1, y1, x2, y2 = v[i:i + 4]
                for k in range(1, 17):
                    t = k / 16; u = 1 - t
                    pts.append((u * u * x + 2 * u * t * x1 + t * t * x2, u * u * y + 2 * u * t * y1 + t * t * y2))
                x, y = x2, y2
        elif cmd == "A":
            for i in range(0, len(v), 7):
                rx, ry, phi, fa, fs, x2, y2 = v[i:i + 7]
                rx, ry = abs(rx), abs(ry)
                c, sn = math.cos(math.radians(phi)), math.sin(math.radians(phi))
                dx, dy = (x - x2) / 2, (y - y2) / 2
                x1p, y1p = c * dx + sn * dy, -sn * dx + c * dy
                lam = x1p**2 / rx**2 + y1p**2 / ry**2
                if lam > 1:
                    rx, ry = rx * math.sqrt(lam), ry * math.sqrt(lam)
                num = max(0.0, rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p)
                co = math.sqrt(num / (rx * rx * y1p * y1p + ry * ry * x1p * x1p))
                if fa == fs:
                    co = -co
                cxp, cyp = co * rx * y1p / ry, -co * ry * x1p / rx
                ccx, ccy = c * cxp - sn * cyp + (x + x2) / 2, sn * cxp + c * cyp + (y + y2) / 2
                ang = lambda ux, uy, vx, vy: math.atan2(ux * vy - uy * vx, ux * vx + uy * vy)
                t1 = ang(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry)
                dt = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
                if not fs and dt > 0:
                    dt -= 2 * math.pi
                if fs and dt < 0:
                    dt += 2 * math.pi
                for k in range(1, 49):
                    a = t1 + dt * k / 48
                    pts.append((ccx + rx * math.cos(a) * c - ry * math.sin(a) * sn, ccy + rx * math.cos(a) * sn + ry * math.sin(a) * c))
                x, y = x2, y2
        elif cmd == "Z":
            x, y = sx, sy; pts.append((x, y))
        cx2, cy2 = x, y
    return pts


def bounds(strokes, dots, half_stroke=0.75):
    xs, ys = [], []
    for path, pad in [(p, half_stroke) for p in strokes] + [(p, 0.0) for p in dots]:
        for px, py in flatten(path):
            xs += [px - pad, px + pad]
            ys += [py - pad, py + pad]
    return min(xs), min(ys), max(xs), max(ys)


def affine(path, k, cx, cy):
    """Scale an absolute path by k about (cx, cy); arc radii scale with it."""
    if abs(k - 1) < 1e-6:
        return path
    out = []
    for cmd, args in re.findall(r"([MLHVCSQTAZ])([^MLHVCSQTAZ]*)", path):
        v = [float(t) for t in re.findall(r"-?\d*\.?\d+(?:e-?\d+)?", args)]
        if cmd == "H":
            text = ",".join(_f(cx + k * (x - cx)) for x in v)
        elif cmd == "V":
            text = ",".join(_f(cy + k * (y - cy)) for y in v)
        elif cmd == "A":
            groups = [v[i:i + 7] for i in range(0, len(v), 7)]
            text = "".join(f"{_f(a * k)},{_f(b * k)} {_f(c)} {int(d)} {int(e)} {_f(cx + k * (x - cx))},{_f(cy + k * (y - cy))}"
                           for a, b, c, d, e, x, y in groups)
        elif cmd == "Z":
            text = ""
        else:
            text = ",".join(_f(cx + k * (t - cx)) if i % 2 == 0 else _f(cy + k * (t - cy)) for i, t in enumerate(v))
        out.append(cmd + text)
    return "".join(out)


def optical_metrics(strokes, dots, half_stroke=0.75):
    """Outer bounds and the area of the convex hull of the drawn ink (strokes padded by half the width)."""
    pts = []
    for path in strokes:
        for x, y in flatten(path):
            for a in range(0, 360, 30):
                pts.append((x + half_stroke * math.cos(math.radians(a)), y + half_stroke * math.sin(math.radians(a))))
    for path in dots:
        pts += flatten(path)
    pts = sorted(set((round(x, 3), round(y, 3)) for x, y in pts))

    def cross(o, a, b):
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])

    lower, upper = [], []
    for q in pts:
        while len(lower) >= 2 and cross(lower[-2], lower[-1], q) <= 0:
            lower.pop()
        lower.append(q)
    for q in reversed(pts):
        while len(upper) >= 2 and cross(upper[-2], upper[-1], q) <= 0:
            upper.pop()
        upper.append(q)
    hull = lower[:-1] + upper[:-1]
    area = abs(sum(hull[i][0] * hull[i - 1][1] - hull[i - 1][0] * hull[i][1] for i in range(len(hull)))) / 2
    xs, ys = [q[0] for q in pts], [q[1] for q in pts]
    return min(xs), min(ys), max(xs), max(ys), area


def clip_out(path, cx, cy, radius):
    """Remove the parts of a single-subpath outline that fall inside a circle (for cut-out badges).

    The outline is resampled into short straight steps; each cut ends exactly on the circle."""
    pts = flatten(path)
    closed = path.rstrip().endswith("Z")
    inside = lambda p: math.hypot(p[0] - cx, p[1] - cy) < radius
    if closed:
        start = next(i for i, p in enumerate(pts) if not inside(p))
        pts = pts[start:] + pts[1:start + 1]

    def hit(a, b):
        dx, dy = b[0] - a[0], b[1] - a[1]
        fx, fy = a[0] - cx, a[1] - cy
        A, B, C = dx * dx + dy * dy, 2 * (fx * dx + fy * dy), fx * fx + fy * fy - radius * radius
        disc = math.sqrt(max(0.0, B * B - 4 * A * C))
        for t in sorted(((-B - disc) / (2 * A), (-B + disc) / (2 * A))):
            if 0 <= t <= 1:
                return a[0] + dx * t, a[1] + dy * t
        return b

    runs, cur = [], []
    for i, p in enumerate(pts):
        if not inside(p):
            if not cur and i > 0 and inside(pts[i - 1]):
                cur.append(hit(p, pts[i - 1]))
            cur.append(p)
        elif cur:
            cur.append(hit(pts[i - 1], p))
            runs.append(cur)
            cur = []
    if cur:
        runs.append(cur)
    length = lambda run: sum(math.hypot(b[0] - a[0], b[1] - a[1]) for a, b in zip(run, run[1:]))
    return ["M" + "L".join(f"{_f(x)},{_f(y)}" for x, y in run) for run in runs if len(run) > 1 and length(run) > 1.0]


def build(g):
    line, poly, rrect, circle, ellipse, arc = g.line, g.poly, g.rrect, g.circle, g.ellipse, g.arc
    arrowhead, rounded_tip, pt = g.arrowhead, g.rounded_tip, g.pt
    LG, MD, SM, DOT = g.R_LG, g.R_MD, g.R_SM, g.DOT

    # ------------------------------------------------------------------ geometry helpers
    def dot(x, y, r=DOT):
        return circle(x, y, r)

    def on(c, r, deg):
        a = math.radians(deg)
        return c[0] + r * math.cos(a), c[1] + r * math.sin(a)

    def rot(points, deg, c=(12, 12)):
        a = math.radians(deg)
        ca, sa = math.cos(a), math.sin(a)
        return [(c[0] + (x - c[0]) * ca - (y - c[1]) * sa, c[1] + (x - c[0]) * sa + (y - c[1]) * ca) for x, y in points]

    def rect_pts(x, y, w, h):
        return [(x, y), (x + w, y), (x + w, y + h), (x, y + h)]

    def regular(n, cx, cy, r, start=-90):
        return [on((cx, cy), r, start + i * 360 / n) for i in range(n)]

    def star(n, cx, cy, r_out, r_in, start=-90):
        return [on((cx, cy), r_out if i % 2 == 0 else r_in, start + i * 180 / n) for i in range(n * 2)]

    def toward(p, q, d):
        """Point at distance d from p towards q."""
        length = math.hypot(q[0] - p[0], q[1] - p[1])
        return p[0] + (q[0] - p[0]) * d / length, p[1] + (q[1] - p[1]) * d / length

    def seg(p, q):
        return line(p[0], p[1], q[0], q[1])

    def heading(p, q):
        return math.degrees(math.atan2(q[1] - p[1], q[0] - p[0]))

    def circles_meet(c1, r1, c2, r2):
        """Upper intersection of two circles."""
        d = math.hypot(c2[0] - c1[0], c2[1] - c1[1])
        a = (r1 * r1 - r2 * r2 + d * d) / (2 * d)
        h = math.sqrt(max(0.0, r1 * r1 - a * a))
        m = (c1[0] + a * (c2[0] - c1[0]) / d, c1[1] + a * (c2[1] - c1[1]) / d)
        p1 = (m[0] + h * (c2[1] - c1[1]) / d, m[1] - h * (c2[0] - c1[0]) / d)
        p2 = (m[0] - h * (c2[1] - c1[1]) / d, m[1] + h * (c2[0] - c1[0]) / d)
        return min(p1, p2, key=lambda p: p[1])

    def frame_path(origin, deg, cmds):
        """Build a path in a local frame (x across, y along an axis) rotated by deg about origin.

        cmds: ("M"|"L", (x, y)), ("C", c1, c2, p), ("A", r, large, sweep, p) or ("Z",)."""
        a = math.radians(deg)
        ca, sa = math.cos(a), math.sin(a)
        T = lambda q: pt((origin[0] + q[0] * ca - q[1] * sa, origin[1] + q[0] * sa + q[1] * ca))
        out = ""
        for c in cmds:
            if c[0] in "ML":
                out += c[0] + T(c[1])
            elif c[0] == "C":
                out += "C" + T(c[1]) + " " + T(c[2]) + " " + T(c[3])
            elif c[0] == "A":
                out += f"A{_f(c[1])},{_f(c[1])} 0 {c[2]} {c[3]} " + T(c[4])
            else:
                out += "Z"
        return out

    def sparkle(c, r, waist=0.3):
        """Four-pointed sparkle with concave sides (quadratic edges through a pinched waist)."""
        tips = [on(c, r, a) for a in (-90, 0, 90, 180)]
        ctrl = [on(c, r * waist, a) for a in (-45, 45, 135, 225)]
        d = f"M{pt(tips[0])}"
        for i in range(4):
            d += f"Q{pt(ctrl[i])},{pt(tips[(i + 1) % 4])}"
        return d + "Z"

    # ------------------------------------------------------------------ shared shapes
    def cloud(base=18.5, gap=None):
        """Cloud from three lobes on a flat base. gap=(x0, x1) opens the base for a glyph to pass."""
        lc, lr = (7.0, base - 3.75), 3.75
        mc, mr = (12.25, base - 7.75), 5.5
        rc, rr = (16.75, base - 4.0), 4.0
        lm, mrp = circles_meet(lc, lr, mc, mr), circles_meet(mc, mr, rc, rr)
        body = (f"A{_f(lr)},{_f(lr)} 0 0 1 {pt(lm)}A{_f(mr)},{_f(mr)} 0 0 1 {pt(mrp)}"
                f"A{_f(rr)},{_f(rr)} 0 0 1 {_f(rc[0])},{_f(base)}")
        if gap is None:
            return f"M{_f(lc[0])},{_f(base)}{body}Z"
        return f"M{_f(gap[0])},{_f(base)}H{_f(lc[0])}{body}H{_f(gap[1])}"

    folder_pts = [(3.75, 5.25), (9.25, 5.25), (11.25, 7.5), (20.25, 7.5), (20.25, 18.75), (3.75, 18.75)]

    def folder():
        return poly(folder_pts, [LG, SM, SM, LG, LG, LG], closed=True)

    fc = (12, 13.1)   # centre of the folder's body below the tab; glyphs stay within y 10.5..15.75

    shield = ("M12,3.75L18,5.9Q19.25,6.35 19.25,7.65V11.5C19.25,15.6 16.3,18.7 12,20.25"
              "C7.7,18.7 4.75,15.6 4.75,11.5V7.65Q4.75,6.35 6,5.9Z")

    def shield_x(y):
        """Right edge of the shield's lower curve at height y (centreline)."""
        if y <= 11.5:
            return 19.25
        p = [(19.25, 11.5), (19.25, 15.6), (16.3, 18.7), (12, 20.25)]
        best = None
        for i in range(2001):
            t = i / 2000
            u = 1 - t
            w = (u * u * u, 3 * u * u * t, 3 * u * t * t, t * t * t)
            xx = sum(wi * pi[0] for wi, pi in zip(w, p))
            yy = sum(wi * pi[1] for wi, pi in zip(w, p))
            if best is None or abs(yy - y) < abs(best[1] - y):
                best = (xx, yy)
        return best[0]

    def chevrons(c, h, w, spread):
        """< > pair centred on c: each chevron h tall and w deep, with its tip spread/2 from c."""
        cx, cy = c
        return [poly([(cx - spread / 2 + w, cy - h / 2), (cx - spread / 2, cy), (cx - spread / 2 + w, cy + h / 2)], SM),
                poly([(cx + spread / 2 - w, cy - h / 2), (cx + spread / 2, cy), (cx + spread / 2 - w, cy + h / 2)], SM)]

    def glyph_arrow(x, y_tail, y_tip, arm=2.75):
        return [line(x, y_tail, x, y_tip), arrowhead((x, y_tip), -90 if y_tip < y_tail else 90, arm=arm, r=SM)]

    def person(cx, head_cy, head_r, sh_r, base):
        return [circle(cx, head_cy, head_r), f"M{_f(cx - sh_r)},{_f(base)}A{_f(sh_r)},{_f(sh_r)} 0 0 1 {_f(cx + sh_r)},{_f(base)}"]

    def asterisk(c, r):
        return [seg(on(c, r, a), on(c, r, a + 180)) for a in (90, 30, -30)]

    def snowflake():
        out, c = [], (12, 12)
        for a in (90, 30, -30):
            out.append(seg(on(c, 8.75, a), on(c, 8.75, a + 180)))
            for end in (a, a + 180):
                tip = on(c, 6.0, end)
                for side in (-1, 1):
                    out.append(seg(tip, on(tip, 2.5, end + side * 45)))
        return out

    def sync_arrows(c=(12, 12), r=7.25, arm=3.5):
        out = []
        for start in (200.0, 20.0):
            sweep = 130.0
            out.append(arc(c[0], c[1], r, start, sweep))
            e, b = on(c, r, start + sweep), on(c, r, start + sweep - 30)
            out.append(arrowhead(e, heading(b, e), arm=arm, spread=40))
        return out

    icons = {}

    def add(name, strokes, dots=(), mirrored=False, nudge=(0.0, 0.0)):
        """Register an icon centred on the grid by its outer bounds (plus an optional optical nudge)."""
        x0, y0, x1, y1 = bounds(strokes, dots)
        dx = round((12 - (x0 + x1) / 2) / 0.05) * 0.05 + nudge[0]
        dy = round((12 - (y0 + y1) / 2) / 0.05) * 0.05 + nudge[1]
        icons[name] = ([translate(s, dx, dy) for s in strokes], [translate(d, dx, dy) for d in dots], mirrored)

    frame = (3.75, 4.75, 16.5, 14.5)   # landscape frame, the same as the terminal icon

    # ================================================================== shapes and symbols
    add("circle", [circle(12, 12, 8.75)])
    add("square", [rrect(4.25, 4.25, 15.5, 15.5, LG)])
    add("hexagon", [poly(regular(6, 12, 12, 9.25), MD, closed=True)])
    add("pentagon", [poly(regular(5, 12, 12.9, 9.5), MD, closed=True)])
    add("change_history", [poly([(12, 3.5), (21, 19.25), (3, 19.25)], MD, closed=True)])
    add("star", [poly(star(5, 12, 12.9, 10.25, 4.4), [SM, 0.75] * 5, closed=True)])
    gem = [(7.25, 4.75), (16.75, 4.75), (20.75, 9.5), (12, 19.75), (3.25, 9.5)]
    add("diamond", [poly(gem, [SM, SM, SM, MD, SM], closed=True),
                    seg(rounded_tip(gem[4], gem[3], gem[0], SM), rounded_tip(gem[2], gem[1], gem[3], SM))])
    add("favorite", ["M12,20C7,16.5 3.5,13.25 3.5,9.25A4.25,4.25 0 0 1 12,7.25A4.25,4.25 0 0 1 20.5,9.25"
                     "C20.5,13.25 17,16.5 12,20Z"])
    add("bolt", [poly([(14, 3.25), (5.75, 13.5), (11.5, 13.5), (10, 20.75), (18.25, 10.5), (12.5, 10.5)], SM, closed=True)])
    add("all_inclusive", ["M12,12C10,8.75 8.5,7.75 6.75,7.75A4.25,4.25 0 0 0 6.75,16.25C8.5,16.25 10,15.25 12,12"
                          "C14,8.75 15.5,7.75 17.25,7.75A4.25,4.25 0 0 1 17.25,16.25C15.5,16.25 14,15.25 12,12Z"])
    add("emergency", asterisk((12, 12), 8.75))
    add("ac_unit", snowflake())
    add("auto_awesome", [sparkle((10, 14), 7.25), sparkle((17.75, 6.25), 3.25)])
    # 2x2 cells on a 9-unit pitch, each glyph about 6.5 across, so neighbours keep ~1.5 clear.
    add("interests", [circle(7.4, 7.4, 3.5), rrect(13.5, 4.25, 6.25, 6.25, SM),
                      poly([(7.4, 12.9), (11.4, 19.9), (3.4, 19.9)], SM, closed=True),
                      "M16.6,20.1C14.1,18.5 12.85,17 12.85,15.35A1.875,1.875 0 0 1 16.6,14.6A1.875,1.875 0 0 1 20.35,15.35"
                      "C20.35,17 19.1,18.5 16.6,20.1Z"])
    add("category", [poly([(12, 3.25), (16.4, 10.75), (7.6, 10.75)], SM, closed=True), circle(7.5, 16.4, 3.5),
                     rrect(13.4, 13.25, 6.25, 6.25, SM)])
    add("widgets", [rrect(4.25, 4.25, 6, 6, SM), rrect(4.25, 13.5, 6, 6, SM), rrect(13.5, 13.5, 6, 6, SM),
                    poly(regular(4, 16.5, 7.25, 4.1), SM, closed=True)])
    add("apps", [], [dot(x, y, 1.65) for x in (5.25, 12, 18.75) for y in (5.25, 12, 18.75)])
    add("dashboard", [rrect(4.25, 4.25, 6.25, 8.25, MD), rrect(4.25, 15.5, 6.25, 4.25, MD),
                      rrect(13.5, 4.25, 6.25, 4.25, MD), rrect(13.5, 11.5, 6.25, 8.25, MD)])
    add("label", [poly([(3.5, 6.25), (15.75, 6.25), (20.75, 12), (15.75, 17.75), (3.5, 17.75)], [MD, SM, SM, SM, MD], closed=True)])
    add("sell", [poly([(3.5, 12.25), (11.75, 4), (20, 4), (20, 12.25), (11.75, 20.5)], [SM, SM, MD, SM, SM], closed=True)],
        [dot(16, 8)])
    add("bookmark", [poly([(6, 3.75), (18, 3.75), (18, 20.25), (12, 15.75), (6, 20.25)], [MD, MD, SM, SM, SM], closed=True)])
    add("flag", [line(5.25, 3.75, 5.25, 20.25),
                 poly([(5.25, 4.5), (18.75, 4.5), (15.25, 9), (18.75, 13.5), (5.25, 13.5)], [0, SM, SM, SM, 0])])
    add("priority_high", [line(12, 4.25, 12, 14.25)], [dot(12, 18.75, 1.4)])
    add("warning", [poly([(12, 3.5), (21, 19.5), (3, 19.5)], MD, closed=True), line(12, 9.25, 12, 13.25)],
        [dot(12, 16.5, 1.15)])
    add("help", [circle(12, 12, 8.75), "M9.5,9.75A2.5,2.5 0 1 1 13.2,11.95C12.4,12.4 12,13 12,13.75"], [dot(12, 16.75, 1.15)])
    add("info", [circle(12, 12, 8.75), line(12, 11, 12, 16.5)], [dot(12, 7.75)])
    add("regular_expression", asterisk((15, 9), 5.25), [dot(6.75, 17.25, 2.1)])
    add("function", ["M16.25,4.6C13.25,3.9 12,5.4 11.5,8L10,16C9.5,18.6 8.25,20.1 5.75,19.4", line(8, 10, 14.75, 10)])
    add("functions", [poly([(17.75, 7), (17.75, 4.25), (6.25, 4.25), (12.5, 12), (6.25, 19.75), (17.75, 19.75), (17.75, 17)], SM)])
    add("token", [poly(regular(6, 12, 12, 9.25), MD, closed=True), poly(regular(4, 12, 12, 4), SM, closed=True)])

    # ================================================================== code and development
    add("code_blocks", [rrect(*frame, LG)] + chevrons((12, 12), 5.5, 2.5, 8.5))
    add("data_object", ["M9,4.25C7,4.25 6.75,5.5 6.75,7.75V9.75C6.75,11.1 6,12 4.5,12C6,12 6.75,12.9 6.75,14.25V16.25"
                        "C6.75,18.5 7,19.75 9,19.75",
                        "M15,4.25C17,4.25 17.25,5.5 17.25,7.75V9.75C17.25,11.1 18,12 19.5,12C18,12 17.25,12.9 17.25,14.25V16.25"
                        "C17.25,18.5 17,19.75 15,19.75"])
    add("data_array", [poly([(9.25, 4.25), (5.5, 4.25), (5.5, 19.75), (9.25, 19.75)], SM),
                       poly([(14.75, 4.25), (18.5, 4.25), (18.5, 19.75), (14.75, 19.75)], SM)])
    add("css", [line(10.25, 4.25, 8.75, 19.75), line(15.25, 4.25, 13.75, 19.75), line(5, 9, 19.75, 9), line(4.25, 15, 19, 15)])
    add("html", [poly([(7.75, 7), (3.25, 12), (7.75, 17)], MD), poly([(16.25, 7), (20.75, 12), (16.25, 17)], MD),
                 line(13.5, 5.25, 10.5, 18.75)])
    add("javascript", [rrect(4.25, 4.25, 15.5, 15.5, LG), poly([(11, 8.75), (11, 16.25), (7.5, 16.25), (7.5, 14.25)], [0, SM, SM, 0]),
                       poly([(17.25, 8.75), (13.75, 8.75), (13.75, 12.5), (17.25, 12.5), (17.25, 16.25), (13.5, 16.25)], [0, SM, SM, SM, SM, 0])])
    add("api", [poly([(7.75, 7), (3.25, 12), (7.75, 17)], MD), poly([(16.25, 7), (20.75, 12), (16.25, 17)], MD),
                poly(regular(4, 12, 12, 3), SM, closed=True)])
    # Clipboard: the clip sits on the board's top edge; the glyph centres on the board below the clip.
    add("integration_instructions", [rrect(4.75, 5, 14.5, 15.25, LG), poly([(9, 5), (9, 3.5), (15, 3.5), (15, 5)], SM)]
        + chevrons((12, 13), 4.5, 2.0, 7.0))
    add("developer_mode", [rrect(6.25, 3.25, 11.5, 17.5, LG)] + chevrons((12, 12), 4.5, 2.0, 6.5))
    add("developer_board", [rrect(3.75, 5, 14, 14, MD)] + [line(17.75, y, 20.5, y) for y in (8.5, 12, 15.5)]
        + [rrect(7.5, 8.75, 6.5, 6.5, SM)])
    # Bug: one capsule outline; its whole top dome is the head (as wide as the body, no neck),
    # marked off by a seam line across, with three legs a side.
    bug, body_r, top_c, bot_c = [], 4.75, 9.75, 15.25
    bug.append(rrect(12 - body_r, top_c - body_r, 2 * body_r, bot_c - top_c + 2 * body_r, body_r))
    bug.append(line(12 - body_r, top_c, 12 + body_r, top_c))
    for y, dy_tip in ((12.75, -1.75), (15.25, 0), (17.75, 1.75)):
        xe = 12 - body_r if y <= bot_c else 12 - math.sqrt(body_r ** 2 - (y - bot_c) ** 2)
        bug.append(line(xe, y, 3.75, y + dy_tip))
        bug.append(line(24 - xe, y, 20.25, y + dy_tip))
    add("bug_report", bug)
    add("schema", [rrect(4, 4, 6.5, 4.5, SM), rrect(4, 15.5, 6.5, 4.5, SM), rrect(13.5, 9.75, 6.5, 4.5, SM),
                   line(7.25, 8.5, 7.25, 15.5), line(7.25, 12, 13.5, 12)])
    add("account_tree", [rrect(4, 3.5, 6.5, 5, SM), rrect(13.5, 9.5, 6.5, 4.5, SM), rrect(13.5, 16, 6.5, 4.5, SM),
                         poly([(7.25, 8.5), (7.25, 18.25), (13.5, 18.25)], MD), line(7.25, 11.75, 13.5, 11.75)])
    add("commit", [line(3.25, 12, 8.25, 12), circle(12, 12, 3.75), line(15.75, 12, 20.75, 12)])
    add("merge", [line(12, 4.25, 12, 11), arrowhead((12, 4.25), -90, arm=3.75), "M12,11C12,14.25 6.75,15.25 6.75,19.75",
                  "M12,11C12,14.25 17.25,15.25 17.25,19.75"])
    add("fork_right", [line(7.5, 20.25, 7.5, 3.75), "M7.5,15.75C7.5,11.5 10.75,9.25 17.5,9.25",
                       arrowhead((17.5, 9.25), 0, arm=3.75)])
    # Two sheets: the back one shows only its top-left L; the front carries a small plus over a minus.
    add("difference", [rrect(8.75, 7.75, 11, 12.5, MD), poly([(4.25, 16.25), (4.25, 3.75), (15, 3.75)], LG),
                       line(14.25, 10.5, 14.25, 14.0), line(12.5, 12.25, 16, 12.25), line(12.5, 17.0, 16, 17.0)])
    R, hw, sw, hc = 4.25, 1.6, 1.6, -11.5
    yh = hc + math.sqrt(R * R - hw * hw)
    ys = hc - math.sqrt(R * R - sw * sw)
    add("build", [frame_path((9, 15), 45, [("M", (hw, 0)), ("L", (hw, yh)), ("A", R, 0, 0, (sw, ys)), ("L", (sw, hc - 0.5)),
                                           ("A", sw, 0, 1, (-sw, hc - 0.5)), ("L", (-sw, ys)), ("A", R, 0, 0, (-hw, yh)),
                                           ("L", (-hw, 0)), ("A", hw, 0, 0, (hw, 0)), ("Z",)])])
    add("handyman", [rrect(3.75, 9, 16.5, 10.75, MD), poly([(9, 9), (9, 5.75), (15, 5.75), (15, 9)], SM),
                     line(3.75, 13.75, 10.25, 13.75), line(13.75, 13.75, 20.25, 13.75), rrect(10.25, 12.5, 3.5, 2.75, 0.75)])
    add("construction", [line(4.5, 19.5, 13.45, 10.55), poly(rot(rect_pts(10, 6.75, 10, 4.5), 45, (15, 9)), SM, closed=True)])
    add("extension", ["M5,10Q5,8.5 6.5,8.5H9.1A2.4,2.4 0 1 1 12.9,8.5H15.5Q17,8.5 17,10V12.35A2.4,2.4 0 1 1 17,16.15V18.5"
                       "Q17,20 15.5,20H6.5Q5,20 5,18.5Z"])
    # Calculator: the four operators on their own, with room around each.
    add("calculate", [line(7.5, 4.75, 7.5, 10.25), line(4.75, 7.5, 10.25, 7.5), line(13.75, 7.5, 19.25, 7.5),
                      line(5.5, 14.5, 9.5, 18.5), line(9.5, 14.5, 5.5, 18.5), line(13.75, 15.25, 19.25, 15.25), line(13.75, 17.75, 19.25, 17.75)])
    add("tune", [line(4, 7, 20, 7), line(4, 12, 20, 12), line(4, 17, 20, 17)], [dot(15, 7, 2), dot(8.5, 12, 2), dot(13, 17, 2)])
    # Connectors end on each node's ring.
    nodes, nr = [(12, 6.5), (6.25, 16.75), (17.75, 16.75)], 2.5
    wh = [circle(*n, nr) for n in nodes]
    for a, b in ((0, 1), (0, 2), (1, 2)):
        wh.append(seg(toward(nodes[a], nodes[b], nr), toward(nodes[b], nodes[a], nr)))
    add("webhook", wh)
    hub_c, hub = (12, 13.25), [circle(12, 13.25, 2.5)]
    for a in (-90, 30, 150):
        hub.append(circle(*on(hub_c, 7.25, a), 1.75))
        hub.append(seg(on(hub_c, 2.5, a), on(hub_c, 7.25 - 1.75, a)))
    add("hub", hub)
    add("database", [ellipse(12, 6.5, 7, 2.5), line(5, 6.5, 5, 17.5), line(19, 6.5, 19, 17.5),
                     "M5,17.5A7,2.5 0 0 0 19,17.5", "M5,12A7,2.5 0 0 0 19,12"])
    add("dns", [rrect(3.75, 4, 16.5, 6.5, MD), rrect(3.75, 13.5, 16.5, 6.5, MD)], [dot(7.5, 7.25), dot(7.5, 16.75)])
    add("router", [rrect(3.75, 11.5, 16.5, 8, MD), line(16.25, 11.5, 16.25, 5.75)], [dot(7.5, 15.5), dot(11, 15.5)])
    add("cable", [rrect(8, 6.25, 8, 6.5, SM), line(10.5, 6.25, 10.5, 3.5), line(13.5, 6.25, 13.5, 3.5), line(12, 12.75, 12, 20.5)])
    # USB trident: the terminals are filled marks so the small glyph stays clean.
    add("usb", [line(12, 19, 12, 4.5), arrowhead((12, 4.5), -90, arm=2.75, r=SM),
                poly([(12, 15.75), (7.75, 13.25), (7.75, 11)], SM), poly([(12, 13), (16.25, 10.5), (16.25, 8.75)], SM)],
        [rrect(6.25, 8.25, 3, 2.75, 0.6), dot(16.25, 7.6, 1.5), dot(12, 19.25, 1.75)])

    # ================================================================== devices and hardware
    add("computer", [rrect(4.75, 5, 14.5, 10.5, MD), line(3, 18.75, 21, 18.75)])
    add("laptop_windows", [rrect(4.75, 5, 14.5, 10.5, MD), line(3, 18.75, 21, 18.75), line(9.75, 15.5, 9.25, 18.75)])
    add("desktop_windows", [rrect(3.25, 4.25, 17.5, 11.75, MD), line(12, 16, 12, 19.75), line(8, 19.75, 16, 19.75)])
    add("monitor", [rrect(3.25, 4.25, 17.5, 12.25, MD), line(8, 19.75, 16, 19.75)])
    add("devices", [rrect(3.25, 5.25, 10.75, 8.75, MD), line(5.25, 18, 12, 18), line(8.62, 14, 8.62, 18),
                    rrect(16.75, 8.75, 4, 10.5, SM)])
    add("smartphone", [rrect(6.25, 3.25, 11.5, 17.5, LG), line(10.5, 17.25, 13.5, 17.25)])
    add("tablet_android", [rrect(4.75, 3, 14.5, 18, LG), line(10.5, 18, 13.5, 18)])
    add("watch", [circle(12, 12, 5.5), poly([(9.5, 7.1), (9.5, 3.5), (14.5, 3.5), (14.5, 7.1)], SM),
                  poly([(9.5, 16.9), (9.5, 20.5), (14.5, 20.5), (14.5, 16.9)], SM), poly([(12, 9.75), (12, 12), (13.75, 13)], SM)])
    add("keyboard", [rrect(3, 6, 18, 12, MD), line(8.5, 15, 15.5, 15)],
        [dot(x, 9.4, 1.0) for x in (6.6, 10.2, 13.8, 17.4)] + [dot(x, 12.2, 1.0) for x in (8.4, 12, 15.6)])
    add("keyboard_command_key", ["M9,9H15V15H9Z", "M9,9V7.25A2.25,2.25 0 1 0 6.75,9.5H9",
                                 "M15,9V7.25A2.25,2.25 0 1 1 17.25,9.5H15", "M9,15V16.75A2.25,2.25 0 1 1 6.75,14.5H9",
                                 "M15,15V16.75A2.25,2.25 0 1 0 17.25,14.5H15"])
    add("hard_drive", [rrect(3.5, 7, 17, 10, MD), line(6.75, 12, 11.75, 12)], [dot(16.75, 12, 1.25)])
    add("sd_card", [poly([(9.25, 3.5), (18.5, 3.5), (18.5, 20.5), (5.5, 20.5), (5.5, 7.25)], [SM, MD, MD, MD, SM], closed=True)]
        + [line(x, 6.75, x, 9.25) for x in (10.25, 12.75, 15.25)])
    add("battery_full", [rrect(7, 5, 10, 15.75, MD), poly([(9.75, 5), (9.75, 3.25), (14.25, 3.25), (14.25, 5)], SM)],
        [rrect(9.75, 8, 4.5, 10, 1)])
    add("power", ["M6.25,7.5H17.75V11A5.75,5.75 0 0 1 6.25,11Z", line(9.5, 7.5, 9.5, 3.5), line(14.5, 7.5, 14.5, 3.5),
                  line(12, 16.75, 12, 20.5)])
    add("power_settings_new", [arc(12, 12.75, 7.75, -55, 290), line(12, 3.5, 12, 11.25)])
    # Printer: the output sheet passes through the body's open bottom; the top sheet sits on the body.
    add("print", [poly([(7.5, 16.75), (3.75, 16.75), (3.75, 8.5), (20.25, 8.5), (20.25, 16.75), (16.5, 16.75)], [0, MD, MD, MD, MD, 0]),
                  poly([(7.5, 8.5), (7.5, 4), (16.5, 4), (16.5, 8.5)], SM),
                  poly([(7.5, 13.25), (16.5, 13.25), (16.5, 20.25), (7.5, 20.25)], SM, closed=True)])
    add("photo_camera", [rrect(3.25, 7, 17.5, 12.5, MD), poly([(8.5, 7), (9.75, 4.75), (14.25, 4.75), (15.5, 7)], SM),
                         circle(12, 13.25, 3.5)])
    add("videocam", [rrect(3.25, 6.75, 12.25, 10.5, MD), poly([(15.5, 10.25), (20.75, 7.75), (20.75, 16.25), (15.5, 13.75)], SM)])
    add("mic", [rrect(9, 3.5, 6, 10.75, 3), "M5.75,11.5A6.25,6.25 0 0 0 18.25,11.5", line(12, 17.75, 12, 20.5)])
    add("headphones", ["M4.25,15V12.5A7.75,7.75 0 0 1 19.75,12.5V15", rrect(4.25, 13.5, 4.25, 6.75, SM),
                       rrect(15.5, 13.5, 4.25, 6.75, SM)])
    add("speed", [arc(12, 14, 8.75, 150, 240), line(12, 14, 15.75, 9.5)], [dot(12, 14, 1.5)])
    add("cell_tower", [poly([(8.5, 20.5), (12, 11), (15.5, 20.5)], SM), arc(12, 7.5, 3.75, 140, 80), arc(12, 7.5, 3.75, -40, 80),
                       arc(12, 7.5, 7.25, 145, 70), arc(12, 7.5, 7.25, -35, 70)], [dot(12, 7.5, 1.35)])
    add("satellite_alt", [poly(rot(rect_pts(9.5, 9.5, 5, 5), 45), SM, closed=True),
                          poly(rot(rect_pts(3.48, 5.6, 7.5, 3.4), -45, (7.23, 7.3)), SM, closed=True),
                          poly(rot(rect_pts(13.02, 15, 7.5, 3.4), -45, (16.77, 16.7)), SM, closed=True),
                          line(10.23, 10.23, 8.43, 8.43), line(13.77, 13.77, 15.57, 15.57), arc(12, 12, 8.5, 112, 46)])
    add("wifi", [arc(12, 18, 11, -133, 86), arc(12, 18, 7.25, -133, 86), arc(12, 18, 3.5, -133, 86)], [dot(12, 18, 1.4)])
    add("rss_feed", [arc(5, 19, 7.5, -90, 90), arc(5, 19, 14, -90, 90)], [dot(6.25, 17.75, 1.6)])
    add("podcasts", [arc(12, 10.5, 8, 145, 250), arc(12, 10.5, 4.5, 145, 250), line(12, 14, 12, 20.5)],
        [dot(12, 10.5, 1.5)])

    # ================================================================== files and documents
    add("folder", [folder()])
    add("folder_open", [poly([(3.75, 18.75), (3.75, 5.25), (9.25, 5.25), (11.25, 7.5), (18, 7.5), (18, 10.5)],
                             [0, LG, SM, SM, LG, 0]),
                        poly([(3.75, 18.75), (6.75, 10.5), (21, 10.5), (18, 18.75)], SM, closed=True)])
    add("folder_code", [folder()] + chevrons(fc, 4.75, 2.1, 7.0))
    add("folder_shared", [folder(), circle(12, 11.75, 1.75), "M7.75,18.75A4.25,2.6 0 0 1 16.25,18.75"])
    add("folder_zip", [folder(), line(12, 7.5, 12, 12), rrect(10.5, 12, 3, 4, 1)])
    add("topic", [folder(), line(7.75, 11.75, 16.25, 11.75), line(7.75, 15, 13.25, 15)])
    add("article", [rrect(4.75, 3.75, 14.5, 16.5, LG), line(8.25, 8.5, 15.75, 8.5), line(8.25, 12, 15.75, 12),
                    line(8.25, 15.5, 12.75, 15.5)])
    add("description", [poly([(5, 3.75), (14, 3.75), (19, 8.75), (19, 20.25), (5, 20.25)], [MD, SM, SM, MD, MD], closed=True),
                        line(8.5, 12.75, 15.5, 12.75), line(8.5, 16.25, 13.25, 16.25)])
    add("sticky_note_2", [poly([(4.25, 4.25), (19.75, 4.25), (19.75, 14.5), (14.5, 19.75), (4.25, 19.75)], [LG, LG, SM, SM, LG],
                               closed=True), poly([(19.75, 14.5), (14.5, 14.5), (14.5, 19.75)], SM)])
    add("edit_note", [line(3.75, 7, 13, 7), line(3.75, 11.25, 10, 11.25), line(3.75, 15.5, 7.25, 15.5),
                      poly([(10.5, 20.25), (10.75, 17.75), (17, 11.5), (19.5, 14), (13.25, 20.25)], SM, closed=True)])
    add("draw", [poly([(6.5, 16.5), (7, 13), (15.75, 4.25), (18.75, 7.25), (10, 16)], MD, closed=True),
                 "M4.25,20C6.25,18.5 8,21 10.25,19.5"])
    add("attach_file", ["M16.25,8V16.25A4.25,4.25 0 0 1 7.75,16.25V6.75A2.75,2.75 0 0 1 13.25,6.75V15.75A1.25,1.25 0 0 1 10.75,15.75V8.5"])
    # Box: lid band on top; the glyph centres on the body under it.
    add("archive", [rrect(3.75, 4.25, 16.5, 4.5, SM), poly([(5.25, 8.75), (5.25, 19.75), (18.75, 19.75), (18.75, 8.75)], MD)]
        + glyph_arrow(12, 11.25, 17.0, arm=2.5))
    add("inventory_2", [rrect(3.75, 4.25, 16.5, 4.5, SM), poly([(5.25, 8.75), (5.25, 19.75), (18.75, 19.75), (18.75, 8.75)], MD),
                        line(10, 12.25, 14, 12.25)])
    pk = [(4.25, 7.75), (6.5, 4.25), (17.5, 4.25), (19.75, 7.75), (19.75, 19.75), (4.25, 19.75)]
    add("package_2", [poly(pk, [SM, SM, SM, SM, MD, MD], closed=True),
                      seg(rounded_tip(pk[0], pk[5], pk[1], SM), rounded_tip(pk[3], pk[2], pk[4], SM)),
                      line(12, 4.25, 12, 11)])
    add("newspaper", [rrect(*frame, LG), rrect(7.25, 8.25, 5, 4.25, SM), line(15, 8.75, 16.75, 8.75),
                      line(15, 12, 16.75, 12), line(7.25, 15.75, 16.75, 15.75)])
    book_l = "M12,8.75C10.9,5.9 7.6,4.75 5.1,5.05Q3.75,5.2 3.75,6.55V16.2Q3.75,17.55 5.1,17.4C7.6,17.15 10.9,17.9 12,20.5"
    book_r = "M12,8.75C13.1,5.9 16.4,4.75 18.9,5.05Q20.25,5.2 20.25,6.55V16.2Q20.25,17.55 18.9,17.4C16.4,17.15 13.1,17.9 12,20.5"
    add("auto_stories", [book_l, book_r, line(12, 8.75, 12, 20.5)])
    add("menu_book", [book_l, book_r, line(12, 8.75, 12, 20.5), "M6.25,8.9C7.5,8.85 8.6,9.2 9.5,9.9", "M17.75,8.9C16.5,8.85 15.4,9.2 14.5,9.9",
                      "M6.25,12.4C7.5,12.35 8.6,12.7 9.5,13.4", "M17.75,12.4C16.5,12.35 15.4,12.7 14.5,13.4"])
    add("image", [rrect(3.75, 4.25, 16.5, 15.5, LG), poly([(3.75, 16.25), (8.5, 11.5), (12, 15), (14.75, 12.25), (20.25, 16.25)], SM)],
        [dot(15.5, 8.75, 1.5)])
    # The back sheet's corner is concentric with the front sheet's (radius grows by the offset), so the
    # two curves read as one stack instead of repeating the same small radius.
    add("photo_library", [rrect(7.5, 3.75, 12.75, 12.75, MD), poly([(7.5, 13.25), (10.5, 10.25), (12.75, 12.5), (15, 10.25), (20.25, 13.5)], SM),
                          poly([(3.75, 8), (3.75, 20.25), (16, 20.25)], MD + 3.75)], [dot(16.5, 7.5, 1.25)])
    add("table_chart", [rrect(*frame, MD), line(3.75, 9.5, 20.25, 9.5), line(10, 9.5, 10, 19.25), line(3.75, 14.5, 20.25, 14.5)])
    add("calendar_month", [rrect(3.75, 5.5, 16.5, 14.75, LG), line(3.75, 10, 20.25, 10), line(8.5, 3.5, 8.5, 7.25),
                           line(15.5, 3.5, 15.5, 7.25)],
        [dot(8.25, 13.6, 1.05), dot(12, 13.6, 1.05), dot(15.75, 13.6, 1.05), dot(8.25, 16.9, 1.05), dot(12, 16.9, 1.05)])
    add("schedule", [circle(12, 12, 8.75), poly([(12, 7.5), (12, 12), (15.25, 14)], SM)])
    # History: the dial's tail starts on the left and its arrow shows counter-clockwise travel.
    hc, hr, h_start = (12.5, 12), 7.75, 165.0
    hs, hb = on(hc, hr, h_start), on(hc, hr, h_start + 25)
    add("history", [arc(hc[0], hc[1], hr, h_start, 285), arrowhead(hs, heading(hb, hs), arm=3.5, spread=42),
                    poly([(12.5, 8), (12.5, 12), (15.25, 13.75)], SM)])
    add("pie_chart", [circle(12, 12, 8.75), poly([(12, 3.25), (12, 12), (20.75, 12)], SM)])
    add("bar_chart", [line(6, 20, 6, 11.5), line(12, 20, 12, 4), line(18, 20, 18, 8.5)])
    add("analytics", [rrect(4.25, 4.25, 15.5, 15.5, LG), line(8.5, 15.75, 8.5, 12.5), line(12, 15.75, 12, 8.25),
                      line(15.5, 15.75, 15.5, 13.5)])
    # The chart line ends clear of the magnifier.
    add("query_stats", [poly([(3.5, 14.25), (7.25, 9), (10.25, 12), (15.75, 5)], SM), circle(15.5, 15.5, 3.5),
                        seg(on((15.5, 15.5), 3.5, 45), (20.25, 20.25))])

    # ================================================================== network, cloud, sync
    add("cloud", [cloud(18.5)])
    # Cut-out: the base opens around the arrow and the arrow runs through the opening.
    add("cloud_upload", [cloud(17.25, gap=(9.5, 14.5))] + glyph_arrow(12, 18.25, 10.75, arm=3))
    add("backup", [cloud(17.25, gap=(9.5, 14.5))] + glyph_arrow(12, 18.25, 10.75, arm=3))
    add("cloud_download", [cloud(17.25, gap=(7.75, 16.25))] + glyph_arrow(12, 11.25, 18.75, arm=2.75))
    # Badge cut-out: the sync glyph sits at the lower right and the cloud is cut away around it.
    sync_c, sync_r, cs = (16.5, 16.5), 3.5, []
    for start in (200.0, 20.0):
        cs.append(arc(sync_c[0], sync_c[1], sync_r, start, 125))
        e, b = on(sync_c, sync_r, start + 125), on(sync_c, sync_r, start + 100)
        cs.append(arrowhead(e, heading(b, e), arm=2.25, spread=42, r=0.9))
    reach = max(math.hypot(x - sync_c[0], y - sync_c[1]) for path in cs for x, y in flatten(path))
    add("cloud_sync", clip_out(cloud(16.25), sync_c[0], sync_c[1], reach + 2.75) + cs)
    add("upload", [line(12, 14.75, 12, 4.25), arrowhead((12, 4.25), -90, arm=5.5),
                   poly([(4.75, 15.25), (4.75, 19.25), (19.25, 19.25), (19.25, 15.25)], LG)])
    add("sync", sync_arrows())
    add("swap_horiz", [line(4, 8.25, 19.5, 8.25), arrowhead((19.5, 8.25), 0, arm=3.75), line(20, 15.75, 4.5, 15.75),
                       arrowhead((4.5, 15.75), 180, arm=3.75)])
    share_n = [(17.5, 5.75), (6.5, 12), (17.5, 18.25)]
    add("share", [circle(*n, 2.6) for n in share_n]
        + [seg(toward(share_n[1], share_n[0], 2.6), toward(share_n[0], share_n[1], 2.6)),
           seg(toward(share_n[1], share_n[2], 2.6), toward(share_n[2], share_n[1], 2.6))])
    add("send", [poly([(3.75, 4.25), (20.5, 12), (3.75, 19.75), (6.5, 12)], [SM, MD, SM, SM], closed=True), line(6.5, 12, 11.75, 12)])
    add("public", [circle(12, 12, 8.75), ellipse(12, 12, 3.75, 8.75), line(3.98, 8.75, 20.02, 8.75), line(3.98, 15.25, 20.02, 15.25)])
    # The magnifier's lens is the globe.
    tc, tr = (10.5, 10.5), 6.75
    add("travel_explore", [circle(*tc, tr), ellipse(tc[0], tc[1], 2.75, tr), line(tc[0] - tr, tc[1], tc[0] + tr, tc[1]),
                           seg(on(tc, tr, 45), (20, 20))])
    add("translate", [line(3.5, 6, 12.5, 6), line(8, 3.75, 8, 6), "M5.25,8.5C6.25,11.5 8.75,14 12,15.25",
                      "M10.75,6C10,10 7.5,13.25 3.75,15.25", poly([(13, 20.25), (16.75, 10.75), (20.5, 20.25)], SM),
                      line(14.25, 17.25, 19.25, 17.25)])
    add("map", [poly([(3.75, 6.25), (9, 4.25), (15, 6.25), (20.25, 4.25), (20.25, 17.75), (15, 19.75), (9, 17.75), (3.75, 19.75)],
                     SM, closed=True), line(9, 4.25, 9, 17.75), line(15, 6.25, 15, 19.75)])
    add("explore", [circle(12, 12, 8.75), poly([(16.375, 7.625), (13.56, 13.56), (7.625, 16.375), (10.44, 10.44)], SM, closed=True)])
    add("flight", ["M12,3.5C12.9,3.5 13.25,4.25 13.25,5.25V9.5L20.25,13.5V15.25L13.25,13.25V17.5L15.25,19V20.5L12,19.5"
                   "L8.75,20.5V19L10.75,17.5V13.25L3.75,15.25V13.5L10.75,9.5V5.25C10.75,4.25 11.1,3.5 12,3.5Z"])
    add("train", [rrect(5.5, 3.5, 13, 13.25, LG), line(5.5, 9.5, 18.5, 9.5), line(8.5, 16.75, 6.75, 20.25),
                  line(15.5, 16.75, 17.25, 20.25)], [dot(8.75, 13.25), dot(15.25, 13.25)])
    add("directions_car", [poly([(3.75, 16.5), (3.75, 12.25), (6.5, 6.75), (17.5, 6.75), (20.25, 12.25), (20.25, 16.5)], SM, closed=True),
                           line(3.75, 12.25, 20.25, 12.25), poly([(5.75, 16.5), (5.75, 19.25), (8.5, 19.25), (8.5, 16.5)], SM),
                           poly([(15.5, 16.5), (15.5, 19.25), (18.25, 19.25), (18.25, 16.5)], SM)])
    # Bicycle: two wheels and a frame whose tubes meet at the hubs and the bottom bracket.
    rh, fh, bb, st, ht = (6.5, 15.75), (17.5, 15.75), (11.25, 15.75), (9.5, 9.75), (15.5, 9.75)
    add("directions_bike", [circle(*rh, 3.5), circle(*fh, 3.5), poly([rh, st, ht, fh], SM), poly([st, bb, ht], SM),
                            line(7.75, 9.75, 11.25, 9.75), poly([ht, (15, 7.25), (17, 7.25)], SM)])

    # ================================================================== people and communication
    add("person", person(12, 7.75, 3.5, 6.75, 20.5))
    fc_, fr_ = (8.75, 19.5), 5.25
    bc_, br_ = (16.75, 19.5), 4.25
    em = circles_meet(bc_, br_, fc_, fr_ + 2.75)
    add("group", [circle(8.75, 8.5, 3), f"M3.5,19.5A5.25,5.25 0 0 1 14,19.5", circle(16.75, 8.25, 2.5),
                  f"M{pt(em)}A{_f(br_)},{_f(br_)} 0 0 1 21,19.5"])
    add("face", [circle(12, 12, 8.75), "M3.78,9C8.5,9.6 12.5,7.5 14.26,3.55"], [dot(9.25, 13), dot(14.75, 13)])
    add("mood", [circle(12, 12, 8.75), "M8.75,14.25Q12,17 15.25,14.25"], [dot(9.25, 10.25), dot(14.75, 10.25)])
    add("psychology", ["M7.5,20.5V16.5C5.4,15 4.25,13 4.25,10.5A7,7 0 0 1 18,9.25L19.75,13H17.75V15.5A1.5,1.5 0 0 1 16.25,17H14V20.5",
                       circle(11.25, 10.25, 2.25)])
    add("support_agent", [arc(12, 11.5, 7.875, 180, 180), rrect(3, 11.5, 2.25, 5, SM), rrect(18.75, 11.5, 2.25, 5, SM),
                          "M19.875,16.5V17A2.75,2.75 0 0 1 17.125,19.75H13.5"])
    add("chat", [poly([(3.75, 4.25), (20.25, 4.25), (20.25, 16.25), (8.5, 16.25), (3.75, 20.25)], [LG, LG, LG, SM, SM], closed=True),
                 line(7.75, 8.75, 16.25, 8.75), line(7.75, 12, 13, 12)])
    add("forum", [poly([(3.5, 8.25), (14.75, 8.25), (14.75, 16), (7.75, 16), (3.5, 19.75)], [MD, MD, MD, SM, SM], closed=True),
                  poly([(9, 8.25), (9, 4.25), (20.5, 4.25), (20.5, 15.25), (14.75, 15.25)], [0, MD, MD, MD, 0])])
    add("call", ["M6.5,4.25L9,4.25L10.5,8.5L8.75,10C9.75,12.25 11.75,14.25 14,15.25L15.5,13.5L19.75,15V17.5"
                 "A2,2 0 0 1 17.75,19.5C10.5,19.25 4.75,13.5 4.5,6.25A2,2 0 0 1 6.5,4.25Z"])
    add("mail", [rrect(3.25, 5.25, 17.5, 13.5, MD), poly([(3.25, 7.75), (12, 13.25), (20.75, 7.75)], SM)])
    add("notifications", ["M6,15.5V9.75A6,6 0 0 1 18,9.75V15.5L19.5,17H4.5Z", "M9.75,19.5A3,3 0 0 0 14.25,19.5"])
    add("theater_comedy", ["M10.25,9.5H17.75Q19,9.5 19,10.75V13.75A5,5 0 0 1 9,13.75V10.75Q9,9.5 10.25,9.5Z",
                           "M11.9,15.5Q14,17 16.1,15.5",
                           "M15,9.5V5.5Q15,4.25 13.75,4.25H6.25Q5,4.25 5,5.5V8.75A5,5 0 0 0 9,13.5"],
        [dot(12, 12.25, 1.05), dot(16, 12.25, 1.05), dot(7.5, 7, 1.05), dot(11.25, 7, 1.05)])
    add("emoji_events", ["M7.5,4.25H16.5V9.75A4.5,4.5 0 0 1 7.5,9.75Z", "M7.5,6.25H5.75A2.25,2.25 0 0 0 7.8,11.25",
                         "M16.5,6.25H18.25A2.25,2.25 0 0 1 16.2,11.25", line(12, 14.25, 12, 17.25), line(8.25, 19.75, 15.75, 19.75)])
    add("celebration", [poly([(4, 20), (9, 8.5), (15.5, 15)], SM, closed=True), line(13, 3.75, 13.75, 6.25), line(17.75, 6.25, 20.25, 5.5),
                        "M15,10C16.25,8.75 17.75,9.25 18.5,10.5"], [dot(19.5, 14, 1.0), dot(10, 4.5, 1.0)])
    add("cake", [rrect(4.5, 11.5, 15, 8.75, MD), line(12, 9.25, 12, 11.5),
                 "M4.5,15.25C6.25,16.75 8.25,16.75 10,15.25S13.75,13.75 15.5,15.25S18.5,16.5 19.5,15.6"],
        ["M12,3.5C13.3,4.95 13.6,6.25 12,7.5C10.4,6.25 10.7,4.95 12,3.5Z"])
    sc_d = [(12, 4.75), (21, 9.25), (12, 13.75), (3, 9.25)]
    sc_y = 9.25 + (6.5 - 3) / 9 * 4.5
    tassel = rounded_tip(sc_d[1], sc_d[0], sc_d[2], SM)
    add("school", [poly(sc_d, SM, closed=True), f"M6.5,{_f(sc_y)}V15.25C8.5,17.5 15.5,17.5 17.5,15.25V{_f(sc_y)}",
                   seg(tassel, (tassel[0], 14.5))])
    add("work", [rrect(3.25, 7.5, 17.5, 12.25, MD), poly([(9, 7.5), (9, 4.75), (15, 4.75), (15, 7.5)], SM), line(3.25, 12.75, 20.75, 12.75)])
    add("store", [poly([(5, 4.25), (19, 4.25), (20.5, 9.5), (3.5, 9.5)], SM, closed=True),
                  poly([(5.25, 9.5), (5.25, 20), (18.75, 20), (18.75, 9.5)], MD), poly([(10, 20), (10, 15), (14, 15), (14, 20)], SM)])
    add("shopping_cart", [poly([(3.25, 4.25), (5.75, 4.25), (8.25, 15.25), (17.75, 15.25), (20.25, 7.25), (6.6, 7.25)], SM)],
        [dot(9, 19.25, 1.6), dot(16.75, 19.25, 1.6)])
    add("payments", [rrect(6, 8, 15, 10.5, MD), circle(13.5, 13.25, 2.25), poly([(3.25, 15.5), (3.25, 5.25), (16.75, 5.25)], MD + 2.75)])
    pc, prx, pry = (11, 12.25), 7.75, 6.25
    leg = lambda x: pc[1] + pry * math.sqrt(1 - ((x - pc[0]) / prx) ** 2)
    add("savings", [ellipse(pc[0], pc[1], prx, pry), rrect(18.75, 10.5, 2, 3.5, 0.8), line(7.5, leg(7.5), 7.5, 19.75),
                    line(14.5, leg(14.5), 14.5, 19.75), line(9.25, 8.75, 12.75, 8.75)], [dot(15.25, 11, 1.0)])
    # The roof's rounded side tips line up with the base line's ends.
    roof_dx = 0.0
    for _ in range(40):
        roof = [(4.5 - roof_dx, 9.25), (12, 4), (19.5 + roof_dx, 9.25)]
        tip = rounded_tip(roof[0], roof[2], roof[1], SM)
        roof_dx += tip[0] - 4.5
    add("account_balance", [poly(roof, SM, closed=True), line(7.75, 12, 7.75, 16.75), line(12, 12, 12, 16.75),
                            line(16.25, 12, 16.25, 16.75), line(4.5, 19.75, 19.5, 19.75)])
    add("home", [poly([(4, 11), (12, 4), (20, 11), (20, 20), (4, 20)], [SM, SM, SM, MD, MD], closed=True),
                 poly([(10, 20), (10, 14.5), (14, 14.5), (14, 20)], SM)])

    # ================================================================== security
    add("shield", [shield])
    add("security", [shield, line(12, 3.75, 12, 20.25)])
    add("verified_user", [shield, poly([(8.75, 11.75), (11, 14), (15.25, 9.75)], SM)])
    # Person on the shield: the shoulders run out to the shield's edge, the head floats clear above.
    bust_y = 16.25
    bx = shield_x(bust_y)
    add("admin_panel_settings", [shield, circle(12, 9.5, 2.1),
                                 f"M{_f(24 - bx)},{_f(bust_y)}C{_f(25.5 - bx)},13.4 {_f(bx - 1.5)},13.4 {_f(bx)},{_f(bust_y)}"])
    add("encrypted", [shield, circle(12, 10.25, 1.9), line(12, 12.15, 12, 15.25)])
    add("lock", [rrect(5.25, 10.25, 13.5, 10, MD), "M8.5,10.25V7.75A3.5,3.5 0 0 1 15.5,7.75V10.25"], [dot(12, 15.25, 1.3)])
    add("lock_open", [rrect(5.25, 10.25, 13.5, 10, MD), "M8.5,10.25V7.75A3.5,3.5 0 0 1 15.5,7.75"], [dot(12, 15.25, 1.3)])
    add("key", [circle(7.75, 12, 4), line(11.75, 12, 20.5, 12), line(18, 12, 18, 15.25), line(15, 12, 15, 14.5)])
    add("vpn_key", [circle(7.5, 12, 3.75), line(11.25, 12, 20.5, 12), line(18, 12, 18, 15.25), line(15, 12, 15, 14.5)],
        [dot(7.5, 12, 1.2)])
    fpc = (12, 13.5)
    add("fingerprint", [arc(fpc[0], fpc[1], 8, 205, 130), arc(fpc[0], fpc[1], 5.25, 190, 160), arc(fpc[0], fpc[1], 2.5, 180, 180),
                        "M9.5,13.5V15.25C9.5,17.25 10.5,19 12,20.25", "M14.5,13.5V16.75",
                        "M6.75,13.5V15.5C6.75,16.75 7,17.75 7.5,18.75", "M17.25,13.5V17", "M12,13.5V17.25"])
    # ================================================================== media and creative
    add("palette", ["M12,3.5A8.5,8.5 0 0 0 12,20.5C13.25,20.5 14,19.75 14,18.75C14,17.25 13,17 13,15.75C13,14.75 13.75,14.25 14.75,14.25"
                    "H16.75A3.75,3.75 0 0 0 20.5,10.5C20.5,6.5 16.75,3.5 12,3.5Z"],
        [dot(7.75, 11.5), dot(9.5, 7.75), dot(13.75, 7), dot(16.75, 10.25)])
    hw = 1.5
    add("brush", [frame_path((13.25, 10.75), 45, [("M", (hw, 0)), ("L", (hw, -9.5)), ("A", hw, 0, 0, (-hw, -9.5)), ("L", (-hw, 0)),
                                                   ("C", (-3.4, 1.6), (-3.3, 4.6), (0, 7.5)), ("C", (3.3, 4.6), (3.4, 1.6), (hw, 0)), ("Z",)]),
                  frame_path((13.25, 10.75), 45, [("M", (-hw, 0)), ("L", (hw, 0))])])
    add("format_paint", [rrect(4.25, 3.75, 13.5, 5.75, MD), poly([(17.75, 6.6), (19.75, 6.6), (19.75, 11.75), (12, 11.75), (12, 14)], SM),
                         rrect(10.6, 14, 2.8, 6.5, SM)])
    dsc, l_end, r_end, yb = (12, 5.25), (6.25, 20), (17.75, 20), 15.25
    lx = dsc[0] + (l_end[0] - dsc[0]) * (yb - dsc[1]) / (l_end[1] - dsc[1])
    add("design_services", [circle(*dsc, 1.75), seg(toward(dsc, l_end, 1.75), l_end), seg(toward(dsc, r_end, 1.75), r_end),
                            f"M{_f(lx)},{_f(yb)}Q12,17.5 {_f(24 - lx)},{_f(yb)}"])
    add("movie", [rrect(*frame, MD), line(3.75, 9.5, 20.25, 9.5), line(8, 4.75, 9.5, 9.5), line(12.5, 4.75, 14, 9.5),
                  line(17, 4.75, 18.5, 9.5)])
    add("music_note", [line(15, 4, 15, 16.5), circle(11.75, 16.5, 3.25), "M15,4C17.25,5 18.75,6.25 18.75,8.5"])
    add("piano", [rrect(3.75, 4.25, 16.5, 15.5, MD), line(8, 12.25, 8, 19.75), line(12, 12.25, 12, 19.75),
                  line(16, 12.25, 16, 19.75)],
        [rrect(6.6, 4.25, 2.8, 8, 0.7), rrect(10.6, 4.25, 2.8, 8, 0.7), rrect(14.6, 4.25, 2.8, 8, 0.7)])
    add("sports_esports", ["M7.5,7.25H16.5C19,7.25 20.5,9.75 20.75,12.75C21,15.75 19.5,17.75 18,17.75C16.5,17.75 15.75,16.25 14.75,15.25"
                           "H9.25C8.25,16.25 7.5,17.75 6,17.75C4.5,17.75 3,15.75 3.25,12.75C3.5,9.75 5,7.25 7.5,7.25Z",
                           line(8.5, 10, 8.5, 13), line(7, 11.5, 10, 11.5)], [dot(15.75, 11, 1.05), dot(17.5, 13.25, 1.05)])
    pent = regular(5, 12, 12, 3.6)
    add("sports_soccer", [circle(12, 12, 8.75), poly(pent, SM, closed=True)]
        + [seg(rounded_tip(pent[i], pent[i - 1], pent[(i + 1) % 5], SM), on((12, 12), 8.75, -90 + 72 * i)) for i in range(5)])
    add("fitness_center", [line(7.75, 12, 16.25, 12), rrect(4.75, 7.25, 3, 9.5, SM), rrect(16.25, 7.25, 3, 9.5, SM),
                           line(4.75, 12, 3, 12), line(19.25, 12, 21, 12)])
    add("lightbulb", ["M9,15.25C9,13.25 6.25,12.25 6.25,9A5.75,5.75 0 0 1 17.75,9C17.75,12.25 15,13.25 15,15.25Z",
                      line(9.5, 18, 14.5, 18), line(10.75, 20.75, 13.25, 20.75)])
    add("rocket_launch", ["M12,3.25C15,5.25 16,8.5 16,12V16H8V12C8,8.5 9,5.25 12,3.25Z",
                          poly([(8, 12.5), (5.25, 15.25), (5.25, 18), (8, 16)], SM),
                          poly([(16, 12.5), (18.75, 15.25), (18.75, 18), (16, 16)], SM),
                          circle(12, 10.25, 1.5), "M10.25,16C10.25,18.1 10.9,19.6 12,20.9C13.1,19.6 13.75,18.1 13.75,16"])
    add("smart_toy", [rrect(5, 8, 14, 11.25, LG), poly([(5, 11), (3.25, 11), (3.25, 16), (5, 16)], SM),
                      poly([(19, 11), (20.75, 11), (20.75, 16), (19, 16)], SM), line(12, 8, 12, 5.5)],
        [dot(12, 5, 1.35), dot(9.25, 13.5, 1.3), dot(14.75, 13.5, 1.3)])
    add("experiment", [line(8.25, 4, 15.75, 4), poly([(10, 4), (10, 20), (14, 20), (14, 4)], MD), line(10, 13, 14, 13)])
    hy0, hy1, amp = 3.5, 20.5, 4.25
    hx = lambda y, ph: 12 + ph * amp * math.cos(2 * math.pi * (y - hy0) / (hy1 - hy0))
    strand = lambda ph: "M" + "L".join(pt((hx(hy0 + (hy1 - hy0) * k / 96, ph), hy0 + (hy1 - hy0) * k / 96)) for k in range(97))
    cross1, cross2 = hy0 + (hy1 - hy0) * 0.25, hy0 + (hy1 - hy0) * 0.75
    back_a = clip_out(strand(-1), 12, cross1, 2.6)      # strand A is behind at the upper crossing
    front_a = []
    for run in back_a:
        front_a += clip_out(run, 12, cross2, 0.01)
    back_b = clip_out(strand(1), 12, cross2, 2.6)       # strand B is behind at the lower crossing
    rungs = [seg((hx(y, -1), y), (hx(y, 1), y)) for y in (5.25, 12, 18.75)]
    add("biotech", front_a + back_b + rungs)
    add("local_cafe", ["M4.5,7.5H16V13.75A4.25,4.25 0 0 1 11.75,18H8.75A4.25,4.25 0 0 1 4.5,13.75Z",
                       "M16,9.25H17.25A2.25,2.25 0 0 1 17.25,13.75H16", line(3.75, 20.5, 17, 20.5)])
    add("restaurant", [line(5.5, 3.75, 5.5, 9), line(10.5, 3.75, 10.5, 9), line(8, 3.75, 8, 20.25), "M5.5,9A2.5,2.5 0 0 0 10.5,9",
                       "M17.75,20.25V3.75C15.75,4.75 14.75,7.5 14.75,11H17.75"])
    add("local_fire_department", ["M12,20.5A6.25,6.25 0 0 1 5.75,14.25C5.75,10.25 9.5,8.5 9.5,3.75C12.5,5.25 14.25,8 14.25,10.75"
                                  "C15.25,10.25 15.75,9.25 15.75,8.25C17.25,9.75 18.25,12 18.25,14.25A6.25,6.25 0 0 1 12,20.5Z"])

    # ================================================================== nature and weather
    add("sunny", [circle(12, 12, 4)] + [seg(on((12, 12), 6.75, a), on((12, 12), 8.75, a)) for a in range(0, 360, 45)])
    add("dark_mode", ["M19.75,14.5A8.25,8.25 0 1 1 9.5,4.25A6.5,6.5 0 0 0 19.75,14.5Z"])
    add("rainy", [cloud(14.5)] + [line(x, 17.25, x - 0.9, 19.75) for x in (8.25, 12.25, 16.25)])
    add("thunderstorm", [cloud(14.5, gap=(9, 15.75)), poly([(13, 12.75), (10.25, 16.5), (13.75, 16.5), (11.25, 20.25)], SM)])
    add("water_drop", ["M12,3.5C14.5,6.75 18.25,10.5 18.25,14.25A6.25,6.25 0 0 1 5.75,14.25C5.75,10.5 9.5,6.75 12,3.5Z"])
    add("waves", ["M3.5,8C5,6.5 6.75,6.5 8.25,8S11.25,9.5 12.75,8S15.75,6.5 17.25,8S19.75,9.25 20.5,8.5",
                  "M3.5,12C5,10.5 6.75,10.5 8.25,12S11.25,13.5 12.75,12S15.75,10.5 17.25,12S19.75,13.25 20.5,12.5",
                  "M3.5,16C5,14.5 6.75,14.5 8.25,16S11.25,17.5 12.75,16S15.75,14.5 17.25,16S19.75,17.25 20.5,16.5"])
    add("eco", ["M4.75,19.25C4.75,10 10,4.75 19.25,4.75C19.25,14 14,19.25 4.75,19.25Z", line(4.75, 19.25, 13, 11)])
    add("park", [poly([(12, 3.5), (16.75, 10), (14.75, 10), (18.75, 16), (5.25, 16), (9.25, 10), (7.25, 10)], SM, closed=True),
                 line(12, 16, 12, 20.5)])
    # Forest: two tiered pines standing on one ground line, the nearer one larger, spaced so their
    # crowns keep a clear gap.
    def pine(cx, top, base, hw):
        y1 = top + (base - top) * 0.45
        return poly([(cx, top), (cx + hw * 0.62, y1), (cx + hw * 0.38, y1), (cx + hw, base), (cx - hw, base),
                     (cx - hw * 0.38, y1), (cx - hw * 0.62, y1)], SM, closed=True)
    ground = 18.5
    add("forest", [pine(7.5, 3.75, 14.75, 4.25), line(7.5, 14.75, 7.5, ground),
                   pine(17.5, 7.25, 15.75, 3.5), line(17.5, 15.75, 17.5, ground)])
    add("landscape", [poly([(2.75, 19), (9, 7.5), (13, 14), (15.75, 10.5), (21.25, 19)], [SM, MD, SM, MD, SM], closed=True)])
    add("pets", ["M8,17.75C8,14.75 10,13 12,13C14,13 16,14.75 16,17.75A2,2 0 0 1 14,19.75H10A2,2 0 0 1 8,17.75Z",
                 ellipse(5, 11.25, 1.75, 2.25), ellipse(8.75, 6.25, 1.75, 2.25), ellipse(15.25, 6.25, 1.75, 2.25), ellipse(19, 11.25, 1.75, 2.25)])
    return icons
