#!/usr/bin/env python3
"""Generate Ajiu Workbench launcher icon resources from the 终端星光 design.

Outputs:
  app/src/main/res/drawable/ic_launcher_foreground.xml
  app/src/main/res/drawable/ic_launcher_monochrome.xml
  app/src/main/res/drawable/ic_launcher_background.xml
  app/src/main/res/mipmap-*/ic_launcher(.png|_round.png|_foreground.png)
"""
import math
import os
import struct
import zlib

ROOT = os.path.dirname(os.path.abspath(__file__))
RES = os.path.normpath(os.path.join(ROOT, "..", "app", "src", "main", "res"))

# Design geometry in the 1024 coordinate space.
TERM = (252, 286, 520, 396, 70)  # x, y, w, h, r
TERM_STROKE = 26
CHEV = [(392, 418), (488, 484), (392, 550)]
CHEV_STROKE = 46
CURSOR = (540, 484, 140, 46, 23)
GOLD = (760, 262, 102)
TEAL = (252, 796, 48)
BLUE = (812, 738, 32)

# Design-space gradient spans (objectBoundingBox in the source SVG).
TERM_GRAD_D = ((252, 286), (772, 682))
CHEV_GRAD_D = ((392, 418), (488, 550))
GOLD_GRAD_D = ((658, 160), (862, 364))

SAFE_R = 32.95  # dp, inside the 66dp adaptive-icon safe circle
MAX_R = 430.59  # farthest foreground point from (512, 512)
S = SAFE_R / MAX_R


def fnum(v):
    s = f"{v:.3f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def tf(x, y):
    return 54 + (x - 512) * S, 54 + (y - 512) * S


def rr_path(x, y, w, h, r):
    x0, y0 = tf(x, y)
    x1, y1 = tf(x + w, y + h)
    rr = r * S
    return (
        f"M{fnum(x0 + rr)},{fnum(y0)} "
        f"L{fnum(x1 - rr)},{fnum(y0)} "
        f"A{fnum(rr)},{fnum(rr)} 0 0 1 {fnum(x1)},{fnum(y0 + rr)} "
        f"L{fnum(x1)},{fnum(y1 - rr)} "
        f"A{fnum(rr)},{fnum(rr)} 0 0 1 {fnum(x1 - rr)},{fnum(y1)} "
        f"L{fnum(x0 + rr)},{fnum(y1)} "
        f"A{fnum(rr)},{fnum(rr)} 0 0 1 {fnum(x0)},{fnum(y1 - rr)} "
        f"L{fnum(x0)},{fnum(y0 + rr)} "
        f"A{fnum(rr)},{fnum(rr)} 0 0 1 {fnum(x0 + rr)},{fnum(y0)} Z"
    )


def poly_path(points):
    return " ".join(
        f"{'M' if i == 0 else 'L'}{fnum(tf(*p)[0])},{fnum(tf(*p)[1])}"
        for i, p in enumerate(points)
    )


def sparkle_path(cx, cy, r):
    tips = [(cx, cy - r), (cx + r, cy), (cx, cy + r), (cx - r, cy)]
    c = tf(cx, cy)
    out = "M" + ",".join(fnum(v) for v in tf(*tips[0]))
    for tip in tips[1:] + tips[:1]:
        out += f" Q{fnum(c[0])},{fnum(c[1])} {fnum(tf(*tip)[0])},{fnum(tf(*tip)[1])}"
    return out + " Z"


def linear_gradient(start, end, stops):
    lines = [
        '            <gradient',
        '                android:type="linear"',
        f'                android:startX="{fnum(start[0])}"',
        f'                android:startY="{fnum(start[1])}"',
        f'                android:endX="{fnum(end[0])}"',
        f'                android:endY="{fnum(end[1])}">',
    ]
    for offset, color in stops:
        lines.append(f'                <item android:offset="{offset}" android:color="{color}" />')
    lines.append('            </gradient>')
    return "\n".join(lines)


CYAN_STOPS = [("0", "#ADFFDE"), ("0.55", "#2AEFD4"), ("1", "#21C5FF")]
GOLD_STOPS = [("0", "#FFE9BD"), ("1", "#FFBB5E")]

