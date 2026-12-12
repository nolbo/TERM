#!/usr/bin/env python3
"""Generate the TERM UI icon set as Android VectorDrawables.

TERM icons are drawn, not picked from a font: a 24-unit grid, a 1.5-unit stroke (thinner than
Material Symbols' ~2), round caps and joins, and corners rounded further than Material. Every
rounded corner uses one of three radii (R_LG 3 for bodies, R_MD 2 for bends, R_SM 1.25 for small
parts), measured as true radii whatever the bend angle. Icons are reduced to the fewest strokes
that still read. Parts that are attached are drawn attached (a handle meets its lens, pins meet
the die, links meet their nodes); a gap is used only between genuinely separate elements (two
copied sheets, a chart line inside its axes). Strokes that end on a rounded corner stop on the
corner's actual curve, and arrow shafts meet the rounded point of their arrowhead exactly, so
nothing pokes out. Dots are small filled circles.

Each icon is defined below from a handful of primitives, so the whole set stays consistent and
can be regenerated:

    python3 tools/icons/generate_term_icons.py android-app/src/main/res/drawable [more dirs...]

Output files are named ic_term_<name>.xml. Directional icons are auto-mirrored for RTL.
"""
import math
import sys
from pathlib import Path

STROKE = 1.5
DOT = 1.2


def f(v):
    s = f"{v:.3f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def pt(p):
    return f"{f(p[0])},{f(p[1])}"


def line(x1, y1, x2, y2):
    return f"M{f(x1)},{f(y1)}L{f(x2)},{f(y2)}"


def fillet_distance(ua, uc, r):
    """Distance along each segment that gives a true corner radius r, whatever the bend angle."""
    cos_phi = max(-1.0, min(1.0, ua[0] * uc[0] + ua[1] * uc[1]))
    phi = math.acos(cos_phi)
    if phi < 1e-3 or phi > math.pi - 1e-3:
        return 0.0
    return r / math.tan(phi / 2)


def poly(points, r=0.0, closed=False):
    """Polyline whose bends are rounded to a true radius r (quadratic fillet, clamped to half segments).

    r may be a single radius or one radius per point.
    """
    n = len(points)
    if n < 2:
        return ""
    radii = r if isinstance(r, (list, tuple)) else [r] * n

    def u(a, b):
        dx, dy = b[0] - a[0], b[1] - a[1]
        length = math.hypot(dx, dy) or 1.0
        return dx / length, dy / length

    def seg(a, b):
        return math.hypot(b[0] - a[0], b[1] - a[1])

    def corner(a, b, c, rad):
        ua, uc = u(b, a), u(b, c)
        d = min(fillet_distance(ua, uc, rad), seg(a, b) / 2, seg(b, c) / 2)
        p1 = (b[0] + ua[0] * d, b[1] + ua[1] * d)
        p2 = (b[0] + uc[0] * d, b[1] + uc[1] * d)
        return p1, p2

    if not closed:
        out = [f"M{pt(points[0])}"]
        for i in range(1, n - 1):
            p1, p2 = corner(points[i - 1], points[i], points[i + 1], radii[i])
            out.append(f"L{pt(p1)}Q{pt(points[i])},{pt(p2)}")
        out.append(f"L{pt(points[-1])}")
        return "".join(out)
    out = []
    for i in range(n):
        p1, p2 = corner(points[i - 1], points[i], points[(i + 1) % n], radii[i])
        out.append(("M" if i == 0 else "L") + pt(p1) + "Q" + pt(points[i]) + "," + pt(p2))
    return "".join(out) + "Z"


def rrect(x, y, w, h, r):
    r = min(r, w / 2, h / 2)
    return (f"M{f(x + r)},{f(y)}H{f(x + w - r)}A{f(r)},{f(r)} 0 0 1 {f(x + w)},{f(y + r)}"
            f"V{f(y + h - r)}A{f(r)},{f(r)} 0 0 1 {f(x + w - r)},{f(y + h)}"
            f"H{f(x + r)}A{f(r)},{f(r)} 0 0 1 {f(x)},{f(y + h - r)}"
            f"V{f(y + r)}A{f(r)},{f(r)} 0 0 1 {f(x + r)},{f(y)}Z")


def circle(cx, cy, r):
    return f"M{f(cx - r)},{f(cy)}A{f(r)},{f(r)} 0 1 1 {f(cx + r)},{f(cy)}A{f(r)},{f(r)} 0 1 1 {f(cx - r)},{f(cy)}Z"


