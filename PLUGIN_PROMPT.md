# Task: build the MineTV server plugin (Paper / Purpur / Folia)

You are building **MineTV**, a server plugin that lets players turn flat walls, floors or ceilings of blocks into video screens. A separate client mod (Fabric) does all video decoding and rendering; this plugin is the authoritative server: it owns screens, permissions, queues, playback timelines and synchronisation. **`PROTOCOL.md` in the repository root is the binding network contract with the mod.** Read it fully before writing code and implement it exactly. Never change it silently (see its header).

Work autonomously, but follow the workflow in section 12.

---

## 1. Project facts

- Name: MineTV. Commands `/minetv`, alias `/mtv`. Java package root: `org.chubur.mineTV`. License: **MIT** (add a `LICENSE` file). Do not add any GPL dependency.
- Targets: **Minecraft Java 26.2 and newer**, on Paper, Purpur and **Folia**. Before you start, look up the current Paper API artifact for 26.2, the required Java version (expected Java 25 — verify it) and the current Gradle version. Do not guess version numbers.
- Build: Gradle (Kotlin DSL). Produce a single shaded jar; relocate every shaded library under `org.chubur.mineTV.libs`.
- `plugin.yml` must contain `folia-supported: true`. Soft-depend on LuckPerms.
- Server UI text: MiniMessage. Language files `lang/ru_RU.yml` and `lang/en_US.yml`; the language is selected in the config, Russian is the default.

## 2. Folia rules (critical)

- Never use `BukkitScheduler`. Write a small scheduler abstraction over Paper's `GlobalRegionScheduler`, `RegionScheduler`, `EntityScheduler` and `AsyncScheduler`. These exist on Paper too, so one code path covers all three servers.
- Block reads and writes at a screen's location go through the region scheduler for that location. Per-player actions (messages, particles, packets) go through the player's entity scheduler.
- Database I/O and any HTTP calls run on the async scheduler, never on a tick thread.
- Shared state (the screen registry, queues, playback states) must be thread-safe: concurrent maps plus immutable snapshots, or per-screen locks. Explain your choice in a code comment.
- Register commands with Paper's Brigadier lifecycle API (`LifecycleEvents.COMMANDS`).

## 3. Core concepts

- **Screen:** a flat rectangle of blocks of the configured screen material (default `BLACK_CONCRETE`). Size from 1×1 up to `maxWidth × maxHeight` (default 50×50), exactly one block thick, in any orientation: vertical walls along X or Z, or horizontal floors and ceilings. Each screen has a `facing`, the side the picture is shown on.
- Persisted screen fields: id (UUID), name, owner UUID + last known name, world, inclusive min/max block coords, facing, locked flag, trusted players, mode (`LOCAL` / `SHARED` / `BROADCAST`), loop mode, shuffle, autoplay, audio mode (`NORMAL` / `SPATIAL`), audio radius, fit mode, the queue, and the playback state (the timeline anchor from PROTOCOL.md). Per-player settings (volume, quality, subtitles, audio track) are client-side and are never stored by the plugin.

## 4. Selection and creation

- **Wand.** Item material from config (default `DIAMOND_AXE`). `wand.requireTag` (default `false`): when `true`, only the item given by `/mtv wand` (marked with a PersistentDataContainer tag) works. Using the wand requires permission `minetv.create`.
- **Left click** on a block sets point 1, **right click** sets point 2. Cancel the event **only** when the clicked block is the screen material, so normal axe use keeps working. After each change, send the `Selection` packet to mod clients (the mod draws the outline) and a chat or action-bar message to everyone.
- **`/mtv create [name]`** validates the selection:
  - both points are set and in the same world;
  - the rectangle is exactly one block thick;
  - width and height are within the config limits;
  - every block in it is the screen material — otherwise report the coordinates of the first block that isn't;
  - it does not overlap an existing screen;
  - the player is below their screen limit (section 7).
- **Facing.** Taken from the player's position relative to the plane at creation time. For a vertical plane, the picture faces the half-space the player stands in. For a horizontal plane, it faces `UP` if the player's eyes are above the plane, otherwise `DOWN`. `/mtv flip` reverses the facing.
- After creation, broadcast `ScreenFull` to mod players in tracking range and clear the creator's selection.

## 5. Interaction and protection

