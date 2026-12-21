# MineTV mod — implementation plan

Status legend: ✅ done · 🔄 in progress · ⏳ not started

## 0. Verified environment (2026-12-14)

| Item | Value | Source |
|---|---|---|
| Minecraft | 26.2 (unobfuscated, official names) | `meta.fabricmc.net` |
| Fabric Loader | 0.20.1 (stable) | `meta.fabricmc.net/v2/versions/loader` |
| Fabric Loom | 1.20-SNAPSHOT (1.20.2 latest release) | Fabric maven |
| Fabric API | 0.161.2+26.2 | Fabric maven |
| Gradle | 9.9.3 (wrapper) | `gradle-wrapper.properties` |
| Java | 25 (Loom/MC requirement, JDK 25.0.2 installed) | `build.gradle`, MC jar |
| FFmpeg presets | `org.bytedeco:ffmpeg:8.1.2-1.5.14` (LGPL build) | Maven Central |
| NewPipeExtractor | v0.27.1 (jitpack, 2026-11-10) | GitHub / jitpack |

Source of truth for the server side: `PLUGIN_PROMPT.md` §3–§11 with the differences of `MOD_PROMPT.md` §9; where they disagree, the finished plugin (`README.md` / `PLAN.md` / sources at `E:\program\java\plugins\mineTV`) wins, because it is the actual behaviour. `docs/plugin/` is not present in this repository; the plugin repository itself was used.

## 1. Packages

Common source set (`src/main`) — loaded on client and dedicated server, **no client classes**:

```
org.chubur.mineTV
├── MineTV                       ModInitializer: payload registration + ServerBootstrap.init()
├── protocol/                    the plugin's protocol package, copied verbatim (wire compatibility by construction)
│   ├── Protocol, Bits, PacketBuffer, ProtocolException
│   ├── data/ (BlockPos, PlaybackState, QueueItem, ScreenData), type/ (all §3 enums)
│   ├── packet/ C2SPacket, S2CPacket (sealed, nested records), PacketCodec
│   ├── Batching                 mod-only: client ADD splitting (≤ 32 000 B)
│   └── QueueAssembler           mod-only: client QueueState reassembly
├── sync/                        ClockSync (§7 filter), ClockPingSchedule
├── media/                       (M3) pure player core, no Minecraft imports — unit-tested with the real DLLs
│   ├── io/     (M5) HttpSource (JDK HttpClient range reader: 8 MiB bounded chunks, resume, stall watchdog),
│   │           FfmpegHttpIo (custom AVIOContext + io_open/io_close2: every FFmpeg network read goes through it)
│   ├── hls/    (M5) HlsPlaylist (master/media parser), LiveHlsFeed (live HLS → one continuous stream, PDT re-timing)
│   ├── resolve/ (M5) ResolvedMedia, PlaybackPlan (variant/audio choice, decode cap), HlsResolver, Http,
│   │           ResolverService (2 threads, cache until expiry), ResolveException (minetv.error.* keys),
│   │           youtube/ (NewPipeExtractor + NewPipeDownloader on the JDK client), twitch/ (GQL + usher, own code)
│   ├── ffmpeg/ FfmpegLibrary (bundled/system loading, version + layout check), Ffmpeg (FFM downcalls),
│   │           FfmpegLayouts (struct offsets for FFmpeg 8.1)
│   └── player/ MediaPlayer (demux/video/audio threads), PacketQueue (time-bounded + Gate), FrameQueue,
│               VideoFrame, AudioOutput (+ SilentAudioOutput), ChunkTimeline, SmoothedClock, AvSyncStats, TimeBase
├── render/                      (M3) ScreenGeometry, FitLayout, AudioFalloff — pure math shared with tests
├── server/                      the plugin's platform-independent core, ported unchanged
│   ├── core/ (MineTVCore, Actor, OpResult, ReasonKeys, PacketSender, PermissionChecker,
│   │          LimitResolver, ScreenPersistence)
│   ├── command/ (SettingValues, TimeParser, CommandFlags, ConfirmationManager)
│   ├── config/ (ServerConfig = PluginConfig without database/metrics, ServerConfigLoader, LocalAutoplayFallback)
│   ├── net/ (PacketHandler, Broadcaster, TrackingService), playback/PlaybackEngine
│   ├── permission/ (Nodes, PermissionService, DefaultPermissions = plugin.yml defaults)
│   ├── screen/, selection/, session/, source/
│   └── storage/ (ScreenJson, JsonScreenStorage = StorageService semantics on a JSON file)
├── mixin/                       protection: Level.setBlock/destroyBlock, ServerExplosion, PistonBaseBlock,
│                                EndermanTakeBlockGoal, FallingBlock, Commands (bypass while a command runs)
└── platform/fabric/
    ├── MineTvPayload, FabricPayloads
    └── server/                  Fabric glue: ServerBootstrap (events), ServerRuntime (per-server state, tick),
                                 FabricNetwork, FabricPermissions (fabric-permissions-api), MtvCommand,
                                 Messages + MiniText (MiniMessage subset), WandService, ParticleOutline,
                                 ScreenProtection, JulBridge
```

Client source set (`src/client`):

```
org.chubur.mineTV.client
├── MineTVClient                 ClientModInitializer
├── net/ClientSession            Hello/HelloAck, clock ping schedule, packet dispatch
├── state/ClientScreens          ScreenData + queue assembly + revisions
├── media/                       (M3/M5) resolvers: youtube/, twitch/, hls/, direct/,
│                                ResolvedMedia, ResolverService (bounded executor)
├── ffmpeg/NativeFfmpeg          (M3) loads FFmpeg once, on a background thread at client init
├── player/                      (M3) ScreenPlayers (one MediaPlayer + VideoTexture per screen), ScreenTargets
│                                (session → what to play), PlaybackTarget; (M4) timeline follow, DriftController,
│                                LOCAL state per screen, Reports (ENDED/ERROR/METADATA)
├── audio/                       (M3) OpenAlAudioOutput; (M6) spatial gain
├── render/                      (M3) ScreenRenderer (pipeline + quads), VideoTexture; (M4) ScreenOverlay; (M6) subtitles
├── debug/AutoTest               (M3) -Dminetv.autotest: scripted playback + A/V log + screenshot + quit
├── debug/DebugOverlay           (M4) /mtvclient debug HUD; debug/SyncTestClient: scripted setup for ./gradlew syncTest
├── ui/                          (M6) MenuScreen + tabs, OptionsScreen, ModMenu
├── config/                      ClientConfig, PersonalScreenSettings
└── platform/fabric/client/      Fabric client glue (receivers, events, commands)
```

## 2. Native strategy: FFM (java.lang.foreign) over the FFmpeg 8.1 C API — revised in M3

The M1 decision (JavaCPP presets) is **revised**. Requirement from the M3 review: natives are bundled **only for windows-x86_64**; on other systems the mod must use the **system FFmpeg**. JavaCPP cannot do that: its JNI glue (`jniavcodec`, `jniavutil`, …) is platform-specific and ships only inside the same platform jar as FFmpeg itself, so a Linux/macOS system `libavcodec` cannot be bound without bundling Linux/macOS jars. The Foreign Function & Memory API (final since Java 22, the game runs on 25) binds the C functions of any `libavcodec` directly, without glue.

- **Bundled (windows-x86_64 only):** the FFmpeg 8.1.2 LGPL DLLs from `org.bytedeco:ffmpeg:8.1.2-1.5.14:windows-x86_64` (`avutil-60`, `swresample-6`, `swscale-9`, `avcodec-62`, `avformat-62`, `libwinpthread-1`; since M4 also `avfilter-11` for `atempo`), copied at build time into `natives/windows-x86_64/` inside the mod jar (JNI glue and avdevice are not copied). At first use they are extracted to `<gameDir>/minetv/natives/<sha-256 prefix>/` and loaded in dependency order with `SymbolLookup.libraryLookup(Path, Arena.global())` (already-loaded DLLs satisfy the imports of the next one). Nothing is downloaded at runtime.
- **Other OS:** `libraryLookup` by name in this order: `ffmpegLibraryPath` from the client config, then the dynamic linker (`libavcodec.so.62`, …; macOS `libavcodec.62.dylib` in `/opt/homebrew/lib`, `/usr/local/lib`, `/opt/local/lib`).
- **ABI guard:** struct fields are read through `StructLayout`s written for FFmpeg 8.1 x86-64/arm64 (LP64 and LLP64 agree: the used fields are `int`, `int64_t`, enums and pointers). The offsets were computed from the n8.1 headers with a C-layout calculator (pcpp + pycparser, dev time only) and are asserted in a unit test. At load the majors are checked: `avutil_version()>>16 == 60`, avcodec 62, avformat 62, swscale 9, swresample 6, avfilter 11 (M4). Any other major → FFmpeg unavailable (never guess a layout). Struct access is limited to the fields listed in `FfmpegLayouts`; everything else goes through functions (`avcodec_parameters_to_context`, `av_opt_set_*`, `sws_scale_frame`, `swr_convert_frame`).
- **Failure:** one log block with what was tried; `NativeFfmpeg.available() == false`; `Hello.capabilities` bit 0 = 0; screens show `minetv.ffmpeg.unavailable`.

## 3. Playback engine — threads

```
          ┌───────────── MediaPlayer (per active screen) ─────────────┐
 input A  │ DemuxThread A ──► VideoPacketQueue (2–4 s) ─► VideoDecodeThread ──► FrameQueue(8) ─┐
 (video)  │                                                                                  │
 input B  │ DemuxThread B ──► AudioPacketQueue (2–4 s) ─► AudioDecodeThread                  │
 (audio,  │                       (muxed: A feeds both)      │ swr (+compensation)           │
  DASH)   │                                                  │ atempo (speed)                 │
          │                                                  ▼                                │
          │                                        AudioRing ──► AudioOutputThread (OpenAL)   │
          │                                                         │ submitted/queued/offset │
          │                                                         ▼                         │
          │                                                     AudioClock  ◄── SyncController│
          └────────────────────────────────────────────────────────┼───────────────────────────┘
 render thread: picks newest frame with pts ≤ clock + ½·frameDur from FrameQueue,
                writes into triple-buffer slot → CommandEncoder.writeToTexture (no blocking, no I/O)
 control thread (per player, low frequency): drift evaluation, seek decisions, re-resolve on 403/410
```

## 4. Sync algorithm (pseudo-code)

```
// clock (§7)
onPong(echo, serverMs):
    now = monoMs(); rtt = now - echo/1e6
    samples.push(offset = serverMs + rtt/2 - now, rtt); keep last 8
    best = min_by_rtt(samples).offset
    if !init or |best - offset| > 1000: offset = best
    else offset += clamp(best - offset, -50, +50)
serverNow() = monoMs() + offset

// every ~100 ms on the control thread (SHARED/BROADCAST, not live)
target = state.PLAYING ? anchorPos + (serverNow - anchorTime)*speed : anchorPos
if state == PAUSED:
    if |pos - target| > 30: accurateSeek(target)
    return
drift = audioClock.position() - target          // ms, + = ahead
if |drift| >= 1000:  accurateSeek(target + seekLatencyEstimate)   // EWMA of measured seek time
elif correcting:     if |drift| < 10: stop compensation
                     else comp = clamp(-drift * k, -4%, +4%)   // swr_set_compensation
elif |drift| >= 30:  correcting = true
// hysteresis 30 → 10 ms prevents oscillation; comp is slew-limited per step

// live: target = PDT-based (serverNow − liveLatencyTarget) or live edge − liveLatencyTarget
// LOCAL: no server timeline; position is local; at EOF → Report ENDED + overlay
```

**As implemented in M4** (`sync/DriftController`, pure, unit-tested in closed loop; `client/player/ScreenPlayers`):
- once per client tick per SHARED/BROADCAST screen: `target = PlaybackState.positionUsAt(serverNow)`, `drift = clock − target`, low-pass EWMA τ = 0.25 s (the raw value is in the debug HUD);
- |drift| < 30 ms → nothing; from 30 ms correct until below 10 ms: `ratio = 1 − clamp(drift / 1.5 s, ±4 %)`, slew-limited to 5 %/s, applied by `swr_set_compensation(delta = distance·(1 − ratio), distance = 4·outRate)` re-armed on each converted chunk; |drift| ≥ 1 s → seek (2 s cooldown); paused → seek above 30 ms (exact and silent while paused; 100 ms left up to 80 ms of pause error, measured in the sync test);
- a new playback revision with |drift| ≥ 200 ms seeks at once (a user seek must not wait for the controller), smaller differences are left to compensation;
- **accurate in-place seek**: `MediaPlayer.seek(target, follow)` bumps a generation; FrameQueue, OpenAL buffers and packet queues drop everything of older generations; the demux thread calls `avformat_seek_file` on the open input, the decoders `avcodec_flush_buffers` and decode-and-discard up to the target (video frame and audio sample accurate). The file is never reopened. Threads stay alive at EOF, so a seek after the end works too;
- **following seek** (timeline running): the start target is `target + elapsed·speed + lead`, where `lead` is learned from the measured residual after each following seek (EWMA, 0–300 ms), so the clock lands on the timeline instead of the seek latency behind it;
- **speed**: libavfilter `abuffer → atempo(×n) → abuffersink` (chained stages below 0.5), the video clock scales with the same factor; a speed change re-seeks with follow so the position stays on the timeline;
- LOCAL: position, pause, speed, item per screen on the client (ClientSetting LOCAL_*); at the end Report ENDED and the overlay "waiting for the next video"; the server timeline is ignored.

