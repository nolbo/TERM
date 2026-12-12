#!/usr/bin/env python3
"""Generate the TERM UI icon set as Android VectorDrawables.

TERM icons are drawn, not picked from a font: a 24-unit grid, a 1.5-unit stroke (thinner than
Material Symbols' ~2), round caps and joins, and corners rounded further than Material
(rounded rectangles use radius 3-3.5, polyline bends 1.6-2.6). Dots are small filled circles.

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


def poly(points, r=0.0, closed=False):
    """Polyline whose bends are rounded with radius r (quadratic fillet, clamped to half segments)."""
    n = len(points)
    if n < 2:
        return ""

    def towards(a, b, d):
        dx, dy = b[0] - a[0], b[1] - a[1]
        length = math.hypot(dx, dy) or 1.0
        return (a[0] + dx * d / length, a[1] + dy * d / length)

    def seg(a, b):
        return math.hypot(b[0] - a[0], b[1] - a[1])

    if not closed:
        out = [f"M{pt(points[0])}"]
        for i in range(1, n - 1):
            a, b, c = points[i - 1], points[i], points[i + 1]
            rr = min(r, seg(a, b) / 2, seg(b, c) / 2)
            p1, p2 = towards(b, a, rr), towards(b, c, rr)
            out.append(f"L{pt(p1)}Q{pt(b)},{pt(p2)}")
        out.append(f"L{pt(points[-1])}")
        return "".join(out)
    out = []
    for i in range(n):
        a, b, c = points[i - 1], points[i], points[(i + 1) % n]
        rr = min(r, seg(a, b) / 2, seg(b, c) / 2)
        p1, p2 = towards(b, a, rr), towards(b, c, rr)
        out.append(("M" if i == 0 else "L") + pt(p1) + "Q" + pt(b) + "," + pt(p2))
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


def gear(cx, cy, outer, inner, teeth, r):
    pts = []
    step = 360 / teeth
    for i in range(teeth):
        a = i * step - 90
        for da, rad in ((-step * 0.32, inner), (-step * 0.18, outer), (step * 0.18, outer), (step * 0.32, inner)):
            t = math.radians(a + da)
            pts.append((cx + rad * math.cos(t), cy + rad * math.sin(t)))
    return poly(pts, r, closed=True)


# name -> (stroke paths, filled dot paths, auto-mirrored)
ICONS = {
    "add": ([line(12, 5, 12, 19), line(5, 12, 19, 12)], [], False),
    "remove": ([line(5, 12, 19, 12)], [], False),
    "close": ([line(6.5, 6.5, 17.5, 17.5), line(17.5, 6.5, 6.5, 17.5)], [], False),
    "check": ([poly([(5, 12.5), (9.5, 17), (19, 7.5)], 1.6)], [], False),
    "check_circle": ([circle(12, 12, 8.75), poly([(8, 12.25), (10.8, 15), (16.25, 9.5)], 1.2)], [], False),
    "chevron_right": ([poly([(9.5, 5.5), (16, 12), (9.5, 18.5)], 2.2)], [], True),
    "expand_more": ([poly([(5.5, 9.25), (12, 15.75), (18.5, 9.25)], 2.2)], [], False),
    "chevron_line_down": ([poly([(6, 7), (12, 13), (18, 7)], 2.2), line(6, 17.5, 18, 17.5)], [], False),
    "arrow_back": ([line(19, 12, 5.5, 12), poly([(11.25, 6.25), (5.5, 12), (11.25, 17.75)], 1.8)], [], True),
    "more_vert": ([], [circle(12, 5.75, DOT + 0.1), circle(12, 12, DOT + 0.1), circle(12, 18.25, DOT + 0.1)], False),
    "delete": ([line(4.5, 6.5, 19.5, 6.5), poly([(9.25, 6.5), (9.25, 4.25), (14.75, 4.25), (14.75, 6.5)], 1.5),
                poly([(6.3, 6.5), (6.9, 19.5), (17.1, 19.5), (17.7, 6.5)], 2.8),
                line(10.25, 10.25, 10.25, 15.75), line(13.75, 10.25, 13.75, 15.75)], [], False),
    "download": ([line(12, 4.5, 12, 14.5), poly([(7.75, 10.5), (12, 14.75), (16.25, 10.5)], 1.6),
                  poly([(4.75, 15), (4.75, 19.25), (19.25, 19.25), (19.25, 15)], 3)], [], False),
    "content_copy": ([rrect(8.75, 8.25, 10.5, 12, 3),
                      poly([(7.75, 16), (4.75, 16), (4.75, 3.75), (15.25, 3.75), (15.25, 6.75)], 3)], [], True),
    "save": ([poly([(4.5, 4.5), (15.5, 4.5), (19.5, 8.5), (19.5, 19.5), (4.5, 19.5)], 2.6, closed=True),
              poly([(8.5, 4.5), (8.5, 8.25), (14.5, 8.25), (14.5, 4.5)], 1.4), circle(12, 14.5, 2.25)], [], False),
    "play_arrow": ([poly([(8, 5.5), (18.75, 12), (8, 18.5)], 2.6, closed=True)], [], False),
    "stop": ([rrect(6, 6, 12, 12, 3.5)], [], False),
    # Open circle with the gap at top-end; the arrowhead at the top tip points along the turn.
    "refresh": ([arc(12, 12, 7, -80, -280), poly([(11.1, 2.6), (13.85, 5.1), (11.1, 7.6)], 1.3)], [], False),
    "search": ([circle(10.5, 10.5, 6.25), line(15.25, 15.25, 19.5, 19.5)], [], False),
    "settings": ([gear(12, 12, 8.75, 6.75, 8, 1.0), circle(12, 12, 2.75)], [], False),
    "layers": ([poly([(12, 4.25), (19.75, 8.6), (12, 12.95), (4.25, 8.6)], 1.6, closed=True),
                poly([(4.25, 12.75), (12, 17.1), (19.75, 12.75)], 1.6),
                poly([(4.25, 16.4), (12, 20.75), (19.75, 16.4)], 1.6)], [], False),
    "team_dashboard": ([rrect(4.5, 4.5, 6.5, 8.5, 2.2), rrect(13, 4.5, 6.5, 5, 2.2),
                        rrect(13, 11.5, 6.5, 8, 2.2), rrect(4.5, 15, 6.5, 4.5, 2.2)], [], False),
    "deployed_code": ([poly([(12, 3.75), (19.5, 8), (19.5, 16), (12, 20.25), (4.5, 16), (4.5, 8)], 2, closed=True),
                       poly([(4.75, 8.15), (12, 12.25), (19.25, 8.15)], 1), line(12, 12.25, 12, 20)], [], False),
    "terminal": ([rrect(3.75, 4.75, 16.5, 14.5, 3.5), poly([(7.5, 9.5), (10, 12), (7.5, 14.5)], 1.1),
                  line(12, 14.5, 16, 14.5)], [], False),
    "science": ([poly([(9.75, 4.5), (9.75, 9.75), (5, 18), (6.5, 19.75), (17.5, 19.75), (19, 18), (14.25, 9.75),
                       (14.25, 4.5)], 1.8), line(8.5, 4.5, 15.5, 4.5), line(7.6, 14.5, 16.4, 14.5)], [], False),
    "memory": ([rrect(6.5, 6.5, 11, 11, 2.6), rrect(9.5, 9.5, 5, 5, 1.3)]
               + [line(x, 4.5, x, 6.5) for x in (9.75, 14.25)] + [line(x, 17.5, x, 19.5) for x in (9.75, 14.25)]
               + [line(4.5, y, 6.5, y) for y in (9.75, 14.25)] + [line(17.5, y, 19.5, y) for y in (9.75, 14.25)],
               [], False),
    "lan": ([rrect(9.5, 3.75, 5, 4.5, 1.6), rrect(3.75, 15.75, 5, 4.5, 1.6), rrect(15.25, 15.75, 5, 4.5, 1.6),
             line(12, 8.25, 12, 12), poly([(6.25, 15.75), (6.25, 12), (17.75, 12), (17.75, 15.75)], 2)], [], False),
    "code": ([poly([(8.5, 7), (3.75, 12), (8.5, 17)], 1.6), poly([(15.5, 7), (20.25, 12), (15.5, 17)], 1.6)], [], False),
    "visibility": (["M2.75,12C5.5,7 8.5,5.25 12,5.25C15.5,5.25 18.5,7 21.25,12C18.5,17 15.5,18.75 12,18.75C8.5,18.75 5.5,17 2.75,12Z",
                    circle(12, 12, 3)], [], False),
    "visibility_off": (["M2.75,12C5.5,7 8.5,5.25 12,5.25C15.5,5.25 18.5,7 21.25,12C18.5,17 15.5,18.75 12,18.75C8.5,18.75 5.5,17 2.75,12Z",
                        circle(12, 12, 3), line(4.5, 4.5, 19.5, 19.5)], [], False),
    "undo": ([poly([(8.5, 5.25), (4.75, 9), (8.5, 12.75)], 1.6), "M4.75,9H14.25A5,5 0 0 1 14.25,19H9.5"], [], True),
    "monitoring": ([poly([(4, 4.25), (4, 19.75), (19.75, 19.75)], 2.6),
                    poly([(7.75, 15.25), (11, 11.75), (13.75, 14.5), (19, 9)], 1.4)], [], False),
    "link": (["M10.25,8.25H7.25A3.75,3.75 0 0 0 7.25,15.75H10.25", "M13.75,8.25H16.75A3.75,3.75 0 0 1 16.75,15.75H13.75",
              line(8.75, 12, 15.25, 12)], [], False),
    "language": ([circle(12, 12, 8.75), ellipse(12, 12, 3.75, 8.75), line(3.25, 12, 20.75, 12),
                  line(4.65, 7.75, 19.35, 7.75), line(4.65, 16.25, 19.35, 16.25)], [], False),
    "folder_data": ([poly([(3.75, 5.25), (9.25, 5.25), (11.25, 7.25), (20.25, 7.25), (20.25, 18.75), (3.75, 18.75)], 2.2,
                          closed=True), line(8, 11.75, 16, 11.75), line(8, 14.75, 13.5, 14.75)], [], False),
    "filter_alt": ([poly([(4.25, 5.25), (19.75, 5.25), (14, 12.75), (14, 18.25), (10, 20), (10, 12.75)], 1.8,
                         closed=True)], [], False),
    "edit": ([poly([(4.25, 19.75), (4.75, 16), (15.25, 5.5), (18.5, 8.75), (8, 19.25)], 1.6, closed=True),
              line(13, 7.75, 16.25, 11)], [], False),
    "block": ([circle(12, 12, 8.5), line(6, 6, 18, 18)], [], False),
    # Formerly custom drawables.
    "app_info": ([circle(12, 12, 8.75), line(12, 11, 12, 16.5)], [circle(12, 7.75, DOT)], False),
    "terminal_single": ([rrect(3, 5, 18, 14, 3.5)], [], False),
    "terminal_split": ([rrect(3, 5, 8, 14, 3), rrect(13, 5, 8, 14, 3)], [], False),
    "toolbar_drag": ([line(5, 9, 19, 9), line(5, 15, 19, 15)], [], False),
    "toolbar_edit": ([poly([(4.25, 19.75), (4.75, 16), (15.25, 5.5), (18.5, 8.75), (8, 19.25)], 1.6, closed=True),
                      line(13, 7.75, 16.25, 11)], [], False),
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


def main(dirs):
    if not dirs:
        sys.exit(__doc__)
    for d in dirs:
        out = Path(d)
        out.mkdir(parents=True, exist_ok=True)
        for name, (strokes, dots, mirrored) in ICONS.items():
            (out / f"ic_term_{name}.xml").write_text(vector(strokes, dots, mirrored))
        print(f"{len(ICONS)} icons -> {out}")


if __name__ == "__main__":
    main(sys.argv[1:])