TERM_GRAD = (tf(*TERM[:2]), tf(TERM[0] + TERM[2], TERM[1] + TERM[3]))
CHEV_GRAD = (tf(*CHEV[0]), tf(*CHEV[2]))
GOLD_GRAD = (tf(GOLD[0] - GOLD[2], GOLD[1] - GOLD[2]), tf(GOLD[0] + GOLD[2], GOLD[1] + GOLD[2]))


def foreground_xml():
    term = rr_path(*TERM)
    chev = poly_path(CHEV)
    cursor = rr_path(*CURSOR)
    gold = sparkle_path(*GOLD)
    teal = sparkle_path(*TEAL)
    blue = sparkle_path(*BLUE)
    return f'''<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:pathData="{term}"
        android:fillColor="#EB0B2032"
        android:strokeWidth="{fnum(TERM_STROKE * S)}"
        android:strokeLineCap="round"
        android:strokeLineJoin="round">
        <aapt:attr name="android:strokeColor">
{linear_gradient(TERM_GRAD[0], TERM_GRAD[1], CYAN_STOPS)}
        </aapt:attr>
    </path>
    <path
        android:pathData="{chev}"
        android:strokeWidth="{fnum(CHEV_STROKE * S)}"
        android:strokeLineCap="round"
        android:strokeLineJoin="round">
        <aapt:attr name="android:strokeColor">
{linear_gradient(CHEV_GRAD[0], CHEV_GRAD[1], CYAN_STOPS)}
        </aapt:attr>
    </path>
    <path
        android:pathData="{cursor}"
        android:fillColor="#EAF9FF" />
    <path
        android:pathData="{gold}">
        <aapt:attr name="android:fillColor">
{linear_gradient(GOLD_GRAD[0], GOLD_GRAD[1], GOLD_STOPS)}
        </aapt:attr>
    </path>
    <path
        android:pathData="{teal}"
        android:fillColor="#71E5D6" />
    <path
        android:pathData="{blue}"
        android:fillColor="#8ACBFF" />
</vector>
'''


def monochrome_xml():
    term = rr_path(*TERM)
    chev = poly_path(CHEV)
    cursor = rr_path(*CURSOR)
    gold = sparkle_path(*GOLD)
    teal = sparkle_path(*TEAL)
    blue = sparkle_path(*BLUE)
    return f'''<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:pathData="{term}"
        android:strokeColor="#FFFFFF"
        android:strokeWidth="{fnum(TERM_STROKE * S)}"
        android:strokeLineCap="round"
        android:strokeLineJoin="round" />
    <path
        android:pathData="{chev}"
        android:strokeColor="#FFFFFF"
        android:strokeWidth="{fnum(CHEV_STROKE * S)}"
        android:strokeLineCap="round"
        android:strokeLineJoin="round" />
    <path
        android:pathData="{cursor}"
        android:fillColor="#FFFFFF" />
    <path
        android:pathData="{gold}"
        android:fillColor="#FFFFFF" />
    <path
        android:pathData="{teal}"
        android:fillColor="#FFFFFF" />
    <path
        android:pathData="{blue}"
        android:fillColor="#FFFFFF" />
</vector>
'''


def background_xml():
    # Background layer maps the 1024 design canvas onto the 108dp layer.
    k = 108 / 1024
    gcy, gr = 477.6 * k, 430 * k
    top = gcy - gr
    bottom = gcy + gr
    circle = (
        f"M54,{fnum(top)} "
        f"A{fnum(gr)},{fnum(gr)} 0 1 0 54,{fnum(bottom)} "
        f"A{fnum(gr)},{fnum(gr)} 0 1 0 54,{fnum(top)} Z"
    )
    return f'''<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path android:pathData="M0,0 L108,0 L108,108 L0,108 Z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="54"
                android:startY="0"
                android:endX="54"
                android:endY="108">
                <item android:offset="0" android:color="#173A55" />
                <item android:offset="1" android:color="#0A1927" />
            </gradient>
        </aapt:attr>
    </path>
    <path android:pathData="{circle}">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="radial"
                android:centerX="54"
                android:centerY="{fnum(gcy)}"
                android:gradientRadius="{fnum(gr)}">
                <item android:offset="0" android:color="#4D2AEFD4" />
                <item android:offset="1" android:color="#002AEFD4" />
            </gradient>
        </aapt:attr>
    </path>
</vector>
'''


# ---------------------------------------------------------------- rasterizer

def hexrgb(h):
    h = h.lstrip("#")
    return tuple(int(h[i:i + 2], 16) / 255 for i in (0, 2, 4))