- **Opening the menu.** The mod sends `OpenMenuRequest` when a player shift + right-clicks a screen. Answer with `OpenMenu` and the player's permission bitmask (PROTOCOL.md §3), or with `Denied`.
- **Block protection.** Cancel breaking of screen blocks by anyone except the owner and `minetv.admin`. When the owner or an admin breaks one block, the whole screen is deleted (with a chat message). Also protect screen blocks from explosions (entity and block), pistons (push and pull), fire, and block changes caused by entities such as endermen.
- **Locking.** When a screen is locked, only the owner, trusted players (`/mtv trust <player>`, `/mtv untrust <player>`) and players with `minetv.bypass.lock` or `minetv.admin` get `CAN_CONTROL`, `CAN_EDIT_QUEUE` and `CAN_EDIT_SETTINGS`. When it is unlocked, every player with `minetv.use` gets them. `CAN_LOCK` and `CAN_DELETE` always belong to the owner and admins only. Whenever lock state, trust list or permissions change, push `PermissionsUpdate` to affected players.
- **BROADCAST mode.** `CAN_CONTROL` is always 0, for every player including the owner.

## 6. Commands

All commands need full tab-completion. Every action available in the mod menu must also be possible through a command. Commands that act on a screen take an optional `--screen <id|name>` argument; when it is omitted, use the screen the player is looking at (ray-trace up to 64 blocks).

```
/mtv wand
/mtv create [name]
/mtv delete [--screen]                (asks for confirmation: /mtv confirm within 15 s)
/mtv list [player]                    (clickable entries)
/mtv info [--screen]
/mtv rename <name>
/mtv flip
/mtv lock | unlock
/mtv trust <player> | untrust <player>
/mtv url <url>                        (= queue REPLACE_ALL)
/mtv queue add <url> | remove <index> | move <from> <to> | clear | list | jump <index>
/mtv play | pause | next | prev
/mtv seek <time>                      (accepts 90, 1:30, 1:02:03, +10, -10)
/mtv speed <0.25..2.0>
/mtv mode <local|shared|broadcast>
/mtv loop <none|one|all>
/mtv shuffle <on|off>
/mtv autoplay <on|off>
/mtv audio <normal|spatial>
/mtv radius <blocks>
/mtv fit <letterbox|stretch|crop>
/mtv volume <0..200>                  (sends a ClientSetting packet; per-player)
/mtv quality <auto|1080p|720p|...>    (ClientSetting)
/mtv subtitles <off|lang code>        (ClientSetting)
/mtv audiotrack <lang code|default>   (ClientSetting)
/mtv reload                           (minetv.reload)
```

- In LOCAL mode, `play`, `pause`, `seek` and `speed` from a mod player are sent back to that player as `ClientSetting` `LOCAL_*` packets, so they affect only that player.
- When the console or a non-mod player adds a URL, store it with `sourceType` detected from the URL pattern (§8), an empty title and `durationMs = -1`, and wait for a `METADATA` report from a mod client.

## 7. Permissions and limits (LuckPerms-friendly)

| Permission | Purpose |
|---|---|
| `minetv.use` | open menus, watch, control unlocked screens. Default: true |
| `minetv.create` | use the wand and create screens. Default: true |
| `minetv.limit.<n>` | screen limit = n; the highest granted value wins |
| `minetv.limit.unlimited` | no limit |
| `minetv.source.youtube` / `.twitch` / `.hls` / `.direct` | allowed sources. Default: true. Drives `allowedSources` in `HelloAck` and is enforced on every queue add |
| `minetv.mode.broadcast` | may switch a screen to BROADCAST. Default: true |
| `minetv.bypass.lock` | control locked screens |
| `minetv.admin` | everything on any screen, including delete. Default: op |
| `minetv.reload` | reload the config. Default: op |

- Effective limit: `minetv.limit.unlimited` → LuckPerms meta key `minetv-limit` (if LuckPerms is present) → highest `minetv.limit.<n>` → `defaultScreenLimit` from config (default 3). Explain this chain in `README.md` with ready-made LuckPerms commands.
- The limit counts screens owned by the player across the whole server.

## 8. Sources

Detect `SourceType` from the URL only; the plugin never downloads or resolves media.

- **YouTube:** `youtube.com/watch`, `youtu.be`, `youtube.com/live`, `youtube.com/shorts`, `youtube.com/playlist` and `music.youtube.com`.
- **Twitch:** `twitch.tv/<channel>` → `TWITCH_LIVE`; `twitch.tv/videos/<id>` → `TWITCH_VOD`; `clips.twitch.tv/...` and `twitch.tv/<channel>/clip/...` → `TWITCH_CLIP`.
- **HLS:** the path ends in `.m3u8`.
- **DIRECT:** other `http(s)` URLs.

