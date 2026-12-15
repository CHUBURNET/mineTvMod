# Task: build the MineTV mod (Fabric, client + built-in server side)

You are building **MineTV**, a Fabric mod that turns flat rectangles of blocks into video screens. It plays YouTube (videos, live streams, Shorts, playlists), Twitch (live streams, VODs, clips), HLS streams and direct video file URLs, in three viewing modes: per-player, synchronised, and broadcast.

The mod has two halves:

1. **Client:** media resolving, decoding, audio, rendering, UI. This is the main and hardest part.
2. **Built-in server side:** the same authoritative server logic as the MineTV Paper plugin. It is used in singleplayer, on LAN, and on Fabric dedicated servers.

**`PROTOCOL.md` in the repository root is the binding network contract**, shared with an independently developed Paper plugin. Read it fully and implement it exactly. Never change it silently (see its header). **`PLUGIN_PROMPT.md`** describes the plugin's behaviour. Sections 3–11 of it define the server behaviour that your built-in server side must mirror (see §9 below).

**The number-one quality goal is rock-solid synchronisation.** An existing mod with the same idea (DreamDisplays) suffers from constant drift: video and audio run ahead of or behind each other, and players go out of sync with each other. Avoiding that is the reason this project exists. Every design decision in the playback pipeline must favour correct A/V sync and stable inter-player sync over features.

---

## 1. Project facts

- Name: MineTV. Mod id `minetv`. Java package root: `org.chubur.mineTV`. License: **GPLv3**, because it bundles NewPipeExtractor. Add `LICENSE` and a `THIRD_PARTY_NOTICES.md` (FFmpeg: LGPL, with a link to the source; JavaCV/JavaCPP: Apache-2.0; NewPipeExtractor: GPLv3; and so on).
- Target: **Minecraft Java 26.2 and newer**, Fabric only for now. A NeoForge port will come later, so keep platform-specific code thin and isolated: one package `platform/fabric`, everything else platform-agnostic where practical.
- Minecraft 26.x is **unobfuscated**: use the official Mojang names directly, without a mappings layer.
- At the 26.2 release, Fabric recommended Loom 1.17, Gradle 9.5.1 and Fabric Loader 0.19.3. **Check the Fabric develop site for the current versions** of Loader, Loom, Fabric API and the required Java version (expected Java 25 — verify it). Do not guess versions.
- **Verify every Minecraft and Fabric API you use against the actual 26.2 sources** (`genSources`). Many rendering and networking APIs changed in 2025–2026. If you remember an API from an older version, confirm it still exists before using it.
- Dependencies are bundled through Loom's `include` (jar-in-jar). **Nothing may be downloaded at runtime.**
- UI language: `assets/minetv/lang/ru_ru.json` and `en_us.json`. Code comments are in English.

## 2. Native FFmpeg — Windows bundled, other OSes best-effort

- Decode with **FFmpeg via JavaCV / JavaCPP presets** (decoding only; the LGPL build). Bundle **only the `windows-x86_64` natives**.
- On Linux and macOS, do not bundle anything. At startup, look for a compatible system FFmpeg:
  - check the standard library paths, Homebrew paths, and an optional `ffmpegLibraryPath` client config value;
  - the library major versions must match what the bundled JavaCPP preset was built against; check this and log clearly which library was found or what was missing.
  - If loading fails, **disable playback without crashing**: screens render black with the localised text "Video playback is unavailable: FFmpeg not found", and `Hello.capabilities` bit 0 = 0. Everything else (menus, queue editing, the server side) keeps working.
- Isolate all native loading in one class with a clear log summary.
- Alternatively, you may propose thin Java FFM (Panama) bindings instead of JavaCV, if you can justify that they are more robust. Decide in `PLAN.md` and give your reasoning. The bundling rules above apply either way.

## 3. Media resolvers (client side; never on the render thread)

Common output model: `ResolvedMedia` with
- title, duration (or live);
- video variants: resolution, fps, bitrate, codec, and either a muxed URL **or** separate video-only + audio-only URLs;
- audio tracks: id, language, display name, type (original / dubbed / descriptive);
- subtitle tracks: language, auto-generated flag, URL or embedded index;
- an expiry time;
- for playlists, the playlist items.

- **YouTube:** use **NewPipeExtractor** (latest release; implement its `Downloader` on `java.net.http.HttpClient`). Support:
  - videos, Shorts, `youtu.be` links and live streams (via their HLS manifest);
  - adaptive (DASH) video-only + audio-only streams, so that high resolutions are available;
  - **multiple audio tracks / dubbed audio languages** — for example, watching a dubbed Russian MrBeast video;
  - subtitles: manual and auto-generated, WebVTT;
  - playlists with pagination, up to `playlistImportLimit` from `HelloAck`.
  - Stream URLs expire and are IP-bound: re-resolve transparently on HTTP 403/410, or when a stream is resumed after its expiry, and continue from the same position.
  - Show clear errors for age-restricted, private, region-blocked and members-only videos.
  - Keep all YouTube code in one package so it can be updated quickly when YouTube changes something.
