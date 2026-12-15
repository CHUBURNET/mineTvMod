"""Per-phase averages of an M7 stress CSV: python phases.py <csv> [<csv> ...]"""
import csv
import statistics
import sys

for path in sys.argv[1:]:
    with open(path, encoding="utf-8") as f:
        rows = list(csv.DictReader(f))
    print(f"== {path}")
    print("phase         n  fps_avg fps_min  cpu%1core  heap_MB  private_MB  video audio players gpu  decoded/s dropped/s uploads/s dist")
    order = []
    for r in rows:
        if r["phase"] not in order:
            order.append(r["phase"])
    for ph in order:
        rs = [r for r in rows if r["phase"] == ph]
        if ph == "six-warmup":
            pass
        num = lambda k: [float(r[k]) for r in rs if r[k] not in ("", None)]
        m = lambda k: statistics.mean(num(k)) if num(k) else float("nan")
        print(f"{ph:12s} {len(rs):3d} {m('fps'):8.0f} {min(num('fps')):7.0f} {m('cpu_pct_one_core'):10.0f} {m('heap_used_mb'):8.0f}"
              f" {m('private_mb'):11.0f} {m('screens_video'):6.1f} {m('screens_audio'):5.1f} {m('players'):7.1f} {m('gpu_players'):4.1f}"
              f" {m('decoded_per_s'):10.0f} {m('dropped_per_s'):9.1f} {m('uploads_per_s'):9.0f} {m('player_from_origin'):5.0f}")
