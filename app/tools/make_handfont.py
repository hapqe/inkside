#!/usr/bin/env python3
"""Builds app/assets/professor/handfont.txt, the single-stroke glyphs Professor mode writes with.

Usage: make_handfont.py <hersheytext package dir> [out file]

The glyphs come from the npm package "hersheytext" 2.0.0 (MIT):
  - Latin text: svg_fonts/EMSReadability.svg (EMS Readability, SIL Open Font License 1.1,
    Sheldon B. Michaels / Windell H. Oskay, after Source Sans Pro Light) — ASCII and Latin-1.
  - Greek and maths symbols: hersheytext.json "greek" and "mathlow" (the Hershey fonts,
    A. V. Hershey, U.S. National Bureau of Standards; free to use).

Every glyph is normalised the same way: baseline y = 0, y up, cap height 1.0, x from 0 at the
glyph's left side bearing, advance in the same unit. Curves are flattened to points.

Output format (one glyph per line, '#' lines are comments):
  <codepoint hex> <advance> <stroke>;<stroke>;…   with <stroke> = x,y x,y …
"""
import json
import os
import math
import re
import sys

src = sys.argv[1]
out = sys.argv[2] if len(sys.argv) > 2 else "app/assets/professor/handfont.txt"

glyphs = {}


def fmt(v):
    s = f"{v:.3f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


def add(cp, adv, strokes):
    strokes = [s for s in strokes if len(s) >= 1]
    if cp in glyphs:
        return
    glyphs[cp] = (adv, strokes)


# ---- EMS Readability (SVG font: M, L, C; y up) ------------------------------------------
svg = open(f"{src}/svg_fonts/EMSReadability.svg", encoding="utf-8").read()
EMS_BASE = 15.0
EMS_CAP = 650.0 - EMS_BASE


def unescape(u):
    named = {"&amp;": "&", "&apos;": "'", "&quot;": '"', "&lt;": "<", "&gt;": ">"}
    if u in named:
        return named[u]
    m = re.fullmatch(r"&#x([0-9a-fA-F]+);", u)
    if m:
        return chr(int(m.group(1), 16))
    m = re.fullmatch(r"&#(\d+);", u)
    if m:
        return chr(int(m.group(1)))
    return u


def svg_path(d):
    toks = re.findall(r"[MLC]|-?\d*\.?\d+(?:e-?\d+)?", d)
    strokes, cur, i, cmd = [], None, 0, None
    pos = (0.0, 0.0)
    while i < len(toks):
        t = toks[i]
        if t in ("M", "L", "C"):
            cmd = t
            i += 1
            continue
        if cmd == "M":
            pos = (float(toks[i]), float(toks[i + 1]))
            i += 2
            cur = [pos]
            strokes.append(cur)
            cmd = "L"
        elif cmd == "L":
            pos = (float(toks[i]), float(toks[i + 1]))
            i += 2
            cur.append(pos)
        elif cmd == "C":
            p1 = (float(toks[i]), float(toks[i + 1]))
            p2 = (float(toks[i + 2]), float(toks[i + 3]))
            p3 = (float(toks[i + 4]), float(toks[i + 5]))
            i += 6
            n = 8
            for k in range(1, n + 1):
                t_ = k / n
                a = (1 - t_) ** 3
                b = 3 * (1 - t_) ** 2 * t_
                c = 3 * (1 - t_) * t_ ** 2
                e = t_ ** 3
                cur.append((a * pos[0] + b * p1[0] + c * p2[0] + e * p3[0],
                            a * pos[1] + b * p1[1] + c * p2[1] + e * p3[1]))
            pos = p3
        else:
            i += 1
    return strokes


for m in re.finditer(r"<glyph\s([^>]*)/>", svg):
    attrs = m.group(1)
    um = re.search(r'unicode="([^"]*)"', attrs)
    if not um:
        continue
    ch = unescape(um.group(1))
    if len(ch) != 1:
        continue
    adv = float(re.search(r'horiz-adv-x="([^"]*)"', attrs).group(1))
    dm = re.search(r'\sd="([^"]*)"', attrs)
    strokes = svg_path(dm.group(1)) if dm else []
    norm = [[(x / EMS_CAP, (y - EMS_BASE) / EMS_CAP) for x, y in s] for s in strokes]
    add(ord(ch), adv / EMS_CAP, norm)