def over(dst, color, alpha):
    r, g, b, a = dst
    if alpha <= 0:
        return dst
    oa = alpha + a * (1 - alpha)
    if oa <= 0:
        return (0.0, 0.0, 0.0, 0.0)
    k = a * (1 - alpha)
    return (
        (color[0] * alpha + r * k) / oa,
        (color[1] * alpha + g * k) / oa,
        (color[2] * alpha + b * k) / oa,
        oa,
    )


def mix(a, b, t):
    return tuple(x + (y - x) * t for x, y in zip(a, b))


def grad_stops(stops, t):
    t = 0.0 if t < 0 else 1.0 if t > 1 else t
    for i in range(len(stops) - 1):
        o0, c0 = stops[i]
        o1, c1 = stops[i + 1]
        if t <= o1:
            f = 0 if o1 == o0 else (t - o0) / (o1 - o0)
            return mix(c0, c1, f)
    return stops[-1][1]


BG_TOP = hexrgb("#173A55")
BG_BOTTOM = hexrgb("#0A1927")
GLOW = hexrgb("#2AEFD4")
TERM_FILL = hexrgb("#0B2032")
CYAN_F = [(0.0, hexrgb("#ADFFDE")), (0.55, hexrgb("#2AEFD4")), (1.0, hexrgb("#21C5FF"))]
GOLD_F = [(0.0, hexrgb("#FFE9BD")), (1.0, hexrgb("#FFBB5E"))]
CURSOR_C = hexrgb("#EAF9FF")
TEAL_C = hexrgb("#71E5D6")
BLUE_C = hexrgb("#8ACBFF")


def clamp01(v):
    return 0.0 if v < 0 else 1.0 if v > 1 else v


def sd_rr(px, py, cx, cy, hw, hh, r):
    qx = abs(px - cx) - hw + r
    qy = abs(py - cy) - hh + r
    return math.hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - r


def seg_dist(px, py, ax, ay, bx, by):
    vx, vy = bx - ax, by - ay
    wx, wy = px - ax, py - ay
    t = (wx * vx + wy * vy) / (vx * vx + vy * vy)
    t = 0.0 if t < 0 else 1.0 if t > 1 else t
    return math.hypot(px - ax - vx * t, py - ay - vy * t)


