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
- pipeline (revised during M3): `RenderPipeline.builder(RenderPipelines.TEXT_SNIPPET).withLocation(minetv:pipeline/screen).withVertexShader("core/text").withFragmentShader("core/text").withShaderDefine("IS_SEE_THROUGH").withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true, 1.0F, 10.0F)).build()`. The vanilla text shader with `IS_SEE_THROUGH` samples `Sampler0` × vertex colour with **no lightmap and no fog** (MOD_PROMPT §6: no fog darkening of the picture); unlike vanilla `TEXT_SEE_THROUGH` it keeps depth test/write and the polygon offset of `TEXT_POLYGON_OFFSET`. Format `POSITION_TEX_COLOR`. Both backends compile pipelines lazily on first use (`GlDevice/VulkanDevice.getOrCompilePipeline`), no registration needed. `RenderType.create("minetv_screen", RenderSetup.builder(PIPELINE).withTexture("Sampler0", id).createRenderSetup())`, memoised per texture id. (`RenderTypes.textPolygonOffset` from the first draft would have applied lightmap and fog.)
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
| M5 | HLS → YouTube → Twitch | ⏳ |
| M6 | Menu UI, client settings, subtitles, spatial audio, quality/audio switching | ⏳ |
| M7 | Limits, hw decoding, Sodium/Iris, leak test | ⏳ |
| M8 | README (ru), THIRD_PARTY_NOTICES | ⏳ |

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
- Client clock for §7 is the monotonic clock (`System.nanoTime()/1e6`), never wall time, so OS clock adjustments cannot cause jumps.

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
- Bugs found by the in-game tests and fixed: OpenAL source left STOPPED after a flush (clock ran at decode speed after the first in-place seek), pause error up to 80 ms with the old 100 ms paused threshold, audio timestamp holes.