Uploading local files is **out of scope** for this version. Keep the code structured so that an upload service can be added later.

## 9. Playback engine (server timeline)

Implement exactly the semantics of PROTOCOL.md §4, §8 and §9:

- Re-anchor on every change and increase the revision. Broadcast `Playback` to all mod players in tracking range.
- Use the server's wall clock (`System.currentTimeMillis()`) for anchors. Answer `ClockPing` immediately on the netty/async path — do not wait for a tick — so the timestamps stay accurate.
- **Autoplay timers.** Use a single async ticking service (every 250 ms) that checks all screens. Do not create one scheduled task per screen.
- **LOCAL-mode autoplay.** Track which viewers have reported `ENDED` for the current item. Advance when the owner reports it, or according to `localAutoplayFallback`.
- **Loop and shuffle.** With `LoopMode.ONE`, restart the item. With `LoopMode.ALL`, wrap to the start. With shuffle on, pick a random unplayed item; keep a played-set and reset it when everything has been played.
- **Errors.** On an `ERROR` report from the owner (or from the majority of viewers), skip to the next item after 3 s and log the error.
- **Restarts.** Persist the playback state. After a server restart, PLAYING screens resume (SHARED and BROADCAST continue from the saved position; live streams simply rejoin the live edge).

## 10. Players without the mod

- Detect them as PROTOCOL.md §6 describes.
- Send the configurable join message (MiniMessage). It supports a `<download_link>` placeholder; `nonModded.showDownloadLink` (default `true`) and `nonModded.downloadUrl` control the link, and the message can be turned off entirely.
- Show a particle outline around every screen within `nonModded.particleRange` (default 32 blocks): `DUST` particles, colour and size from config, every `nonModded.particleIntervalTicks` (default 20) ticks, step `nonModded.particleSpacing` (default 0.5 blocks). Send the particles only to non-mod players, using the player-targeted `spawnParticle`. Keep the cost low: batch per player and skip screens the player cannot see by distance.

## 11. Storage, config, tracking

- **Storage.** SQLite by default (bundled driver); MySQL/MariaDB optional through HikariCP. Write a schema-versioned migration system. Keep everything in memory and write through asynchronously with debouncing (playback anchors at most once per 5 s per screen, except on shutdown, when everything is flushed synchronously).
- **Tracking.** Send screens only to mod players in the same world within `trackingRange` (default 128 blocks from the nearest point of the screen). Re-evaluate every second and on teleport, world change, join and quit. Send `ScreenRemove` when a screen leaves range.
- **Config** (`config.yml`, every key commented): language, screen material(s) (a list), wand material and `requireTag`, `maxWidth`, `maxHeight`, `defaultScreenLimit`, `maxRadius` (default 64), `defaultRadius` (default 24), `playlistImportLimit` (default 200), `trackingRange`, `modDetectionTimeoutSeconds`, `localAutoplayFallback`, rate limits, `nonModded.*`, and the database settings. `/mtv reload` applies everything that can be applied at runtime.
- Optional bStats metrics, disabled by default.

## 12. Workflow and quality bar

1. **Before coding**, write `PLAN.md` with: the module and package layout, the class list, the threading model for Folia, and the order of milestones. Then implement milestone by milestone, keeping the project building at every step.
2. **Milestones:**
   - M1 — protocol codec + unit tests (include the PROTOCOL.md examples);
   - M2 — screens, selection, creation, protection, storage;
   - M3 — commands + permissions + limits;
   - M4 — playback timeline, clock sync, queue, autoplay, modes;
   - M5 — non-mod players (message + particles), tracking;
   - M6 — README, polishing, a test run on Paper **and** Folia.
3. Use `run-paper` (or an equivalent Gradle task) for Paper and Folia test servers. Since the mod may not exist yet, write a **fake-client test harness**: unit or integration tests that feed raw protocol bytes into the packet handlers and assert the packets that come out.
4. No stubs, TODO placeholders or "left as an exercise" code in delivered milestones. If something is genuinely impossible, say so clearly in `PLAN.md` and in your reply.
5. Keep classes small and focused. Write Javadoc on public APIs. Write code comments in English. User-facing text goes only into the lang files.
6. Finish with a `README.md` (in Russian) that covers installation, the config, every command and permission, LuckPerms examples and known limitations.
