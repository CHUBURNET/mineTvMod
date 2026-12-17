# Protocol backlog

Ideas for a later protocol version. **Deferred** — none of them is waiting for a decision now; PROTOCOL.md is
unchanged. New proposals that need a decision still go to `PROTOCOL_CHANGES.md` (PROTOCOL.md, preamble).

## 1. Server-chosen live latency — deferred to the next protocol version (decided after 1.0.0-beta.3)

Status: **deferred**. Meanwhile (1.0.0-beta.3) SHARED and BROADCAST screens use the fixed 8 s minimum on every
client and `liveLatencyTarget` applies to LOCAL screens only, which removes the second case below; the first
(a publication delay at a 5 s step) remains.

**Problem.** A live item is shown at PDT `serverNow − latency`, and every client chooses `latency` on its own:
its `liveLatencyTarget` (client config, MOD_PROMPT §4) and, since beta.3, the publication delay of the stream
(segments of some Twitch channels appear ~25 s after their PDT). Clients with the same config agree in practice:
the delay is measured when a new segment appears (not from one playlist snapshot), moved to server time, rounded
up to a 5 s grid and kept for the stream (`LiveLatency`). It is still a measurement per client: if the true
delay lies within the measurement error (≈ 0.1–0.3 s) of a grid step, two clients can pick neighbouring steps
and show the stream 5 s apart. Two clients with different `liveLatencyTarget` values never agreed (fixed in
beta.3 without a protocol change, see above).

**Proposal.** The server owns the latency of a live item, like it owns the timeline of other items:

- `PlaybackState` (and `QueueState`'s current item) gets `Int liveLatencyMs` for live items (0 = not live /
  not decided yet), part of the revision.
- The first client that plays the item measures it (`LiveLatency.required` with the server's default target)
  and reports it with a new C→S packet `LiveLatency(screenId, revision, Int latencyMs)`. The server accepts the
  first report per revision (later ones and reports for other revisions are ignored), stores it, bumps the
  revision and broadcasts. Alternatively the server resolves the stream itself when it can (the built-in
  Fabric server can; the Paper plugin has no FFmpeg but only needs the playlist).
- Clients use the server's value for SHARED and BROADCAST and their own only in LOCAL. `liveLatencyTarget`
  becomes the server's default (server config) instead of a client option.
- A later report may raise it (the stream became later); the server then broadcasts the higher value, everyone
  follows with one seek.
