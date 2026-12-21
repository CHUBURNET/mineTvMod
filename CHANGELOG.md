# Changelog

🇷🇺 Русская версия → [docs/ru/CHANGELOG.md](docs/ru/CHANGELOG.md)

All notable changes to MineTV (the Fabric mod) are listed here, as players and server administrators see them.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Versions are pre-releases
(`1.0.0-beta.N`).

The mod and the MineTV plugin for Paper speak one network protocol. A client and a server work together only when
their protocol versions are equal; each entry names the protocol and the oldest compatible plugin.

## [Unreleased]

## [1.0.0-beta.9] - 2026-12-21

Protocol v2 (packets unchanged, new queue behaviour, PROTOCOL.md §11.5). **Update the mod and the MineTV plugin
together: the new behaviour needs mod 1.0.0-beta.9 and plugin 1.0.0-beta.7.** With an older plugin the menu still
asks, but "Yes" only moves the video and does not switch. Minecraft **26.2.x** only.

### Changed

- Reordering the queue past the playing video now switches on the server, and the playing video is no longer
  removed. Two moves switch: a video from below the playing one moved onto its place or higher (the moved video
  plays), and the playing video moved down (the video that took its place plays). The new video starts from the
  beginning; the one that was playing stays in the queue at its new place. Before, "Yes" in the menu also removed
  it, as a jump does. The menu asks only in these two cases; `/mtv queue move` follows the same rule without asking.
  Other moves, including moving a video from above the playing one or moving the playing one up, switch nothing.

## [1.0.0-beta.8] - 2026-12-21

Protocol v2 (unchanged). Compatible with the MineTV plugin **1.0.0-beta.2 or newer**; **1.0.0-beta.6 or newer is
recommended**: it has the same chat messages and the same ways to clear the selection. Minecraft **26.2.x** only.

### Changed

- Server language files in `config/minetv/lang/` no longer freeze the texts. At start-up (and on `/mtv reload`)
  each copy gets the keys it is missing, and every line nobody edited is updated to the mod's new text; lines an
  administrator changed are left as they are. The log says once how many keys were added or updated. The mod keeps
  the texts each copy was last updated from in `config/minetv/lang/.bundled/` (do not edit them). The beta.7 advice
  to delete a copy for the new `/mtv help` is no longer needed.

### Fixed

- The chat line about a failed video said "skipped" when it was the last video and the loop was off, although
  nothing else played; it now says the video could not be played.
- Moving the playing video down in the menu queue left it playing although another video was now above it. Moving
  works the same in both directions now: whenever another video ends up above the playing one, the menu asks
  "Another video will start playing. Switch?", and "Yes" switches to that video.

## [1.0.0-beta.7] - 2026-12-21

Protocol v2 (unchanged). Compatible with the MineTV plugin **1.0.0-beta.2 or newer**. Minecraft **26.2.x** only.

### Added

- `/mtv wand clear` (also `/mtv deselect`) clears the wand selection; so does Shift + right-click into the air
  with the wand. The selection outline disappears at once.
- When a video cannot be played and the screen skips it (or stops on it), everyone watching that screen gets a chat
  line with the title and the reason, e.g. "“Some stream” skipped: This channel is not live right now".
- Moving a queue item above the one that is playing asks "This video will start playing now. Switch?"; "Yes"
  moves it and plays it right away.

### Changed

- The screen shows why a video could not be played (not live, private, 18+, not available in your country, members
  only…) instead of the generic "This video could not be played", which is left for unknown reasons.
- The "⏮ Previous" button is now "⟲ From start" (it always restarted the current video). It is disabled when
  nothing is playing or the video is a live stream; "Next ⏭" is disabled on the last video when the loop is off.
  The tooltip of a disabled button says why.
- `/mtv url` and `/mtv queue add` on the built-in server treat YouTube links exactly like the plugin: a playlist is
  refused with a hint to import it through the mod menu, a channel, search or feed page is refused as several
  videos, and a video link that carries a playlist adds only that video.
- The menu imports every form of a YouTube playlist link (`watch?list=`, `youtu.be/?list=`, embedded playlists,
  YouTube Music `browse/VL…`), not only `/playlist?list=`.
- The picture no longer uses a depth offset: it cannot show through blocks or entities right in front of it, even
  at a grazing angle.