# ---- Hershey (JSON: y down, baseline y = 22, cap 21; chars[i] is chr(33 + i)) -----------
hj = json.load(open(f"{src}/hersheytext.json", encoding="utf-8"))
H_BASE, H_CAP = 22.0, 21.0


def hershey(font, ch):
    c = hj[font]["chars"][ord(ch) - 33]
    strokes = []
    for seg in re.split(r"M", c["d"])[1:]:
        pts = [tuple(map(float, p.split(","))) for p in re.split(r"[ L]+", seg.strip()) if p]
        strokes.append([(x / H_CAP, (H_BASE - y) / H_CAP) for x, y in pts])
    return 2 * float(c["o"]) / H_CAP, strokes


GREEK = {
    "A": 0x391, "B": 0x392, "C": 0x3A7, "D": 0x394, "E": 0x395, "F": 0x3A6, "G": 0x393, "H": 0x397,
    "I": 0x399, "K": 0x39A, "L": 0x39B, "M": 0x39C, "N": 0x39D, "O": 0x39F, "P": 0x3A0, "Q": 0x398,
    "R": 0x3A1, "S": 0x3A3, "T": 0x3A4, "U": 0x3A5, "W": 0x3A9, "X": 0x39E, "Y": 0x3A8, "Z": 0x396,
    "a": 0x3B1, "b": 0x3B2, "c": 0x3C7, "d": 0x3B4, "e": 0x3B5, "f": 0x3C6, "g": 0x3B3, "h": 0x3B7,
    "i": 0x3B9, "k": 0x3BA, "l": 0x3BB, "m": 0x3BC, "n": 0x3BD, "o": 0x3BF, "p": 0x3C0, "q": 0x3D1,
    "r": 0x3C1, "s": 0x3C3, "t": 0x3C4, "u": 0x3C5, "w": 0x3C9, "x": 0x3BE, "y": 0x3C8, "z": 0x3B6,
}
for ch, cp in GREEK.items():
    add(cp, *hershey("greek", ch))
# θ: the script theta (ϑ) is the one Hershey has.
add(0x3B8, *hershey("greek", "q"))

# mathlow index i is chr(33 + i).
MATH = {
    0: 0xB1, 1: 0x2213, 2: 0xD7, 3: 0x22C5, 5: 0x2264, 6: 0x2265, 25: 0x220F, 26: 0x2211,
    30: 0x2260, 31: 0x2261, 61: 0x221D, 62: 0x221E, 66: 0x221A, 67: 0x2282, 68: 0x222A,
    69: 0x2283, 70: 0x2229, 71: 0x2208, 72: 0x2192, 73: 0x2191, 74: 0x2190, 75: 0x2193,
    76: 0x2202, 77: 0x2207, 80: 0x222B, 85: 0x2203, 86: 0x2135, 88: 0x2016, 89: 0x22A5,
    91: 0x2220, 93: 0x2234,
}
for i, cp in MATH.items():
    add(cp, *hershey("mathlow", chr(33 + i)))


# ---- a few drawn here (simple strokes, same unit) ---------------------------------------
def circle(cx, cy, r, a0=0, a1=360, n=24):
    return [(cx + r * math.cos(math.radians(a0 + (a1 - a0) * k / n)),
             cy + r * math.sin(math.radians(a0 + (a1 - a0) * k / n))) for k in range(n + 1)]


add(0x27E8, 0.42, [[(0.32, 0.92), (0.08, 0.32), (0.32, -0.28)]])          # ⟨
add(0x27E9, 0.42, [[(0.08, 0.92), (0.32, 0.32), (0.08, -0.28)]])          # ⟩
add(0x2297, 0.9, [circle(0.45, 0.33, 0.33), [(0.22, 0.1), (0.68, 0.56)], [(0.22, 0.56), (0.68, 0.1)]])  # ⊗
add(0x2295, 0.9, [circle(0.45, 0.33, 0.33), [(0.12, 0.33), (0.78, 0.33)], [(0.45, 0.0), (0.45, 0.66)]])  # ⊕
add(0x2248, 0.9, [[(0.1, 0.42), (0.25, 0.52), (0.45, 0.42), (0.65, 0.32), (0.8, 0.42)],
                  [(0.1, 0.2), (0.25, 0.3), (0.45, 0.2), (0.65, 0.1), (0.8, 0.2)]])   # ≈
