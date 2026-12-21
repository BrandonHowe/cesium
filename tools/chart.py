"""Regenerate docs/images/benchmark.svg from the plain Forge results in BENCHMARKS.md: python3 tools/chart.py docs/images"""
import sys

rows = [  # label, detail, Forge FPS, Forge + Cesium FPS (benchmarks/forge.csv)
    ("Singleplayer world", "", 338.6, 1365.1),
    ("Hypixel Bedwars lobby", "", 167.6, 619.5),
    ("Hypixel Bedwars match", "", 246.4, 1338.2),
]
TEXT, SUB, GRID, AXIS, S1, S2 = "#191919", "#666666", "#e8e8e8", "#bdbdbd", "#257de0", "#f47230"
W, PAD, LEFT, RIGHT = 960, 28, 250, 120
PLOT = W - LEFT - RIGHT
XMAX = 1500
BAR, GAP, GROUP, TOP = 26, 2, 34, 74
FONT = "-apple-system, BlinkMacSystemFont, 'Segoe UI', Helvetica, Arial, sans-serif"


def x(v):
    return LEFT + v / XMAX * PLOT


def bar(y, v, color):
    w, r = x(v) - LEFT, 4
    return (f'<path d="M{LEFT},{y} h{w-r:.1f} a{r},{r} 0 0 1 {r},{r} v{BAR-2*r} '
            f'a{r},{r} 0 0 1 -{r},{r} h-{w-r:.1f} z" fill="{color}"/>')


gh = 2 * BAR + GAP
bottom = TOP + len(rows) * gh + (len(rows) - 1) * GROUP + 8
H = bottom + 30 + PAD
desc = "; ".join(f"{s}: {a:,.0f} FPS without Cesium, {b:,.0f} with ({b/a:.1f}x)" for s, d, a, b in rows)
o = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" font-family="{FONT}" role="img" aria-labelledby="t d">',
     '<title id="t">Average FPS without and with Cesium</title>', f'<desc id="d">{desc}</desc>',
     f'<rect width="{W}" height="{H}" rx="12" fill="#ffffff"/>']
lx = PAD
for label, col in (("Without Cesium", S1), ("With Cesium", S2)):
    o.append(f'<rect x="{lx}" y="{PAD}" width="14" height="14" rx="3" fill="{col}"/>')
    o.append(f'<text x="{lx+20}" y="{PAD+12}" font-size="14" fill="{TEXT}">{label}</text>')
    lx += 20 + len(label) * 8 + 28
o.append(f'<text x="{W-RIGHT+34}" y="{PAD+12}" font-size="13" fill="{SUB}">Speedup</text>')
for v in range(0, XMAX + 1, 250):
    o.append(f'<line x1="{x(v):.1f}" y1="{TOP-12}" x2="{x(v):.1f}" y2="{bottom}" stroke="{GRID if v else AXIS}" stroke-width="1"/>')
    if v % 500 == 0:
        o.append(f'<text x="{x(v):.1f}" y="{bottom+20}" font-size="13" text-anchor="middle" fill="{SUB}">{v:,} FPS</text>' if v == XMAX else
                 f'<text x="{x(v):.1f}" y="{bottom+20}" font-size="13" text-anchor="middle" fill="{SUB}">{v:,}</text>')
for i, (label, detail, a, b) in enumerate(rows):
    y = TOP + i * (gh + GROUP)
    o.append(f'<text x="{LEFT-16}" y="{y+33}" font-size="16" font-weight="600" text-anchor="end" fill="{TEXT}">{label}</text>')
    for j, (v, col) in enumerate(((a, S1), (b, S2))):
        by = y + j * (BAR + GAP)
        o.append(bar(by, v, col))
        o.append(f'<text x="{x(v)+8:.1f}" y="{by+18}" font-size="15" fill="{TEXT}">{v:,.0f}</text>')
    o.append(f'<text x="{W-RIGHT+34}" y="{y+35}" font-size="24" font-weight="700" fill="{TEXT}">{b/a:.1f}×</text>')
o.append('</svg>')
open(f"{sys.argv[1]}/benchmark.svg", "w").write("\n".join(o) + "\n")