- Server language files copied to `config/minetv/lang/` earlier keep their old `/mtv help` text; new messages come
  from the mod. Delete a copy to get the updated help.

## [1.0.0-beta.6] - 2026-12-21

Protocol v2. Compatible with the MineTV plugin **1.0.0-beta.2 or newer**. Minecraft **26.2.x** only.

### Added

- "Auto" quality adapts to the connection: after two stalls (buffering while playing) within a minute the screen
  switches one quality step down, and after 90 seconds without a stall it tries one step up again. A step up that
  stalls again waits twice as long before the next try (up to 8 minutes). The switch is the usual seamless one, so
  synchronisation does not change. A quality chosen in the menu is never changed; `/mtvclient debug` shows the
  current limit.

### Fixed

- The game crashed (EXCEPTION_ACCESS_VIOLATION in `avformat-62.dll`) when a live stream ended, when a Twitch
  stream was closed, or when the playing item was removed from the queue — on every player watching that screen.
- Changing the audio device wrote the same "OpenAL context changed" line to the log once per screen; it is now one
  line per change.

## [1.0.0-beta.5] - 2026-12-17

Protocol v2. Compatible with the MineTV plugin **1.0.0-beta.2 or newer**. Minecraft **26.2.x** only.

### Fixed

- The game crashed at start-up on Minecraft 26.3 and 26.4 ("Mixin target … EndermanTakeBlockGoal was not found").

### Changed

- **Action may be needed:** the mod now declares only the Minecraft versions it was tested on (26.2.x). On another
  version Fabric does not start the game and names the version the mod needs; until a build for your version is
  released, stay on Minecraft 26.2.
- Screen protection (against endermen, explosions, pistons, falling blocks and other world mechanics) can no longer
  stop the game: if a part of it does not fit the Minecraft version, the game starts and the log says once which
  protection is not available.

## [1.0.0-beta.4] - 2026-12-17

Protocol v2. Compatible with the MineTV plugin **1.0.0-beta.2 or newer**; plugin 1.0.0-beta.3 and newer use the
same server texts and the same language rule.

### Added