def ellipse(cx, cy, rx, ry):
    return f"M{f(cx - rx)},{f(cy)}A{f(rx)},{f(ry)} 0 1 1 {f(cx + rx)},{f(cy)}A{f(rx)},{f(ry)} 0 1 1 {f(cx - rx)},{f(cy)}Z"


def arc(cx, cy, r, start, sweep):
    """Circular arc from angle start (degrees, 0 = +x, clockwise on screen) sweeping by sweep."""
    a0, a1 = math.radians(start), math.radians(start + sweep)
    p0 = (cx + r * math.cos(a0), cy + r * math.sin(a0))
    p1 = (cx + r * math.cos(a1), cy + r * math.sin(a1))
    large = 1 if abs(sweep) > 180 else 0
    flag = 1 if sweep > 0 else 0
    return f"M{pt(p0)}A{f(r)},{f(r)} 0 {large} {flag} {pt(p1)}"


def unit(dx, dy):
    length = math.hypot(dx, dy) or 1.0
    return dx / length, dy / length


def rounded_tip(b, a, c, r):
    """Where a bend at b (between a and c) actually ends up after rounding with radius r."""
    ua, uc = unit(a[0] - b[0], a[1] - b[1]), unit(c[0] - b[0], c[1] - b[1])
    d = min(fillet_distance(ua, uc, r), math.hypot(a[0] - b[0], a[1] - b[1]) / 2, math.hypot(c[0] - b[0], c[1] - b[1]) / 2)
    return (b[0] + 0.25 * d * (ua[0] + uc[0]), b[1] + 0.25 * d * (ua[1] + uc[1]))


def arrowhead(tip, angle, arm=4.5, spread=45, r=None):
    """Chevron whose rounded point lands exactly on tip, so a shaft ending at tip joins cleanly."""
    r = R_MD if r is None else r
    back = math.radians(angle + 180)
    ua = (math.cos(back - math.radians(spread)), math.sin(back - math.radians(spread)))
    uc = (math.cos(back + math.radians(spread)), math.sin(back + math.radians(spread)))
    d = min(fillet_distance(ua, uc, r), arm / 2)
    b = (tip[0] - 0.25 * d * (ua[0] + uc[0]), tip[1] - 0.25 * d * (ua[1] + uc[1]))
    a = (b[0] + ua[0] * arm, b[1] + ua[1] * arm)
    c = (b[0] + uc[0] * arm, b[1] + uc[1] * arm)
    return poly([a, b, c], r)


def gear(cx, cy, outer, inner, teeth, r):
    pts = []
    step = 360 / teeth
    for i in range(teeth):
        a = i * step - 90
        for da, rad in ((-step * 0.3, inner), (-step * 0.16, outer), (step * 0.16, outer), (step * 0.3, inner)):
            t = math.radians(a + da)
            pts.append((cx + rad * math.cos(t), cy + rad * math.sin(t)))
    return poly(pts, r, closed=True)


# Curvature tokens: every rounded corner in the set uses one of these three radii.
R_LG = 3.0    # bodies and closed shapes
R_MD = 2.0    # bends: chevrons, arrowheads, polygons
R_SM = 1.25   # small parts


def _refresh():
    # Tail: an arc from the right going clockwise round to the upper right. The arrowhead's rounded
    # point sits exactly on the tail's end. Its wings are set symmetrically about the direction the
    # tail actually travels over the arrowhead's length (the chord back along the arc), not the
    # end tangent, so on a curved tail they look even rather than skewed.
    r, end, back = 7.25, -45.0, 30.0
    e = (12 + r * math.cos(math.radians(end)), 12 + r * math.sin(math.radians(end)))
    p = (12 + r * math.cos(math.radians(end - back)), 12 + r * math.sin(math.radians(end - back)))
    heading = math.degrees(math.atan2(e[1] - p[1], e[0] - p[0]))
    return [arc(12, 12, r, 0, 315), arrowhead(e, heading, arm=4, spread=40)]


def _deployed_code():
    # Cube: the inner Y runs from the centre to three corners, ending on each corner's rounded tip.
    hexagon = [(12, 3.75), (19.25, 7.9), (19.25, 16.1), (12, 20.25), (4.75, 16.1), (4.75, 7.9)]
    tip = lambda i: rounded_tip(hexagon[i], hexagon[i - 1], hexagon[(i + 1) % 6], R_SM)
    left, right, bottom, centre = tip(5), tip(1), tip(3), (12, 12.1)
    c = rounded_tip(centre, left, right, R_SM)
    return [poly(hexagon, R_SM, closed=True), poly([left, centre, right], R_SM), line(c[0], c[1], bottom[0], bottom[1])]


