# MineTV

🇷🇺 Русская версия → [docs/ru/README.md](docs/ru/README.md)

A Minecraft Java (Fabric) mod that turns flat rectangles of blocks into video screens. Screens play YouTube, Twitch,
HLS streams and direct links to video files. Playback is synchronised between players: everyone sees the same frame
and hears the same sound.

- Minecraft **26.2** (26.2.x; other versions are not supported yet), **Fabric** (Loader 0.20.1+, Fabric API), **Java 25**.
- The mod is needed on the client, and on the server too when it is a dedicated Fabric server. In singleplayer and
  LAN games the server part is built into the client.
- License: **GPL-3.0-only** (see [LICENSE](LICENSE)); third-party components are listed in
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- What changed in each version, and which plugin version it works with: [CHANGELOG.md](CHANGELOG.md).

## Contents

- [Installation](#installation)
- [Features](#features)
- [Playback modes](#playback-modes)
- [How to use](#how-to-use)
- [Client settings](#client-settings)
- [Server: commands, permissions, configuration](#server-commands-permissions-configuration)
- [Operating systems and FFmpeg](#operating-systems-and-ffmpeg)
- [Compatibility](#compatibility)
- [Languages and translations](#languages-and-translations)
- [Known limitations](#known-limitations)
- [Building from source](#building-from-source)

## Installation

1. Install [Fabric Loader](https://fabricmc.net/use/) for Minecraft 26.2 and Java 25.
2. Put into the `mods` folder:
   - `minetv-<version>.jar`;
   - [Fabric API](https://modrinth.com/mod/fabric-api) for your Minecraft version.
3. Optional: [Mod Menu](https://modrinth.com/mod/modmenu) (the "Configure" button in the mod list),
   [Sodium](https://modrinth.com/mod/sodium), [Iris](https://modrinth.com/mod/iris).

Everything else is already inside the jar (jar-in-jar): NewPipeExtractor and its dependencies,
fabric-permissions-api and, for Windows, the FFmpeg libraries. **The mod downloads nothing at runtime.**

**Dedicated Fabric server:** the same jar and Fabric API go into the server's `mods` folder. Client classes are not
loaded on the server (checked by starting a dedicated server). Players without the mod can still join: they get a
message with a link to the mod and see screen outlines drawn with particles.

## Features

- **Sources:**
  - YouTube: videos, live streams, Shorts, playlists, YouTube Music;
  - Twitch: live streams, VODs, clips;
  - HLS (`.m3u8`);
  - direct links to files (MP4, WebM, MKV and anything else FFmpeg reads).
- **Synchronisation:** the server keeps one timeline and clients follow it (their clocks are synchronised with the
  server; drift is corrected by a smooth speed change, a large one by a seek). Sound and picture stay within one
  frame of each other.
- **Quality:** "Auto" or a specific resolution. Switching quality shows no black frame: the new stream catches up
  with the old one, then the screen switches.
- **Sound:** played through MineTV's own OpenAL sources. The Minecraft master volume, the MineTV volume and the
  personal volume of each screen (0–200 %) all apply.
  - NORMAL: stereo, full volume within 80 % of the radius, then a smooth fade;
  - SPATIAL: mono from the point of the screen closest to the listener, so a large screen sounds like a wall,
    not like a point.
- **Tracks:** dubbed audio by language (for example, `ru` picks a Russian dub when there is one) and subtitles
  (WebVTT for YouTube, HLS and Twitch; text subtitles of files).
- **Queue:** add, reorder, remove, jump to an item, loop (none / one / all), shuffle, autoplay, YouTube playlist
  import. A watched video leaves the queue (details below).
- **Display:** fit modes (LETTERBOX with black bars, STRETCH, CROP), picture rotation by 0/90/180/270° (a portrait
  video on a rotated screen fits the new proportions), on-screen messages (loading, buffering, "waiting for the
  next video", errors). Whether a stream is live is shown in the menu and in `/mtvclient debug`; the screen itself
  shows no badge.
- **Performance:** only the nearest visible screens decode video (the limit is configurable). A screen out of view
  keeps playing sound, and its picture is back at once when you look again (see the "Keep video" settings). A screen
  beyond both the sound radius and the render distance frees its decoder and memory completely.
- **Debugging:** `/mtvclient debug` shows an overlay with the decoder, frames per second, the audio/video offset,
  the drift from the server, buffers and the live latency.

## Playback modes

| Mode | Who controls it | What players see |
|---|---|---|
| **SHARED** | Everyone with the control right (`CAN_CONTROL`) | The same moment of the video for everyone |
| **BROADCAST** | Pause, seek and speed are disabled for everyone; the queue is edited as usual | Late joiners start at the current moment; live streams play live |
| **LOCAL** | The queue and the current video are shared; position, pause, seek and speed are each player's own | Everyone watches at their own pace; a player who has finished sees "Waiting for the next video…" |

In LOCAL mode the next video starts on `NEXT`/`JUMP_TO` or automatically when the screen owner finishes it. If the
owner is not around, the server's fallback rule `localAutoplayFallback` applies: when all viewers have finished
(the default), when the first one has, or never.

When a screen is switched from LOCAL to SHARED or BROADCAST in the menu, shared playback continues from the position
of the player who switched it (the `/mtv mode` command starts the video from the beginning).

### Queue

- When the screen moves to the next video (finished, "Next", a jump to an item, a skip after an error), the current
  video is **removed** from the queue. A jump removes only the video that was playing; the skipped ones stay.
- Loop "all": the video is not removed but moved to the end, so the queue goes round. With shuffle the next video is
  chosen at random among the others.
- Loop "one": a finished video starts again and stays. "Next" and a jump remove it, as without loop.
- "Previous" restarts the current video from the beginning (in LOCAL, for you only).
- Reordering with the up/down arrows (or `/mtv queue move`) switches the video in two cases only: a video from below
  the playing one is moved onto its place or higher (the moved video plays), or the playing video is moved down (the
  video that took its place plays). The new video starts from the beginning; the one that was playing is **not**
  removed and stays in the queue at its new place. The menu asks first ("Another video will start playing.
  Switch?"); the command does not. Other moves, including moving a video from above the playing one or moving the
  playing one up, switch nothing.
- When the last video finishes without loop, the queue becomes empty and the screen stops.
- After a server restart, SHARED screens are paused at the saved position; BROADCAST screens and live streams keep
  playing; in LOCAL the current video starts from the beginning.

## How to use

1. Build a rectangle of screen blocks (black concrete by default), vertical or horizontal.
2. Take the wand (a diamond axe by default, or get one with `/mtv wand`): left-click one corner, right-click the
   opposite one. A green outline means the selection is valid; a red one comes with the problem in text.
3. `/mtv create [name]`. The screen faces the side you are standing on (`/mtv flip` turns it around). A horizontal
   screen (on a floor or ceiling) is created so that the picture reads correctly from where you were looking; turn
   it with the "Rotation" button on the "Screen" tab or with `/mtv rotate`.
4. **Shift + right-click** a screen to open the menu with the tabs "Player", "Queue", "Video", "Audio" and "Screen".
   Controls you may not use are disabled, and their tooltip says why.

Personal screen settings (volume, quality, subtitles, audio track) are saved in `config/minetv/screens.json`
separately for every server and screen.

Client commands:

| Command | What it does |
|---|---|
| `/mtvclient options` | Open the MineTV settings |
| `/mtvclient debug` | Toggle the debug overlay for the screen you look at |
| `/mtvclient status` | Status: connection to the server, whether FFmpeg is loaded |

## Client settings

Menu: `/mtvclient options`, or Mod Menu → MineTV → "Configure". File: `config/minetv/client.json` (values out of
range are clamped to the nearest valid one).

| Key in the file | In the menu | Default | Values | Description |
|---|---|---|---|---|
| `preferredQuality` | Quality | `auto` | `auto`, `1080p`, `720p60`, … | Default quality for all screens; a screen's menu can change it for you personally |
| `maxDecodeResolution` | Limit | `1080` | `360`, `480`, `720`, `1080`, `1440`, `2160` | The largest decoded frame height (short side) |
| `preferredAudioLanguage` | Audio language | `default` | `default` or a language code (`ru`, `en`, `pt-br`) | `default` is the original track; a language code picks a dub when there is one |
| `preferredSubtitleLanguage` | Subtitle language | `off` | `off` or a language code | Default subtitles |
| `hardwareDecoding` | Hardware decoding | `false` | `true` / `false` | Decoding on the GPU (Windows only, d3d11va), falling back to the CPU on failure. **Off by default**, see [limitations](#known-limitations). `/mtvclient debug` shows which decoder runs |
| `volume` | MineTV volume | `100` | 0–100 % | Volume of all screens (on top of the Minecraft master volume) |
| `maxRenderDistance` | Screen distance | `64` | 8–256 blocks | Beyond this distance a screen is neither drawn nor decoded |
| `maxActiveScreens` | Active screens | `4` | 1–16 | How many of the nearest visible screens decode video. The others show "Inactive: screen limit reached" and play sound only |
| `liveLatencyTarget` | Min. live latency (LOCAL) | `8000` | 2000–60000 ms | How far behind the live edge a stream plays, **on screens in LOCAL mode only**. SHARED and BROADCAST screens always use 8 s, so that every player sees the same moment of the stream. It is a minimum: with long or late segments the latency is higher |
| `videoResumeKeepMb` | Keep video, MB | `32` | 0–256 MB | A screen out of view keeps the video since the last keyframe so the picture is back at once. Above the limit the stored video is dropped and the picture returns at the next keyframe. `0` keeps nothing |
| `videoResumeKeepSeconds` | Keep video, s | `10` | 0–60 s | The same limit by the duration of the stored video |
| `ffmpegLibraryPath` | FFmpeg library folder | empty | folder path | For systems without the bundled FFmpeg (Linux/macOS): the folder with `libavcodec` etc. Empty means bundled (Windows) or system. Applies after a restart |

The server can change some personal settings with commands (`/mtv volume`, `/mtv quality`, `/mtv subtitles`,
`/mtv audiotrack`); they arrive as a `ClientSetting` packet and apply to the screen you are looking at.

## Server: commands, permissions, configuration

Commands (`/minetv` or `/mtv`):

```
/mtv wand                              get the wand
/mtv create [name]                     create a screen from the selection
/mtv delete [--screen]                 delete (confirm with /mtv confirm within 15 s)
/mtv list [player]                     list screens (clickable)
/mtv info [--screen]
/mtv rename <name>
/mtv flip
/mtv rotate [0|90|180|270]             rotate the picture; without an argument by 90° clockwise
/mtv lock | unlock
/mtv trust <player> | untrust <player>
/mtv url <link>                        replace the queue with one link
/mtv queue add <link> | remove <n> | move <from> <to> | clear | list | jump <n>
/mtv play | pause | next | prev         prev restarts the current video
/mtv seek <time>                       90, 1:30, 1:02:03, +10, -10
/mtv speed <0.25..2.0>
/mtv mode <local|shared|broadcast>
/mtv loop <none|one|all>
/mtv shuffle <on|off>
/mtv autoplay <on|off>
/mtv audio <normal|spatial>
/mtv radius <blocks>
/mtv fit <letterbox|stretch|crop>
/mtv volume <0..200>                   the player's personal volume
/mtv quality <auto|1080p|720p|...>
/mtv subtitles <off|language code>
/mtv audiotrack <language code|default>
/mtv reload                            reload the configuration
```

Permissions (through [fabric-permissions-api](https://github.com/lucko/fabric-permissions-api), that is LuckPerms
and other providers; without a provider, operator levels apply and admin = op 2):

| Permission | Purpose | Default |
|---|---|---|
| `minetv.use` | Open the menu, watch, control unlocked screens | everyone |
| `minetv.create` | Use the wand and create screens | everyone |
| `minetv.limit.<n>` | Screen limit = n (the largest one counts) | — |
| `minetv.limit.unlimited` | No limit | — |
| `minetv.source.youtube` / `.twitch` / `.hls` / `.direct` | Allowed sources | everyone |
| `minetv.mode.broadcast` | Switch a screen to BROADCAST | everyone |
| `minetv.bypass.lock` | Control locked screens | op |
| `minetv.admin` | Everything on any screen, including deletion | op |
| `minetv.reload` | `/mtv reload` | op |

A player's screen limit (all their screens on the server count) is resolved in this order:
`minetv.limit.unlimited` → the LuckPerms meta key `minetv-limit` → the largest `minetv.limit.<n>` →
`defaultScreenLimit` from the configuration (3). LuckPerms examples:

```
/lp group default permission set minetv.limit.2 true
/lp group vip meta set minetv-limit 10
/lp user Steve permission set minetv.limit.unlimited true
/lp group default permission set minetv.source.direct false
```

Server configuration: `config/minetv-server.json` (created on first start; `/mtv reload` applies everything that can
be applied at runtime). Screens are stored in the world folder and move with it.

| Key | Default | Description |
|---|---|---|
| `language` | `en_US` | The console language and the fallback. Every player gets server messages in the language of their client; if there is no such file, in this language, and if that is missing too, in English |
| `screenMaterials` | `["minecraft:black_concrete"]` | Blocks a screen can be built from |
| `wandMaterial` | `minecraft:diamond_axe` | The wand item |
| `wandRequireTag` | `false` | Only the wand given by `/mtv wand` works |
| `maxWidth`, `maxHeight` | `50`, `50` | The largest screen size in blocks |
| `defaultScreenLimit` | `3` | Screen limit when permissions set none |
| `maxRadius`, `defaultRadius` | `64`, `24` | The largest audio radius and the radius of new screens |
| `playlistImportLimit` | `200` | The longest queue |
| `trackingRange` | `128` | Radius in which players receive a screen's state |
| `modDetectionTimeoutSeconds` | `5` | How long to wait for the mod of a joining player |
| `localAutoplayFallback` | `ALL_VIEWERS_ENDED` | Autoplay rule in LOCAL when the owner is away: `ALL_VIEWERS_ENDED`, `FIRST_VIEWER_ENDED`, `NEVER` |
| `controlPerSecond`, `queueEditPerSecond`, `otherPerSecond` | `10`, `10`, `20` | Packet rate limits per player |
| `nonModded.*` | on | Message with a link (`downloadUrl`) and particle outline for players without the mod |

## Operating systems and FFmpeg

Video is decoded by FFmpeg **8.1** (libraries `avutil 60`, `avcodec 62`, `avformat 62`, `swscale 9`,
`swresample 6`, `avfilter 11`), called directly through Java FFM.

| OS | FFmpeg | Hardware decoding |
|---|---|---|
| **Windows x86-64** | Bundled with the mod (an LGPL build, see THIRD_PARTY_NOTICES); nothing to install | d3d11va (off by default) |
| **Linux** | System FFmpeg 8.x | no, CPU only |
| **macOS** | System FFmpeg 8.x (Homebrew/MacPorts) | no, CPU only |

The mod looks for libraries with **exactly these major versions**: in the `ffmpegLibraryPath` folder, then in the
system library search path, then in the usual folders (`/usr/lib/x86_64-linux-gnu`, `/usr/lib/aarch64-linux-gnu`,
`/usr/lib64`, `/usr/lib`, `/usr/local/lib`; on macOS `/opt/homebrew/lib`, `/usr/local/lib`, `/opt/local/lib`). The
library found, or the reason none was, goes to the log (`MineTV/ffmpeg`). Without FFmpeg the game does not crash:
screens show "Video playback is unavailable: FFmpeg not found", while the menu, the queue and the server part work.

How to install FFmpeg 8:

- **macOS:** `brew install ffmpeg` (Homebrew), then check that `ffmpeg -version` shows 8.x.
- **Linux with an FFmpeg 8.x package** (for example Arch Linux and other distributions with recent packages):
  install the `ffmpeg` package (or just its libraries) and check that `ffmpeg -version` shows 8.x.
- **Ubuntu / Debian** with FFmpeg 6 or 7 in the repository: these versions **do not work** (other library major
  versions). Options: a newer distribution release; a third-party repository with FFmpeg 8; or build the shared
  libraries yourself:
  ```
  wget https://ffmpeg.org/releases/ffmpeg-8.1.2.tar.xz && tar xf ffmpeg-8.1.2.tar.xz && cd ffmpeg-8.1.2
  ./configure --prefix=$HOME/ffmpeg8 --enable-shared --disable-static --disable-programs --disable-doc
  make -j$(nproc) && make install
  ```
  and set `ffmpegLibraryPath` to `$HOME/ffmpeg8/lib`.

To check: `/mtvclient status` in the game, or the `MineTV/ffmpeg` line in `logs/latest.log`.

## Compatibility

**Minecraft versions.** The mod declares only the versions it was tested on (`~26.2`, that is 26.2.x). On another
version Fabric does not start the game and names the version the mod needs, instead of crashing. Screen protection
(against endermen, explosions, pistons, falling and other world mechanics) is built from optional hooks: if one of them
does not fit the game, the game still starts and the log says once which protection is not available.

| Mod | Status |
|---|---|
| **Sodium** 0.9.x | Supported; screens checked on OpenGL and Vulkan |
| **Iris** 1.11.x | Supported **on OpenGL only** (Iris itself does not start on Vulkan in 26.2). A screen is drawn with the shader pack's program for emissive entities: visible, bright at night, no flicker; checked with Complementary Reimagined |
| **Mod Menu** | The "Configure" button opens the MineTV settings |
| **LuckPerms** (and other fabric-permissions-api providers) | Permissions and the `minetv-limit` meta key |
| MineTV plugin for Paper | The same network protocol (v2): a client with the mod works on a Paper server with the plugin of the same protocol version. Mod 1.0.0-beta.1 (protocol v1) does not work with a v2 server and gets an "update the mod" message |

## Languages and translations

English is the main language of the mod and the default. The interface (menu, settings, on-screen messages) and
the server messages (chat, action bar, command errors, denials) are translated into 10 languages:

| Language | Client (`assets/minetv/lang`) | Server (`config/minetv/lang`) | Translation |
|---|---|---|---|
| English | `en_us` | `en_US` | author |
| Русский | `ru_ru` | `ru_RU` | author |
| Українська | `uk_ua` | `uk_UA` | machine |
| Deutsch | `de_de` | `de_DE` | machine |
| Français | `fr_fr` | `fr_FR` | machine |
| Español | `es_es` | `es_ES` | machine |
| Português (Brasil) | `pt_br` | `pt_BR` | machine |
| Polski | `pl_pl` | `pl_PL` | machine |
| 简体中文 | `zh_cn` | `zh_CN` | machine |
| 日本語 | `ja_jp` | `ja_JP` | machine |

- The client interface follows the language chosen in Minecraft, and English for a language without a translation.
- The server sends every player its messages in the language of that player's client. Another country of the same
  language gets the bundled file of that language (for example `de_at` → `de_DE`, `pt_pt` → `pt_BR`,
  `es_mx` → `es_ES`, `zh_tw` → `zh_CN`). Without a matching file, the `language` from the configuration is used,
  and English when that is missing too. The console uses the configured language. A server can add a language as a
  file in `config/minetv/lang/`; missing keys come from English.
- Command names (`/mtv`, `/minetv`, `/mtvclient`) and permissions (`minetv.*`) are not translated.

All translations except English and Russian are machine translations. If you spot a mistake or an awkward phrase,
please report it in [GitHub Issues](https://github.com/CHUBURNET/mineTvMod/issues).

## Known limitations

- **Hardware decoding is off by default.** The decoded frame is still copied from video memory to system memory,
  so it does not always take load off the CPU (in measurements at 1080p60 it used more). Every screen with hardware
  decoding keeps a pool of 20 frames in video memory (≈ 65 MB at 1080p H.264). Turn it on if the CPU cannot keep up.
- Hardware decoding exists on Windows only (d3d11va). On Linux and macOS the CPU decodes.
- Linux and macOS need a system FFmpeg of **exactly 8.x**; FFmpeg 6 and 7 do not work. These platforms were not
  tested on real hardware, only the library lookup logic.
- Iris works on OpenGL only.
- DRM sources (Netflix etc.), private and deleted videos, age-restricted or subscriber-only videos do not play; the
  screen shows an error with the reason.
- YouTube changes its site from time to time; link extraction (NewPipeExtractor) may break until the mod is updated.
- The live latency is at least three HLS segments (usually 6–12 s) and at least 8 s on SHARED and BROADCAST screens
  (`liveLatencyTarget` on LOCAL screens). If a channel publishes segments late (Twitch channels do, up to 25 s after
  their time), the latency grows to the delay + one segment + 1.5 s, rounded up to 5 s (30 s for such a channel). It
  is chosen once per stream and computed on the server clock, so on SHARED and BROADCAST screens it is the same on
  every client (except in the rare case where the delay is within tenths of a second of a 5 s step; a latency chosen
  by the server is deferred to the next protocol version, see [docs/PROTOCOL_BACKLOG.md](docs/PROTOCOL_BACKLOG.md)).
- Video codecs of the bundled FFmpeg: H.264, HEVC, VP9, VP8 and AV1 (AV1 in software only, through libaom, which is
  heavy at 1080p60). Variants in codecs FFmpeg cannot decode are never chosen; at equal quality "Auto" takes H.264.
  If a source has no suitable variant at all, the screen says "The stream uses a video codec MineTV cannot decode".
- If a video or stream opened but showed no frame in 20 s, the screen says "No picture" instead of staying black;
  details are in `/mtvclient debug` and in the log.
- Subtitles: text only (WebVTT, SRT, mov_text, ASS/SSA without styling); image subtitles (PGS, DVB, VobSub) are not
  shown.
- On OpenGL every created and deleted screen leaves about 0.5 MB of process memory (measured: OpenGL driver memory;
  no growth on Vulkan). It becomes noticeable only after hundreds of screen re-creations in one game session.
- Players without the mod see only the particle outline of a screen.
- 1440p/2160p video loads the CPU heavily with software decoding; the default limit is 1080p.

## Building from source

JDK 25 is required.

```
./gradlew build
```

The mod is `build/libs/minetv-<version>.jar` (the one without a `-sources` suffix). Unit tests run in `build`;
network tests run separately: `./gradlew test -Dminetv.test.network=true` (Twitch test links are set with
properties, for example `-Dminetv.tw.vod=https://www.twitch.tv/videos/<id>` and
`-Dminetv.tw.live=https://www.twitch.tv/<channel>`; without them the VOD and live tests are skipped).

Run: `./gradlew runClient` and `./gradlew runServer`.