Audio clock: `pos = (samplesSubmitted − samplesQueuedInAL + AL_SAMPLE_OFFSET) / rate · speed + basePts − outputLatency` (latency via `AL_SOFT_source_latency` when available). No audio → monotonic clock driven by the same rate controller.

## 5. Rendering on 26.2 (verified APIs, M3)

All drawing goes through the Blaze3D abstraction (`com.mojang.blaze3d.systems.*`); the mod contains no `GL*` or `VK*` calls, so the same code runs on both backends that 26.2 ships (`com.mojang.blaze3d.opengl` and `com.mojang.blaze3d.vulkan`).

**Texture (one per playing screen)** — `client.render.VideoTexture extends net.minecraft.client.renderer.texture.AbstractTexture`:
- create: `RenderSystem.getDevice()` → `GpuDevice.createTexture(Supplier<String> label, GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, w, h, 1, 1)`, then `GpuDevice.createTextureView(GpuTexture)`; fields `texture`, `textureView`, `sampler` of `AbstractTexture` are set, sampler = `RenderSystem.getSamplerCache().getSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, false)` (clamp avoids edge bleeding, linear for scaled video);
- register: `Minecraft.getInstance().getTextureManager().register(Identifier minetv:screen/<uuid>, texture)`; released with `TextureManager.release(id)` (→ `AbstractTexture.close()`);
- upload: on the render thread, at most once per rendered frame and only when the player published a new frame: `RenderSystem.getDevice().createCommandEncoder().writeToTexture(GpuTexture, ByteBuffer rgba, 0, 0, 0, 0, w, h)` (the same call path `DynamicTexture.upload()` uses), from the direct buffer of the frame slot the decoder filled; called from `LevelExtractionEvents.END_EXTRACTION`, i.e. before the frame graph opens render passes (`writeToTexture` throws inside a pass). Resolution changes recreate the texture.

**Quad** — Fabric `LevelRenderEvents.COLLECT_SUBMITS` → `LevelRenderContext.submitNodeCollector().submitCustomGeometry(PoseStack, RenderType, SubmitNodeCollector.CustomGeometryRenderer)`:
- pipeline (revised during M3): `RenderPipeline.builder(RenderPipelines.TEXT_SNIPPET).withLocation(minetv:pipeline/screen).withVertexShader("core/text").withFragmentShader("core/text").withShaderDefine("IS_SEE_THROUGH").withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true)).build()` (beta.7: no polygon offset, see §7). The vanilla text shader with `IS_SEE_THROUGH` samples `Sampler0` × vertex colour with **no lightmap and no fog** (MOD_PROMPT §6: no fog darkening of the picture); unlike vanilla `TEXT_SEE_THROUGH` it keeps depth test/write. Format `POSITION_TEX_COLOR`. Both backends compile pipelines lazily on first use (`GlDevice/VulkanDevice.getOrCompilePipeline`), no registration needed. `RenderType.create("minetv_screen", RenderSetup.builder(PIPELINE).withTexture("Sampler0", id).createRenderSetup())`, memoised per texture id. (`RenderTypes.textPolygonOffset` from the first draft would have applied lightmap and fog.)
- geometry: `ScreenGeometry` (picture rectangle on the `facing` side; floors/ceilings have the picture top towards north); vertices `addVertex(pose, x − camX, y − camY, z − camZ).setUv(u, v).setColor(-1)`, made camera-relative in double precision, counter-clockwise seen from the front, 0.002 blocks in front of the face. `FitLayout`: LETTERBOX shrinks the quad, CROP cuts UVs, STRETCH fills.
- black bars / "no frame yet": the same pipeline with the 1×1 texture `minetv:screen/black`, 0.0015 blocks in front of the face.

**Triple buffering** — `VideoTexture` holds three `GpuTexture`s and writes each new frame into the one used longest ago, then makes it current (`AbstractTexture.texture/textureView`). Upload cost measured per 1080p frame: Vulkan 0.7–0.9 ms; OpenGL 0.7–1.3 ms with vsync off. With vsync on, OpenGL reports ~16 ms inside `writeToTexture`: the driver blocks the first heavy GL call of the frame until the previous frame presents (frame rate stays at 60), so this is vsync wait, not upload work.

**Switching the backend for verification** — 26.2 selects the backend in `Minecraft` from the launch argument `--graphicsBackend <opengl|vulkan>` (`Main` → `GameConfig.forcedGraphicsApi`, overrides the in-game option *Graphics API*) and logs `Using graphics backend {}`. `build.gradle` defines two client run configurations, `runClientOpenGL` and `runClientVulkan`, which pass that argument; both are launched with the same auto-test (see §8 M3) and the log line is checked together with the A/V numbers.

**Auto-test** — `./gradlew runClientOpenGL|runClientVulkan -Dminetv.autotest=<file or URL> [-Dminetv.autotest.seconds=N -Dminetv.autotest.start=S -Dminetv.autotest.server=true]` starts the game straight into the save `run/saves/mtvtest` (`--quickPlaySingleplayer`), places an 8×5 screen 6 blocks ahead, plays, logs one `[A/V]` line per second, takes a screenshot and quits. With `server=true` the screen is created on the integrated server via the selection + `/mtv create` + `/mtv url`, so playback arrives through the protocol and server timeline. Audio gain ×0.1 (`minetv.autotest.gain`).

## 6. Milestones

| # | Content | Status |
|---|---|---|
| M1 | Skeleton (mod id `minetv`, package `org.chubur.mineTV`), protocol codec + tests, payload registration, handshake, clock sync | ✅ (in-game `/mtvclient status` = ACTIVE, checked by the user) |
| M2 | Built-in server side (port of the plugin, PLUGIN_PROMPT §3–§11 + MOD_PROMPT §9) | ✅ code + 145 tests; dedicated-server run; in-game check pending |
| M3 | FFmpeg loading, direct MP4: decode, OpenAL, A/V sync, rendering GL+Vulkan | ✅ |
| M4 | Server-timeline sync, modes, drift correction, seek, speed, debug overlay | ✅ |
| M5 | HLS → YouTube → Twitch | ✅ (accepted) |
| M6 | Menu UI, client settings, subtitles, spatial audio, quality/audio switching | ✅ (accepted) |
| M7 | Limits, hw decoding, Sodium/Iris, leak test | ✅ |
| M8 | README (ru), THIRD_PARTY_NOTICES, keep limits, d3d11va memory, final checks | ✅ (1.0.0-beta.1) |
| v2 | PROTOCOL v2 (§11: rotation, SET_MODE position, watched items leave the queue, restart state), disconnect audio, LIVE badge, selection message | ✅ (1.0.0-beta.2) |
| beta.3 | Player churn fixes (native interrupt callback, HTTP session/connect/watchdog), Twitch live with a lagging playlist edge, codec-aware variant choice, on-screen errors instead of a black screen | ✅ (1.0.0-beta.3) |

## 6a. Changelog rule

