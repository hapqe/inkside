#!/usr/bin/env python3
"""More hand-drawn maths glyphs for Professor mode's handwriting (app/assets/professor/handfont.txt).

make_handfont.py calls extras() after its own glyphs. Run on its own, it adds the ones the
font file lacks to that file in place (no need for the Hershey / EMS sources):

    handfont_extras.py [app/assets/professor/handfont.txt]

Same units as make_handfont.py: baseline 0, y up, cap height 1, maths axis at about 0.33.
"""
import math
import sys


def circle(cx, cy, r, a0=0, a1=360, n=24):
    return [(cx + r * math.cos(math.radians(a0 + (a1 - a0) * k / n)),
             cy + r * math.sin(math.radians(a0 + (a1 - a0) * k / n))) for k in range(n + 1)]


def mirror(strokes, adv):
    return [[(adv - x, y) for x, y in s] for s in strokes]


def shift(strokes, dx=0.0, dy=0.0):
    return [[(x + dx, y + dy) for x, y in s] for s in strokes]


def extras(add, glyphs):
    """Adds the glyphs; {@code glyphs} maps code point → (advance, strokes) of what is there."""
    def strokes(cp):
        return [list(s) for s in glyphs[cp][1]]

    def adv(cp):
        return glyphs[cp][0]

    # Sets and order (from the Hershey ⊂ ⊃ the font has).
    sub, sup, under = strokes(0x2282), strokes(0x2283), [(0.19, -0.2), (0.952, -0.2)]
    add(0x2287, adv(0x2283), sup + [under])   # ⊇
    add(0x228A, adv(0x2282), sub + [under, [(0.62, -0.05), (0.5, -0.35)]])   # ⊊
    add(0x228B, adv(0x2283), sup + [under, [(0.62, -0.05), (0.5, -0.35)]])   # ⊋
    add(0x2284, adv(0x2282), sub + [[(0.8, 1.0), (0.35, -0.15)]])   # ⊄
    add(0x2285, adv(0x2283), sup + [[(0.8, 1.0), (0.35, -0.15)]])   # ⊅
    add(0x2288, adv(0x2282), sub + [under, [(0.8, 1.0), (0.3, -0.4)]])   # ⊈
    add(0x220B, adv(0x2208), mirror(strokes(0x2208), adv(0x2208)))   # ∋
    add(0x2204, adv(0x2203), strokes(0x2203) + [[(0.75, 1.12), (0.05, -0.12)]])   # ∄
    add(0x2216, 0.6, [[(0.1, 0.75), (0.5, -0.05)]])   # ∖
    prec = [[(0.78, 0.72), (0.7, 0.52), (0.55, 0.4), (0.3, 0.34), (0.1, 0.33), (0.3, 0.32), (0.55, 0.26),
             (0.7, 0.14), (0.78, -0.06)]]   # both arms bowed in to the tip, so it is not "<"
    add(0x227A, 0.85, prec)   # ≺
    add(0x227B, 0.85, mirror(prec, 0.85))   # ≻
    add(0x227C, 0.85, [[(0.75, 0.82), (0.45, 0.62), (0.1, 0.47), (0.45, 0.32), (0.75, 0.12)],
                       [(0.1, 0.2), (0.45, 0.02), (0.75, -0.18)]])   # ≼
    add(0x227D, 0.85, mirror([[(0.75, 0.82), (0.45, 0.62), (0.1, 0.47), (0.45, 0.32), (0.75, 0.12)],
                              [(0.1, 0.2), (0.45, 0.02), (0.75, -0.18)]], 0.85))   # ≽
    add(0x226A, 1.1, [[(0.55, 0.7), (0.08, 0.33), (0.55, -0.04)], [(1.0, 0.7), (0.53, 0.33), (1.0, -0.04)]])   # ≪
    add(0x226B, 1.1, [[(0.1, 0.7), (0.57, 0.33), (0.1, -0.04)], [(0.55, 0.7), (1.02, 0.33), (0.55, -0.04)]])   # ≫
    wave = [(0.1, 0.55), (0.25, 0.65), (0.45, 0.55), (0.65, 0.45), (0.8, 0.55)]
    add(0x2245, 0.9, [wave, [(0.1, 0.3), (0.8, 0.3)], [(0.1, 0.1), (0.8, 0.1)]])   # ≅
    add(0x2243, 0.9, [shift([wave], dy=-0.1)[0], [(0.1, 0.2), (0.8, 0.2)]])   # ≃
    add(0x2254, 0.95, [circle(0.12, 0.46, 0.025, n=8), circle(0.12, 0.2, 0.025, n=8),
                       [(0.3, 0.45), (0.88, 0.45)], [(0.3, 0.21), (0.88, 0.21)]])   # ≔
    add(0x225C, 0.9, [[(0.25, 0.62), (0.45, 0.95), (0.65, 0.62), (0.25, 0.62)],
                      [(0.1, 0.45), (0.8, 0.45)], [(0.1, 0.21), (0.8, 0.21)]])   # ≜
    add(0x2225, 0.5, [[(0.15, 1.0), (0.15, -0.25)], [(0.35, 1.0), (0.35, -0.25)]])   # ∥
    add(0x2224, 0.5, [[(0.25, 1.0), (0.25, -0.25)], [(0.05, 0.2), (0.45, 0.55)]])   # ∤
    add(0x2226, 0.6, [[(0.2, 1.0), (0.2, -0.25)], [(0.4, 1.0), (0.4, -0.25)], [(0.05, 0.2), (0.55, 0.55)]])   # ∦

    # Logic.
    add(0x22A2, 0.8, [[(0.12, 0.75), (0.12, -0.08)], [(0.12, 0.33), (0.7, 0.33)]])   # ⊢
    add(0x22A8, 0.8, [[(0.12, 0.75), (0.12, -0.08)], [(0.12, 0.45), (0.7, 0.45)], [(0.12, 0.21), (0.7, 0.21)]])   # ⊨
    add(0x22A4, 0.8, [[(0.1, 0.75), (0.7, 0.75)], [(0.4, 0.75), (0.4, 0.0)]])   # ⊤
    add(0x22BB, 0.8, [[(0.1, 0.75), (0.4, 0.08), (0.7, 0.75)], [(0.1, -0.08), (0.7, -0.08)]])   # ⊻
    add(0x2235, 0.75, [[(0.37, 0.05), (0.38, 0.0)], [(0.12, 0.6), (0.13, 0.55)], [(0.62, 0.6), (0.63, 0.55)]])   # ∵

    # Arrows.
    add(0x21D0, 1.1, mirror(strokes(0x21D2), 1.1))   # ⇐
    add(0x21D1, 0.7, [[(0.23, 0.0), (0.23, 0.8)], [(0.47, 0.0), (0.47, 0.8)], [(0.05, 0.62), (0.35, 1.0), (0.65, 0.62)]])   # ⇑
    add(0x21D3, 0.7, [[(0.23, 1.0), (0.23, 0.2)], [(0.47, 1.0), (0.47, 0.2)], [(0.05, 0.38), (0.35, 0.0), (0.65, 0.38)]])   # ⇓
    add(0x21AA, 1.2, [[(0.25, 0.55), (0.12, 0.5), (0.08, 0.42), (0.12, 0.35), (0.25, 0.33), (1.08, 0.33)],
                      [(0.86, 0.55), (1.08, 0.33), (0.86, 0.11)]])   # ↪
    add(0x21CC, 1.2, [[(0.1, 0.45), (1.1, 0.45), (0.85, 0.65)], [(1.1, 0.21), (0.1, 0.21), (0.35, 0.01)]])   # ⇌
    add(0x2197, 0.8, [[(0.1, 0.0), (0.7, 0.75)], [(0.35, 0.72), (0.7, 0.75), (0.68, 0.4)]])   # ↗
    add(0x2198, 0.8, [[(0.1, 0.75), (0.7, 0.0)], [(0.35, 0.03), (0.7, 0.0), (0.68, 0.35)]])   # ↘
    add(0x2195, 0.6, [[(0.3, 1.0), (0.3, -0.2)], [(0.1, 0.8), (0.3, 1.0), (0.5, 0.8)], [(0.1, 0.0), (0.3, -0.2), (0.5, 0.0)]])   # ↕
    add(0x21C0, 1.1, [[(0.08, 0.33), (0.98, 0.33), (0.72, 0.55)]])   # ⇀
    add(0x21DD, 1.2, [[(0.08, 0.33), (0.2, 0.43), (0.32, 0.33), (0.44, 0.23), (0.56, 0.33), (0.68, 0.43), (0.8, 0.33),
                       (1.08, 0.33)], [(0.86, 0.55), (1.08, 0.33), (0.86, 0.11)]])   # ⇝

    # Operators and shapes.
    add(0x2217, 0.6, [[(0.3, 0.6), (0.3, 0.1)], [(0.08, 0.47), (0.52, 0.23)], [(0.08, 0.23), (0.52, 0.47)]])   # ∗
    star = [(0.4 + 0.32 * math.sin(math.radians(144 * k)), 0.33 + 0.32 * math.cos(math.radians(144 * k))) for k in range(6)]
    add(0x22C6, 0.8, [star])   # ⋆
    add(0x2296, 0.9, [circle(0.45, 0.33, 0.33), [(0.12, 0.33), (0.78, 0.33)]])   # ⊖
    add(0x2299, 0.9, [circle(0.45, 0.33, 0.33), circle(0.45, 0.33, 0.04, n=8)])   # ⊙
    add(0x2298, 0.9, [circle(0.45, 0.33, 0.33), [(0.22, 0.1), (0.68, 0.56)]])   # ⊘
    add(0x25A1, 0.85, [[(0.12, 0.0), (0.12, 0.65), (0.72, 0.65), (0.72, 0.0), (0.12, 0.0)]])   # □
    add(0x220E, 0.85, [[(0.12, 0.0), (0.12, 0.65), (0.72, 0.65), (0.72, 0.0), (0.12, 0.0)],
                       [(0.12, 0.15), (0.27, 0.0)], [(0.12, 0.33), (0.45, 0.0)], [(0.12, 0.5), (0.62, 0.0)],
                       [(0.2, 0.65), (0.72, 0.13)], [(0.38, 0.65), (0.72, 0.3)], [(0.55, 0.65), (0.72, 0.48)]])   # ∎
    add(0x25B3, 0.9, [[(0.1, 0.0), (0.45, 0.7), (0.8, 0.0), (0.1, 0.0)]])   # △
    add(0x25CB, 0.85, [circle(0.42, 0.33, 0.3)])   # ○
    add(0x22EE, 0.4, [[(0.2, 0.85), (0.2, 0.8)], [(0.2, 0.47), (0.2, 0.42)], [(0.2, 0.09), (0.2, 0.04)]])   # ⋮
    add(0x22F1, 1.0, [[(0.15, 0.85), (0.16, 0.8)], [(0.48, 0.47), (0.49, 0.42)], [(0.81, 0.09), (0.82, 0.04)]])   # ⋱
    add(0x2021, 0.6, [[(0.3, 1.0), (0.3, -0.2)], [(0.08, 0.75), (0.52, 0.75)], [(0.08, 0.2), (0.52, 0.2)]])   # ‡
    add(0x2113, 0.55, [[(0.12, 0.15), (0.3, 0.45), (0.42, 0.75), (0.42, 0.95), (0.33, 1.0), (0.25, 0.9), (0.2, 0.6),
                        (0.2, 0.2), (0.27, 0.03), (0.4, 0.0), (0.5, 0.08)]])   # ℓ
    add(0x2713, 0.85, [[(0.08, 0.38), (0.3, 0.05), (0.78, 0.85)]])   # ✓
    add(0x2717, 0.8, [[(0.1, 0.75), (0.7, 0.0)], [(0.7, 0.75), (0.1, 0.0)]])   # ✗
    add(0x2300, 0.9, [circle(0.45, 0.33, 0.3), [(0.15, -0.05), (0.75, 0.72)]])   # ⌀
    add(0x25E6, 0.5, [circle(0.25, 0.4, 0.12)])   # ◦
    add(0x2219, 0.5, [circle(0.25, 0.33, 0.06, n=10), circle(0.25, 0.33, 0.03, n=8)])   # ∙
    add(0x2210, adv(0x220F), [[(x, 0.857 - y) for x, y in s] for s in strokes(0x220F)])   # ∐
    add(0x2293, 0.8, [[(0.1, 0.0), (0.1, 0.7), (0.7, 0.7), (0.7, 0.0)]])   # ⊓
    add(0x2294, 0.8, [[(0.1, 0.7), (0.1, 0.0), (0.7, 0.0), (0.7, 0.7)]])   # ⊔


