"""M8 leak chart: native memory over screen create/delete cycles, before and after the fix.

Usage: python cycles.py <out.svg> <label>=<screens.csv> [<label>=<screens.csv> ...]
For every GC sample ("deleted-N" rows of the M7Test screens CSV) plots native memory = process private bytes
minus the committed Java heap, relative to cycle 20 (after the warm-up), against the cycle number. One axis;
legend above the plot plus direct labels at the line ends; reference palette slots 1 and 2.
"""
import csv
import sys

SURFACE, TEXT, TEXT2, GRID = "#ffffff", "#191919", "#666666", "#e6e6e6"
COLOURS = ["#257de0", "#f47230"]
W, H, ML, MR, MT, MB = 920, 420, 70, 230, 80, 60


def series(path):
    pts = []
    with open(path, encoding="utf-8") as f:
        for r in csv.DictReader(f):
            if r["phase"].startswith("deleted-") and r["heap_after_gc_mb"]:
                pts.append((int(r["phase"][8:]), float(r["private_mb"]) - float(r["heap_committed_mb"])))
    base = next(v for c, v in pts if c >= 20)
    return [(c, v - base) for c, v in pts if c >= 20]


def main():
    target = sys.argv[1]
    data = []
    for arg in sys.argv[2:]:
        label, path = arg.split("=", 1)
        data.append((label, series(path)))
    xmax = max(c for _, s in data for c, _ in s)
    lo = min(0, min(v for _, s in data for _, v in s))
    hi = max(v for _, s in data for _, v in s)
    step = 50
    ymin, ymax = (int(lo / step) - 1) * step if lo < 0 else 0, (int(hi / step) + 1) * step
    pw, ph = W - ML - MR, H - MT - MB

    def X(c):
        return ML + pw * c / xmax

    def Y(v):
        return MT + ph - ph * (v - ymin) / (ymax - ymin)

    out = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" '
           f'font-family="Segoe UI, Arial, sans-serif">', f'<rect width="{W}" height="{H}" fill="{SURFACE}"/>',
           f'<text x="{ML}" y="26" font-size="16" font-weight="700" fill="{TEXT}">'
           f'Нативная память при создании и удалении экрана, {xmax} циклов</text>']
    v = ymin
    while v <= ymax:
        out.append(f'<line x1="{ML}" x2="{ML + pw}" y1="{Y(v):.1f}" y2="{Y(v):.1f}" stroke="{GRID}"/>')
        out.append(f'<text x="{ML - 8}" y="{Y(v) + 4:.1f}" font-size="11" fill="{TEXT2}" text-anchor="end">'
                   f'{v:+g}</text>')
        v += step
    for c in range(20, xmax + 1, 20):
        out.append(f'<text x="{X(c):.1f}" y="{MT + ph + 18}" font-size="11" fill="{TEXT2}" '
                   f'text-anchor="middle">{c}</text>')
    out.append(f'<text x="{ML + pw / 2}" y="{MT + ph + 40}" font-size="11" fill="{TEXT2}" text-anchor="middle">'
               f'цикл</text>')
    out.append(f'<text x="{ML - 50}" y="{MT + ph / 2}" font-size="11" fill="{TEXT2}" text-anchor="middle" '
               f'transform="rotate(-90 {ML - 50} {MT + ph / 2})">МБ относительно 20-го цикла</text>')
    lx = ML
    for i, (label, pts) in enumerate(data):
        col = COLOURS[i]
        d = " ".join(f"{'M' if j == 0 else 'L'}{X(c):.1f},{Y(v):.1f}" for j, (c, v) in enumerate(pts))
        out.append(f'<path d="{d}" fill="none" stroke="{col}" stroke-width="2" stroke-linejoin="round"/>')
        for c, v in pts:
            out.append(f'<circle cx="{X(c):.1f}" cy="{Y(v):.1f}" r="8" fill="transparent">'
                       f'<title>{label}, цикл {c}: {v:+.0f} МБ</title></circle>')
        c, v = pts[-1]
        out.append(f'<text x="{X(c) + 10:.1f}" y="{Y(v) + 4:.1f}" font-size="12" fill="{TEXT}">'
                   f'<tspan fill="{col}">━</tspan> {label}: {v:+.0f} МБ</text>')
        out.append(f'<text x="{lx}" y="{MT - 18}" font-size="12" fill="{TEXT}"><tspan fill="{col}">━</tspan> '
                   f'{label}</text>')
        lx += 30 + 7 * len(label)
    out.append("</svg>")
    with open(target, "w", encoding="utf-8") as f:
        f.write("\n".join(out))


if __name__ == "__main__":
    main()