- `CHANGELOG.md` (English, [Keep a Changelog](https://keepachangelog.com)) and its Russian copy `docs/ru/CHANGELOG.md` are kept up to date. On top `## [Unreleased]`, then versions newest first: `## [1.0.0-beta.N] - YYYY-MM-DD`, grouped into Added, Changed, Fixed, Removed.
- **Every change goes into [Unreleased] in the same commit as the change**, in both files, written as a player or server administrator sees it (features, fixes, commands, permissions, configuration, compatibility); no class names, refactoring or tests unless they affect users.
- Always mark changes that need action (new protocol version, removed or renamed settings, mod and plugin to be updated together) in bold, and state the protocol version and the oldest compatible plugin version for every release.
- **On a release, [Unreleased] becomes `## [<version>] - <date of the release commit>` in the same commit that raises `mod_version`**; a new empty [Unreleased] stays on top, and the compare links at the bottom get the new tag.

## 7. Decisions and deviations log

- Permissions: `me.lucko:fabric-permissions-api` 0.7.2 (bundled jar-in-jar), the API LuckPerms-Fabric implements, with the plugin's string nodes. Fabric API's own `fabric-permission-api-v1` uses Identifier nodes whose mapping to LuckPerms is unknown, so it is not used. Resolution (`DefaultPermissions`): explicit provider value → children of `minetv.admin` when admin → plugin.yml default (`true`, or op = op level 2 / singleplayer host).
- Screen limit: `minetv.limit.unlimited` → option `minetv-limit` (LuckPerms meta through `Options`) → highest `minetv.limit.<n>` set to true, probed from 1000 down to 0 (the API cannot list nodes) → `defaultScreenLimit`.
- Permission changes: LuckPerms events are not available through the API; once a second the relevant values (op, 7 nodes, source mask) are compared, and on a change HelloAck, per-screen bitmasks and the command tree are resent.
- Storage: one JSON file `<world>/minetv/screens.json`, written by a single background thread through a temporary file + atomic move. Same dirty flags and debouncing as the plugin's StorageService (flush every second, timeline-only writes at most once per 5 s per screen, synchronous flush on stop); `savedAt` per screen is the plugin's `pb_saved_at`. An unreadable file is never overwritten: the core stays "not ready".
- Ticking: one END_SERVER_TICK handler replaces the plugin's per-player entity tasks and the async AutoplayService: engine tick every 5 ticks (250 ms), tracking every 20 ticks per player, plus at once on a dimension change or a move above 8 blocks in one tick (teleport), and one tick after respawn.
- Protection: Fabric has no events for explosions, pistons, fire, fading, endermen or falling blocks, so mixins do it. `Level.setBlock` refuses a block-type change of a screen block and `Level.destroyBlock` refuses destruction (both return "unchanged", which vanilla callers handle without drops); explosions filter their block list; pistons see screen blocks as immovable; endermen and falling blocks are stopped before they would duplicate the block. Command execution bypasses the guard (as commands bypass Bukkit events).
- ClockPong: answered in `FabricNetwork` with the midpoint of the wall-clock receive time (derived from the decoder's `nanoTime` stamp) and the send time, so the wait for the server thread does not bias the offset. Wire format unchanged.
- Messages: the plugin's lang YAML converted 1:1 to JSON (same keys/texts), rendered by `MiniText`, a MiniMessage subset (colours, hex, gradient, decorations, click, hover, newline, reset, placeholders) to vanilla Components.
- Clock offset filter: on top of §7 (min-RTT of last 8, ≤50 ms per update, jump above 1 s) each update applies only 25 % of the remaining error. Without it the estimate wandered 29 ms peak-to-peak under 25 ms + 0..40 ms jitter (unit test); with it 16 ms, below the 30 ms drift dead band. This is the "smooth changes" of §7, not a protocol change.
- Pong timing: the client stamps `System.nanoTime()` when the payload is decoded on the network thread, so main-thread delay does not inflate RTT. Fabric runs server payload handlers on the server thread, so the server's pong time includes up to one tick of queueing; the min-RTT filter selects the samples with the least queueing.
- Hello timing: sent on `ClientPlayConnectionEvents.JOIN` when the server already announced `minetv:main` (Fabric), otherwise on `ServerboundPlayChannelEvents.REGISTER` (Paper announces channels after join). No Hello is sent to servers without MineTV.
- FFmpeg via FFM (M3), see §2. Struct offsets are hard-coded for FFmpeg 8.1 and guarded by the major check and a default-value self-check; AVCodecContext is never touched by offset (`pkt_timebase`, `threads`, `skip_frame` go through `av_opt_set*`).
- A/V offset metric: for each newly shown frame, `frame PTS − master clock` at the moment it is picked. The rule "newest frame with PTS ≤ clock + ½ frame" makes the ideal range −frame…+½ frame, and the 60 Hz render loop puts the mean at about +5…+13 ms; |offset| is bounded by one render interval (16.7 ms) when nothing is late.
- Master clock smoothing: OpenAL reports the play offset in mixer-period steps; `SmoothedClock` extrapolates with `nanoTime` and pulls 8 % of the error per sample, snaps above 60 ms (seek/underrun/device change), and freezes while paused or starved.
- Hello capability bit 0 is set when FFmpeg has finished loading by join time (loading takes 0.2 s from cache, 2.4 s on first extraction, and starts at client init).
- M3 scope limits, done in later milestones: seeking by a new playback revision reopens the player when the error exceeds 1 s (accurate in-place seek and drift control are M4); SPATIAL uses the spatial gain curve but no positioning (M6); per-screen/MineTV volume = 100 % until the settings exist (M6); hardware decoding and the real distance/active-screen limits (96-block guard for now) are M7.
- M4: avfilter-11 is now bundled (7th DLL) and part of the major check, for `atempo`. OpenAL queue reduced from 32 to 16 buffers so compensation and seeks take effect sooner. Each audio chunk records its media duration, so the clock advances at speed × real time.
- M4: revision change → seek when |error| ≥ 200 ms; below that compensation (≤ 4 %) closes the gap in < 1 s without an audible jump.
- M4 scope limits: ClientSetting VOLUME/QUALITY/SUBTITLES/AUDIO_TRACK are parsed and kept but applied in M6; live streams (`live = true`) follow the edge in M5; decoding stays software until M7.
- Sync test (`./gradlew syncTest`): a dedicated Fabric server (Loom run `syncServer`, offline-mode, flat world, port 25577) and two clients (`syncClientA`/`syncClientB`, nicknames SyncA/SyncB) are launched from argument files written by `prepareSyncLaunch`; `SyncOrchestrator` serves the media over HTTP with Range, drives the server console and parses the `[SYNC]` lines (INFO with `-Dminetv.syncLog`). On one machine the server time is wall time, so `serverNow − wallMs` in each line also measures the clock-sync error. `-Dminetv.synctest.server=paper` runs the same scenario against Paper + the plugin.
- M4 fix found by the sync test: after `alSourceStop` an OpenAL source is STOPPED, and a STOPPED source reports every queued buffer as processed, also buffers queued later that never played. After the first in-place seek the output unqueued each chunk right after queueing it, never started, and the clock ran at decode speed. `flush` and the underrun path now `alSourceRewind` the source to INITIAL. The unit tests could not catch it (they use `SilentAudioOutput`); the in-game two-client test did.
- M4: holes in the audio timestamps (forward gaps of 20 ms … 2 s, e.g. the 424 ms hole at each seam of a stream-copied concatenation) are played as silence, so the audio clock stays on the timestamps and with the video; backward jumps and gaps above 2 s are timestamp resets and re-anchor. Before the fix the clock jumped 0.4 s ahead at each seam of the 30-minute test file and compensation needed 10 s to return.
- M4 test harness: the sync-test clients set `inactivityFpsLimit` to `minimized` (vanilla drops to 30 fps after a minute without input). The Paper plugin stores the wand tag under `custom_data.PublicBukkitValues`, the built-in server at the top level; the test client accepts both.
- Sync test metric (after M4): drift is evaluated against the timeline at the true server time (one machine, one wall clock), so clock-sync error counts against the ±80 ms target; client B can go through `LatencyProxy` (delay ± jitter per direction, in-order).
- Client clock for §7 is the monotonic clock (`System.nanoTime()/1e6`), never wall time, so OS clock adjustments cannot cause jumps.
- **M5, deviation from MOD_PROMPT §3 "FFmpeg HTTP options":** FFmpeg's own HTTP/TLS stack is not used at all. avformat-62.dll from the bytedeco build links OpenSSL 3.5.7 statically; two FFmpeg HTTPS connections on different threads (video + audio input of a DASH pair, or two screens) corrupted the native heap within minutes (0xC0000005 in jvm.dll, 0xC0000374 heap corruption, 0xC0000409, no hs_err; reproduced repeatedly, never with plain HTTP). Every network read now goes through the JDK `HttpClient` (`HttpSource`), handed to FFmpeg as a custom AVIOContext for the top-level input and through `io_open`/`io_close2` for nested resources (HLS playlists, segments, byte ranges from the `offset`/`end_offset` options). What the FFmpeg options were meant to give is kept: browser user agent and per-source headers; reconnect = up to 3 retries resuming at the current byte position; `rw_timeout` = a 15 s stall watchdog; connect timeout 10 s. HLS demuxer options `http_persistent=0` and `http_multiple=0` (persistent mode asserts on a non-FFmpeg AVIOContext). Non-http URLs inside playlists (`data:`, `file:`, encrypted keys) are refused with EPERM.
- M5: googlevideo throttles open-ended range requests to ~0.75 MB/s; bounded ranges get the full rate (~11.7 MB/s measured). `HttpSource` requests 8 MiB ranges and opens the next one when a range ends. Before: 1080p start 4–5 s and A/V −1.3 s from starved video; after: start 0.2–0.5 s.
- M5: per-open FFM arenas are confined (closing a shared arena handshakes with every thread and crashed while another input thread sat in an FFmpeg upcall); upcall stubs (read/seek/io_open/io_close2/interrupt) are created once in the global arena and find their object through an id in `opaque`.
- M5: decoders are opened synchronously on the input thread and shut down before the format context is closed (a decoder used to read `codecpar` of an already closed context).
- M5: quality steps use the short side of the picture (`VideoVariant.quality()`), so a vertical 1080×1920 Short is "1080p" as on YouTube; the decode cap box is rotated for portrait video.
- M5: HLS audio choice prefers widely decodable codecs (AAC/Opus/MP3) on a tie (Apple's test stream otherwise picked AC-3).
- M5: audio start gate: when video and audio both exist, the audio output stays paused after an open or seek until the first video frame of that generation is published (max 3 s). Without it the audio clock ran ahead while a 1080p60 decoder was still catching up and the first ~50 ms of frames were 170–400 ms late.
- M5: live sync target = `serverNow − liveLatencyTarget` (8 s, `-Dminetv.liveLatencyMs` until the M6 config) on a PDT timeline with an epoch of the previous whole hour; the same DriftController corrects it; without PDT the feed's own continuous time is used.
- M5: YouTube through NewPipeExtractor (visionOS client streams): video-only adaptive streams + separate audio (all language tracks, ORIGINAL/DUBBED/DESCRIPTIVE), muxed only if nothing adaptive exists; TTML captions rewritten to `fmt=vtt`; expiry from the URL's `expire=`; live through the HLS manifest. Errors map to `minetv.error.{age_restricted, private, region_blocked, members_only, unavailable, not_live, bot_check}`.
- M5: Twitch is own code in `media.resolve.twitch`: GQL `streamPlaybackAccessToken`/`videoPlaybackAccessToken` (web client id, raw queries), usher master playlists (`supported_codecs=avc1`), clip `playbackAccessToken` + `videoQualities` (signed MP4). Token `authorization.forbidden` → region error; offline channel → `not_live`; usher 403 on a VOD → `members_only`. Ads and `EXT-X-DISCONTINUITY` are played as delivered; no ad blocking.
- M5: `Hello.capabilities` bits 1 and 2 are always set (both resolvers are in the jar); the playlist size limit comes from `HelloAck.playlistImportLimit`.
- M5, follow starts (found by the two-client live test): (1) the 3 s start-gate window now counts from the moment the input is open, not from player construction (a 2 s Twitch open used most of it up); (2) in a following start the first audio chunk is held on the audio thread until the video has published its first frame, and audio overtaken by the moving target meanwhile is discarded, so audio no longer starts late by the gate wait; (3) the learned follow lead is measured once the clock advances, not on the frozen head of a queue that has not started. Before: client B joined a live stream 0.55–0.63 s behind and needed 14–16 s at 4 % compensation; after: 3 s.
- M5, live latency: the shown latency is `max(liveLatencyTarget, 3 × median segment duration)`. YouTube live uses 5 s segments whose newest one ends 1.5–6.1 s before now (measured); at 8 s the feed starved every 3–4 segments (clock −0.6…−0.9 s, re-seeks). The median comes from the playlist read at resolve time (`ResolvedMedia.liveSegmentMs`), so all clients choose the same latency: Twitch (2 s segments) stays at 8 s, YouTube live becomes 15 s. Client-side only, PROTOCOL unchanged.
- M5: `ScreenTargets` still skipped non-DIRECT and live items (an M4 placeholder); removed — found by the in-game live test.
- M5: logged URLs drop the query, every path segment between the second and the last, and long segments (YouTube manifest paths carry `/ip/<client IP>/`, Twitch playlist paths carry the token).
- Sync test: scenario `live` (`-Dminetv.synctest.scenario=live -Dminetv.synctest.liveUrl=<url>`): no media server; A plays the live URL, B joins 20 s later, then 4 × 30 s steady windows. Drift = shown PDT − (true server time − latency), so A−B is the PDT divergence of the two clients.
- M5 deviations approved by the user: JDK HttpClient instead of FFmpeg's HTTP; live latency `max(liveLatencyTarget, 3 × median segment)`. In M6 the option is labelled as a minimum and `/mtvclient debug` shows the actual latency, the target and the minimum.
- M6, menu: `MineTvMenuScreen` with five tabs (Player, Queue, Video, Audio, Screen) on 26.2's `TabManager`/`MenuTabBar`. Opened only by the server's `OpenMenu` (Shift + right-click on a screen block sends `OpenMenuRequest`; the client returns FAIL so no use-item packet follows). Every action is a protocol packet; controls the player may not use are disabled with the reason as a tooltip (`ui.MenuRules`, unit-tested). The menu is not a pause screen: in singleplayer a pause would freeze the local players while the integrated server's timeline keeps running.
- M6, playlist import: a playlist URL in the Player/Queue field asks "Replace / Append / Cancel"; items are sent as `QueueEdit` ADD batches (or REPLACE) up to `HelloAck.playlistImportLimit`.
- M6, delete: PROTOCOL has no delete packet, so the Screen tab's "Delete screen" asks for confirmation and then runs `mtv delete --screen <uuid>` + `mtv confirm` as commands. PROTOCOL unchanged.
- M6, personal settings: quality, subtitles, audio track and volume are per player per screen (`screens.json`, keyed by server), applied on `ClientSetting` and from the menu.
- M6, seamless switch (quality / audio track): a candidate player opens the new plan as a follow start at the current target with gain 0 and its own DriftController; its frames are decoded and dropped. After 3 ticks within the 30 ms dead band it replaces the old player, whose gain ramps to 0 in 50 ms (cross-fade) before it closes 150 ms later. Timeout 20 s → toast, the old player keeps going. **Deviation:** MOD_PROMPT asks to keep the audio running when only the video changes; we replace both inputs and cross-fade the identical audio within ±30 ms instead (simpler, same audible result).
- M6, subtitles: WebVTT (whole file) and HLS WebVTT for VOD (segments within −10…+60 s of the position, nearest first); text subtitle streams embedded in the media (SRT/ASS/mov_text/WebVTT) are routed from the demuxer. Live HLS subtitles are out of scope. Invisible format characters (Cf/Co/Cn) are stripped — they rendered as hex boxes.
- M6, audio: SPATIAL places the OpenAL source at the nearest point of the screen (smoothed); NORMAL uses the distance falloff only. Gain = master × MineTV volume (0–100 %) × personal volume (0–200 %) × falloff, clamped to OpenAL's `AL_MAX_GAIN` 2.
- M6, options: `MineTvOptionsScreen` (`/mtvclient options`, and ModMenu 20.0.5 — the version for 26.2 — as a compile-only, optional dependency). `hardwareDecoding` and `maxActiveScreens` are stored now and applied in M7; `maxRenderDistance`, decode cap and live latency apply at once.
- M6, wand: the client draws the selection outline (green = valid, red = invalid, with the reason above the hotbar).
- M6 fix (found by the rapid-switch test): YouTube 240p (426 px wide) corrupted the native heap (`0xC0000374`, the JVM died without hs_err). swscale's vector output runs past `width·4` and past the last row, and `VideoFrame` held exactly `w·h·4` bytes with a `w·4` stride. Pre-existing since M3, it only showed once 240p was chosen. Final fix (after review): frame buffers follow FFmpeg's rules (`FrameLayout`): 64-byte aligned start, stride `FFALIGN(w·4, 64)` as `av_image_fill_linesizes`/`av_image_get_buffer_size` with align 64, `AV_INPUT_BUFFER_PADDING_SIZE` (64) after the last row, and that stride is what `sws_scale` gets. Blaze3D's `writeToTexture` has no row length, so the texture is `stride/4` wide and the quad's `u` is scaled by `w / (stride/4)`; the last column is repeated into the first padding column so linear filtering at the right edge does not pick up stale bytes. Tests: `PlayerLogicTest.frameBuffersFollowFfmpegAlignmentRules` and `FrameScaleTest` (real swscale, yuv420p and nv12, 426×240, 854×480, 1080×1920, 1366×768, 1×1 and downscales, a 4 KiB canary after the buffer stays intact, colours checked), `SwitchStressNetworkTest`. Checked in game at 240p on OpenGL and Vulkan.
- M6 fix (found by the switch sync test): with separate video and audio inputs, the input that did not fail could overwrite the other's HTTP 403 in `MediaPlayer.httpStatus`, so an expired audio URL was never re-resolved (B sat on a failed player for 25 s). The first 4xx is now kept.
- M7, hardware decoding: `HardwareDecoder` creates one shared D3D11 device (`av_hwdevice_ctx_create`, type d3d11va) and attaches it to a video decoder whose codec offers `AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX` for it (`avcodec_get_hw_config`); FFmpeg's default `get_format` then picks `AV_PIX_FMT_D3D11`. `hw_device_ctx` has no AVOption, so its offset is derived from `hwaccel_flags` (`av_opt_ptr`) − 8 and verified (`extra_hw_frames` at +4, both pointer slots NULL before opening). Frames are copied to NV12 with `av_hwframe_transfer_data`, then go through the usual `sws_scale` → RGBA. Fallback to software: device creation fails, the codec has no d3d11va config, opening fails (retried in software at once), or a transfer fails while decoding (a software decoder is opened and starts at the next keyframe). The debug overlay shows `d3d11va (GPU)` or `software (<reason>)`.
- M7, tests: creating a D3D11 device kills Gradle's test worker JVM (0xC0000409 inside `av_hwdevice_ctx_create`) although the same code works in the game, in a plain JVM and in a JVM started by the worker; `HardwareDecodingNetworkTest` therefore runs the GPU cases in a child JVM and parses its `RESULT` line.
- M7, activity (MOD_PROMPT §6): `ScreenTargets` now keeps screens within max(`maxRenderDistance`, audio radius); `ScreenActivity` builds the camera's view pyramid (`ViewCone`, camera FOV and aspect + 10° margin, screens seen from behind are out) and `ActivityPlanner` decides per screen: VIDEO for the nearest `maxActiveScreens` in view within `maxRenderDistance` (2 s grace after leaving the view); AUDIO_ONLY when within the audio radius, or in view but over the limit (drawn black with "Inactive: screen limit reached"); otherwise OFF — the target is dropped and the player released (decoders, OpenAL source, texture), LOCAL state survives as before and SHARED/BROADCAST position comes from the timeline when it returns.
- M7, audio-only mode in the engine: video packets are not decoded; the video thread takes them as the audio clock reaches them (so the demuxer keeps its usual 3 s lead instead of reading ahead on audio alone) and keeps those since the last keyframe (limits in M8: `videoResumeKeepMb` 32 MB / `videoResumeKeepSeconds` 10 s). On re-enable it decodes that group at full speed and discards the frames before the clock, so the picture is back in tens of milliseconds; the decoding still starts at a keyframe as §6 requires, it just does not wait for the next one. If no complete group was kept, it starts at the next keyframe.
- M7 fix (found by the leak test): Fabric's `ClientPlayConnectionEvents.DISCONNECT` runs on the network thread; `closeAll()` released the video textures there, `GlStateManager._deleteTexture` failed off the render thread and `TextureManager.safeClose` only logged a warning — 3 GPU textures per playing screen leaked on every disconnect (≈ 107 MB per world change with 6 screens). `closeAll()` now always runs on the client thread.
- M7, Iris: a shader pack draws only the pipelines Iris knows; ours (text-shader based) was drawn outside the pack's buffers and vanished under Complementary. `IrisCompat` assigns it through `IrisApi.assignPipeline` (reflection, Iris stays optional) to `EMISSIVE_ENTITIES` — unlit and colour-true at day and night; `BEACON_BEAM` and `ENTITIES` stay invisible, `TEXTURED` is washed out (screenshots in `docs/reports/m7/screenshots/compat-*`). Override for tests: `-Dminetv.irisProgram=<IrisProgram>`.
- M7, versions for the compatibility runs (test run dirs only, nothing is bundled): Sodium 0.9.4 alone; Iris 1.11.4 (the newest for 26.2) with Sodium 0.9.2 — Sodium 0.9.4 declares `breaks iris <= 1.11.4`. Iris 1.11.4 is OpenGL-only: on the Vulkan backend it aborts the game in `IrisRenderSystem.<clinit>` (`glGetInteger` without a GL context) before MineTV draws anything.
- M8, keep limits for the instant video return: client settings `videoResumeKeepMb` (32, 0–256) and `videoResumeKeepSeconds` (10, 0–60), in the options screen and `client.json`, passed through `MediaPlayer.Options.resumeKeepBytes/Us`. When the kept packets since the last keyframe exceed either limit (bytes, or pts span from the keyframe), they are freed and the video resumes at the next keyframe, as §6 describes. `MediaPlayer.lastResumeReplayed()` tells which way the last resume went (packets replayed, or −1).
- M8, d3d11va memory (`HwMemoryProbeTest`, six 1080p h264 decoders, private bytes and the per-adapter "GPU Process Memory" counters): FFmpeg's pool = 4 + 16 refs + `extra_hw_frames` + frame threads; with automatic threads (13) that is 33 surfaces of 1920×1088 per decoder, and the frame threads also held ~1.2 GB more private memory than one thread, growing per open/close cycle (peaks 1.85 → 2.09 → 2.41 GB) — the reported 1–2 GB jumps. Hardware decoders now run one thread (pool 20; 1080p60 still decodes 59.8 fps). Second finding — `hw_frames_ctx` lifetime: after `avcodec_free_context` the pools stayed in video memory (313–385 MB of 6 decoders) because Direct3D 11 defers destruction until the immediate context is flushed and the shared device sees no more work; `HardwareDecoder.releaseDeferred()` calls `ID3D11DeviceContext::Flush` (vtable entry 111) under FFmpeg's device lock after a hardware decoder is freed → 25 MB left. The default device is adapter 0 (the discrete GPU here). `hardwareDecoding` stays off by default (as asked; the tooltip explains that frames are still copied back to RAM, so it does not always save CPU). Diagnostics: `-Dminetv.hw.threads`, `-Dminetv.hw.adapter`, `HwMemoryProbeTest` (`-Dminetv.test.hwmem=true`).
- M8, leak in screen create/delete cycles (200 cycles in the game, NMT, Windows `HeapSummary`, isolated runs — `docs/reports/m8`): native memory grew 1.37 MB per cycle with no plateau. Not the JVM (NMT flat), not textures, OpenAL or the screen lifecycle (isolated runs flat), and the process heaps — where FFmpeg's `av_malloc`, OpenAL Soft and the JVM's malloc live — show no growth of live allocations. The cause was FFmpeg's automatic frame-thread count (cores + 1 = 13) per software decoder: memory freed by those threads stays in a fragmented C heap. Software video decoding now uses `min(4, cores)` threads (`-Dminetv.video.threads` overrides it): 1080p60 still decodes at 59.9 fps, growth 0.46 MB per cycle over cycles 100–200. That remainder exists only on OpenGL (Vulkan: flat) and lies outside the heaps and the JVM, i.e. in memory the OpenGL driver allocates itself; synthetic texture cycles did not reproduce it, so this attribution is by elimination. Diagnostics added: M7Test `parts` (`-Dminetv.m7.part=texture|audio`, `-Dminetv.m7.uploads`), `-Dminetv.m7.noMedia`, `-Dminetv.m7.nmt` (nmt.csv with private bytes, JVM committed, heap in-use and committed), EngineLeakNetworkTest `-Dminetv.test.nmt`, `-Dminetv.test.leakResolve`, OS handle/thread counts.
- M8, jar: `THIRD_PARTY_NOTICES.md` is packed into the jar next to `LICENSE_minetv` (the LGPL FFmpeg binaries ship with their notice).
- M8, Twitch VOD test: the URL comes only from `-Dminetv.tw.vod`; without it the case is skipped (it no longer depends on who is live).
- M8, reports: `build/m7` → `docs/reports/m7` (CSV, charts and their scripts, screenshots as JPEG q82 26.8 → 2.9 MB, three logs with local paths removed; `.gitignore` keeps `docs/reports/**/*.log`).
- M8, metadata: `fabric.mod.json` — `GPL-3.0-only`, `environment: *`, depends (fabricloader, fabric-api, minecraft, java ≥ 25, fabric-permissions-api-v0), suggests (sodium, iris, modmenu), empty contact links for the owner to fill.
- M7, measurement tools: `M7Test` (`-Dminetv.m7=stress|worlds|screens|shots`, CSV per second in `<run dir>/minetv-m7/`), `EngineLeakNetworkTest`, `HardwareDecodingNetworkTest` (Twitch 1080p60 software vs d3d11va), dedicated server run `runServerCheck` with `-Xlog:class+load`.
- v2, rotation (PROTOCOL §11.1): `ScreenGeometry` turns its frame (right/up axes) by the rotation, so fit (swapped aspect), overlays, subtitles and hit tests follow without knowing about it. Floor/ceiling rotation 0 = top to the north; a clockwise quarter turn moves the top onto the right axis (east for UP, west for DOWN); `FacingResolver.defaultRotation` points the top along the creator's yaw rounded to N/E/S/W (a test checks it against the geometry for every yaw and both facings). Saves without `rotation` (beta.1) load as 0.
- v2, queue (§11.3) in `PlaybackEngine.retireCurrentLocked`: ALL moves the item to the end, otherwise it is removed — the same for autoplay, NEXT, JUMP_TO and the ERROR skip. ONE acts only at the natural end of the item (restart); a manual NEXT/JUMP_TO under ONE removes it as with NONE (§11.3 as updated after beta.2; beta.2 first kept it). The next item is the one that took the old place, wrapping to the start when items remain before it; the screen goes IDLE only when the queue is empty. Shuffle picks uniformly among the other items (the old "played" set is gone). Every move that changes the queue also sends `QueueState`.
- v2, PREV: denied with `nothing_playing` when nothing plays; otherwise restarts the current item at 0 (a paused item stays paused); in LOCAL the server changes nothing and the mod restarts locally (menu, and `/mtv prev` sends `LOCAL_SEEK 0` to a mod player); on a live item it does nothing.
- v2, SET_MODE: the menu sends its shown local position when leaving LOCAL (not for live items); the server clamps it to the known duration. `/mtv mode` sends -1 (start at 0).
- v2, restart (§11.4): SHARED non-live → PAUSED at the saved position; BROADCAST → PLAYING at the saved position; live → PLAYING at the edge; LOCAL → PLAYING at 0.
- v2, disconnect audio: Fabric fires `ClientPlayConnectionEvents.DISCONNECT` from `Connection.channelInactive` (Netty thread) or `handleDisconnection`; `Minecraft.disconnect()` calls `dropAllTasks()` before closing the listener. The beta.1 handler queued the cleanup with `client.execute`, so when Netty reported the closed channel before the client thread reached `dropAllTasks()`, the cleanup was discarded and the players kept decoding and playing in the title screen. Now the handler stops and deletes every MineTV OpenAL source at once on the calling thread (`OpenAlAudioOutput.closeAllNow`, synchronized per output, writes refused afterwards) and requests the release, which the next client tick performs; the tick also releases players whenever there is no level (safety net for any path). `CLIENT_STOPPING` does the same. `ScreenPlayers.closeAll()` is client-thread only (it used to re-queue itself with `execute`, which can be dropped the same way). Reproduction: M7Test `worlds` with `-Dminetv.m7.leave=race` (channel closed, 300 ms, then `disconnectFromWorld`) or `kick`.
- v2, LIVE badge: no longer drawn on the screen (it also hid the subtitles of live streams, which are drawn only without an overlay); the menu title row and `/mtvclient debug` still show it.
- v2, too-large selection: the client drew its own red line with the problem key above the hotbar in addition to the server's action-bar message; the client line is gone, the server's detailed message (`maximum <w>×<h>`) is the only one, as with the plugin.
- beta.3, native crash on player churn (the user's EXCEPTION_ACCESS_VIOLATION in `jvm.dll`, JUMP_TO + pause): the root cause was **not** found; what was checked is below. Fixed on the way: (1) FFmpeg's interrupt callback is now the C library's `strlen` on a per-player byte flag instead of a Java upcall stub — with the upcall, opening and closing HLS players crashed the JVM within 100–250 cycles (0xC0000005 / 0xC0000409 / 0xC0000028 / 0xC0000374, no hs_err), with `strlen` 2 × 300 cycles of local HLS did not; (2) `FfmpegHttpIo.Session.close()` removes its entry only if it is still its own (`remove(key, value)`): a new player can get the same `AVFormatContext` address and lost its session to the old player's late close; (3) `HttpSource` retries a connect up to 6 times (25–400 ms back-off, not for HTTP status errors) — the JDK client reused stale keep-alive connections and failed ~40 % of quick reopens with "header parser received no bytes"; (4) `HttpSource`'s stall watchdog removes a cancelled timer at once (`setRemoveOnCancelPolicy`): the executor kept every cancelled per-read timer queued for its 15 s delay, each holding its source with the stream and buffers — 11 253 queued timers alive after 150 stress cycles; in the game every closed source stayed reachable for 15 s. `PlayerChurnStressTest` (`-Dminetv.test.stress=true`, 500 cycles of JUMP / NEXT / quality switch with a pause 0–500 ms later, frames held across a close) runs for MP4: 3 × 500 cycles, 0 failed, 2 160–3 921 frames shown, 0 player threads and 0 HTTP streams left, live `byte[]` flat at 12 MB. Its first runs ran out of the 512 MB test heap because of the test's own server — `com.sun.net.httpserver` read each 57 MB file whole per request and kept every connection a player dropped mid-response in `ServerImpl.allConnections` (518 entries with 128 kB buffers, sockets already closed); it now uses a small socket file server that streams in 64 kB chunks. Its HLS cases are `@Disabled` because they still crash. Checked and excluded: pause, seek, `Thread.interrupt`, `getAllStackTraces`, GC (crashes with no GC or safepoint logged; also with SerialGC), stack size (`-Xss8m`), stack alignment at the callback (rsp & 15 = 8, correct), XMM6–15 across upcalls (preserved), FfmpegHttpIo (local HLS files without our I/O still crashed with the upcall callback), our upcall stubs alone (11 936 threads × 119 M upcalls without FFmpeg: no crash). It does not crash with `-Xint`, `-XX:TieredStopAtLevel=1` or `-XX:-TieredCompilation` (300 cycles each). Remaining: HTTP HLS still crashes in the stress test through the `read` / `io_open` upcalls of `FfmpegHttpIo` (HLS demuxer + Java upcalls + tiered JIT); HTTP MP4 2 × 300 cycles did not. A further fix would move HLS I/O off upcalls (FFmpeg's own HTTP or a native ring buffer). The 3 reopens of the paused screen in the user's log were releases by `ActivityPlanner` (screen out of view and beyond the audio radius while the selection points were placed), not failures; a grace period before OFF would avoid them.
- beta.3, Twitch stintik (author and title shown, no picture): the channel's media playlists are fMP4 (`EXT-X-VERSION:6`, `EXT-X-MAP`, `emsg` boxes; already handled by `LiveHlsFeed`), but their newest segment's `EXT-X-PROGRAM-DATE-TIME` lagged real time by ~25 s (edge ≈ now on TS channels). The live target `serverNow − latency` (8 s) was past the playlist edge, so the feed started at the newest segment and every frame was dropped as "before the target" — forever. Not the cause: codecs (the master playlist is H.264 only, also with `supported_codecs=av1,h265,h264`), the token (`forbidden=false`, no geoblock, `mature=false`, `subscriber=false`), decoding (FFmpeg CLI decoded init + segments: h264 Main 1920×1080 60 fps + aac). Fix, first version (tag moved off it): the lag of one playlist snapshot, rounded up to segments + two segments — not the same on every client: a snapshot's lag holds the 0…1 segment phase of its fetch time (25.1–26.9 s on the local copy) and was converted with a clock offset that moves every tick, so clients could pick latencies a segment apart. Final: `HlsResolver.publishDelayMs` — when a snapshot is more than one segment + 1 s late, the playlist is polled every 200 ms until the next segment appears, and the delay is taken at that moment (24.9–25.03 s measured on two clients; under that threshold the snapshot lag is kept, it cannot change the result). `ResolvedMedia.livePublishDelayMs` keeps it on the local clock; `ScreenPlayers` moves it to server time with the clock offset once, when it chooses the latency: `LiveLatency.required` = max(target, 3 segments, and if the newest segment can be older than that, delay + segment + 1.5 s rounded **up to a multiple of 5 s**), then `LiveLatency.sticky` — a latency chosen for the stream URL is kept unless the requirement exceeds it or fell by ≥ 10 s; per player it is fixed until a new resolve or a change of the minimum (it used to be recomputed every tick). Channels without a late playlist keep 8 s. Residual risk: two clients whose delay estimates (±0.1–0.3 s) straddle a 5 s step still differ by 5 s; that needs the server to own the latency (docs/PROTOCOL_BACKLOG.md §1, deferred to the next protocol version).
- beta.3, codecs: `VideoCodecs` maps manifest codec strings to families; the client registers the families the loaded FFmpeg decodes in software (`VideoDecoders.probe`: bundled build h264, hevc, vp9, vp8, av1 = libaom-av1; no dav1d). `PlaybackPlan` drops variants of other families (unknown codec strings stay, FFmpeg decides); at equal height and fps the order stays H.264 → HEVC/VP9 → AV1. A source whose video variants are all undecodable shows `minetv.error.unsupported_codec` (no audio-only fallback). FFmpeg's native `av1` decoder is hardware-only, and `avcodec_find_decoder(AV1)` may return it: software decoding now opens libdav1d/libaom-av1 instead, and with hardware decoding on, a failed d3d11va attach (the bundled build has no d3d11va AV1) reopens in libaom. Usher gets `supported_codecs=h265,h264` when HEVC decodes (else `h264`; it was `avc1`); AV1 is not requested — libaom is too slow for live 1080p60.
- beta.3, errors: a Twitch token refused for entitlements (sub-only stream) and a 403 VOD show `minetv.error.subscribers_only`; geo-blocks stay `region_blocked`. A mature mark (`mature` in the token) does not refuse the token and gets no own key; not tried on a mature channel. A player that should show video and has shown no frame for 20 s (`-Dminetv.noPictureMs`) gets the overlay `minetv.overlay.no_picture[_live]` + `no_picture_hint` instead of a black screen or endless "Loading", with one WARN in the log per open.
- beta.3, live latency minimum (deviation from MOD_PROMPT §4, where `liveLatencyTarget` is the client's for every mode): SHARED and BROADCAST screens use `ClientConfig.DEFAULT_LIVE_LATENCY_MS` (8 s) as the minimum on every client and ignore `liveLatencyTarget`; it applies to LOCAL screens only (`ScreenPlayers.liveLatencyMinimum`; the dev property `-Dminetv.liveLatencyMs` overrides both). Two clients with different settings used to show the same stream seconds apart. The sticky latency per stream is kept per minimum too, so a value chosen in LOCAL does not carry over to SHARED. The option's label and tooltip say "LOCAL". The server-chosen latency is deferred (docs/PROTOCOL_BACKLOG.md).
- beta.4, i18n: English is the main language. README.md and THIRD_PARTY_NOTICES.md are English; the Russian versions moved to docs/ru/ (cross-linked). PLAN.md and docs/reports stay as they are (internal). Ten languages, client (`assets/minetv/lang/<xx_yy>.json`) and server (`minetv-server/lang/<xx_YY>.json`): en, ru, uk, de, fr, es, pt_BR, pl, zh_CN, ja; all but en and ru are machine translations (README says so and asks for GitHub issues).
- beta.4, server messages per player: `Localization` loads every `config/minetv/lang/*.json` and renders each message in the receiving player's client language (`ServerPlayer.clientInformation().language()`); `LanguageMatch.resolve`: exact locale → another country of the same language, bundled first (de_at → de_DE, pt_pt → pt_BR, es_mx → es_ES, zh_tw → zh_CN) → the configured `language` → en_US; the console uses the configured one. Default `language` is now `en_US` (was ru_RU; deviation from MOD_PROMPT, which follows the plugin prompt's "Russian default"; decided by the user). The rule, the 10 bundled names and the `values.*` keys are the same as in the plugin (coordinated with the plugin session).
- beta.4, server texts identical to the plugin's: every shared key of `minetv-server/lang` is taken from the plugin's `lang/*.yml` (1.0.0-beta.3), except `cmd.info` (the mod's shows the rotation) and `join.download-link` (the mod's MiniText has no `<download_click>`; same text, `<click:open_url:'<url>'>`). New keys from that alignment: `values.enabled/disabled/live`, `values.state.*`, `values.facing.*` (words that were hardcoded English in /mtv info, list, created, flipped, the queue listing); `cmd.rotated` now names the screen; `cmd.prev` says the current item restarts (it does); `reasons.denied.live` covers pause, seek and speed. Client: `/mtvclient status` lines "HelloAck: …" and "FFmpeg: loaded/unavailable/loading" moved to `minetv.status.limits` / `ffmpeg_*`. Left as literals on purpose: debug HUD and `PLAYERS.describe()` lines (technical, like F3), raw FFmpeg/resolver error details under a translated headline, command tokens (`on/off`, mode/loop/fit names as typed in commands).
- beta.4, menu layout: the rotation button (beta.2) was drawn over the owner label on the Screen tab; it now takes the right half of that row. The volume note on the Audio tab wraps (German ran off the screen).
- beta.5, crash on Minecraft 26.3/26.4 (`@Mixin target …EnderMan$EndermanTakeBlockGoal was not found`): `depends.minecraft` was `>=26.2`, so Fabric started the mod on versions it was never built for. It is now `~26.2` (26.2.x): on another version Fabric shows its "incompatible mods" message naming the required version. Supporting a newer version means building and testing on it, then widening the range.
- beta.5, optional mixins: `minetv.mixins.json` is `"required": false` with `defaultRequire: 0`, so a missing target class, method or injection point never stops the game. The config plugin `MineTvMixinPlugin` records each applied mixin and checks in the target's bytecode that every `minetv$…` handler is called; at start-up `MineTV` loads each target class and logs one warning per protection that did not hook in ("protection against endermen is not available on this Minecraft version").
- beta.5, endermen without the inner goal class: `EnderManMixin` hooks the public `EnderMan.setCarriedBlock`. `LevelMixin` remembers (per thread) the screen block whose replacement it refused; a pickup of the same block type in the same tick, same level, within 5 blocks is the rest of the take-block goal (which ignores the failed `removeBlock`) and is refused, so nothing is duplicated. `EndermanTakeBlockGoalMixin` is gone.

- beta.6, native crash on a live stream's end / removal (`avformat-62.dll+0x5f929`, reading 0xffffffffffffffff in `avformat_close_input`, stack `Ffmpeg.closeInput ← Input.closeOpened ← Input.main`, threads "MineTV demux" and "MineTV demux (audio)"; user's hs_err_pid29060/32776, Folia + plugin, mod beta.5). Cause: a double `avformat_close_input`. A live seek (the drift controller's following SEEK, or any seek) makes `Input.loop` close its context and open a new one, but `Input.main` kept the first `Opened` in a local variable that only `loop`'s normal return updated. When the player was closed, `stop()` interrupted the demux thread; `liveRead` restores the interrupt flag, so the next `Thread.sleep` in `loop` (at the end of the stream, or with the packet queues full) threw `InterruptedException` out of `loop`, and `main`'s `finally` closed the stale first context a second time (and leaked the open one). In the registers of both crash files the context memory no longer starts with `av_class`. Every live item that ever re-seeked and was then released crashed: the stream ended (Report ENDED → the server moves on → release), the Twitch item was closed, or the playing item was removed. Fix: `Input.current` holds the context open right now (set to null before a close, to the new one after a reopen); `main` closes exactly that one; `Opened.closed` refuses a second close (logged, counted by `MediaPlayer.secondCloses()`). The order of the rest was checked and kept: `avformat_close_input` (custom pb not closed by FFmpeg) → `av_free(pb->buffer)` + `avio_context_free` → `FfmpegHttpIo.Session.close` (streams removed once from its map, `io_close2` for nested ones) → the confined arena with the read upcall stub; all on the demux thread.
- beta.6, adaptive "auto" quality (`media.resolve.AdaptiveQuality`, per screen in `ScreenPlayers.adaptive`, kept for the session): a stall is a buffering episode ≥ 300 ms while PLAYING (not opening, not seeking); 2 stalls within 60 s → one quality step down (`PlaybackPlan.qualitySteps`: distinct decodable heights up to the decode cap); 90 s without a stall → one step up (the top step removes the limit); a step down within 2 min of a step up doubles the wait (max 8 min), 10 min calm resets it; 15 s after a change nothing is decided and older stalls are forgotten. The limit only narrows `PlaybackPlan.choose`'s height for "auto"; the switch is the normal seamless candidate, so sync is unchanged. A failed adaptive switch shows no message and undoes a step up. A fixed quality from the menu is never adapted. `/mtvclient debug` shows "adaptive <= 480p".
- beta.6, log: "OpenAL context changed" was logged by every MineTV source on every write while the context was gone (22 lines on a device change); `ContextChanges` logs once per change ("gone", then "changed").
- beta.7, specific error on the screen: after the client's ERROR report the server turns the screen to `ERROR`, the client releases the playback, and the overlay used to fall back to the generic `minetv.overlay.server_error`. `ScreenPlayers.reportedErrors` keeps the key and detail this client reported per screen and item (resolver key, or `minetv.overlay.error` + FFmpeg text for a player failure); the ERROR overlay shows it, the generic text only for viewers who did not fail themselves.
- beta.7, skip notice: `PlaybackEngine.onError(ErrorListener)` is told (outside the lock) when an accepted ERROR report turns the screen to ERROR, with the tracking viewers and whether it skips or stops; `ServerRuntime.notifyError` sends `playback.skipped` / `playback.stopped` in each viewer's language, the reason from `playback.reasons.<key>` (the `[minetv.error.*]` prefix the mod puts in the report, `PlaybackEngine.reportedKey`), `unknown` otherwise. Chat, not action bar: the line stays readable. Protocol unchanged. beta.8 (agreed with the plugin, 1.0.0-beta.6): the listener's `skipping` is true only when another item exists (`queue size > 1`); a skip of the only item (loop NONE) just ends the queue and is announced as stopped. The skip itself is unchanged.
- beta.7, selection: `/mtv wand clear` and `/mtv deselect` (CREATE permission), Shift + right-click into the air with the wand (`UseItemCallback`; only when no block is within interaction range, because a right click on a block that passes also reaches the item use; a left click into the air never reaches the server). `ServerRuntime.clearSelection` forgets it and sends the empty `Selection` to a mod player; `/mtv create` uses it too. Wand lore line 3 names the shortcut.
- beta.7, YouTube links in commands: `server.source.YouTubeLinks` is the plugin's class (1.0.0-beta.5) with the shared cases file `src/test/resources/youtube-links.tsv`, copied byte for byte (never edit one copy). `classify` → PLAYLIST (`cmd.playlist-via-mod`), MULTIPLE_VIDEOS (`cmd.multiple-videos`), OTHER (`withoutPlaylist`, then added). Mod-only addition `playlistPage`: every PLAYLIST form is rewritten to `/playlist?list=<id>` for the menu's playlist import (`YoutubeResolver.isPlaylistUrl`).
- beta.7, menu: "Previous" → "⟲ From start" (`minetv.menu.restart`; §11.3 PREV always restarts); `MenuRules.restartBlock` (nothing playing, live, permission; LOCAL needs none) and `nextBlock` (disabled only when NEXT would just stop: the current item is the only one and loop is not ALL; with items above the current one NEXT wraps to the first, so it stays enabled). `MenuRules.movesAboveCurrent` (beta.7, ↑ only), since beta.8 `MenuRules.playNowAfterMove` (the same rule both ways): when a move puts another item above the current one — an item moved ↑ onto or above it, or the current item moved ↓ — the menu asks "Another video will start playing. Switch?"; "Yes" sends MOVE then JUMP_TO(the item now in that place: the moved item, or the one that took the current item's place) in order; "No" leaves the queue as it was.
- beta.7, picture depth: the manual check reported the picture "cutting through" textures (no screenshot). Not reproduced in vanilla OpenGL or Vulkan (blocks, a fence, an armor stand and a villager right against the face, stone flush beside it, straight on, grazing at 10 and 28 blocks). The depth buffer is `D32_FLOAT` with reversed Z (`DepthStencilState.DEFAULT` = GREATER_THAN_OR_EQUAL), so the 0.002-block geometric offset alone is resolvable far beyond the video distance; the pipeline's polygon offset (slope 1, constant 10, copied from text) is removed, because its slope term pulls the picture towards the camera at grazing angles, the one way it could show through geometry right in front. Overlay text keeps vanilla `POLYGON_OFFSET` (small, in front of the picture).
- beta.9, §11.5 reordering past the playing item (PROTOCOL.md as clarified by the user, behaviour only, protocol stays 2): `PlaybackEngine.move` switches only when an item from after the playing one is moved to or above its index (the moved item plays, at `to`) or the playing item is moved down (the item now at its previous index plays, at `from`); the new item starts from 0 (`setItem(…, PLAYING)`, like a jump, in every mode and state) and the old item is **not** retired. Moving an item from before the playing one (either way, even past it) or the playing item up switches nothing. Rule in `PlaybackEngine.switchIndexAfterMove`; the menu uses the same one (`MenuRules.playNowAfterMove`) to decide whether to confirm, and sends only MOVE. The first draft of §11.5 also read as "anything that changes which item sits at the playing index" (the plugin's first beta.7 did that); the user chose the narrow rule and rewrote §11.5 with examples. A beta.8 client still sends JUMP_TO after the MOVE: it targets the item already playing, so nothing more happens. `/mtv queue move` goes through the same engine method, without confirmation.
- beta.8, language file copies: `Messages.copyBundled` only created missing copies, so a copy froze the texts of the version that wrote it (new keys came from the bundled fallback, changed texts never). `LanguageFiles.sync` (called by `Localization.load`, so at start-up and on reload) applies `server.config.LangSync` to every bundled language's copy: a missing key is added; a line equal to the bundled text the copy was last synced from is replaced by the new text; any other line is the administrator's and stays. "Last synced from" is the snapshot `config/minetv/lang/.bundled/<language>.json` (the bundled file's bytes, written after each sync). Copies older than snapshots (≤ 1.0.0-beta.7) are compared with `minetv-server/lang-history/<language>.json`: every text the tags v1.0.0-beta.1…7 bundled per key, generated once from git and frozen (later versions rely on the snapshots). Keys the mod dropped stay; a copy that is not valid JSON is left alone. One INFO line per load when anything changed (added / updated / kept counts and the languages). The copy is rewritten through a temp file with Gson (pretty, no HTML escaping), so its formatting may change.

## 8. Verification log

### M1
- `./gradlew build`: compiles main + client source sets, 33 unit tests pass:
  - PROTOCOL.md §2 examples (`300 → AC 02`, `"hi" → 02 68 69`), VarInt/VarLong edge values, big-endian layout, string limits (chars and bytes, malformed UTF-8), enum ordinals of every §3 enum;
  - encode/decode round trip of every C2S (all 17 `ControlAction` argument kinds, all 5 `QueueOp`s, all 3 `ReportEvent`s) and every S2C packet; exact byte layout of `Hello` and `Control SEEK`; unknown ids reported separately from malformed data; trailing bytes rejected; C2S size limit enforced;
  - batching: `ADD` batches ≤ 32 000 B in order, `REPLACE_ALL` first, `QueueState` split and reassembled, stale revisions dropped;
  - clock sync: convergence under jitter, ≤ 50 ms steps, jump above 1 s, no oscillation (16 ms peak-to-peak with 0..40 ms jitter), §7 ping cadence.
- Dedicated server (`./gradlew runServer`, 2026-12-14): MineTV 0.1.0 loads, `initialised (protocol v1)`, server reaches `Done`, no class-loading errors, so no client classes are touched on the dedicated server. (The `No key layers in MapLike[{}]` error in that log is vanilla, from the flat world with empty `generator-settings`.)
- Client handshake in game (Hello → HelloAck, clock sync via `/mtvclient status`) still to be run with `runClient`.

### M2
- `./gradlew build`: 145 tests pass — the plugin's PacketCodecTest (57), ClarificationsTest (12), FakeClientProtocolTest (32), HelpersTest (8) run unchanged against the ported core; new: ClientHelpersTest (Batching ≤ 32 000 B / order / REPLACE_ALL first, QueueAssembler order-independent, stale and superseded revisions), ServerConfigLoaderTest (bundled file = documented defaults, empty file = defaults, Bukkit names, every clamp of the plugin's ConfigLoader), PermissionDefaultsTest (plugin.yml defaults, admin children, explicit values, meta limit parsing), StorageTest (JSON round trip, delete, 5 s timeline debounce, queue-only writes keep `savedAt`, shutdown flush), MiniTextTest (styles, unparsed placeholders, gradient, click/hover with URL placeholder, ru/en key parity, reason fallback), ClockSyncTest.
- Jar: `META-INF/jars/fabric-permissions-api-0.7.2.jar` bundled; `minetv.mixins.json` applies.
- Dedicated server (`runServer`, commands typed after `Done`): stored screens load one tick after start; `config/minetv-server.json` and `config/minetv/lang/{ru_RU,en_US}.json` created; `/minetv`, `/mtv list`, `/mtv info`, `/mtv info --screen nope`, `/mtv quality 720p`, `/mtv reload`, `/mtv seek 1:30` answer from the console with the expected ru_RU texts; clean stop.
- Still to run in game: wand selection, `/mtv create`, protection, particles for a vanilla client, mod handshake against the built-in server.

### M3
- `./gradlew build`: 167 tests pass. New: PlayerLogicTest (frame pick/drop rule, producer back-pressure and close, packet-queue time accounting, PTS span, flush/serial, demux gate never starves a stream, chunk timeline across discontinuities, silent output prebuffer/real-time/pause/underrun, smoothed clock stays within 15 ms of a jittery 21 ms-step source and is monotonic, snapping/freezing, stats, time-base conversion incl. overflow), RenderMathTest (geometry for all 6 facings, nearest-point distance, the 3 fit modes, falloff curves, decode cap, loader helpers), FfmpegPlaybackTest (loads the bundled DLLs and passes the layout self-check; plays an MP4 from 0 and from 5 s with a silent real-time clock: first frame within 100 ms of the target, |offset| ≤ 45 ms; missing file → FAILED).
- Jar: `natives/windows-x86_64/*.dll` (6 files, 62 MB raw, jar 25 MB); sources jar excludes them.
- In game (NVIDIA, 60 Hz, vsync on; `Using graphics backend OpenGL|Vulkan` checked in each log); `[A/V]` totals:

| run | backend | media | frames | dropped | mean offset | max abs offset | p95 per 1 s window (median / worst) |
|---|---|---|---|---|---|---|---|
| client screen, 10 s | OpenGL | 320×176 25 fps AAC | 249 | 0 | +11.0 ms | 20.0 ms | 19.3 / 19.8 ms |
| client screen, 10 s | Vulkan | same | 249 | 0 | +9.9 ms | 19.7 ms | 18.6 / 19.4 ms |
| client screen, start 2:00, 60 s | OpenGL | 1920×1080 30 fps | 1792 | 6 | +5.2 ms | 16.7 ms | 9.4 / 16.6 ms |
| client screen, start 2:00, 25 s | Vulkan | same | 740 | 8 | +7.1 ms | 16.6 ms | 15.0 / 16.6 ms |
| server screen over HTTP, 60 s | OpenGL | same | 1781 | 14 | +12.1 ms | 16.7 ms | 15.2 / 16.5 ms |
| server screen over HTTP, 60 s | Vulkan | same | 1795 | 1 | −4.1 ms | 16.7 ms | 15.8 / 16.6 ms |

  Drops: 3–7 right after the start-at-position seek, the rest when the render loop missed a frame; in both 60 s server runs the game dropped to 30 fps for the last ~9 s (vanilla AFK `inactivityFpsLimit`). The seek starts are accurate: clock 120.93–120.95 s one second after opening at 120 s. Screenshots on both backends show the picture upright with letterbox bars and correct colours.

### M4
- `./gradlew build`: 187 tests pass. New/extended: DriftControllerTest (dead band, hysteresis, ±4 % clamp and slew, seek at 1 s with cooldown, paused re-seek above 30 ms, closed loop with 0.35 s actuator delay and ±3 ms jitter converges without oscillation), SyncHelpersTest (LOCAL_* values, fallback titles, look ray, atempo staging, `swr_set_compensation` arguments, audio gap classification), PlayerLogicTest (generations: stale frames/audio dropped after a seek, chunk media duration at speed ≠ 1), FfmpegPlaybackTest on a real MP4 with a silent real-time clock:

| check | result |
|---|---|
| in-place seek to 6.0 s / back to 1.0 s | clock 6.003 / 1.004 s, first frame at the target, ~10 ms |
| speed 2.0 / 0.5 / 0.25 / 1.0 (clock rate measured over 3 s) | 1.993 / 0.499 / 0.249 / 0.997 |
| compensation +4 % for 3 s | +96.7 ms (upper bound 4 % × 3 s = 120 ms; audio already queued in OpenAL still plays at the old rate) |
| following seek (target moves during the seek) | clock 4.005 s vs 4.006 s expected |

- **Two clients, dedicated Fabric server** (`./gradlew syncTest`, offline-mode, SyncA + SyncB, 1080p30 h264 + mp3 over HTTP, both clients and the server on one machine, NVIDIA, Vulkan default). Drift = client position − server timeline, sampled once per server second; target ±80 ms 10 s after each event:

| event | A @10 s | B @10 s | A−B @10 s | max \|drift\| A / B after 10 s | max \|A−B\| after 10 s |
|---|---|---|---|---|---|
| join (B opens ~35 s after A) | −2.7 | +1.0 | −3.7 | 2.7 / 3.8 | 6.1 |
| seek +4 min (to 5:00) | −18.5 | −8.4 | −10.1 | 19.2 / 10.6 | 10.8 |
| seek back (to 1:00) | −4.8 | −7.5 | +2.7 | 5.1 / 8.3 | 4.8 |
| seek +5 s | −4.6 | −7.4 | +2.8 | 5.0 / 7.6 | 3.5 |
| pause | 0.0 | 0.0 | 0.0 | 0.0 / 0.0 | 0.0 |
| play | +0.4 | 0.0 | +0.4 | 1.4 / 2.1 | 2.4 |
| speed 1.5 | −24.1 | +4.8 | −28.9 | 25.8 / 4.8 | 29.0 |
| speed 0.5 | −3.8 | +12.2 | −16.0 | 4.2 / 13.0 | 16.9 |
| speed 1.0 | −18.1 | +0.4 | −18.5 | 19.3 / 1.6 | 20.5 |

  All events settle within 1–2 s. Clock-sync error (`serverNow − wall time`, same machine) mean −0.2 / +0.5 ms, max 12 ms; 7 seeks per client (one per seek/speed event, none from the controller); seek latency median 183 / 166 ms (HTTP); follow-seek residual median −5.6 / −8.0 ms.
- **Same test against Paper 26.2 + the MineTV plugin** (`-Dminetv.synctest.server=paper`): all events OK; worst after 10 s: |drift| 28.9 ms (B, speed 1.5), |A−B| 28.3 ms; pause 0.0; clock-sync error max 10 / 39 ms; follow residual −9.3 / −5.6 ms.
- **30-minute run, SHARED, 1080p30** (3× bbb concatenated, 1903.8 s, client A):

| window | frames | dropped | A/V offset mean | A/V max \|off\| | fps (min) | drift mean | max \|drift\| | compensation |
|---|---|---|---|---|---|---|---|---|
| start (0–1 min) | 1757 | 1 | +8.0 ms | 16.7 ms | 59 | −3.2 ms | 31.1 ms (first second) | 1.0000–1.0222 |
| middle | 1809 | 0 | +7.8 ms | 16.7 ms | 60 | −3.8 ms | 5.3 ms | 1.0000 |
| end (last min) | 1779 | 0 | +7.7 ms | 16.7 ms | 60 | −4.9 ms | 6.1 ms | 1.0000 |

  Whole run: 54 007 frames, 3 dropped, max |drift| after the first 10 s 6.4 ms, 0 seeks, compensation active 2 s of 1803 (the start). A first run showed two 0.4 s jumps at the file's concat seams (audio timestamp holes) and was fixed (§7, gap fill).
- Debug HUD (`-Dminetv.autotest.debug=true`, Vulkan screenshot): mode/state/revision/speed, source and codecs, decode/render fps, drops, A/V offset, drift (raw/filtered), compensation, seeks and seek latency, clock offset and RTT, buffer levels, position/duration of the screen under the crosshair; "Not looking at a screen" otherwise.
- **Two clients, B behind a latency proxy** (`-Dminetv.synctest.proxyDelay=150 -Dminetv.synctest.proxyJitter=50`, after the M4 review): `LatencyProxy` delays every TCP chunk in each direction by 150 ± 50 ms (uniform), never reordering (applied: mean 153 ms, max 200 ms one way; RTT ≈ 300 ms). From this run on, the report measures the **true** drift: all processes share one wall clock, so the timeline at the true server time is known and `drift = own drift + (serverNow − wallMs)·speed` includes each client's clock-sync error (the earlier tables used the clients' own view; their clock error was ≤ 12 ms).

| event | A @10 s | B @10 s | A−B @10 s | max \|drift\| A / B after 10 s | max \|A−B\| after 10 s |
|---|---|---|---|---|---|
| join (B late) | −2.1 | +11.1 | −13.2 | 3.6 / 13.8 | 16.4 |
| seek +4 min (to 5:00) | −18.8 | −25.9 | +7.1 | 19.6 / 25.9 | 8.1 |
| seek back (to 1:00) | −9.5 | −12.9 | +3.4 | 11.4 / 15.2 | 6.0 |
| seek +5 s | +3.5 | +12.0 | −8.5 | 4.9 / 12.8 | 9.4 |
| pause | 0.0 | 0.0 | 0.0 | 0.0 / 0.0 | 0.0 |
| play | −2.1 | +15.4 | −17.5 | 3.1 / 18.0 | 19.7 |
| speed 1.5 | −9.6 | +48.5 | −61.0 | 12.3 / 52.9 | 65.1 |
| speed 0.5 | +22.4 | +48.5 | −11.9 | 23.2 / 48.5 | 11.9 |
| speed 1.0 | +19.3 | +38.3 | −18.9 | 20.9 / 39.2 | 20.2 |

  All events within ±80 ms. B's clock-sync error: mean +17.8 ms, max 38 ms (A: +0.2 / 9 ms); it enters the drift multiplied by the speed (×1.5 → the 52.9 ms). Cause: the vanilla client sends a packet every tick, so with in-order delivery the client→server delay sits near the top of 100…200 ms, while server→client delays spread evenly; the §7 min-RTT choice then picks pings whose pong was fast, i.e. the most asymmetric samples (`(≈175 − ≈100)/2 ≈ +37 ms`). The first 5 samples (2 s cadence) were good; after 8 × 15 s they leave the window. Path asymmetry cannot be measured by any ping scheme; the §7 filter is protocol, so it is unchanged.
- Bugs found by the in-game tests and fixed: OpenAL source left STOPPED after a flush (clock ran at decode speed after the first in-place seek), pause error up to 80 ms with the old 100 ms paused threshold, audio timestamp holes.

### M5
- `./gradlew test` with `-Dminetv.test.network=true`: 231 tests, 0 failures (network cases included). New unit tests: HttpSourceTest (bounded chunks, resume, 416/200 handling, stall watchdog), TwitchUrlTest, HttpShortenTest, HlsAndPlanTest (vertical Shorts on the short side, audio codec tie-break, live segment median), PlayerLogicTest (`TimeBase.fromMicros`).
- Network cases (resolver → plan → engine with a silent real-time clock; A/V = shown frame PTS − master clock):

| case | result |
|---|---|
| HLS Apple fMP4 (24 variants, 3 audio renditions, subtitles) | auto → 1080p60 avc1 + separate AAC rendition (AC-3 avoided); start 0.8 s; A/V max 8.3 ms; 480p → 432p; start at 1:00 → first frame 60.000 s |
| HLS Elephants Dream (alternative audio en/sp) | both tracks play, 720p, A/V max 20.6 ms |
| HLS Mux (720/184/288/480/1080) | auto → 1080p, start 0.38 s; 360p → 288p |
| Live HLS with PDT (Unified Streaming) | first frame at the PDT target ±52 ms (8 s and 60 s behind) |
| YouTube plain | 1080p avc1 + opus, start 0.37 s, A/V max 20 ms |
| YouTube 4K | 2160p offered → 1080p60 chosen, start 0.34 s |
| YouTube dubs (MrBeast) | 23 languages; default = en-US ORIGINAL, ru DUBBED plays, start 0.2 s |
| YouTube subtitles | 5 manual + 1 auto as WebVTT |
| YouTube Shorts | 1080×1920 decoded at full size (short side = 1080p) |
| YouTube playlist | 182 entries in 1.2 s |
| YouTube live | 1080p + separate audio on the PDT timeline |
| YouTube 18+ / private | `minetv.error.age_restricted` / `minetv.error.private` |
| Twitch live | 1080p60 (source), start 1.3 s, first frame at the PDT target −86…−133 ms |
| Twitch VOD | 1080p, start at 60 s → first frame 59.99 s |
| Twitch clip | 1080p60 signed MP4, start 0.9 s |
| Twitch offline / missing VOD / missing clip | `not_live` / `unavailable` / `unavailable` |

- YouTube DASH A/V alignment (separate video-only + audio-only inputs; flash vs beep on sync-test videos; no muxed reference is offered by the client NewPipe uses): vzgJz6KRTIg −3.6 ms at 5 s and at 300 s; 6MqqCTXLTR0 +1.4 ms at 5 s and at 3600 s; shown−clock max 8 ms in every run (1080p60).
- Two clients, live, by PDT (dedicated Fabric server):

| stream | B path | max \|A−B\| after B settled | B @10 s after joining | latency |
|---|---|---|---|---|
| Twitch (2 s segments) | direct | 4.0 ms | −0.7 ms | 8 s |
| YouTube live (5 s segments, separate audio) | 150 ± 50 ms proxy | 16.6 ms | +11.9 ms | 15 s |

- M4 proxy sync test rerun on the final M5 player: all events within ±80 ms, worst |A−B| 44.8 ms (speed 1.5; B's clock-sync error through the proxy, mean +17.9 ms).

### M6
- `./gradlew test -Dminetv.test.network=true`: 246 tests = 243 passed + 1 failed + 2 skipped (FfmpegPlaybackTest cases that need `-Dminetv.test.media`). The failure was `liveHlsOnTheProgramDateTimeTimeline` (third-party live demo stream starved: 26 frames in 10 s); it passed on two reruns (−325 ms / −50 ms). New tests: SubtitleTest (6), MenuRulesTest (4), ClientConfigTest, PlayerLogicTest (frame buffer layout), SwitchStressNetworkTest.
- Menu tour (`runClientOpenGL -Dminetv.autotest.server=true -Dminetv.autotest.menu=<playlist> -Dminetv.autotest.rapid=true`, Russian UI): menu opened through `OpenMenuRequest` → server `OpenMenu`; playlist of 182 videos appended with "Добавить"; personal subtitles ru (1598 cues) and 480p chosen in the menu; screenshots `run/screenshots/minetv-menu-1-playback … 6-world.png`, `minetv-selection-1-red/2-green.png`, `minetv-options.png`. Rapid switches 360p → 240p → 144p → 720p 0.5 s apart: each candidate replaced the previous one, the last swapped at −27.0 ms, the client kept running.
- Single client, SHARED, quality 1080p → 480p from the menu: swap after 1.9 s, candidate −25.6…−26.4 ms, new − old −8.0…−23.9 ms, picture on screen within ±28.2 ms of the timeline for the whole switch (100 ticks traced).
- Two clients (`./gradlew syncTest -Dminetv.synctest.scenario=switch`, YouTube 0e3GPea1Tyg with 23 dubs, dedicated Fabric server, one client switches while the other keeps playing; report `build/synctest/report-switch-fabric.md`, earlier runs in `build/synctest/archive/m6-switch-run*`):

| event | client | request → swap (s) | candidate drift at swap (ms) | new − old at swap (ms) | max \|drift\| on screen during switch (ms) | max \|A−B\| (ms) |
|---|---|---|---|---|---|---|
| quality 480p | B | 1.0 | −28.6 | −26.0 | 28.4 | 20.1 |
| quality 720p | A | 1.4 | −27.1 | −24.6 | 26.0 | 17.5 |
| dub es | B | 1.5 | −26.5 | −5.4 | 24.8 | 5.4 |
| dub ru | A | 1.6 | −26.4 | −9.0 | 24.9 | 8.3 |
| quality 1080p + original audio | B | 0.3 | −16.6 | −0.6 | 19.3 | 3.0 |
| original audio | A | 0.4 | −23.3 | −5.5 | 24.7 | 5.6 |

  All switches within ±80 ms (worst 28.4 ms on screen, 25.8 ms at 1 Hz, A−B ≤ 20.1 ms); the previous run on the same build before the 240p fix gave the same picture (worst 30.2 ms).

### M7
- `./gradlew test -Dminetv.test.network=true`: 260 tests = 257 passed + 1 failed + 2 skipped (FfmpegPlaybackTest cases that need `-Dminetv.test.media`). The failure was a fixture: today's most watched Twitch channel has no archive VOD; `TwitchNetworkTest.vod` with `-Dminetv.tw.vod=<a fps_shaka VOD>` passed (1080p, A/V max 16.7 ms). New: HardwareDecodingNetworkTest (3), EngineLeakNetworkTest, ActivityTest (9).
- d3d11va (engine, child JVM): YouTube 1080p h264 decoded on the GPU, 24.9 fps, 0 dropped. Audio-only: clock +5.99 s in 6 s, 0 frames decoded, queues 3.1 s / 3.0 s; video back 17 ms after re-enabling.
- Twitch 1080p60 (fps_shaka live, one screen, game capped at 60 fps, 39 s each):

| decoder | decoded/s | dropped/s | game FPS | CPU (% of one core, whole game) |
|---|---|---|---|---|
| software | 60 | 3.6 | 58 | 75 |
| d3d11va | 60 | 2.9 | 59 | 83 |

  Both decode every frame; the drops are frames the 58–59 fps render loop has no slot for (engine without the game: 2.4 % d3d11va, 3.6 % software).
- Six screens (YouTube 1080p25 each, OpenGL, `docs/reports/m7/data/stress-*.csv`):

| phase | FPS uncapped (sw / hw) | CPU at 60 fps cap, % of one core (sw / hw) | private bytes MB (hw) |
|---|---|---|---|
| no screens | 1014 / 1104 | 83 / 88 | 1922 |
| 6 × video | 848 / 919 | 212 / 198 | 3696 |
| limit 4 (2 inactive) | 931 / 957 | 146 / 152 | 3668 |
| turned away (audio only) | 1107 / 1190 | 78 / 72 | 3656 |
| 200 blocks away (released) | 913 / 946 | 94 / 105 | 3462 |
| back, 4 video | 862 / 957 | 171 / 153 | 3202 |

- Leaks (`docs/reports/m7/charts/mem-*.svg|png`): 20 joins/leaves of a world with 6 playing screens — heap after full GC 235–240 MB, textures 3 (the black 1×1), MineTV threads 1, OpenAL sources 0 after every leave; native (private − committed heap) 2.07–2.27 GB from cycle 4 to 20 (before the fix +107 MB per cycle). 50 screen create/delete cycles — heap after GC 249–250 MB, native 1677 → 1761 MB from cycle 5 to 50 (≈ 1.9 MB per cycle); the engine alone: +0.86 MB per open/close, direct buffers back to 0.1 MB. Short +1–2 GB plateaus of private bytes appear only with d3d11va on and go away by themselves (cause found in M8: frame threads of the hardware decoder and D3D11 deferred destruction).
- Sodium 0.9.4: screens drawn on OpenGL and Vulkan. Iris 1.11.4 + Complementary Reimagined r5.10.1 (OpenGL): visible after `IrisCompat`, bright at night, no flicker between two screenshots 6 s apart.
- Dedicated Fabric server (`runServerCheck`): 26 350 classes loaded, 157 of MineTV, 0 of `org.chubur.mineTV.client`, `net.minecraft.client`, `com.mojang.blaze3d`, LWJGL OpenGL/OpenAL; FFmpeg classes not loaded.

### M8
- Keep limits: audio-only 6 s then video on — 32 MB / 10 s: back after 16–35 ms from 17–25 kept packets; 32 MB / 0.2 s (exceeded): kept packets dropped, back after 573–591 ms at the next keyframe. Unit tests for the limit check and the config clamps.
- d3d11va memory (`HwMemoryProbeTest`, 6 × 1080p h264): before — pool 33 surfaces, private peak 1845 → 2093 → 2407 MB over 3 cycles, 313 MB of video memory kept after closing; after (1 thread + `Flush`) — pool 20, peak 982–1304 MB over 5 cycles, 25 MB of video memory after closing. Twitch 1080p60: software 59.9 fps decoded / 3.0–3.7 % dropped, d3d11va 59.8 fps / 3.1–3.4 %.
- 200 screen create/delete cycles (`docs/reports/m8/charts/leak-200.svg`): native memory at cycles 20/100/200 — before 1350/1478/1602 MB, after 1305/1407/1432 MB; heap after GC 249–256 MB; threads, textures, OpenAL sources and direct buffers back to the idle values after every deletion. Vulkan, 100 cycles: flat (994–1025 MB).
- `./gradlew test -Dminetv.test.network=true`: 263 = 260 passed + 3 skipped (two need `-Dminetv.test.media`, `HwMemoryProbeTest` needs `-Dminetv.test.hwmem`); one Twitch connect timeout passed on a rerun.
- Clean tree (the 288 files `git ls-files --cached --others --exclude-standard` lists, copied to an empty folder): `./gradlew build` successful in 1 min 5 s, 263 tests (236 passed, 27 network tests skipped); the jar carries the 7 nested jars, the 7 FFmpeg DLLs, `LICENSE_minetv` and `THIRD_PARTY_NOTICES.md`. Client from that tree: FFmpeg 8.1.2 from the jar in 222 ms, 5 screen cycles with a picture. Dedicated server from that tree: `Done` in 0.87 s, 26 940 classes, 155 of MineTV, 0 of the client packages, Blaze3D or LWJGL OpenGL/OpenAL.

### v2 (1.0.0-beta.2)
- `./gradlew build`: 280 tests — 253 passed, 27 network tests skipped, 0 failed; after the §11.3 update (LoopMode.ONE) 283 — 256 passed, 27 skipped. New: codec (SET_MODE position bytes, SET_ROTATION byte, ScreenData rotation, version 2), geometry (turned frame, swapped size, fit with the turned aspect, default rotation for every yaw on UP/DOWN), storage (rotation round trip, beta.1 save without the key → 0), §11.2–§11.4 and rotation through the fake client (`ClarificationsTest`), the earlier protocol tests moved to the removal semantics.
- Disconnect audio, M7Test `worlds`, 2 screens × 2 cycles, the title-screen rows (`docs/reports/beta2/data`):

| exit path | handler | players | MineTV threads | OpenAL sources |
|---|---|---|---|---|
| `race` (channel closed, 300 ms, then disconnect) | beta.1 | 2 | 9–10 | 2 |
| `race` | beta.2 | 0 | 1–2 (idle) | 0 |
| `kick` (server disconnects the player) | beta.2 | 0 | 1–2 | 0 |
| `quit` (save and quit) | beta.2 | 0 | 1–2 | 0 |

### beta.3 (1.0.0-beta.3)
- `./gradlew build`: 299 tests — 265 passed, 34 skipped (network and optional), 0 failed. New: codec families, undecodable variants never chosen and H.264 first at equal quality (stintik-like Enhanced Broadcasting master), `undecodable` → no plan, edge lag from the newest PDT, latency covering the lag, Twitch refusal keys, usher codec list.
- `LiveEdgeLagTest` (local live HLS whose segments appear 25 s after their PDT): publish delay 25 006 ms → latency 30 000 ms; at 8 000 ms 0 frames in 10 s (the stintik symptom), at 30 000 ms 299 frames in 10 s. 8 measurements at phases spread over the 2 s cadence: snapshot lag 25 112…26 921 ms would give latencies {30 000, 35 000}; the publish delay gives {30 000} every time.
- syncTest `live` on that local copy (`-Dminetv.synctest.liveLag=25 -Dminetv.synctest.bDelay=30000`; B launched 30 s after A plays, `docs/reports/beta3/sync-live-lag25.md`), live clients compared by the PDT on their screens: both chose 30 000 ms (publish delay on server time 24 909 / 25 026 ms); A−B at 10 s after B's join +2.0 ms, over 4 × 30 s steady −1…+3 ms, max |A−B| 4 ms, max |drift| 3.8 ms, 0 seeks — all within ±80 ms. Unit tests: 301 — 267 passed, 34 skipped, 0 failed.
- `CodecSupportTest` (`-Dminetv.test.codecMedia`, 720p30 clips, 4 s each): hevc.mp4 hevc software 117 frames; av1.mp4 libaom-av1 software 119; fMP4 HLS HEVC 119; with hardware decoding on (child JVM): HEVC on d3d11va 104, AV1 libaom-av1 ("codec not supported by d3d11va") 109.
- Twitch live with `-Dminetv.tw.live` (stintik offline at the time, top channels): caseoh_, xqc, kato_junichi0817, emiru — edge lag 0–1 976 ms, latency stays 8 000 ms, 1080p60 H.264, 575–580 frames in 10 s, clock vs target −59…−63 ms, A/V max 8.6–17.6 ms.
- stintik master playlist (usher, `supported_codecs=avc` and `av1,h265,h264` give the same): 1080p60 8.04 Mbit/s `avc1.4D401F`, 720p60 3.32 Mbit/s, 480p30 1.33, 360p30 0.63, 160p30 0.22 (all `avc1.4D401F,mp4a.40.2`), audio_only `mp4a.40.2`.

### beta.4 (1.0.0-beta.4, i18n)

- Unit tests: every bundled language has exactly the English key set (client 174, server 111 keys); client texts have the same Java format arguments (`%s`, `%n$s`, `%%`), server texts the same multiset of MiniMessage tags and placeholders and the same line count, and every server text renders; `LanguageMatch` cases (exact, other country, zh_tw, configured, console, missing configured → en_US, server-added file).
- Menu tour (`runClientOpenGL -Dminetv.autotest.server=true -Dminetv.autotest.menu=<playlist>`, `lang:` in run/options.txt) in all 10 languages: all five tabs, the options screen and the selection outline screenshotted. Found and fixed: rotation button over the owner label (all languages); Audio-tab note running off the screen (de); labels that filled or overflowed their buttons: "Hardware-Dekodierung" (de), "Decodificación por hardware" (es), "Decodificação por hardware" (pt), "Швидкість: 1×" (uk), "Velocidade: 1×" (pt), "Reproducir" on the queue tab (es), the YouTube link hint cut by its field (uk, fr, ru). uk, fr, es, pt and ru re-shot after the fixes. Japanese and Chinese render with the vanilla font fallback, nothing clipped.
- Server messages in the same runs (integrated server, config `language` not changed): chat in the client's language, e.g. de "Bildschirm autotest (8×5, Richtung Westen) erstellt!", ja "スクリーン autotest（8×5、向き 西）を作成しました！", zh, pl, ru, en likewise.
- `./gradlew build --rerun-tasks`: 303 tests, 0 failures, 34 skipped.

### beta.5 (1.0.0-beta.5, version range, optional mixins)

- Unit tests: `ProtectionHooksTest` (merged handler names, missing target class, skipped injection, unapplied mixin; the mixin config is optional, uses the plugin and lists exactly the known features; every handler is named `minetv$…`), `RecentRefusalTest` (same tick/level/block/nearby only, consumed once), `MinecraftRangeTest` (the built `fabric.mod.json` accepts 26.2 and 26.2.1, refuses 26.1, 26.3, 26.4), `MiniTextTest.downloadLinkOpensTheRealUrlInEveryLanguage` (the real `join.download-link` of all 10 languages keeps the URL in click and hover through a JSON round trip; the plugin had `<url>` unresolved there).
- `runClientOpenGL -Dminetv.autotest.server=true -Dminetv.autotest.protect=true` (26.2): no protection warning at start; enderman take-block sequence on a screen block → block stays, nothing carried; on a plain block next to it → picked up (no false refusal); explosion (power 4) behind the wall → 40/40 screen blocks left. "Auto-test protection: OK".
- Same run with two mixins broken on purpose (EnderManMixin aimed at a missing class, PistonBaseBlockMixin at a missing method): the game started and ran the test; the log had Mixin's own "target was not found" warning and exactly two MineTV warnings: "protection against endermen / pistons is not available on this Minecraft version". Reverted.
- `runServerCheck` with `depends.minecraft` set to `~26.3` on purpose: Fabric stopped before the game with "Mod 'MineTV' (minetv) 1.0.0-beta.4 requires any version between 26.3 (inclusive) and 26.4- (exclusive) of 'Minecraft' (minecraft), but only the wrong version is present: 26.2!". Reverted to `~${minecraft_version}`.

### beta.9 (1.0.0-beta.9, §11.5 reordering past the playing item)

- Unit tests: `ClarificationsTest` (the seven examples of §11.5 one to one (also: the menu asks exactly when the server switches), one step up onto the playing item, the playing item one and two steps down, a long move up through the command path (the moved item plays), moves that switch nothing: below→below, above→below, in place, the playing item up; a beta.8 client's MOVE + JUMP_TO), `MenuRulesTest` (`playNowAfterMove` up and down), `FakeClientProtocolTest.removeMoveClear` adapted (its first move now switches by §11.5).
- `./gradlew build --rerun-tasks`: 479 tests, 0 failures, 34 skipped.

### beta.8 (1.0.0-beta.8, language copies, skip notice, moving the playing item)

- Unit tests: `LanguageFilesTest` (an old copy without a snapshot: missing keys added, unedited lines updated from the release history, edited ones kept, one log line, a second start changes nothing; snapshot mode; fresh, unknown-language and broken copies untouched; unknown keys kept; history for every language), `ClarificationsTest` (the last item without loop and the only item with loop ALL are told as stopped), `MenuRulesTest` (`playNowAfterMove` up and down).
- Real copies in `run/config/minetv/lang` from earlier betas: one log line "210 keys added, 17 updated"; for ru only lines nobody edited were updated.
- `./gradlew build --rerun-tasks`: 473 tests, 0 failures, 34 skipped.

### beta.7 (1.0.0-beta.7, results of the manual check)

- Unit tests: `YouTubeLinksTest` (the shared `youtube-links.tsv`, every case also through `playlistPage`; `cmd.playlist-via-mod`, `cmd.multiple-videos` and every `playback.reasons.*` in all 10 languages; `PlaybackEngine.reportedKey`), `MenuRulesTest` (`restartBlock`, `nextBlock`, `movesAboveCurrent`), `ClarificationsTest` (the error listener is told once, with the viewers, skipping or stopping; not for a minority report or a repeated one).
- In game, depth (`runClientOpenGL` and `runClientVulkan`, `-Dminetv.autotest.occlude=true`): a stone column and a fence flush against the face, red glass, an armor stand and a villager in front, stone flush beside the screen; screenshots straight on, grazing at 10 and 28 blocks, straight on at 50 blocks, with the old polygon offset and without it. Both backends hid the picture behind everything in front with and without it (the reported see-through was not reproduced); without it no z-fighting at 50 blocks.
- In game, errors (`-Dminetv.autotest=https://www.youtube.com/watch?v=AAAAAAAAAAA -Dminetv.autotest.server=true`): the screen shows "This video is unavailable" + the resolver detail, the chat line "“…” skipped: This video is unavailable".
- In game, menu tour: the Player tab shows "⟲ From start" enabled and "Next ⏭" disabled (one item, loop off); the playlist given as `watch?list=…` (no `v`) was imported through the menu ("Playlist appended (2 videos)").
- `./gradlew build --rerun-tasks`: 465 tests, 0 failures, 34 skipped.

### beta.6 (1.0.0-beta.6, live end crash, adaptive quality)

- Reproduction: `LiveEndStressTest` (live HLS muxed from a local server whose playlists grow in real time and can end with `#EXT-X-ENDLIST`, live HLS with separate video and audio renditions, DASH-style separate video/audio MP4; random ends and removals, 0–3 following seeks per cycle) against the beta.5 `MediaPlayer`: JVM crash within 50 cycles with the user's signature (`avformat-62.dll+0x5f929`, reading 0xffffffffffffffff, `closeInput ← closeOpened ← Input.main`, thread "MineTV demux").
- After the fix, `-Dminetv.test.stress=true`, 500 cycles each: live HLS muxed 268/268 ends, 658 seeks, 46 657 frames, 1616 s; DASH 269/269, 591 seeks, 21 557 frames, 771 s; live HLS video + audio 246/246, 629 seeks, 45 451 frames, 1565 s. No crash, 0 refused second closes, 0 failed players, 0 MineTV threads and 0 HTTP streams left. A normal build runs 10 cycles per source.
- In game (`runClientOpenGL -Dminetv.autotest=<YouTube live> -Dminetv.autotest.server=true -Dminetv.autotest.replace=8`, 120 s): 14 replacements of the playing live item (separate video and audio inputs), 30 inputs opened, no crash, no second close. The drift stayed within ~35 ms, so no live seek (reopen) happened in this run: the reopen-then-release path is covered by the stress test only.
- Unit tests: `AdaptiveQualityTest` (two stalls in 60 s step down, further apart nothing, blips < 300 ms ignored, keeps stepping down to the lowest, up after 90 s steady, back-off after a failed probe, failed switch restores the limit, one quality nothing; `PlaybackPlan.qualitySteps`), `ContextChangesTest` (22 sources × repeated checks across a device switch → 2 lines).
- `./gradlew build --rerun-tasks`: 322 tests, 0 failures, 34 skipped.