_LAYER = [(12, 4.5), (20.25, 9), (12, 13.5), (3.75, 9)]
_LAYER_TIP_L = rounded_tip(_LAYER[3], _LAYER[2], _LAYER[0], R_MD)
_LAYER_TIP_R = rounded_tip(_LAYER[1], _LAYER[0], _LAYER[2], R_MD)
# Same slope as the upper layer's edges, so the two layers stay parallel.
_LAYER_LOW_END = 18.75 - (_LAYER[2][1] - _LAYER[3][1]) / (_LAYER[2][0] - _LAYER[3][0]) * (12 - _LAYER_TIP_L[0])

EYE = "M2.75,12C5.5,7 8.5,5.25 12,5.25C15.5,5.25 18.5,7 21.25,12C18.5,17 15.5,18.75 12,18.75C8.5,18.75 5.5,17 2.75,12Z"
PENCIL = poly([(4.5, 19.5), (5, 15.75), (15.25, 5.5), (18.5, 8.75), (8.25, 19)], R_MD, closed=True)

# name -> (stroke paths, filled dot paths, auto-mirrored)
ICONS = {
    "add": ([line(12, 5, 12, 19), line(5, 12, 19, 12)], [], False),
    "remove": ([line(5, 12, 19, 12)], [], False),
    "close": ([line(6.5, 6.5, 17.5, 17.5), line(17.5, 6.5, 6.5, 17.5)], [], False),
    "check": ([poly([(5, 12.5), (9.5, 17), (19, 7.5)], R_MD)], [], False),
    "check_circle": ([circle(12, 12, 8.75), poly([(8, 12.25), (10.75, 15), (16.25, 9.5)], R_SM)], [], False),
    "chevron_right": ([poly([(9.5, 5.5), (16, 12), (9.5, 18.5)], R_MD)], [], True),
    "expand_more": ([poly([(5.5, 9.25), (12, 15.75), (18.5, 9.25)], R_MD)], [], False),
    "chevron_line_down": ([poly([(6, 7), (12, 13), (18, 7)], R_MD), line(6, 17.5, 18, 17.5)], [], False),
    "arrow_back": ([line(19, 12, 5.5, 12), arrowhead((5.5, 12), 180, arm=8)], [], True),
    "more_vert": ([], [circle(12, 5.75, DOT + 0.1), circle(12, 12, DOT + 0.1), circle(12, 18.25, DOT + 0.1)], False),
    # Lid with the handle and the body both attached to it.
    "delete": ([line(4.75, 6.25, 19.25, 6.25), poly([(9.75, 6.25), (9.75, 3.75), (14.25, 3.75), (14.25, 6.25)], R_SM),
                poly([(6.75, 6.25), (6.75, 19.75), (17.25, 19.75), (17.25, 6.25)], R_LG)], [], False),
    "download": ([line(12, 4.25, 12, 14), arrowhead((12, 14), 90, arm=5.5),
                  poly([(4.75, 15.25), (4.75, 19.25), (19.25, 19.25), (19.25, 15.25)], R_LG)], [], False),
    # Front sheet tighter (R_MD), the sheet behind it softer (R_LG): the two corners read as two layers.
    "content_copy": ([rrect(9, 9, 10.5, 10.5, R_MD), poly([(5, 14.5), (5, 5), (14.5, 5)], R_LG)], [], True),
    # A disk with its corner clipped and one label line: the floppy reduced to its two cues.
    "save": ([poly([(4.75, 4.75), (14.25, 4.75), (19.25, 9.75), (19.25, 19.25), (4.75, 19.25)], R_LG, closed=True),
              poly([(8.25, 19.25), (8.25, 14.25), (15.75, 14.25), (15.75, 19.25)], R_SM)], [], False),
    "play_arrow": ([poly([(7.5, 4.75), (19.5, 12), (7.5, 19.25)], R_MD, closed=True)], [], False),
    "stop": ([rrect(6, 6, 12, 12, R_LG)], [], False),
    "refresh": (_refresh(), [], False),
    "search": ([circle(10.5, 10.5, 6.25), line(10.5 + 6.25 / math.sqrt(2), 10.5 + 6.25 / math.sqrt(2), 19.5, 19.5)], [], False),
    "settings": ([gear(12, 12, 8.5, 6.5, 6, R_SM), circle(12, 12, 2.75)], [], False),
    # The lower layer's ends line up with the upper layer's rounded side tips, so both read equally wide.
    "layers": ([poly(_LAYER, R_MD, closed=True),
                poly([(_LAYER_TIP_L[0], _LAYER_LOW_END), (12, 18.75), (_LAYER_TIP_R[0], _LAYER_LOW_END)], R_MD)], [], False),
    # Tiles keep ~1.5 clear between stroke edges, like every other multi-part icon.
    "team_dashboard": ([rrect(4.25, 4.25, 6.25, 8.25, R_MD), rrect(13.5, 4.25, 6.25, 4.25, R_MD),
                        rrect(13.5, 11.5, 6.25, 8.25, R_MD), rrect(4.25, 15.5, 6.25, 4.25, R_MD)], [], False),
    "deployed_code": (_deployed_code(), [], False),
    "terminal": ([rrect(3.75, 4.75, 16.5, 14.5, R_LG), poly([(7.5, 9.5), (10, 12), (7.5, 14.5)], R_MD),
                  line(12, 14.5, 16, 14.5)], [], False),
    # Flask with its mouth line; the liquid level meets both walls.
    "science": ([poly([(10, 4.25), (10, 9.75), (5.25, 18.25), (6.75, 19.75), (17.25, 19.75), (18.75, 18.25),
                       (14, 9.75), (14, 4.25)], R_MD), line(8.5, 4.25, 15.5, 4.25),
                 line(10 - 4.75 * (5.5 / 8.5), 15.25, 14 + 4.75 * (5.5 / 8.5), 15.25)], [], False),
    # Pins grow straight out of the die's edges.
    "memory": ([rrect(5.75, 5.75, 12.5, 12.5, R_LG)]
               + [line(x, 3.75, x, 5.75) for x in (9.75, 14.25)] + [line(x, 18.25, x, 20.25) for x in (9.75, 14.25)]
               + [line(3.75, y, 5.75, y) for y in (9.75, 14.25)] + [line(18.25, y, 20.25, y) for y in (9.75, 14.25)],
               [], False),
    "lan": ([rrect(9.5, 3.75, 5, 4.5, R_SM), rrect(3.75, 15.75, 5, 4.5, R_SM), rrect(15.25, 15.75, 5, 4.5, R_SM),
             line(12, 8.25, 12, 12), poly([(6.25, 15.75), (6.25, 12), (17.75, 12), (17.75, 15.75)], R_MD)], [], False),
    "code": ([poly([(8.5, 7), (3.75, 12), (8.5, 17)], R_MD), poly([(15.5, 7), (20.25, 12), (15.5, 17)], R_MD)], [], False),
    "visibility": ([EYE, circle(12, 12, 3)], [], False),
    # Hidden = the eye closed: one lid curve and three lashes, nothing crossing.
    "visibility_off": (["M3.5,8.5C6.5,12.75 9,14 12,14C15,14 17.5,12.75 20.5,8.5",
                        line(12, 16, 12, 18.25), line(6.9, 13.9, 5.6, 15.85), line(17.1, 13.9, 18.4, 15.85)], [], False),
    "undo": ([arrowhead((4.75, 9), 180, arm=4.5), "M4.75,9H14.25A5,5 0 0 1 14.25,19H9.5"], [], True),
    "monitoring": ([poly([(4, 4.25), (4, 19.75), (19.75, 19.75)], R_LG),
                    poly([(7.75, 15.25), (11, 11.75), (13.75, 14.5), (19, 9)], R_SM)], [], False),
    "link": (["M10.25,8.25H7.25A3.75,3.75 0 0 0 7.25,15.75H10.25", "M13.75,8.25H16.75A3.75,3.75 0 0 1 16.75,15.75H13.75",
              line(8.75, 12, 15.25, 12)], [], False),
    # Globe: the meridian and the equator both meet the rim.
    "language": ([circle(12, 12, 8.75), ellipse(12, 12, 3.75, 8.75), line(3.25, 12, 20.75, 12)], [], False),
    # Folder drawn as one continuous outline, tab included.
    "folder_data": ([poly([(3.75, 5.25), (9.25, 5.25), (11.25, 7.5), (20.25, 7.5), (20.25, 18.75), (3.75, 18.75)],
                          [R_LG, R_SM, R_SM, R_LG, R_LG, R_LG], closed=True)], [], False),
    "filter_alt": ([poly([(4.25, 5.25), (19.75, 5.25), (14, 12.75), (14, 18.25), (10, 20), (10, 12.75)], R_MD,
                         closed=True)], [], False),
    "edit": ([PENCIL], [], False),
    "block": ([circle(12, 12, 8.5), line(12 - 8.5 / math.sqrt(2), 12 - 8.5 / math.sqrt(2), 12 + 8.5 / math.sqrt(2),
                                         12 + 8.5 / math.sqrt(2))], [], False),
    # Formerly custom drawables.
    "app_info": ([circle(12, 12, 8.75), line(12, 11, 12, 16.5)], [circle(12, 7.75, DOT)], False),
    "terminal_single": ([rrect(3, 5, 18, 14, R_LG)], [], False),
    "terminal_split": ([rrect(3, 5, 7.5, 14, R_LG), rrect(13.5, 5, 7.5, 14, R_LG)], [], False),
    "toolbar_drag": ([line(5, 9, 19, 9), line(5, 15, 19, 15)], [], False),
    "toolbar_edit": ([PENCIL], [], False),
    "toolbar_remove": ([line(5.5, 12, 18.5, 12)], [], False),
}