- **Twitch:** implement it yourself with Twitch's public web GQL (playback access tokens), plus the `usher.ttvnw.net` HLS endpoints for live and VOD, and the clip access token for clips. **Live streams are the priority**; VODs and clips come next. Keep it in one isolated package. It is unofficial and can break, so fail gracefully with a clear message. Play ad segments as delivered and handle `#EXT-X-DISCONTINUITY` correctly. **Do not implement ad blocking.**
- **HLS:** parse the master playlist yourself:
  - variants: `BANDWIDTH`, `RESOLUTION`, `FRAME-RATE`, `NAME`;
  - `EXT-X-MEDIA` audio groups: language and name → audio tracks;
  - subtitle groups: WebVTT.
  Then hand the chosen variant to FFmpeg.
- **Direct URLs:** probe them with FFmpeg. Audio tracks and subtitle tracks come from the container's streams (text subtitles only). There is a single quality, which the UI shows as such.
- **FFmpeg HTTP options:** a browser-like user agent, `reconnect=1`, `reconnect_streamed=1`, `reconnect_on_network_error=1`, `reconnect_delay_max`, and sensible `rw_timeout`/`timeout` values.

## 4. Playback engine (the core — design it carefully)

Per active screen, use one `MediaPlayer`:

- **Threads:** one demux thread per input (two inputs for separate DASH video and audio), a video decode thread and an audio decode thread. Use bounded packet queues (time-based, about 2–4 s), a bounded decoded-frame queue (about 6–8 frames) and an audio ring buffer. The render thread only picks the right frame and uploads it — no decoding, no blocking, no I/O.
- **Master clock = audio clock**, computed from OpenAL: samples submitted minus samples still queued, using `AL_SAMPLE_OFFSET` and the processed buffer count, plus a measured output-latency correction. If an item has no audio, fall back to a monotonic system clock driven by the same rate controller. **Video always follows the audio clock.** Present the newest frame whose PTS ≤ clock + ½ frame duration; drop frames that are late by more than one frame interval. If decoding falls behind, first enable `skip_frame = NONREF`, then show a "decoder too slow" hint in the debug overlay.
- **Separate DASH video and audio:** both inputs are aligned to the same PTS timeline. Seeking seeks both and discards until the target PTS. Never let one input run free.
- **Accurate seek:** seek to the previous keyframe, then decode and discard until the target PTS, for both audio and video, before resuming output.
- **Speed (0.25–2.0×):** use libavfilter `atempo` (chained for values below 0.5) to keep the pitch. The audio clock accounts for the speed.
- **Fine drift correction** must be smooth and click-free. Use libswresample compensation (`swr_set_compensation`, at most ±4 %) to slightly speed up or slow down audio. Video follows automatically because it is slaved to the audio clock.

### Synchronisation to the server timeline (SHARED / BROADCAST)

- Clock offset from `ClockPing` / `ClockPong`, using the min-RTT filter from PROTOCOL.md §7.
- `target = serverTimelinePosition(serverNow)`; `drift = audioClockPosition − target`.
  - |drift| < 30 ms → do nothing.
  - 30 ms ≤ |drift| < 1000 ms → rate compensation (above) until |drift| < 10 ms.
  - |drift| ≥ 1000 ms → accurate seek to `target + expected seek latency` (measure it), then fine-correct.
- **PAUSED:** hold exactly at `anchorPositionMs`; if the current position is off by more than 100 ms, re-seek.
- **Buffering:** show a spinner overlay. When data is available again, rejoin the timeline (seek forward). Never pause other players because of one slow client.
- **Live (Twitch / HLS / YouTube live):** treat as non-seekable, with no pause and no speed change, regardless of mode. Sync between players using `EXT-X-PROGRAM-DATE-TIME` when it is present: everyone shows the media whose PDT is `serverNow − liveLatencyTarget` (client config, default 8 s). Without PDT, play at the live edge with `liveLatencyTarget` delay. Correct drift with the same rate compensation, or by skipping or holding when the error is large.
- **Singleplayer pause menu:** pause audio output and resync on resume.

### LOCAL mode

The current item comes from the server; the position is purely local. Pause, seek and speed are applied locally. At the end of the item, send `Report ENDED` and show a "Waiting for the next video…" overlay. When the server switches the item, switch immediately, even mid-video.

### Seamless quality switching

Open the new variant in the background, seek it to the current position plus a margin, and swap at the next frame boundary when it is ready. If the audio input is separate and unchanged (YouTube DASH), keep audio playing uninterrupted. Audio-track switching works the same way, replacing only the audio input.

