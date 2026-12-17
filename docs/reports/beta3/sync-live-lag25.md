# MineTV two-client sync test (live-fabric server)

Live stream http://127.0.0.1:53935/live.m3u8 (local copy, segments published 25 s after their PDT): drift = shown PDT − (true server time − the client's live latency); A−B = PDT on A's screen − PDT on B's screen at the same true time, so different latencies show up in it.

Drift = client player position − server timeline at the true server time (ms, + = ahead; includes the client's clock-sync error), sampled once per server second. “@10 s” = first sample ≥ 10 s after the event. Target |drift| and |A−B| ≤ 80 ms.

| event | A @10 s | B @10 s | A−B @10 s | settle A / B (s) | max |drift| A / B after 10 s | max |A−B| after 10 s | result |
|---|---|---|---|---|---|---|---|
| join (B late) | -0.6 | -2.9 | +2.0 | 0 / 2 | 2.3 / 2.9 | 3.0 | OK |
| live steady 1 | +0.5 | -1.5 | +3.0 | 0 / 1 | 2.0 / 3.2 | 4.0 | OK |
| live steady 2 | -0.5 | -0.6 | +0.0 | 0 / 1 | 2.9 / 3.8 | 4.0 | OK |
| live steady 3 | -2.0 | -3.4 | +2.0 | 0 / 1 | 2.6 / 3.4 | 3.0 | OK |
| live steady 4 | -1.3 | -1.1 | -1.0 | 0 / 1 | 2.0 / 3.6 | 4.0 | OK |

| client | samples | clock-sync error mean / max (ms) | seeks | seek latency median (ms) | follow residual median (ms) | live latency (ms) |
|---|---|---|---|---|---|---|
| clientA | 196 | +0.5 / 17.0 | 0 | 1466 | -24.5 | [30000] |
| clientB | 146 | +0.1 / 17.0 | 0 | 1317 | -37.3 | [30000] |

Result: **all events within ±80 ms**