- Ten languages for the client interface and the server messages: English, Russian, Ukrainian, German, French,
  Spanish, Portuguese (Brazil), Polish, Chinese (Simplified) and Japanese. All but English and Russian are machine
  translations; corrections are welcome as [GitHub issues](https://github.com/CHUBURNET/mineTvMod/issues).
- Server messages (chat, action bar, command errors, "denied") reach every player in the language of their client.
  A missing language falls back to another country of the same language (for example `pt_pt` → Portuguese
  (Brazil)), then to the server's `language`, then to English.

### Changed

- English is the default language. In the server configuration `language` now defaults to `en_US` for new
  installations; an existing `config/minetv-server.json` keeps its value. The console uses this language.
- Words that were always English are translated: on/off, yes/no, "live", playback states and facings in
  `/mtv info`, `/mtv list`, the "created" and "flipped" messages and the queue listing, and the lines of
  `/mtvclient status`.
- The documentation is in English; the Russian README and third-party notices moved to `docs/ru/`.

### Fixed

- Menu, "Screen" tab: the rotation button covered the owner's name.
- Menu, "Audio" tab: the volume note ran off the screen in long languages.
- Labels that did not fit their buttons in several languages were shortened.

## [1.0.0-beta.3] - 2026-12-17

Protocol v2. Compatible with the MineTV plugin **1.0.0-beta.2 or newer**.

### Added

- Error message for Twitch streams and VODs for subscribers only.
- Error message when a source has video only in codecs MineTV cannot decode.
- "No picture" message on a screen that should show video but has shown no frame for 20 seconds, instead of a black
  screen or endless loading. Details are in `/mtvclient debug`.

### Changed

- **Client setting `liveLatencyTarget`** (in the menu: "Min. live latency (LOCAL)") now applies to screens in LOCAL
  mode only. SHARED and BROADCAST screens always use 8 seconds, so that every player sees the same moment of a live
  stream.
- Live latency is chosen once per stream and is the same on every client; streams that publish segments late get a
  latency large enough to play.
- "Auto" quality never picks a stream variant in a codec the client cannot decode. Twitch is asked for HEVC streams
  when the client can decode them. AV1 decodes in software.

### Fixed

- Some Twitch channels showed the author and title but no picture (their playlists lag about 25 seconds behind real
  time).
- Two players with different live latency settings saw the same live stream seconds apart.
- Game crashes when videos were switched quickly (jump to an item, next, quality change), above all with HLS and
  live streams. Very fast repeated switching of HLS streams can still crash in rare cases; this is being
  investigated.
- A quick reopen of a video sometimes failed with a network error ("header parser received no bytes").
- Memory of a closed video was held for 15 more seconds.

## [1.0.0-beta.2] - 2026-12-16

Protocol **v2**. Compatible with the MineTV plugin **1.0.0-beta.2 or newer**.

### Added

- Picture rotation by 0/90/180/270°: `/mtv rotate [0|90|180|270]` and the "Rotation" button on the "Screen" tab. A
  portrait video on a rotated screen fits the new proportions.
- A new horizontal screen (floor or ceiling) is created so that the picture reads correctly from where its creator
  was looking.

### Changed

- **Action required: protocol v2.** Update the mod on clients and servers together, and the plugin on Paper servers
  to 1.0.0-beta.2. A client with mod 1.0.0-beta.1 cannot use screens on a v2 server and gets an "update the mod"
  message. Screens saved by beta.1 load without changes (rotation 0).
- Queue: a watched video leaves the queue. Loop "all" moves it to the end instead; loop "one" restarts a video only
  when it ends by itself, while "Next" and a jump remove it.
- "Previous" restarts the current video (in LOCAL, for you only); with nothing playing it is refused.
- Switching a screen from LOCAL to SHARED or BROADCAST in the menu continues from the position of the player who
  switched it.
- After a server restart SHARED screens come back paused at the saved position; BROADCAST screens and live streams
  keep playing; LOCAL screens start the current video from the beginning.
- The LIVE badge is no longer drawn on the screen (the menu and `/mtvclient debug` still show it).
- An invalid wand selection shows a red outline; the reason comes only from the server, as a detailed message.

### Fixed

- After leaving a world, the sound of screens kept playing in the title screen.

## [1.0.0-beta.1] - 2026-12-16

Protocol v1. Works with the MineTV plugin **1.0.0-beta.1** only.

### Added

- First public version: video screens built from blocks (black concrete by default), created with a wand and
  `/mtv create`.
- Sources: YouTube (videos, live streams, Shorts, playlists, YouTube Music), Twitch (live streams, VODs, clips), HLS
  and direct links to video files. Nothing is downloaded at runtime; FFmpeg is bundled for Windows, Linux and macOS
  use a system FFmpeg 8.
- Playback synchronised between players in SHARED, BROADCAST and LOCAL modes; queue with loop, shuffle, autoplay and
  playlist import.
- Menu on Shift + right-click with the tabs "Player", "Queue", "Video", "Audio" and "Screen"; personal volume,
  quality, subtitles and audio track per screen.
- NORMAL and SPATIAL sound, dubbed audio tracks and subtitles.
- Only the nearest visible screens decode video (`maxActiveScreens`); optional hardware decoding on Windows.
- Built-in server part for singleplayer, LAN and dedicated Fabric servers: `/mtv` commands, permissions through
  fabric-permissions-api (LuckPerms), screen limits, `config/minetv-server.json`, protection of screen blocks, a
  download link and particle outlines for players without the mod.
- Client settings (`/mtvclient options`, Mod Menu), `/mtvclient debug` and `/mtvclient status`.
- Compatible with Sodium and Iris (Iris on OpenGL only).

[Unreleased]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.9...HEAD
[1.0.0-beta.9]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.8...v1.0.0-beta.9
[1.0.0-beta.8]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.7...v1.0.0-beta.8
[1.0.0-beta.7]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.6...v1.0.0-beta.7
[1.0.0-beta.6]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.5...v1.0.0-beta.6
[1.0.0-beta.5]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.4...v1.0.0-beta.5
[1.0.0-beta.4]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.3...v1.0.0-beta.4
[1.0.0-beta.3]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.2...v1.0.0-beta.3
[1.0.0-beta.2]: https://github.com/CHUBURNET/mineTvMod/compare/v1.0.0-beta.1...v1.0.0-beta.2
[1.0.0-beta.1]: https://github.com/CHUBURNET/mineTvMod/releases/tag/v1.0.0-beta.1