def vector(strokes, dots, mirrored):
    lines = ['<?xml version="1.0" encoding="utf-8"?>',
             "<!-- Generated by tools/icons/generate_term_icons.py; edit the generator, not this file. -->",
             '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
             '    android:width="24dp"', '    android:height="24dp"',
             '    android:viewportWidth="24"', '    android:viewportHeight="24"'
             + ('\n    android:autoMirrored="true">' if mirrored else ">")]
    if strokes:
        lines += ["    <path",
                  '        android:fillColor="#00000000"',
                  '        android:strokeColor="@android:color/white"',
                  f'        android:strokeWidth="{STROKE}"',
                  '        android:strokeLineCap="round"',
                  '        android:strokeLineJoin="round"',
                  f'        android:pathData="{"".join(strokes)}" />']
    if dots:
        lines += ["    <path",
                  '        android:fillColor="@android:color/white"',
                  f'        android:pathData="{"".join(dots)}" />']
    lines.append("</vector>")
    return "\n".join(lines) + "\n"


# Optical size: every icon is scaled about its centre so the convex hull of its ink has the same
# area (sqrt(area) = OPTICAL_TARGET), within OPTICAL_RANGE so curvature tokens stay recognisable and
# never beyond MAX_EXTENT. Lines and dot columns (aspect < 0.35) keep their drawn length. The stroke
# width is not scaled, so every icon keeps the same 1.5 line.
OPTICAL_TARGET = 16.0
OPTICAL_RANGE = (0.9, 1.12)
MAX_EXTENT = 19.5


