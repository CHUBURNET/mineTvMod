"""Memory chart for the M7 leak runs: heap and process private bytes over time, one SVG per CSV.

Usage: python memchart.py <csv> <out.svg> <title>
Two stacked panels on a shared time axis (never a dual axis): heap (used, thin line; after full GC, markers)
and process private bytes. Light surface, reference palette slot 1 (blue) and slot 2 (orange).
"""
import csv
import sys

SURFACE = "#ffffff"
TEXT = "#191919"
TEXT2 = "#666666"
GRID = "#e6e6e6"
BLUE = "#257de0"
ORANGE = "#f47230"

W, PH, ML, MR, MT, GAP = 920, 230, 70, 170, 56, 56


def nice_max(v):
    for step in (50, 100, 200, 250, 500, 1000):
        if v / step <= 6:
            return (int(v / step) + 1) * step, step
    return v, v / 5


def panel(out, y0, rows, series, title, xmax):
    """series: list of (key, label, colour, kind) with kind 'line' or 'dot'."""
    vals = [float(r[k]) for k, _, _, _ in series for r in rows if r[k] not in ("", None)]
    ymax, ystep = nice_max(max(vals) * 1.05)
    pw = W - ML - MR

    def X(t):
        return ML + pw * t / xmax

    def Y(v):
        return y0 + PH - PH * v / ymax

    out.append(f'<text x="{ML}" y="{y0 - 12}" font-size="13" font-weight="600" fill="{TEXT}">{title}</text>')
    v = 0
    while v <= ymax + 1e-9:
        out.append(f'<line x1="{ML}" x2="{ML + pw}" y1="{Y(v):.1f}" y2="{Y(v):.1f}" stroke="{GRID}" stroke-width="1"/>')
        out.append(f'<text x="{ML - 8}" y="{Y(v) + 4:.1f}" font-size="11" fill="{TEXT2}" text-anchor="end">{v:g}</text>')
        v += ystep
    for key, label, colour, kind in series:
        pts = [(float(r["t_s"]), float(r[key])) for r in rows if r[key] not in ("", None)]
        if not pts:
            continue
        if kind == "line":
            d = " ".join(f"{'M' if i == 0 else 'L'}{X(t):.1f},{Y(v):.1f}" for i, (t, v) in enumerate(pts))
            out.append(f'<path d="{d}" fill="none" stroke="{colour}" stroke-width="2" stroke-linejoin="round">'
                       f'<title>{label}</title></path>')
        else:
            for t, v in pts:
                out.append(f'<circle cx="{X(t):.1f}" cy="{Y(v):.1f}" r="4.5" fill="{colour}" stroke="{SURFACE}" '
                           f'stroke-width="2"><title>{label}: {v:.0f} MB at {t:.0f} s</title></circle>')
        lt, lv = pts[-1]
        if len(series) == 1:  # one series: direct label at the end, no legend
            out.append(f'<text x="{X(lt) + 10:.1f}" y="{Y(lv) + 4:.1f}" font-size="12" fill="{TEXT}">'
                       f'<tspan fill="{colour}">●</tspan> {label}: {lv:.0f} MB</text>')
    if len(series) > 1:  # legend in one row above the plot, last values in text ink
        lx = ML + 160
        for key, label, colour, kind in series:
            pts = [float(r[key]) for r in rows if r[key] not in ("", None)]
            text = f"{label} (last {pts[-1]:.0f} MB)"
            out.append(f'<text x="{lx}" y="{y0 - 12}" font-size="12" fill="{TEXT}"><tspan fill="{colour}">'
                       f'{"━" if kind == "line" else "●"}</tspan> {text}</text>')
            lx += 12 + 7 * len(text)
    out.append(f'<text x="{ML - 52}" y="{y0 + PH / 2}" font-size="11" fill="{TEXT2}" '
               f'transform="rotate(-90 {ML - 52} {y0 + PH / 2})" text-anchor="middle">MB</text>')


def main():
    path, target, title = sys.argv[1], sys.argv[2], sys.argv[3]
    with open(path, encoding="utf-8") as f:
        rows = list(csv.DictReader(f))
    xmax = max(float(r["t_s"]) for r in rows)
    xmax = (int(xmax / 60) + 1) * 60
    H = MT + 2 * PH + GAP + 60
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" '
           f'font-family="Segoe UI, Arial, sans-serif">',
           f'<rect width="{W}" height="{H}" fill="{SURFACE}"/>',
           f'<text x="{ML}" y="24" font-size="16" font-weight="700" fill="{TEXT}">{title}</text>']
    panel(out, MT + 18, rows, [("heap_used_mb", "heap used", BLUE, "line"),
                               ("heap_after_gc_mb", "heap after full GC", ORANGE, "dot")],
          "Java heap", xmax)
    y2 = MT + 18 + PH + GAP
    panel(out, y2, rows, [("private_mb", "process private bytes", BLUE, "line")],
          "Process private bytes (heap + native: FFmpeg, OpenAL, drivers)", xmax)
    pw = W - ML - MR
    base = y2 + PH
    for t in range(0, xmax + 1, 60):
        x = ML + pw * t / xmax
        out.append(f'<text x="{x:.1f}" y="{base + 18}" font-size="11" fill="{TEXT2}" text-anchor="middle">{t}</text>')
    out.append(f'<text x="{ML + pw / 2}" y="{base + 38}" font-size="11" fill="{TEXT2}" text-anchor="middle">'
               f'time, s</text>')
    out.append("</svg>")
    with open(target, "w", encoding="utf-8") as f:
        f.write("\n".join(out))


if __name__ == "__main__":
    main()
