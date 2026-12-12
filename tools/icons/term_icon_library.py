"""TERM icon library: the user-selectable profile/workspace icons and the runtime marks.

Same grammar as the UI set in generate_term_icons.py (1.5 stroke, round caps and joins, the three
curvature tokens R_LG/R_MD/R_SM as true radii, attached parts drawn attached). Runtime marks
(Android, Userspace Linux, Debian, Ubuntu, Arch) are reduced to the one shape each brand is known
by and redrawn as TERM line icons rather than copied artwork.

build(g) receives the generator module (for its primitives) and returns name -> (strokes, dots, mirrored).
"""
import math


def build(g):
    line, poly, rrect, circle, ellipse, arc = g.line, g.poly, g.rrect, g.circle, g.ellipse, g.arc
    arrowhead, rounded_tip = g.arrowhead, g.rounded_tip
    LG, MD, SM, DOT = g.R_LG, g.R_MD, g.R_SM, g.DOT

    def dot(x, y, r=DOT):
        return circle(x, y, r)

    def rot(points, deg, c=(12, 12)):
        a = math.radians(deg)
        ca, sa = math.cos(a), math.sin(a)
        return [(c[0] + (x - c[0]) * ca - (y - c[1]) * sa, c[1] + (x - c[0]) * sa + (y - c[1]) * ca) for x, y in points]

    def rect_pts(x, y, w, h):
        return [(x, y), (x + w, y), (x + w, y + h), (x, y + h)]

    def regular(n, cx, cy, r, start=-90):
        return [(cx + r * math.cos(math.radians(start + i * 360 / n)), cy + r * math.sin(math.radians(start + i * 360 / n)))
                for i in range(n)]

    def star(n, cx, cy, r_out, r_in, start=-90):
        pts = []
        for i in range(n * 2):
            r = r_out if i % 2 == 0 else r_in
            a = math.radians(start + i * 180 / n)
            pts.append((cx + r * math.cos(a), cy + r * math.sin(a)))
        return pts

    def on_circle(cx, cy, r, deg):
        a = math.radians(deg)
        return cx + r * math.cos(a), cy + r * math.sin(a)

    def cloud(dx=0.0, dy=0.0):
        return (f"M{7.5 + dx},{18.5 + dy}A4.25,4.25 0 0 1 {6.9 + dx},{10.05 + dy}"
                f"A5.75,5.75 0 0 1 {17.9 + dx},{9.6 + dy}A4.5,4.5 0 0 1 {17.5 + dx},{18.5 + dy}Z")

    def folder():
        return poly([(3.75, 5.25), (9.25, 5.25), (11.25, 7.5), (20.25, 7.5), (20.25, 18.75), (3.75, 18.75)],
                    [LG, SM, SM, LG, LG, LG], closed=True)

    SHIELD = ("M12,3.75L18,5.9Q19.25,6.35 19.25,7.65V11.5C19.25,15.6 16.3,18.7 12,20.25"
              "C7.7,18.7 4.75,15.6 4.75,11.5V7.65Q4.75,6.35 6,5.9Z")
    TRAY = poly([(4.75, 15.25), (4.75, 19.25), (19.25, 19.25), (19.25, 15.25)], LG)

    def check(cx, cy, s=1.0):
        return poly([(cx - 3.25 * s, cy), (cx - 1 * s, cy + 2.25 * s), (cx + 3.25 * s, cy - 2)], SM)

    def spiral():
        # Debian: one continuous swirl of three tangent arcs with shrinking radii.
        c1, r1 = (12.0, 12.0), 7.5
        a0, s1 = -40.0, -260.0
        def pt_(c, r, a):
            return (c[0] + r * math.cos(math.radians(a)), c[1] + r * math.sin(math.radians(a)))
        out = [arc(c1[0], c1[1], r1, a0, s1)]
        p = pt_(c1, r1, a0 + s1)
        c2 = (p[0] + (c1[0] - p[0]) * (5 / r1), p[1] + (c1[1] - p[1]) * (5 / r1))
        a2 = a0 + s1
        q = pt_(c2, 5, a2 - 200)
        out.append(arc(c2[0], c2[1], 5, a2, -200))
        c3 = (q[0] + (c2[0] - q[0]) * 0.5, q[1] + (c2[1] - q[1]) * 0.5)
        out.append(arc(c3[0], c3[1], 2.5, a2 - 200, -150))
        return out

    def ubuntu():
        out, dots = [], []
        ring, head_r, head_d = 5.5, 2.0, 7.25
        for i in range(3):
            node = -90 + i * 120
            out.append(arc(12, 12, ring, node + 28, 64))
            hx, hy = on_circle(12, 12, head_d, node)
            out.append(circle(hx, hy, head_r))
        return out

    def android():
        base_y, r = 17.5, 8.0
        out = [f"M{12 - r},{base_y}A{r},{r} 0 0 1 {12 + r},{base_y}Z"]
        for deg, sign in ((-123, -1), (-57, 1)):
            x, y = on_circle(12, base_y, r, deg)
            out.append(line(x, y, x + sign * 1.75, y - 2.9))
        return out, [dot(9, 14), dot(15, 14)]

    def penguin():
        body = ("M12,3.75C15.1,3.75 16.4,6.4 16.4,9.4C16.4,11 17.6,12.4 18.4,14.4C19.4,17.2 17.6,20.25 12,20.25"
                "C6.4,20.25 4.6,17.2 5.6,14.4C6.4,12.4 7.6,11 7.6,9.4C7.6,6.4 8.9,3.75 12,3.75Z")
        return [body, ellipse(12, 15.5, 3.25, 3.25)], [dot(10.4, 8.25, 1.0), dot(13.6, 8.25, 1.0)]

    def arch():
        return ["M12,3.75L20,20C17.4,18.25 15.9,17.6 14.9,17.4C14.9,14.9 13.8,13.25 12,13.25"
                "C10.2,13.25 9.1,14.9 9.1,17.4C8.1,17.6 6.6,18.25 4,20Z"]

    def snowflake():
        out = []
        for a in (90, 30, -30):
            p1, p2 = on_circle(12, 12, 8.5, a), on_circle(12, 12, 8.5, a + 180)
            out.append(line(*p1, *p2))
            for end in (a, a + 180):
                tip = on_circle(12, 12, 6.25, end)
                for side in (-1, 1):
                    w = on_circle(tip[0], tip[1], 2.25, end + side * 50)
                    out.append(line(tip[0], tip[1], w[0], w[1]))
        return out

    def asterisk(cx, cy, r):
        out = []
        for a in (90, 30, -30):
            p1, p2 = on_circle(cx, cy, r, a), on_circle(cx, cy, r, a + 180)
            out.append(line(*p1, *p2))
        return out

    def sync_arrows(r=7.0):
        a1, s = 200.0, 130.0
        out = []
        for start in (a1, a1 - 180):
            out.append(arc(12, 12, r, start, s))
            end = start + s
            e = on_circle(12, 12, r, end)
            back = on_circle(12, 12, r, end - 30)
            heading = math.degrees(math.atan2(e[1] - back[1], e[0] - back[0]))
            out.append(arrowhead(e, heading, arm=3.5, spread=40))
        return out

    def person(cx, cy, head=3.25, span=6.75, base=20):
        return [circle(cx, cy, head), f"M{cx - span},{base}A{span},{span * 0.95} 0 0 1 {cx + span},{base}"]

    icons = {}

    def add(name, strokes, dots=(), mirrored=False):
        icons[name] = (list(strokes), list(dots), mirrored)

    # --- shapes and symbols
    add("circle", [circle(12, 12, 8)])
    add("square", [rrect(5, 5, 14, 14, LG)])
    add("hexagon", [poly(regular(6, 12, 12, 8.5, -90), MD, closed=True)])
    add("pentagon", [poly(regular(5, 12, 12.5, 8.5, -90), MD, closed=True)])
    add("change_history", [poly([(12, 4.75), (20, 18.75), (4, 18.75)], MD, closed=True)])
    add("star", [poly(star(5, 12, 12.75, 9.25, 4), SM, closed=True)])
    add("diamond", [poly([(7, 4.75), (17, 4.75), (20.25, 9.25), (12, 19.75), (3.75, 9.25)], SM, closed=True),
                    line(3.75, 9.25, 20.25, 9.25)])
    add("favorite", ["M12,19.5C7,16 4,13 4,9.25A3.75,3.75 0 0 1 12,7.5A3.75,3.75 0 0 1 20,9.25C20,13 17,16 12,19.5Z"])
    add("bolt", [poly([(13.5, 3.5), (6, 13.5), (11.5, 13.5), (10.5, 20.5), (18, 10.5), (12.5, 10.5)], SM, closed=True)])
    add("all_inclusive", ["M12,12C10,9 8.5,8 7,8A4,4 0 0 0 7,16C8.5,16 10,15 12,12C14,9 15.5,8 17,8A4,4 0 0 1 17,16"
                          "C15.5,16 14,15 12,12Z"])
    add("emergency", asterisk(12, 12, 8.25))
    add("ac_unit", snowflake())
    add("auto_awesome", [poly(star(4, 10, 13, 7.25, 2.1), SM, closed=True),
                         poly(star(4, 17.5, 6.5, 3, 1), 0.6, closed=True)])
    add("interests", [circle(8, 8, 3.25), rrect(13.25, 4.75, 6.5, 6.5, SM),
                      poly([(8, 13.25), (11.25, 19.25), (4.75, 19.25)], SM, closed=True),
                      "M16.5,19.25C14.25,17.75 13,16.5 13,15A1.75,1.75 0 0 1 16.5,14.5A1.75,1.75 0 0 1 20,15C20,16.5 18.75,17.75 16.5,19.25Z"])
    add("category", [poly([(12, 4), (16.25, 10.75), (7.75, 10.75)], SM, closed=True), circle(8, 16.25, 3.25),
                     rrect(13.25, 13, 6.5, 6.5, SM)])
    add("widgets", [rrect(4, 5, 6.5, 6.5, SM), rrect(4, 13.5, 6.5, 6.5, SM), rrect(13.5, 13.5, 6.5, 6.5, SM),
                    poly(regular(4, 16.75, 8.25, 4, -90), SM, closed=True)])
    add("apps", [], [dot(x, y, 1.6) for x in (6.5, 12, 17.5) for y in (6.5, 12, 17.5)])
    add("dashboard", [rrect(4.5, 4.5, 6.5, 6.5, MD), rrect(13, 4.5, 6.5, 6.5, MD), rrect(4.5, 13, 6.5, 6.5, MD),
                      rrect(13, 13, 6.5, 6.5, MD)])
    add("label", [poly([(4, 7), (15.5, 7), (20, 12), (15.5, 17), (4, 17)], [MD, SM, SM, SM, MD], closed=True)])
    add("sell", [poly([(4, 12), (12, 4), (20, 4), (20, 12), (12, 20)], [SM, SM, MD, SM, SM], closed=True)], [dot(16.25, 7.75)])
    add("bookmark", [poly([(6.5, 4), (17.5, 4), (17.5, 20), (12, 16), (6.5, 20)], [MD, MD, SM, SM, SM], closed=True)])
    add("flag", [line(5.5, 3.75, 5.5, 20.25),
                 poly([(5.5, 4.75), (18.5, 4.75), (15, 9), (18.5, 13.25), (5.5, 13.25)], [0, SM, SM, SM, 0], closed=True)])
    add("priority_high", [line(12, 4.5, 12, 14.5)], [dot(12, 19, 1.3)])
    add("warning", [poly([(12, 4), (20.5, 19.25), (3.5, 19.25)], MD, closed=True), line(12, 9.75, 12, 13.75)],
        [dot(12, 16.6, 1.1)])
    add("help", [circle(12, 12, 8.75), "M9.5,9.75A2.5,2.5 0 1 1 13,12C12.25,12.4 12,13 12,13.75"], [dot(12, 16.6, 1.1)])
    add("info", [circle(12, 12, 8.75), line(12, 11, 12, 16.5)], [dot(12, 7.75)])
    add("regular_expression", asterisk(15.5, 8.5, 4), [dot(7.25, 17, 1.75)])
    add("function", ["M15,4.5C12,4.5 11.5,6 11,8.5L9.5,16C9,18.5 8.5,19.5 6,19.5", line(8.5, 10, 14, 10)])
    add("functions", [poly([(17.5, 6.75), (17.5, 4.5), (6.5, 4.5), (12.5, 12), (6.5, 19.5), (17.5, 19.5), (17.5, 17.25)], SM)])
    add("token", [poly(regular(6, 12, 12, 8.5, -90), MD, closed=True), poly(regular(4, 12, 12, 3.75, -90), SM, closed=True)])

    # --- code and development
    add("code_blocks", [rrect(3.75, 4.75, 16.5, 14.5, LG), poly([(10, 9.25), (7.5, 12), (10, 14.75)], MD),
                        poly([(14, 9.25), (16.5, 12), (14, 14.75)], MD)])
    add("data_object", ["M9,4.75C7,4.75 7,6 7,8V10C7,11.25 6.25,12 5,12C6.25,12 7,12.75 7,14V16C7,18 7,19.25 9,19.25",
                        "M15,4.75C17,4.75 17,6 17,8V10C17,11.25 17.75,12 19,12C17.75,12 17,12.75 17,14V16C17,18 17,19.25 15,19.25"])
    add("data_array", [poly([(9, 4.5), (5.5, 4.5), (5.5, 19.5), (9, 19.5)], SM), poly([(15, 4.5), (18.5, 4.5), (18.5, 19.5), (15, 19.5)], SM)])
    add("css", [line(10, 4.5, 8.5, 19.5), line(15.5, 4.5, 14, 19.5), line(5, 9, 19.5, 9), line(4.5, 15, 19, 15)])
    add("html", [poly([(8, 7), (3.75, 12), (8, 17)], MD), poly([(16, 7), (20.25, 12), (16, 17)], MD), line(13.25, 5.5, 10.75, 18.5)])
    add("javascript", [rrect(3.75, 3.75, 16.5, 16.5, LG), "M11,8.5V14.75A1.75,1.75 0 0 1 7.5,14.75",
                       "M17,9.25C16.6,8.75 16,8.5 15.4,8.5C14.4,8.5 13.75,9.1 13.75,9.9C13.75,11.75 17.25,11.25 17.25,13.6"
                       "C17.25,14.75 16.4,15.5 15.3,15.5C14.5,15.5 13.85,15.1 13.5,14.5"])
    add("api", [poly([(8, 7), (3.75, 12), (8, 17)], MD), poly([(16, 7), (20.25, 12), (16, 17)], MD),
                poly(regular(4, 12, 12, 2.75, -90), SM, closed=True)])
    add("integration_instructions", [rrect(5, 5, 14, 15.25, MD), poly([(9, 5), (9, 3.75), (15, 3.75), (15, 5)], SM),
                                     poly([(10.25, 10.25), (8.25, 12.5), (10.25, 14.75)], MD),
                                     poly([(13.75, 10.25), (15.75, 12.5), (13.75, 14.75)], MD)])
    add("developer_mode", [rrect(6.5, 3.5, 11, 17, LG), poly([(10.5, 10), (8.75, 12), (10.5, 14)], SM),
                           poly([(13.5, 10), (15.25, 12), (13.5, 14)], SM)])
    add("developer_board", [rrect(3.75, 5, 14.5, 14, MD)] + [line(18.25, y, 20.5, y) for y in (8.5, 12, 15.5)]
        + [rrect(7.25, 8.5, 7, 7, SM)])
    add("bug_report", [rrect(7.5, 8.5, 9, 11.5, 4.5), "M9.25,9.44A2.75,2.75 0 0 1 14.75,9.44", line(12, 12, 12, 17),
                       line(7.5, 13.25, 4.5, 12.25), line(7.6, 16.5, 4.75, 17.75), line(16.5, 13.25, 19.5, 12.25),
                       line(16.4, 16.5, 19.25, 17.75)])
    add("schema", [rrect(4, 4, 6, 4.5, SM), rrect(4, 15.5, 6, 4.5, SM), rrect(14, 9.75, 6, 4.5, SM),
                   line(7, 8.5, 7, 15.5), line(7, 12, 14, 12)])
    add("account_tree", [rrect(4, 3.75, 6, 5.25, SM), rrect(14, 10.25, 6, 5, SM), rrect(14, 16, 6, 4.25, SM),
                         poly([(7, 9), (7, 18.1), (14, 18.1)], MD), line(7, 12.75, 14, 12.75)])
    add("commit", [line(3.5, 12, 8.25, 12), circle(12, 12, 3.75), line(15.75, 12, 20.5, 12)])
    add("merge", [line(12, 4.5, 12, 11), arrowhead((12, 4.5), -90, arm=4), "M12,11C12,14 7,15 7,20", "M12,11C12,14 17,15 17,20"])
    add("fork_right", [line(8, 20.25, 8, 3.75), "M8,16C8,12 11,9.5 16.5,9.5", arrowhead((16.5, 9.5), 0, arm=3.5)])
    add("difference", [rrect(8.75, 8, 10.75, 12.25, MD), poly([(4.75, 15.5), (4.75, 3.75), (15.25, 3.75)], LG),
                       line(14.1, 11, 14.1, 14.5), line(12.35, 12.75, 15.85, 12.75), line(12.35, 17, 15.85, 17)])
    add("build", ["M14.75,4.25A4.75,4.75 0 0 0 10.4,10.9L4.9,16.4A1.9,1.9 0 0 0 7.6,19.1L13.1,13.6"
                  "A4.75,4.75 0 0 0 19.75,9.25L16.6,12.4L11.6,11.1Z"])
    add("handyman", [rrect(3.75, 9, 16.5, 10.75, MD), poly([(9, 9), (9, 5.75), (15, 5.75), (15, 9)], SM),
                     line(3.75, 13.75, 10.5, 13.75), line(13.5, 13.75, 20.25, 13.75), rrect(10.5, 12.5, 3, 2.5, 0.75)])
    add("construction", [line(4.5, 19.5, 13.45, 10.55), poly(rot(rect_pts(10, 6.75, 10, 4.5), 45, (15, 9)), SM, closed=True)])
    add("extension", ["M5,8.5H9V7A2,2 0 0 1 13,7V8.5H17V12.5H18.5A2,2 0 0 1 18.5,16.5H17V20H13V18.5A2,2 0 0 0 9,18.5V20H5Z"])
    add("calculate", [rrect(4.5, 4.5, 15, 15, LG), line(7.75, 9, 11, 9), line(9.375, 7.375, 9.375, 10.625), line(13.25, 9, 16.5, 9),
                      line(7.95, 13.65, 10.8, 16.5), line(10.8, 13.65, 7.95, 16.5), line(13.25, 14.1, 16.5, 14.1),
                      line(13.25, 16.4, 16.5, 16.4)])
    add("tune", [line(4, 7, 20, 7), line(4, 12, 20, 12), line(4, 17, 20, 17)], [dot(15, 7, 2), dot(8.5, 12, 2), dot(13, 17, 2)])
    add("webhook", [circle(12, 6.75, 2.5), circle(6.5, 16.75, 2.5), circle(17.5, 16.75, 2.5),
                    line(10.8, 8.95, 7.7, 14.55), line(13.2, 8.95, 16.3, 14.55), line(9, 16.75, 15, 16.75)])
    add("hub", [circle(12, 12, 2.5)] + [circle(*on_circle(12, 12, 7, a), 1.75) for a in (-90, 30, 150)]
        + [line(*on_circle(12, 12, 2.5, a), *on_circle(12, 12, 5.25, a)) for a in (-90, 30, 150)])
    add("database", [ellipse(12, 6.5, 7, 2.5), line(5, 6.5, 5, 17.5), line(19, 6.5, 19, 17.5),
                     "M5,17.5A7,2.5 0 0 0 19,17.5", "M5,12A7,2.5 0 0 0 19,12"])
    add("dns", [rrect(4, 4.5, 16, 6.25, MD), rrect(4, 13.25, 16, 6.25, MD)], [dot(7.5, 7.6), dot(7.5, 16.4)])
    add("router", [rrect(3.75, 12, 16.5, 7.5, MD), line(16.5, 12, 16.5, 6.5)], [dot(7.5, 15.75), dot(11, 15.75)])
    add("cable", [rrect(8, 6, 8, 6.5, SM), line(10.5, 6, 10.5, 3.75), line(13.5, 6, 13.5, 3.75), line(12, 12.5, 12, 20.25)])
    add("usb", [line(12, 19, 12, 4.75), arrowhead((12, 4.75), -90, arm=2.75), poly([(12, 15.5), (8, 13), (8, 10.5)], SM),
                poly([(12, 13), (16, 10.5), (16, 8.75)], SM)],
        [rrect(6.75, 8, 2.5, 2.5, 0.6), dot(16, 7.75, 1.35), dot(12, 19.5, 1.6)])
    # --- devices and hardware
    add("computer", [rrect(5, 5, 14, 10, MD), line(3.25, 18.5, 20.75, 18.5)])
    add("laptop_windows", [rrect(5, 5, 14, 10, MD), poly([(3.25, 18.5), (20.75, 18.5)], 0), line(10, 15, 9.5, 18.5)])
    add("desktop_windows", [rrect(3.5, 4.5, 17, 11.5, MD), line(12, 16, 12, 19.5), line(8, 19.5, 16, 19.5)])
    add("monitor", [rrect(3.5, 4.5, 17, 12, MD), line(8, 19.5, 16, 19.5)])
    add("devices", [rrect(3.5, 5, 11.5, 9, MD), line(6, 17.5, 12.5, 17.5), line(9.25, 14, 9.25, 17.5), rrect(16, 9, 4.75, 10.5, SM)])
    add("smartphone", [rrect(6.5, 3.5, 11, 17, LG), line(10.5, 17.25, 13.5, 17.25)])
    add("tablet_android", [rrect(5, 3, 14, 18, LG), line(10.5, 18, 13.5, 18)])
    add("watch", [circle(12, 12, 5.5), poly([(9.5, 7.1), (9.5, 3.75), (14.5, 3.75), (14.5, 7.1)], SM),
                  poly([(9.5, 16.9), (9.5, 20.25), (14.5, 20.25), (14.5, 16.9)], SM), poly([(12, 9.75), (12, 12), (13.75, 13)], SM)])
    add("keyboard", [rrect(3, 6, 18, 12, MD), line(8.5, 15, 15.5, 15)],
        [dot(x, 9.5, 1.0) for x in (6.75, 10.25, 13.75, 17.25)] + [dot(x, 12.25, 1.0) for x in (8.5, 12, 15.5)])
    add("keyboard_command_key", ["M9,9H15V15H9Z", "M9,9V7.25A2,2 0 1 0 7.25,9H9", "M15,9V7.25A2,2 0 1 1 16.75,9H15",
                                 "M9,15V16.75A2,2 0 1 1 7.25,15H9", "M15,15V16.75A2,2 0 1 0 16.75,15H15"])
    add("hard_drive", [rrect(3.75, 7, 16.5, 10, MD), line(6.75, 12, 11.5, 12)], [dot(16.5, 12)])
    add("sd_card", [poly([(9, 3.75), (18.25, 3.75), (18.25, 20.25), (5.75, 20.25), (5.75, 7)], [SM, MD, MD, MD, SM], closed=True)]
        + [line(x, 6.5, x, 9) for x in (10, 12.5, 15)])
    add("battery_full", [rrect(7.5, 5, 9, 15.5, MD), poly([(10, 5), (10, 3.5), (14, 3.5), (14, 5)], SM)], [rrect(10, 8, 4, 10, 1)])
    add("power", ["M6.5,7.5H17.5V11A5.5,5.5 0 0 1 6.5,11Z", line(9.5, 7.5, 9.5, 3.75), line(14.5, 7.5, 14.5, 3.75),
                  line(12, 16.5, 12, 20.25)])
    add("power_settings_new", [arc(12, 12.75, 7.5, -60, 300), line(12, 3.75, 12, 11.5)])
    add("print", [rrect(3.75, 8.5, 16.5, 8, MD), poly([(7.5, 8.5), (7.5, 4), (16.5, 4), (16.5, 8.5)], SM),
                  poly([(7.5, 13.5), (7.5, 20), (16.5, 20), (16.5, 13.5)], SM), line(7.5, 13.5, 16.5, 13.5)])
    add("photo_camera", [rrect(3.5, 7, 17, 12, MD), poly([(8.5, 7), (9.75, 5), (14.25, 5), (15.5, 7)], SM), circle(12, 13, 3.5)])
    add("videocam", [rrect(3.5, 7, 12, 10, MD), poly([(15.5, 10.5), (20.5, 8), (20.5, 16), (15.5, 13.5)], SM, closed=True)])
    add("mic", [rrect(9, 3.75, 6, 10.5, 3), "M6,11.5A6,6 0 0 0 18,11.5", line(12, 17.5, 12, 20.25)])
    add("headphones", ["M4.5,15V12.5A7.5,7.5 0 0 1 19.5,12.5V15", rrect(4.5, 13.5, 4, 6.5, SM), rrect(15.5, 13.5, 4, 6.5, SM)])
    add("speed", [arc(12, 15, 8.25, 180, 180), line(12, 15, 15.75, 10.25)], [dot(12, 15, 1.1)])
    add("cell_tower", [poly([(8.5, 20.25), (12, 11), (15.5, 20.25)], SM), arc(12, 8, 3.75, 140, 80), arc(12, 8, 3.75, -40, 80),
                       arc(12, 8, 7, 145, 70), arc(12, 8, 7, -35, 70)], [dot(12, 8, 1.3)])
    add("satellite_alt", [poly(rot(rect_pts(9.5, 9.5, 5, 5), 45), SM, closed=True),
                          poly(rot(rect_pts(3.83, 5.955, 7.5, 3.25), -45, (7.58, 7.58)), SM, closed=True),
                          poly(rot(rect_pts(12.67, 14.795, 7.5, 3.25), -45, (16.42, 16.42)), SM, closed=True),
                          line(10.23, 10.23, 8.73, 8.73), line(13.77, 13.77, 15.27, 15.27), arc(12, 12, 8.5, 112, 46)])
    add("wifi", [arc(12, 18.5, 10.5, -135, 90), arc(12, 18.5, 7, -135, 90), arc(12, 18.5, 3.5, -135, 90)], [dot(12, 18.5, 1.3)])
    add("rss_feed", [arc(5.5, 18.5, 6.75, -90, 90), arc(5.5, 18.5, 12.25, -90, 90)], [dot(6.5, 17.5, 1.4)])
    add("podcasts", [arc(12, 10.5, 8, 150, 240), arc(12, 10.5, 4.5, 150, 240), line(12, 13.5, 12, 20.25)], [dot(12, 10.5, 1.4)])

    # --- files and documents
    add("folder", [folder()])
    add("folder_open", [poly([(3.75, 18.75), (3.75, 5.25), (9.25, 5.25), (11.25, 7.5), (18.25, 7.5), (18.25, 10.25)],
                             [0, LG, SM, SM, LG, 0]),
                        poly([(3.75, 18.75), (6.5, 10.25), (20.75, 10.25), (18, 18.75)], SM, closed=True)])
    add("folder_code", [folder(), poly([(10.5, 10.5), (8.5, 13), (10.5, 15.5)], SM), poly([(13.5, 10.5), (15.5, 13), (13.5, 15.5)], SM)])
    add("folder_shared", [folder(), circle(12, 11.5, 1.75), "M8.5,16.75A3.5,3 0 0 1 15.5,16.75"])
    add("folder_zip", [folder(), line(11.25, 10, 12.75, 10), line(11.25, 12.25, 12.75, 12.25), rrect(10.75, 14, 2.5, 2.75, 0.8)])
    add("topic", [folder(), line(7.75, 11.75, 16.25, 11.75), line(7.75, 14.75, 13.5, 14.75)])
    add("article", [rrect(4.75, 3.75, 14.5, 16.5, LG), line(8.25, 8.5, 15.75, 8.5), line(8.25, 12, 15.75, 12), line(8.25, 15.5, 12.75, 15.5)])
    add("description", [poly([(5, 3.75), (14, 3.75), (19, 8.75), (19, 20.25), (5, 20.25)], [MD, SM, SM, MD, MD], closed=True),
                        line(8.5, 12.5, 15.5, 12.5), line(8.5, 16, 13.5, 16)])
    add("sticky_note_2", [poly([(4.5, 4.5), (19.5, 4.5), (19.5, 14.5), (14.5, 19.5), (4.5, 19.5)], [LG, LG, SM, SM, LG], closed=True),
                          poly([(19.5, 14.5), (14.5, 14.5), (14.5, 19.5)], SM)])
    add("edit_note", [line(4, 7.5, 13, 7.5), line(4, 11.5, 10.5, 11.5), line(4, 15.5, 8, 15.5),
                      poly([(11.5, 19.75), (11.75, 17.5), (17.5, 11.75), (19.75, 14), (14, 19.75)], SM, closed=True)])
    add("draw", [poly([(6.5, 16.5), (7, 13), (15.75, 4.25), (18.75, 7.25), (10, 16)], MD, closed=True),
                 "M4.5,20C6.5,18.5 8,21 10,19.5"])
    add("attach_file", ["M16.25,8V16.25A4.25,4.25 0 0 1 7.75,16.25V6.75A2.75,2.75 0 0 1 13.25,6.75V15.75A1.25,1.25 0 0 1 10.75,15.75V8.5"])
    add("archive", [rrect(3.75, 4.5, 16.5, 4.25, SM), poly([(5.25, 8.75), (5.25, 19.75), (18.75, 19.75), (18.75, 8.75)], MD),
                    line(12, 11.5, 12, 16.25), arrowhead((12, 16.25), 90, arm=2.5)])
    add("inventory_2", [rrect(3.75, 4.5, 16.5, 4.25, SM), poly([(5.25, 8.75), (5.25, 19.75), (18.75, 19.75), (18.75, 8.75)], MD),
                        line(10, 12.5, 14, 12.5)])
    add("package_2", [rrect(4.5, 7.5, 15, 12.25, MD), poly([(4.5, 7.5), (6.5, 4.5), (17.5, 4.5), (19.5, 7.5)], SM),
                      line(12, 4.5, 12, 19.75)])
    add("newspaper", [rrect(3.75, 4.5, 16.5, 15, MD), rrect(7, 8, 5, 4.5, SM), line(14.25, 8.75, 17, 8.75),
                      line(14.25, 11.75, 17, 11.75), line(7, 15.75, 17, 15.75)])
    add("auto_stories", ["M12,7C10,5.75 7,5.25 4,5.75V18C7,17.5 10,18 12,19.25", "M12,7C14,5.75 17,5.25 20,5.75V18C17,17.5 14,18 12,19.25",
                         line(12, 7, 12, 19.25)])
    add("menu_book", ["M12,7C10,5.75 7,5.25 4,5.75V18C7,17.5 10,18 12,19.25", "M12,7C14,5.75 17,5.25 20,5.75V18C17,17.5 14,18 12,19.25",
                      line(12, 7, 12, 19.25), line(6.5, 9.5, 9.5, 9.9), line(14.5, 9.9, 17.5, 9.5), line(6.5, 13, 9.5, 13.4),
                      line(14.5, 13.4, 17.5, 13)])
    add("image", [rrect(4, 4.5, 16, 15, LG), poly([(4, 16.75), (8.75, 12), (12.25, 15.5), (15, 12.75), (20, 17.75)], SM)],
        [dot(15.5, 8.75, 1.5)])
    add("photo_library", [rrect(7.5, 4, 12.5, 12.5, MD), poly([(7.5, 14), (10.75, 10.75), (13, 13), (15, 11), (20, 15.5)], SM),
                          poly([(4, 8), (4, 20), (16, 20)], MD)])
    add("table_chart", [rrect(3.75, 4.5, 16.5, 15, MD), line(3.75, 9.25, 20.25, 9.25), line(10, 9.25, 10, 19.5),
                        line(3.75, 14.5, 20.25, 14.5)])
    add("calendar_month", [rrect(4, 5.5, 16, 14.5, LG), line(4, 10, 20, 10), line(8.5, 3.75, 8.5, 7.25), line(15.5, 3.75, 15.5, 7.25)],
        [dot(8.5, 13.75, 1.0), dot(12, 13.75, 1.0), dot(15.5, 13.75, 1.0), dot(8.5, 16.75, 1.0), dot(12, 16.75, 1.0)])
    add("schedule", [circle(12, 12, 8.75), poly([(12, 7.5), (12, 12), (15.25, 14)], SM)])
    add("history", [arc(12, 12, 8, 180, 270), arrowhead(on_circle(12, 12, 8, 180), -90 + 0, arm=3.25, spread=45),
                    poly([(12, 8), (12, 12), (15, 14)], SM)], mirrored=False)
    add("pie_chart", [circle(12, 12, 8.75), poly([(12, 3.25), (12, 12), (20.75, 12)], SM)])
    add("bar_chart", [line(6.5, 19.5, 6.5, 12), line(12, 19.5, 12, 5), line(17.5, 19.5, 17.5, 9)])
    add("analytics", [rrect(4, 4, 16, 16, LG), line(8.5, 15.5, 8.5, 12), line(12, 15.5, 12, 8.5), line(15.5, 15.5, 15.5, 13)])
    add("query_stats", [poly([(3.75, 16), (7.5, 10), (10.5, 13), (15.5, 6)], SM), circle(15, 14.5, 3.25), line(17.3, 16.8, 20, 19.5)])

    # --- network, cloud, sync
    add("cloud", [cloud()])
    add("cloud_upload", [cloud(), line(12, 16.75, 12, 11.5), arrowhead((12, 11.5), -90, arm=3)])
    add("backup", [cloud(), line(12, 16.75, 12, 11.5), arrowhead((12, 11.5), -90, arm=3)])
    add("cloud_download", [cloud(), line(12, 11, 12, 16.25), arrowhead((12, 16.25), 90, arm=3)])
    add("cloud_sync", [cloud(), line(10, 16.5, 10, 11.75), arrowhead((10, 11.75), -90, arm=2.25),
                       line(14, 11.75, 14, 16.5), arrowhead((14, 16.5), 90, arm=2.25)])
    add("upload", [line(12, 15, 12, 4.75), arrowhead((12, 4.75), -90, arm=5.5), TRAY])
    add("sync", sync_arrows())
    add("swap_horiz", [line(4, 8.5, 19.25, 8.5), arrowhead((19.25, 8.5), 0, arm=3.5), line(20, 15.5, 4.75, 15.5),
                       arrowhead((4.75, 15.5), 180, arm=3.5)])
    add("share", [circle(17.5, 5.75, 2.5), circle(6.5, 12, 2.5), circle(17.5, 18.25, 2.5), line(8.67, 10.77, 15.33, 6.98),
                  line(8.67, 13.23, 15.33, 17.02)])
    add("send", [poly([(4, 4.5), (20.25, 12), (4, 19.5), (6.5, 12)], SM, closed=True), line(6.5, 12, 12, 12)])
    add("public", [circle(12, 12, 8.75), ellipse(12, 12, 3.75, 8.75), line(3.98, 8.5, 20.02, 8.5), line(3.98, 15.5, 20.02, 15.5)])
    add("travel_explore", [circle(10.25, 10.25, 6.5), ellipse(10.25, 10.25, 2.75, 6.5), line(3.75, 10.25, 16.75, 10.25),
                           line(14.85, 14.85, 20, 20)])
    add("translate", [line(3.75, 6, 12.25, 6), line(8, 3.75, 8, 6), "M5.5,8.5C6.5,11.5 9,14 12,15",
                      "M10.75,6C10,10 7.5,13.25 4,15", poly([(13, 20), (16.75, 10.5), (20.5, 20)], SM), line(14.25, 17, 19.25, 17)])
    add("map", [poly([(4, 6.5), (9, 4.5), (15, 6.5), (20, 4.5), (20, 17.5), (15, 19.5), (9, 17.5), (4, 19.5)], SM, closed=True),
                line(9, 4.5, 9, 17.5), line(15, 6.5, 15, 19.5)])
    add("explore", [circle(12, 12, 8.75), poly([(15.5, 8.5), (13.25, 13.25), (8.5, 15.5), (10.75, 10.75)], SM, closed=True)])
    add("flight", ["M12,3.75C12.9,3.75 13.25,4.5 13.25,5.5V9.5L20,13.5V15.25L13.25,13.25V17.5L15.25,19V20.25L12,19.25"
                   "L8.75,20.25V19L10.75,17.5V13.25L4,15.25V13.5L10.75,9.5V5.5C10.75,4.5 11.1,3.75 12,3.75Z"])
    add("train", [rrect(5.5, 3.75, 13, 13, LG), line(5.5, 9.5, 18.5, 9.5), line(8.5, 16.75, 6.5, 20), line(15.5, 16.75, 17.5, 20)],
        [dot(8.75, 13.25), dot(15.25, 13.25)])
    add("directions_car", [poly([(4, 16.5), (4, 12.5), (6.5, 7), (17.5, 7), (20, 12.5), (20, 16.5)], [SM, SM, SM, SM, SM, SM], closed=True),
                           line(4, 12.5, 20, 12.5), poly([(6, 16.5), (6, 19), (8.5, 19), (8.5, 16.5)], SM),
                           poly([(15.5, 16.5), (15.5, 19), (18, 19), (18, 16.5)], SM)])
    add("directions_bike", [circle(6.5, 16, 3.5), circle(17.5, 16, 3.5), poly([(6.5, 16), (10, 9.5), (14.75, 9.5), (17.5, 16)], SM),
                            line(10, 9.5, 12.5, 16), line(12.5, 16, 6.5, 16), line(8.5, 7, 11, 7), line(10, 7, 10, 9.5)])

    # --- people and communication
    add("person", person(12, 8, 3.5, 7, 20))
    add("group", person(9, 8.75, 3, 5.5, 19.25) + [circle(16.25, 9.25, 2.5), "M16.25,13.6A4.5,4.5 0 0 1 20.25,18.75"])
    add("face", [circle(12, 12, 8.75), "M3.78,9C8.5,9.6 12.5,7.5 14.26,3.55"], [dot(9.25, 13), dot(14.75, 13)])
    add("mood", [circle(12, 12, 8.75), "M8.75,14.25Q12,17 15.25,14.25"], [dot(9.25, 10.25), dot(14.75, 10.25)])
    add("psychology", ["M7.5,20.25V16.5C5.4,15 4.25,13 4.25,10.5A7,7 0 0 1 18,9.25L19.75,13H17.75V15.5A1.5,1.5 0 0 1 16.25,17H14V20.25",
                       circle(11.25, 10.25, 2.25)])
    add("support_agent", [circle(12, 12.5, 4.25), arc(12, 11, 7.5, 180, 180), rrect(3.25, 11, 2.5, 4.75, SM),
                          rrect(18.25, 11, 2.5, 4.75, SM), "M19.5,15.75V16.25A2.75,2.75 0 0 1 16.75,19H14"])
    add("chat", [poly([(4.25, 4.5), (19.75, 4.5), (19.75, 16.25), (8.5, 16.25), (4.25, 20)], [LG, LG, LG, SM, SM], closed=True),
                 line(8, 9, 16, 9), line(8, 12.25, 13, 12.25)])
    add("forum", [poly([(3.75, 8.25), (14.75, 8.25), (14.75, 16), (7.75, 16), (3.75, 19.5)], [MD, MD, MD, SM, SM], closed=True),
                  poly([(9, 8.25), (9, 4.25), (20.25, 4.25), (20.25, 15), (14.75, 15)], [0, MD, MD, MD, 0])])
    add("call", ["M6.5,4.5L9,4.5L10.5,8.5L8.75,10C9.75,12.25 11.75,14.25 14,15.25L15.5,13.5L19.5,15V17.5"
                 "A2,2 0 0 1 17.5,19.5C10.5,19 5,13.5 4.5,6.5A2,2 0 0 1 6.5,4.5Z"])
    add("mail", [rrect(3.75, 5.5, 16.5, 13, MD), poly([(3.75, 7.75), (12, 13), (20.25, 7.75)], SM)])
    add("notifications", ["M6,16.5V11A6,6 0 0 1 18,11V16.5L19.5,18H4.5Z", "M10,20A2,2 0 0 0 14,20"])
    add("theater_comedy", ["M10.25,9.5H17.75Q19,9.5 19,10.75V13.5A5,5 0 0 1 9,13.5V10.75Q9,9.5 10.25,9.5Z",
                           "M12,15.25Q14,16.75 16,15.25",
                           "M15,9.5V5.75Q15,4.5 13.75,4.5H6.25Q5,4.5 5,5.75V8.5A5,5 0 0 0 9,13.4"],
        [dot(12, 12, 1.0), dot(16, 12, 1.0), dot(7.75, 7.25, 1.0), dot(11.75, 7.25, 1.0)])
    add("emoji_events", ["M7.5,4.5H16.5V10A4.5,4.5 0 0 1 7.5,10Z", "M7.5,6.5H5.75A2.25,2.25 0 0 0 7.8,11.5",
                         "M16.5,6.5H18.25A2.25,2.25 0 0 1 16.2,11.5", line(12, 14.5, 12, 17.75), line(8.5, 19.5, 15.5, 19.5)])
    add("celebration", [poly([(4, 20), (9, 8.5), (15.5, 15)], SM, closed=True), line(13, 4, 13.75, 6.5), line(17.5, 6.5, 20, 5.75),
                        "M15,9.5C16.25,8.25 17.75,8.75 18.5,10"], [dot(19.25, 13.75, 1.0), dot(10.5, 4.75, 1.0)])
    add("cake", [rrect(4.75, 11.5, 14.5, 8.75, MD), line(12, 8.75, 12, 11.5),
                 "M4.75,15.25C6.5,16.75 8.25,16.75 10,15.25S13.5,13.75 15.25,15.25S18.25,16.5 19.25,15.6"],
        ["M12,3.75C13.3,5.2 13.6,6.5 12,7.75C10.4,6.5 10.7,5.2 12,3.75Z"])
    add("school", [poly([(12, 5), (20.25, 9.5), (12, 14), (3.75, 9.5)], SM, closed=True),
                   "M6.75,11.25V15.25C8.5,17.5 15.5,17.5 17.25,15.25V11.25", line(20.25, 9.5, 20.25, 14)])
    add("work", [rrect(3.75, 7.5, 16.5, 12, MD), poly([(9, 7.5), (9, 5), (15, 5), (15, 7.5)], SM), line(3.75, 12.75, 20.25, 12.75)])
    add("store", [poly([(5, 4.5), (19, 4.5), (20.25, 9.5), (3.75, 9.5)], SM, closed=True),
                  poly([(5.5, 9.5), (5.5, 19.75), (18.5, 19.75), (18.5, 9.5)], MD), poly([(10, 19.75), (10, 15), (14, 15), (14, 19.75)], SM)])
    add("shopping_cart", [poly([(3.5, 4.5), (5.75, 4.5), (8.25, 15.5), (17.5, 15.5), (19.75, 7.5), (6.6, 7.5)], SM),
                          circle(9, 19, 1.5), circle(16.5, 19, 1.5)])
    add("payments", [rrect(5.5, 8, 15, 10, MD), circle(13, 13, 2.25), poly([(3, 15), (3, 5.5), (16.5, 5.5)], MD)])
    add("savings", [ellipse(11.5, 13, 7, 5.25), rrect(18.5, 11.25, 2, 3.5, 0.8), line(9, 17.85, 9, 20.25), line(14, 17.85, 14, 20.25),
                    line(10, 9.5, 13, 9.5)], [dot(15, 12, 0.9)])
    add("account_balance", [poly([(3.75, 9), (12, 4.25), (20.25, 9)], SM, closed=True), line(7, 11.5, 7, 16.75), line(12, 11.5, 12, 16.75),
                            line(17, 11.5, 17, 16.75), line(4, 19.75, 20, 19.75)])
    add("home", [poly([(4.25, 11), (12, 4.25), (19.75, 11), (19.75, 19.75), (4.25, 19.75)], [SM, SM, SM, MD, MD], closed=True),
                 poly([(10, 19.75), (10, 14.5), (14, 14.5), (14, 19.75)], SM)])

    # --- security
    add("shield", [SHIELD])
    add("security", [SHIELD, line(12, 4.25, 12, 19.75)])
    add("verified_user", [SHIELD, check(12, 12)])
    add("admin_panel_settings", [SHIELD, circle(12, 10, 2), "M8.75,15.75Q12,12.75 15.25,15.75"])
    add("encrypted", [SHIELD, circle(12, 10.5, 1.75), line(12, 12.25, 12, 15)])
    add("lock", [rrect(5.5, 10.5, 13, 9.5, MD), "M8.5,10.5V8A3.5,3.5 0 0 1 15.5,8V10.5"], [dot(12, 15.25)])
    add("lock_open", [rrect(5.5, 10.5, 13, 9.5, MD), "M8.5,10.5V8A3.5,3.5 0 0 1 15.5,8"], [dot(12, 15.25)])
    add("key", [circle(8, 12, 3.75), line(11.75, 12, 20, 12), line(17.5, 12, 17.5, 15), line(14.75, 12, 14.75, 14.25)])
    add("vpn_key", [circle(7.5, 12, 3.5), line(11, 12, 20, 12), line(17.75, 12, 17.75, 15), line(15, 12, 15, 14.25)], [dot(7.5, 12, 1.1)])
    add("fingerprint", [arc(12, 13, 8, 200, 140), arc(12, 13, 5.25, 190, 210), arc(12, 13, 2.5, 180, 240), line(12, 13, 12, 17.5)])

    # --- media and creative
    add("palette", ["M12,3.75A8.25,8.25 0 0 0 12,20.25C13.25,20.25 14,19.5 14,18.5C14,17 13,16.75 13,15.5C13,14.5 13.75,14 14.75,14"
                    "H16.5A3.75,3.75 0 0 0 20.25,10.25C20.25,6.5 16.5,3.75 12,3.75Z"],
        [dot(7.75, 11.25), dot(9.5, 7.75), dot(13.75, 7.1), dot(16.75, 10.25)])
    add("brush", ["M9,15C6.5,15 5,16.75 5,19.25C7.5,19.25 9.25,18 9.25,15.25", line(10.25, 13.75, 19.25, 4.75)])
    add("format_paint", [rrect(4.5, 4, 13, 5.5, MD), poly([(17.5, 6.75), (19.5, 6.75), (19.5, 11.5), (12, 11.5), (12, 14)], SM),
                         rrect(10.75, 14, 2.5, 6.25, SM)])
    add("design_services", [circle(12, 5.5, 1.75), line(11.2, 7.05, 6.5, 19.5), line(12.8, 7.05, 17.5, 19.5), "M7.9,15.5Q12,17.5 16.1,15.5"])
    add("movie", [rrect(3.75, 5, 16.5, 14.5, MD), line(3.75, 9.5, 20.25, 9.5), line(8, 5, 9.5, 9.5), line(12.5, 5, 14, 9.5),
                  line(17, 5, 18.5, 9.5)])
    add("music_note", [line(15, 4.5, 15, 16.5), circle(12, 16.5, 3), "M15,4.5C17,5.5 18.5,6.5 18.5,8.5"])
    add("piano", [rrect(3.75, 4.5, 16.5, 15, MD), line(8.25, 4.5, 8.25, 19.5), line(12, 4.5, 12, 19.5), line(15.75, 4.5, 15.75, 19.5)],
        [rrect(9.1, 4.5, 2.05, 7.5, 0.6), rrect(12.85, 4.5, 2.05, 7.5, 0.6)])
    add("sports_esports", ["M7.5,7.5H16.5C19,7.5 20.5,10 20.75,13C21,16 19.5,18 18,18C16.5,18 15.75,16.5 14.75,15.5H9.25"
                           "C8.25,16.5 7.5,18 6,18C4.5,18 3,16 3.25,13C3.5,10 5,7.5 7.5,7.5Z",
                           line(8, 11, 8, 14), line(6.5, 12.5, 9.5, 12.5)], [dot(15.5, 11.5, 1.0), dot(17.25, 13.5, 1.0)])
    add("sports_soccer", [circle(12, 12, 8.75), poly(regular(5, 12, 12, 3, -90), SM, closed=True)]
        + [line(*on_circle(12, 12, 3, a), *on_circle(12, 12, 8.75, a)) for a in (-90, -18, 54, 126, 198)])
    add("fitness_center", [line(7.5, 12, 16.5, 12), rrect(4.5, 8, 3, 8, SM), rrect(16.5, 8, 3, 8, SM), line(3, 10.25, 3, 13.75),
                           line(21, 10.25, 21, 13.75)])
    add("lightbulb", ["M9,16C9,14 6.25,12.5 6.25,9.25A5.75,5.75 0 0 1 17.75,9.25C17.75,12.5 15,14 15,16Z",
                      line(9.5, 18.5, 14.5, 18.5), line(10.75, 20.5, 13.25, 20.5)])
    add("rocket_launch", ["M12,3.5C15,5.5 16,8.5 16,12V16H8V12C8,8.5 9,5.5 12,3.5Z",
                          poly([(8, 12.5), (5.5, 15.25), (5.5, 18), (8, 16)], SM), poly([(16, 12.5), (18.5, 15.25), (18.5, 18), (16, 16)], SM),
                          circle(12, 9.5, 1.75), line(12, 18.25, 12, 20.5)])
    add("smart_toy", [rrect(5, 8, 14, 11, LG), line(12, 8, 12, 4.75), line(3.75, 12, 3.75, 15), line(20.25, 12, 20.25, 15)],
        [dot(12, 4.25, 1.0), dot(9.25, 13.25), dot(14.75, 13.25)])
    add("experiment", [line(8.5, 4.5, 15.5, 4.5), poly([(10, 4.5), (10, 19.5), (14, 19.5), (14, 4.5)], MD), line(10, 13, 14, 13)])
    add("biotech", ["M8,4C8,8 16,8 16,12S8,16 8,20", "M16,4C16,8 8,8 8,12S16,16 16,20",
                    line(9.25, 6.375, 14.75, 6.375), line(9.25, 17.625, 14.75, 17.625)])
    add("local_cafe", ["M4.75,8H16V14A4,4 0 0 1 12,18H8.75A4,4 0 0 1 4.75,14Z", "M16,9.5H17.25A2.25,2.25 0 0 1 17.25,14H16",
                       line(4, 20.25, 17, 20.25)])
    add("restaurant", [line(6, 3.75, 6, 9), line(10, 3.75, 10, 9), line(8, 3.75, 8, 20.25), "M6,9A2,2 0 0 0 10,9",
                       "M17,20.25V3.75C15,4.75 14.25,7.5 14.25,11H17"])
    add("local_fire_department", ["M12,20A6,6 0 0 1 6,14C6,10 9.5,8.5 9.5,4.5C12.5,6 14,8.5 14,11C15,10.5 15.5,9.5 15.5,8.5"
                                  "C17,10 18,12 18,14A6,6 0 0 1 12,20Z"])

    # --- nature and weather
    add("sunny", [circle(12, 12, 4)] + [line(*on_circle(12, 12, 6.5, a), *on_circle(12, 12, 8.5, a)) for a in range(0, 360, 45)])
    add("dark_mode", ["M19.5,14.5A8,8 0 1 1 9.5,4.5A6.25,6.25 0 0 0 19.5,14.5Z"])
    add("rainy", [cloud(0, -3.5), line(8, 17.75, 7, 20.25), line(12, 17.75, 11, 20.25), line(16, 17.75, 15, 20.25)])
    add("thunderstorm", [cloud(0, -3.5), poly([(13, 14.25), (10, 18), (13.5, 18), (11, 21.25)], SM)])
    add("water_drop", ["M12,3.75C14.5,7 18,10.5 18,14.25A6,6 0 0 1 6,14.25C6,10.5 9.5,7 12,3.75Z"])
    add("waves", ["M3.75,8C5.25,6.5 6.75,6.5 8.25,8S11.25,9.5 12.75,8S15.75,6.5 17.25,8S20,9 20.25,8.75",
                  "M3.75,12C5.25,10.5 6.75,10.5 8.25,12S11.25,13.5 12.75,12S15.75,10.5 17.25,12S20,13 20.25,12.75",
                  "M3.75,16C5.25,14.5 6.75,14.5 8.25,16S11.25,17.5 12.75,16S15.75,14.5 17.25,16S20,17 20.25,16.75"])
    add("eco", ["M5,19C5,10 10,5 19,5C19,14 14,19 5,19Z", line(5, 19, 13, 11)])
    add("park", [poly([(12, 3.5), (16.75, 10), (14.75, 10), (18.75, 16), (5.25, 16), (9.25, 10), (7.25, 10)], SM, closed=True),
                 line(12, 16, 12, 20.25)])
    add("forest", [poly([(8, 4), (11.5, 9), (10, 9), (13, 14), (3, 14), (6, 9), (4.5, 9)], SM, closed=True), line(8, 14, 8, 19.5),
                   poly([(16.5, 7), (19.5, 11.25), (18.25, 11.25), (21, 15.5), (12, 15.5), (14.75, 11.25), (13.5, 11.25)], SM, closed=True),
                   line(16.5, 15.5, 16.5, 19.5)])
    add("landscape", [poly([(3, 19), (9, 9.5), (13, 15.5), (15.5, 12), (21, 19)], [SM, MD, SM, MD, SM], closed=True)])
    add("pets", ["M8,17.5C8,14.5 10,12.75 12,12.75C14,12.75 16,14.5 16,17.5A2,2 0 0 1 14,19.5H10A2,2 0 0 1 8,17.5Z",
                 ellipse(6, 11, 1.75, 2.25), ellipse(9.5, 6.75, 1.75, 2.25), ellipse(14.5, 6.75, 1.75, 2.25), ellipse(18, 11, 1.75, 2.25)])

    # --- runtime marks
    a_strokes, a_dots = android()
    add("runtime_native", a_strokes, a_dots)
    p_strokes, p_dots = penguin()
    add("runtime_rootless_group", p_strokes, p_dots)
    add("runtime_debian", spiral())
    add("runtime_ubuntu", ubuntu())
    add("runtime_arch", arch())
    return icons