def normalize(strokes, dots):
    from term_icon_library import affine, optical_metrics
    x0, y0, x1, y1, area = optical_metrics(strokes, dots)
    w, h = x1 - x0, y1 - y0
    if min(w, h) / max(w, h) < 0.35:
        return strokes, dots
    k = min(max(OPTICAL_TARGET / math.sqrt(area), OPTICAL_RANGE[0]), OPTICAL_RANGE[1], MAX_EXTENT / max(w, h))
    cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
    return [affine(p, k, cx, cy) for p in strokes], [affine(p, k, cx, cy) for p in dots]


def all_icons():
    """The UI set plus the selectable library, optically normalised; a UI icon wins over a library name."""
    import term_icon_library
    library = term_icon_library.build(sys.modules[__name__])
    out = {}
    for name, (strokes, dots, mirrored) in {**library, **ICONS}.items():
        out[name] = (*normalize(strokes, dots), mirrored)
    return out


def runtime_icons():
    """Runtime and distribution marks traced from their original artwork, normalised the same way."""
    import runtime_marks
    return {name: normalize(strokes, dots) for name, (strokes, dots) in runtime_marks.build(sys.modules[__name__]).items()}


def main(dirs):
    if not dirs:
        sys.exit(__doc__)
    icons = all_icons()
    for d in dirs:
        out = Path(d)
        out.mkdir(parents=True, exist_ok=True)
        for name, (strokes, dots, mirrored) in icons.items():
            (out / f"ic_term_{name}.xml").write_text(vector(strokes, dots, mirrored))
        for name, (strokes, dots) in runtime_icons().items():
            (out / f"ic_runtime_{name}.xml").write_text(vector(strokes, dots, False).replace(
                "edit the generator, not this file. -->",
                "traced from runtime_sources/ic_runtime_" + name + ".xml; see runtime-logos-NOTICE.txt. -->"))
        # ic_term_* files are generator output only: drop any left over from a renamed or removed icon.
        for stale in out.glob("ic_term_*.xml"):
            if stale.stem[len("ic_term_"):] not in icons:
                stale.unlink()
        print(f"{len(icons)} icons -> {out}")


if __name__ == "__main__":
    main(sys.argv[1:])