### Hardware decoding

On Windows, use `d3d11va` with automatic fallback to software, toggled by the client option `hardwareDecoding` (default on). Transfer frames to system memory, then use `sws_scale` → RGBA into a reusable direct buffer. Cap decode output at `maxDecodeResolution` (default 1080p).

### Acceptance criteria — measure and report them

The criteria are measured with the debug overlay (§8).

- A/V offset within ±40 ms continuously over a 30-minute 1080p YouTube video.
- Two clients on the same server in SHARED mode within ±80 ms of each other, 10 s after join, seek or quality change.
- A seek converges in under 2 s.
- No audible clicks or pops during drift correction.

## 5. Audio

- Use your own OpenAL sources through LWJGL, not Minecraft's `SoundManager`. Respect Minecraft's master volume and a "MineTV" volume in the mod's options, and add the **per-player, per-screen volume** (0–200 %) on top.
- **SPATIAL:**
  - mono downmix;
  - the source sits at the point of the screen rectangle **nearest to the listener**, smoothed over time, so a large screen sounds like a wall rather than a point;
  - compute gain manually (OpenAL distance model off): full volume up to 20 % of the radius, then a smooth falloff to 0 at the radius;
  - stereo panning comes from OpenAL positioning.
- **NORMAL:** stereo, listener-relative (no positioning), full volume inside 80 % of the radius, then a smooth fade to 0 at the radius.
- Gain changes are ramped over about 50 ms, so there is never a click.
- If the listener is outside the radius, the audio output stops, but the clock keeps running for sync.

## 6. Rendering

- 26.2 has **Vulkan and OpenGL backends**. Use **only Minecraft's backend-agnostic GPU abstraction** (Blaze3D `GpuDevice`, `GpuTexture`, `CommandEncoder.writeToTexture`, `RenderPipeline`, and so on, verified against the 26.2 sources). **No raw GL calls.** Test on both backends.
- One texture per screen, sized to the decoded frame. Upload only the newest ready frame each render frame, through a triple-buffered handoff. Keep the upload path allocation-free.
- Draw a full-bright quad (no lighting, no fog darkening of the picture itself), offset about 0.002 blocks from the block face on the `facing` side. Apply the fit mode in the UVs and geometry: `LETTERBOX` draws black bars, `STRETCH` fills the screen, `CROP` cuts the edges.
- Use the Fabric world-render hook that exists in 26.2. **Sodium compatibility is mandatory** (do not depend on vanilla chunk-rendering internals). **Iris shader compatibility** is strongly desired: the screen must be visible and not black or flickering with popular shader packs. Test with one, for example Complementary.
- Apply frustum culling and distance culling (`maxRenderDistance`, default 64 blocks). Only the nearest `maxActiveScreens` (default 4) visible screens decode video.
- A screen out of view but within audio range decodes audio only, discards video packets and resumes video at the next keyframe.
- A screen out of both ranges stops its decoders and frees its native resources (its position is recomputed from the timeline when it comes back).
- **Overlays** are drawn on the screen with the Minecraft font, scaled to the screen size: loading, buffering, "waiting for next video", errors, "live" badge.
- **Subtitles** sit at the bottom of the picture over a semi-transparent background. Support WebVTT (YouTube, HLS, Twitch) and the text subtitle streams of direct files; strip styling tags.
- **Selection outline:** draw the wand selection from the `Selection` packet — a green box when valid, red with the problem text when invalid.

## 7. Interaction and UI

- **Shift + right-click** on any block of a screen (either side) cancels the vanilla use action client-side (no packet to the server, no block placement) and sends `OpenMenuRequest`. The menu opens only on the server's `OpenMenu` reply.
- The menu is a Minecraft `Screen` with tabs. Controls the player lacks permission for (bitmask) or that the mode forbids are disabled, with a tooltip explaining why.
  - **Playback:**
    - a URL field with "Play now" and "Add to queue";
    - title;
    - a seek bar that previews while dragging and sends one `SEEK` on release;
    - time labels;
    - play/pause, previous and next;
    - a speed selector;
    - a "LIVE" indicator.
  - **Queue:**
    - a list with title, duration and who added each item;
    - reorder (drag, or up/down buttons), remove, jump-to, clear;
    - entering a YouTube playlist URL offers "Replace queue with playlist" or "Append playlist". The client resolves the playlist and sends `ADD` batches within the PROTOCOL size limits.
  - **Video:**
    - quality ("Auto" plus the resolved variants);
    - subtitles ("Off" plus the tracks);
    - **audio track / dub language**;
    - fit mode.
  - **Audio:**
    - **personal volume** (0–200 %, saved per screen);
    - audio mode NORMAL/SPATIAL and radius (screen settings, permission-gated).
  - **Screen:**
    - name, mode, loop, shuffle, autoplay;
    - lock/unlock, flip;
    - delete, with confirmation.