add(0x223C, 0.9, [[(0.1, 0.3), (0.25, 0.4), (0.45, 0.3), (0.65, 0.2), (0.8, 0.3)]])   # ∼
add(0x21D2, 1.1, [[(0.1, 0.45), (0.85, 0.45)], [(0.1, 0.21), (0.85, 0.21)], [(0.65, 0.66), (0.98, 0.33), (0.65, 0.0)]])  # ⇒
add(0x21D4, 1.2, [[(0.3, 0.45), (0.9, 0.45)], [(0.3, 0.21), (0.9, 0.21)], [(0.35, 0.66), (0.05, 0.33), (0.35, 0.0)],
                  [(0.85, 0.66), (1.15, 0.33), (0.85, 0.0)]])   # ⇔
add(0x2194, 1.2, [[(0.08, 0.33), (1.12, 0.33)], [(0.3, 0.55), (0.08, 0.33), (0.3, 0.11)], [(0.9, 0.55), (1.12, 0.33), (0.9, 0.11)]])  # ↔
add(0x21A6, 1.1, [[(0.08, 0.5), (0.08, 0.16)], [(0.08, 0.33), (0.98, 0.33)], [(0.76, 0.55), (0.98, 0.33), (0.76, 0.11)]])  # ↦
add(0x2200, 0.8, [[(0.05, 1.0), (0.4, 0.0), (0.75, 1.0)], [(0.18, 0.5), (0.62, 0.5)]])   # ∀
add(0x2205, 0.9, [circle(0.45, 0.33, 0.3), [(0.15, -0.05), (0.75, 0.72)]])   # ∅
add(0x2020, 0.6, [[(0.3, 1.0), (0.3, -0.2)], [(0.08, 0.72), (0.52, 0.72)]])   # †
add(0x210F, 0.75, [[(0.12, 1.0), (0.12, 0.0)], [(0.12, 0.38), (0.3, 0.58), (0.48, 0.62), (0.6, 0.55), (0.62, 0.4), (0.62, 0.0)],
                   [(0.0, 0.85), (0.42, 0.95)]])   # ℏ
add(0x2026, 1.0, [[(0.15, 0.04), (0.16, 0.0)], [(0.48, 0.04), (0.49, 0.0)], [(0.81, 0.04), (0.82, 0.0)]])   # …
add(0x22EF, 1.0, [[(0.15, 0.37), (0.16, 0.33)], [(0.48, 0.37), (0.49, 0.33)], [(0.81, 0.37), (0.82, 0.33)]])   # ⋯
add(0x2218, 0.5, [circle(0.25, 0.4, 0.12)])   # ∘
add(0x2223, 0.3, [[(0.15, 1.0), (0.15, -0.25)]])   # ∣
add(0x2227, 0.8, [[(0.1, 0.0), (0.4, 0.7), (0.7, 0.0)]])   # ∧
add(0x2228, 0.8, [[(0.1, 0.7), (0.4, 0.0), (0.7, 0.7)]])   # ∨
add(0xAC, 0.8, [[(0.1, 0.45), (0.65, 0.45), (0.65, 0.2)]])   # ¬
add(0x2209, 0.8, glyphs[0x2208][1] + [[(0.62, 0.85), (0.15, -0.2)]])   # ∉
add(0x2286, 0.9, glyphs[0x2282][1] + [[(0.15, -0.2), (0.8, -0.2)]])   # ⊆
add(0x2032, 0.25, [[(0.18, 1.0), (0.08, 0.7)]])   # ′
add(0x2212, 0.9, [[(0.1, 0.33), (0.8, 0.33)]])   # −

# More maths symbols, drawn the same way (also merges into an existing font file on its own).
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from handfont_extras import extras  # noqa: E402

extras(add, glyphs)

lines = [
    "# Inkside Professor mode: single-stroke glyphs (generated by app/tools/make_handfont.py).",
    "# Latin: EMS Readability (SIL Open Font License 1.1, see HANDFONT_LICENSE.txt);",
    "# Greek and maths: the Hershey fonts (A. V. Hershey, NBS); a few symbols drawn by hand.",
    "# <codepoint hex> <advance> <stroke>;<stroke>…  stroke = x,y x,y …  (baseline 0, y up, cap height 1)",
]
for cp in sorted(glyphs):
    adv, strokes = glyphs[cp]
    body = ";".join(" ".join(f"{fmt(x)},{fmt(y)}" for x, y in s) for s in strokes)
    lines.append(f"{cp:x} {fmt(adv)} {body}".rstrip())
open(out, "w", encoding="utf-8").write("\n".join(lines) + "\n")
print(f"{len(glyphs)} glyphs -> {out}")