def render(size, mode):
    """mode: 'full' rounded square | 'round' circle | 'fg' transparent foreground."""
    if mode == "fg":
        pxsz = (108.0 / size) / S
        ox = oy = 512.0 - (size / 2.0) * pxsz
    else:
        pxsz = 1024.0 / size
        ox = oy = 0.0

    tx0, ty0, tw, th, tr = TERM
    tcx, tcy = tx0 + tw / 2.0, ty0 + th / 2.0
    ccx, ccy = CURSOR[0] + CURSOR[2] / 2.0, CURSOR[1] + CURSOR[3] / 2.0
    (tax, tay), (tbx, tby) = TERM_GRAD_D
    tden = (tbx - tax) ** 2 + (tby - tay) ** 2
    (cax, cay), (cbx, cby) = CHEV_GRAD_D
    cden = (cbx - cax) ** 2 + (cby - cay) ** 2
    (gax, gay), (gbx, gby) = GOLD_GRAD_D
    gden = (gbx - gax) ** 2 + (gby - gay) ** 2
    sparkles = ((GOLD[0], GOLD[1], GOLD[2], GOLD_F[0][1], GOLD_F),
                (TEAL[0], TEAL[1], TEAL[2], TEAL_C, None),
                (BLUE[0], BLUE[1], BLUE[2], BLUE_C, None))
    sub = (-0.375, -0.125, 0.125, 0.375)

    data = bytearray()
    for j in range(size):
        y = oy + (j + 0.5) * pxsz
        data.append(0)
        for i in range(size):
            x = ox + (i + 0.5) * pxsz
            col = (0.0, 0.0, 0.0, 0.0)
            mcov = 1.0

            if mode in ("full", "round"):
                t = clamp01(y / 1024.0)
                col = (BG_TOP[0] + (BG_BOTTOM[0] - BG_TOP[0]) * t,
                       BG_TOP[1] + (BG_BOTTOM[1] - BG_TOP[1]) * t,
                       BG_TOP[2] + (BG_BOTTOM[2] - BG_TOP[2]) * t, 1.0)
                gd = math.hypot(x - 512.0, y - 477.6)
                if gd < 430.0:
                    col = over(col, GLOW, 0.30 * (1 - gd / 430.0))
                if mode == "full":
                    sd = sd_rr(x, y, 512.0, 512.0, 512.0, 512.0, 230.0)
                else:
                    sd = math.hypot(x - 512.0, y - 512.0) - 512.0
                mcov = clamp01(0.5 - sd / pxsz)

            # terminal window: fill + gradient stroke
            sd = sd_rr(x, y, tcx, tcy, tw / 2.0, th / 2.0, tr)
            if sd < 14.0:
                cov = clamp01(0.5 - sd / pxsz)
                if cov > 0:
                    col = over(col, TERM_FILL, cov * 0.92)
                scov = clamp01(0.5 - (abs(sd) - 13.0) / pxsz)
                if scov > 0:
                    tt = ((x - tax) * (tbx - tax) + (y - tay) * (tby - tay)) / tden
                    col = over(col, grad_stops(CYAN_F, tt), scov)

            # chevron prompt
            d = min(seg_dist(x, y, *CHEV[0], *CHEV[1]), seg_dist(x, y, *CHEV[1], *CHEV[2]))
            if d < 24.0:
                cov = clamp01(0.5 - (d - 23.0) / pxsz)
                if cov > 0:
                    tt = ((x - cax) * (cbx - cax) + (y - cay) * (cby - cay)) / cden
                    col = over(col, grad_stops(CYAN_F, tt), cov)

            # cursor bar
            sd = sd_rr(x, y, ccx, ccy, CURSOR[2] / 2.0, CURSOR[3] / 2.0, CURSOR[4])
            if sd < 0.5:
                col = over(col, CURSOR_C, clamp01(0.5 - sd / pxsz))

            # sparkles: sqrt(|dx|/r) + sqrt(|dy|/r) < 1 is the quadratic-star contour
            for (sx, sy, sr, flat, grad) in sparkles:
                if abs(x - sx) < sr + pxsz and abs(y - sy) < sr + pxsz:
                    hits = 0
                    for uy in sub:
                        yy = y + uy * pxsz
                        ay_ = abs(yy - sy) / sr
                        if ay_ >= 1.0:
                            continue
                        for ux in sub:
                            aa = abs(x + ux * pxsz - sx) / sr
                            if math.sqrt(aa) + math.sqrt(ay_) < 1.0:
                                hits += 1
                    if hits:
                        cov = hits / 16.0
                        if grad is not None:
                            tt = ((x - gax) * (gbx - gax) + (y - gay) * (gby - gay)) / gden
                            c = grad_stops(grad, tt)
                        else:
                            c = flat
                        col = over(col, c, cov)

            a = col[3] * mcov
            data.append(max(0, min(255, int(round(col[0] * 255)))))
            data.append(max(0, min(255, int(round(col[1] * 255)))))
            data.append(max(0, min(255, int(round(col[2] * 255)))))
            data.append(max(0, min(255, int(round(a * 255)))))
    return bytes(data)


def write_png(path, size, rows):
    def chunk(t, data):
        c = struct.pack(">I", len(data)) + t + data
        return c + struct.pack(">I", zlib.crc32(t + data) & 0xFFFFFFFF)

    raw = rows
    data = (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw, 9))
        + chunk(b"IEND", b"")
    )
    with open(path, "wb") as f:
        f.write(data)


DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}


def main():
    drawable = os.path.join(RES, "drawable")
    with open(os.path.join(drawable, "ic_launcher_foreground.xml"), "w") as f:
        f.write(foreground_xml())
    with open(os.path.join(drawable, "ic_launcher_monochrome.xml"), "w") as f:
        f.write(monochrome_xml())
    with open(os.path.join(drawable, "ic_launcher_background.xml"), "w") as f:
        f.write(background_xml())

    for name, mult in DENSITIES.items():
        folder = os.path.join(RES, "mipmap-" + name)
        os.makedirs(folder, exist_ok=True)
        for fname, base, mode in (
            ("ic_launcher.png", 48, "full"),
            ("ic_launcher_round.png", 48, "round"),
            ("ic_launcher_foreground.png", 108, "fg"),
        ):
            size = int(round(base * mult))
            write_png(os.path.join(folder, fname), size, render(size, mode))
            print("wrote", os.path.join("mipmap-" + name, fname), size)


if __name__ == "__main__":
    main()