- Personal per-screen settings (volume, quality, subtitles, audio track) are saved in `config/minetv/screens.json`, keyed by server address + screen id.
- Global client defaults, editable in an options screen with optional ModMenu integration:
  - preferred quality;
  - **preferred audio language** — for example `ru`, which auto-selects a Russian dub when one exists;
  - preferred subtitle language;
  - `hardwareDecoding`, `maxDecodeResolution`, `maxRenderDistance`, `maxActiveScreens`, `liveLatencyTarget`, the global MineTV volume and `ffmpegLibraryPath`.
- Handle the `ClientSetting` packets (from server commands such as `/mtv volume 80`), including `LOCAL_*` in LOCAL mode.

## 8. Debug overlay

A client command `/mtvclient debug` toggles an overlay for the screen you are looking at. It shows:

- source type, variant and codecs, hardware/software decoding;
- decode fps, dropped and late frames;
- A/V offset (ms), drift to the server timeline (ms) and current rate compensation;
- clock offset and RTT;
- buffer levels (s);
- playback state and revision.

This overlay is how the acceptance criteria are verified. Also log sync statistics at debug level.

## 9. Built-in server side (singleplayer, LAN, Fabric dedicated server)

Mirror §3–§11 of `PLUGIN_PROMPT.md` (screens, wand selection, creation rules, facing, protection, locking and trust, all commands with the same syntax, limits, the playback timeline, autoplay, LOCAL-mode autoplay rules, players without the mod, tracking), with these differences:

- **No Folia or Paper APIs.** Use Fabric server events and the server thread; database-like work happens off-thread.
- **Storage:** world `SavedData` (or a JSON file in the world folder), so screens travel with the world.
- **Permissions:** `fabric-permissions-api` (verify that a 26.2 build exists; if not, fall back to op levels). The same permission nodes as the plugin; admin defaults to op level 2. The screen limit is read through the permissions API's options or meta support (LuckPerms on Fabric works through it), otherwise through `minetv.limit.<n>`.
- **Singleplayer:** the host is admin. Clock pong comes from the integrated server.
- **Players without the mod on a Fabric dedicated server:** the same join message and per-player particle outline as the plugin. The config is `config/minetv-server.json`.
- Put server logic in its own package (`server`), sharing only the protocol and model classes with the client. No client classes may be loaded on a dedicated server — verify by actually starting one.

## 10. Robustness and performance

- Never block the client thread. All resolving and HTTP runs on a bounded executor; all native work stays on the media threads.
- Free every native resource (FFmpeg contexts, OpenAL sources and buffers, GPU textures, direct buffers) on screen removal, disconnect, world change and game exit. Verify that there are no leaks by joining and leaving a world 20 times while watching memory.
- One failing screen must never crash the game or affect other screens. Catch, log, and show the error on that screen.
- `Hello` → `HelloAck`: if the server is incompatible (wrong protocol version), disable MineTV for that session with a clear chat message. On servers without MineTV, the mod does nothing and costs nothing.

## 11. Workflow and quality bar

1. **Before coding**, write `PLAN.md`: packages and classes, the thread diagram of the playback engine, the sync algorithm in pseudo-code, the native-loading strategy, the rendering approach on 26.2 (the exact APIs you verified), and the milestone order.
2. **Milestones** — keep the project building and runnable at every step:
   - M1 — skeleton, protocol codec + unit tests (including the PROTOCOL.md examples), networking, handshake, clock sync;
   - M2 — built-in server side: selection, create, protect, commands, storage, timeline (testable in singleplayer);
   - M3 — FFmpeg loading, direct MP4 playback: decode, OpenAL audio, A/V sync, rendering on OpenGL **and** Vulkan;
   - M4 — server-timeline sync, all three modes, drift correction, seek, speed, debug overlay;
   - M5 — HLS, then YouTube (DASH, audio tracks, subtitles, playlists, live), then Twitch (live first, then VOD and clips);
   - M6 — menu UI, client settings, subtitles, spatial audio, quality and audio-track switching;
   - M7 — performance limits, hardware decoding, Sodium + Iris testing, leak testing;
   - M8 — `README.md` in Russian (installation, features, client options, known limitations, OS support), `THIRD_PARTY_NOTICES.md`.
3. **Unit-test** everything that is pure logic: the protocol, the sync and drift controller (simulate clocks with jitter and check convergence and the absence of oscillation), the HLS parser, URL detection, time-string parsing and the queue logic.
4. No stubs, TODOs or placeholder code in finished milestones. If something proves impossible (for example, an API that does not exist in 26.2), stop, explain it in `PLAN.md` and in your reply, and propose an alternative.
5. After each milestone, report what works, how you tested it, and the measured sync numbers when they are relevant.