def parse(path):
    glyphs, order = {}, []
    for line in open(path, encoding="utf-8"):
        line = line.rstrip("\n")
        if not line or line.startswith("#"):
            continue
        head = line.split(" ", 2)
        cp, a = int(head[0], 16), float(head[1])
        strokes = []
        if len(head) > 2 and head[2].strip():
            for part in head[2].split(";"):
                strokes.append([tuple(map(float, p.split(","))) for p in part.strip().split(" ")])
        glyphs[cp] = (a, strokes)
    return glyphs


def fmt(v):
    s = f"{v:.3f}".rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s


if __name__ == "__main__":
    path = sys.argv[1] if len(sys.argv) > 1 else "app/assets/professor/handfont.txt"
    text = open(path, encoding="utf-8").read().splitlines()
    glyphs = parse(path)
    new = {}

    def add(cp, a, strokes):
        strokes = [s for s in strokes if len(s) >= 1]
        if cp in glyphs or cp in new:
            return
        new[cp] = (a, strokes)

    extras(add, glyphs)
    header = [l for l in text if l.startswith("#")]
    body = {int(l.split(" ", 1)[0], 16): l for l in text if l and not l.startswith("#")}
    for cp, (a, strokes) in new.items():
        b = ";".join(" ".join(f"{fmt(x)},{fmt(y)}" for x, y in s) for s in strokes)
        body[cp] = f"{cp:x} {fmt(a)} {b}".rstrip()
    open(path, "w", encoding="utf-8").write("\n".join(header + [body[cp] for cp in sorted(body)]) + "\n")
    print(f"{len(new)} glyphs added -> {path}")
