# MineTV Network Protocol — v2 (binding contract)

This file is shared verbatim between two independent codebases:

- **MineTV plugin** (Paper / Purpur / Folia, Java, MIT)
- **MineTV mod** (Fabric, Java, GPLv3) — its client talks to the plugin, and its own built-in server side (singleplayer / Fabric dedicated server) must speak the exact same protocol.

Both implementations MUST follow this document byte-for-byte. Neither side may change it unilaterally. If an implementer believes a change is necessary, they must not silently diverge: they write the proposal into `PROTOCOL_CHANGES.md` and stop to ask the human, who will apply it to both projects.

---

## 1. Transport

- One plugin channel / custom payload id: **`minetv:main`**.
- Every payload = `VarInt packetId` followed by that packet's fields.
- Fabric side: register one play payload type for `minetv:main` in both directions (C2S and S2C) with a raw-bytes codec, and do your own encoding/decoding on top. This makes Fabric automatically announce the channel via `minecraft:register`, which Paper requires.
- Paper side: `registerIncomingPluginChannel` / `registerOutgoingPluginChannel` for `minetv:main`.
- Size limits: C2S payloads must stay **≤ 32 000 bytes** (vanilla serverbound custom-payload limit). S2C payloads must stay **≤ 1 000 000 bytes**. Anything that could exceed a limit (big queues, playlists) must be split into batches (see `QueueEdit` and `QueueState`).
- Unknown packet ids: log once at debug level and ignore. Never kick for that.

## 2. Primitive encoding (all big-endian)

| Type | Encoding |
|---|---|
| `Bool` | 1 byte, 0 or 1 |
| `Byte` | 1 byte signed |
| `Int` | 4 bytes |
| `Long` | 8 bytes |
| `Float` | 4 bytes IEEE-754 |
| `VarInt` / `VarLong` | Minecraft-style LEB128, 7 bits per byte, low groups first. Example: 300 → `AC 02` |
| `String(max)` | `VarInt` byte length + UTF-8 bytes. Reject if byte length > max×4 or char length > max. Example: "hi" → `02 68 69` |
| `UUID` | `Long` most-significant bits + `Long` least-significant bits |
| `Enum` | `VarInt` ordinal, using the exact order listed in this document |
| `Optional<T>` | `Bool` present + `T` if present |
| `List<T>` | `VarInt` count + items |

Both projects must contain unit tests that encode/decode every packet and check the two examples above.

## 3. Enums (order = ordinal, never reorder; only append)

- `PlaybackMode`: `LOCAL`, `SHARED`, `BROADCAST`
- `PlayState`: `IDLE`, `PLAYING`, `PAUSED`, `WAITING_NEXT`, `ERROR`
- `LoopMode`: `NONE`, `ONE`, `ALL`
- `AudioMode`: `NORMAL`, `SPATIAL`
- `FitMode`: `LETTERBOX`, `STRETCH`, `CROP`
- `SourceType`: `UNKNOWN`, `YOUTUBE`, `TWITCH_LIVE`, `TWITCH_VOD`, `TWITCH_CLIP`, `HLS`, `DIRECT`
- `Facing`: `DOWN`, `UP`, `NORTH`, `SOUTH`, `WEST`, `EAST` (same order as Minecraft `Direction`)
- `ControlAction`: `PLAY`, `PAUSE`, `SEEK`, `NEXT`, `PREV`, `JUMP_TO`, `SET_SPEED`, `SET_MODE`, `SET_LOOP`, `SET_SHUFFLE`, `SET_AUDIO_MODE`, `SET_RADIUS`, `SET_LOCKED`, `FLIP`, `SET_NAME`, `SET_FIT`, `SET_AUTOPLAY`, `SET_ROTATION` (v2)
- `QueueOp`: `ADD`, `REMOVE`, `MOVE`, `CLEAR`, `REPLACE_ALL`
- `ReportEvent`: `ENDED`, `ERROR`, `METADATA`
- `ClientSettingKey`: `VOLUME`, `QUALITY`, `SUBTITLES`, `AUDIO_TRACK`, `LOCAL_PLAY`, `LOCAL_PAUSE`, `LOCAL_SEEK`, `LOCAL_SPEED`

Permission bitmask (`Int`), sent per player per screen:

| Bit | Meaning |
|---|---|
| 0 | `CAN_CONTROL` — play/pause/seek/speed (only meaningful in SHARED; in BROADCAST always 0) |
| 1 | `CAN_EDIT_QUEUE` — add/remove/move/clear/next/prev/jump |
| 2 | `CAN_EDIT_SETTINGS` — mode, loop, shuffle, autoplay, audio mode, radius, fit, name, flip |
| 3 | `CAN_LOCK` — lock/unlock (owner + admin only) |
| 4 | `CAN_DELETE` — owner + admin only |

Source-permission bitmask (`Int`): bit = `SourceType` ordinal (bit 1 YouTube, 2 Twitch live, 3 Twitch VOD, 4 Twitch clip, 5 HLS, 6 Direct).

## 4. Shared data structures

```
QueueItem {
  UUID   itemId
  String(2048) url
  Enum   SourceType sourceType
  String(256)  title          // "" if unknown yet
  Long   durationMs           // -1 = unknown, -2 = live stream
  UUID   addedBy
}

PlaybackState {
  VarLong revision            // monotonically increasing per screen; clients drop older revisions
  Optional<UUID> itemId       // current queue item; absent = nothing playing
  VarInt queueIndex           // -1 if none
  Enum   PlayState state
  Long   anchorServerTimeMs   // server wall-clock (ms) at which anchorPositionMs was valid
  Long   anchorPositionMs     // media position at the anchor
  Float  speed                // 0.25 .. 2.0
}

ScreenData {
  UUID   screenId
  String(64) name
  UUID   owner
  String(16) ownerName
  String(128) dimension       // e.g. "minecraft:overworld"
  Int minX, Int minY, Int minZ, Int maxX, Int maxY, Int maxZ   // inclusive block coords
  Enum   Facing facing        // side the picture is shown on
  Bool   locked
  Enum   PlaybackMode mode
  Enum   LoopMode loop
  Bool   shuffle
  Bool   autoplay
  Enum   AudioMode audioMode
  Float  radius               // audio radius in blocks
  Enum   FitMode fit
  Byte   rotation             // v2: 0..3 quarter turns clockwise, seen from the facing side; 0 = picture top points up (vertical) / see §11.1 (horizontal)
  Int    permissions          // bitmask for the RECEIVING player
  PlaybackState playback
}
```

Position formula for SHARED and BROADCAST, used everywhere:

```
if state == PLAYING:
    position = anchorPositionMs + (serverNow - anchorServerTimeMs) * speed
else:
    position = anchorPositionMs
```

The server re-anchors (new anchor = current computed position, new revision) on every state change: play, pause, seek, speed change, item change.

## 5. Packets

### Client → Server

| Id | Name | Fields |
|---|---|---|
| 0x00 | `Hello` | `VarInt protocolVersion` (=2), `String(32) modVersion`, `Int capabilities` (bit0 = can decode video, bit1 = YouTube resolver, bit2 = Twitch resolver) |
| 0x01 | `ClockPing` | `Long clientMonotonicNanos` |
| 0x02 | `OpenMenuRequest` | `UUID screenId` |
| 0x03 | `Control` | `UUID screenId`, `Enum ControlAction action`, then the action argument: `SEEK` → `Long positionMs`; `JUMP_TO` → `VarInt index`; `SET_SPEED`/`SET_RADIUS` → `Float`; `SET_MODE` → `Enum PlaybackMode`, `Long positionMs` (v2, see §11.2; -1 = none); `SET_LOOP`/`SET_AUDIO_MODE`/`SET_FIT` → `Enum`; `SET_ROTATION` → `Byte` (0..3); `SET_SHUFFLE`/`SET_LOCKED`/`SET_AUTOPLAY` → `Bool`; `SET_NAME` → `String(64)`; `PLAY`/`PAUSE`/`NEXT`/`PREV`/`FLIP` → nothing |
| 0x04 | `QueueEdit` | `UUID screenId`, `Enum QueueOp op`, then: `ADD` → `VarInt insertIndex` (-1 = end), `List<QueueItem> items` (client fills in title/duration/sourceType it resolved; `itemId` and `addedBy` are ignored and assigned by the server); `REMOVE` → `UUID itemId`; `MOVE` → `UUID itemId`, `VarInt newIndex`; `CLEAR` → nothing; `REPLACE_ALL` → same as `ADD` (clears first, then starts playing index 0). Large playlists are sent as several `ADD` packets |
| 0x05 | `Report` | `UUID screenId`, `UUID itemId`, `Enum ReportEvent event`, then: `ENDED` → nothing; `ERROR` → `String(256) message`; `METADATA` → `String(256) title`, `Long durationMs`, `Enum SourceType` |

### Server → Client

| Id | Name | Fields |
|---|---|---|
| 0x00 | `HelloAck` | `VarInt protocolVersion`, `Int maxWidth`, `Int maxHeight`, `Float maxRadius`, `Int allowedSources` (source bitmask for this player), `Int playlistImportLimit` |
| 0x01 | `ClockPong` | `Long clientMonotonicNanos` (echo), `Long serverTimeMs` |
| 0x02 | `ScreenFull` | `ScreenData` — sent when a screen enters the player's tracking range, is created, or any non-playback field changes |
| 0x03 | `ScreenRemove` | `UUID screenId` |
| 0x04 | `Playback` | `UUID screenId`, `PlaybackState` |
| 0x05 | `QueueState` | `UUID screenId`, `VarLong revision`, `VarInt totalCount`, `VarInt offset`, `List<QueueItem> items` — full queue, possibly split into several packets with the same revision (client assembles by offset, replaces queue once `offset + items.size == totalCount`) |
| 0x06 | `OpenMenu` | `UUID screenId`, `Int permissions` |
| 0x07 | `Selection` | `String(128) dimension`, `Optional<BlockPos> pos1`, `Optional<BlockPos> pos2`, `Bool valid`, `String(128) problem` (translation key or ""). `BlockPos` = 3 × `Int` |
| 0x08 | `ClientSetting` | `Optional<UUID> screenId` (absent = screen the player is looking at), `Enum ClientSettingKey key`, `String(64) value` — produced by commands such as `/mtv volume 80`; the client applies the setting locally |
| 0x09 | `Denied` | `UUID screenId`, `String(128) reasonTranslationKey` |
| 0x0A | `PermissionsUpdate` | `UUID screenId`, `Int permissions` |

## 6. Handshake and detection

1. On join the client sends `Hello` as soon as the play phase starts.
2. The server answers `HelloAck`, then `ScreenFull` + `QueueState` for every screen in tracking range.
3. A player who has not sent `Hello` within `modDetectionTimeoutSeconds` (server config, default 5) is treated as a non-mod player (warning message + particle outline, see the plugin spec).
4. On `protocolVersion` mismatch the server sends nothing else and shows the configured "outdated mod" message.

## 7. Clock synchronisation

- The client sends `ClockPing` every 2 s for the first 10 s after join, then every 15 s.
- For each pong: `rtt = nowNanos - echoedNanos`; `offset = serverTimeMs + rtt/2 - nowClientMs`.
- Keep the last 8 samples and use the offset from the sample with the **lowest RTT**. Smooth changes, never jump more than 50 ms per update unless the error exceeds 1 s.
- `serverNow = clientNow + offset`. All SHARED/BROADCAST positions are computed from `serverNow`.

## 8. Mode semantics

**SHARED.** The server is the single source of truth. Anyone with `CAN_CONTROL` can play, pause, seek and change speed. The client follows `PlaybackState` (drift-correction rules are in the mod spec).

**BROADCAST.** Same timeline as SHARED, but pause, seek and speed are rejected for everyone (`CAN_CONTROL` is always 0). Players who join late enter at the current timeline position. Queue editing, next/prev and mode switching still follow the normal permission rules. Live sources always play at the live edge.

**LOCAL.**
- The queue and the *current item* are shared and server-controlled.
- Playback position, pause, seek and speed are per-player and handled entirely client-side; the server ignores `PLAY`/`PAUSE`/`SEEK`/`SET_SPEED` in this mode.
- When a player reaches the end of the item, their client shows a "Waiting for the next video…" overlay.
- Switching to the next item happens:
  - on `NEXT`/`JUMP_TO` from anyone with `CAN_EDIT_QUEUE`; or
  - automatically (if `autoplay`) when the **screen owner** reports `ENDED`.
  - If the owner is offline or not within range, the server falls back to `localAutoplayFallback` (config): `ALL_VIEWERS_ENDED` (default), `FIRST_VIEWER_ENDED` or `NEVER`.
- When the item switches, every client switches immediately, even if they had not finished.

**Autoplay in SHARED/BROADCAST.** If `durationMs` is known, the server advances at `anchor + remaining/speed`. Otherwise it advances on the first `ENDED` report from a client whose position is plausible (within 5 s of the server timeline). It then applies `LoopMode` and `shuffle`.

**Metadata.** The server does not resolve media itself. The client that adds an item sends title/duration/type. For items added from the console or by a player without the mod, the first mod client that loads the item sends `Report METADATA`, and the server stores it and rebroadcasts `QueueState`.

## 9. Validation rules (server side, always)

- Re-check permissions for every C2S packet. Never trust the client's permission bitmask.
- Reject URLs longer than 2048 characters, URLs with a scheme other than `http`/`https`, and source types the player is not allowed to use.
- Rate-limit `Control` and `QueueEdit` (config, default 10 per second per player) and the size of `ADD` batches (`playlistImportLimit`, default 200 items per screen queue).

## 10. Clarifications (v1, binding)

This section does not change the wire format by itself; §11 lists the v2 changes. It fixes values and behaviour that §1–§9 left open. Both sides MUST follow it.

### 10.1 Translation keys

`Denied.reasonTranslationKey` and `Selection.problem` carry exactly one of the keys below, or `""` when there is no problem. Both projects ship all of them in `ru_ru` and `en_us`. The mod shows `Denied` as an action-bar message (or as a menu toast while the menu is open).

| Key | Meaning |
|---|---|
| `minetv.denied.no_permission` | Missing permission |
| `minetv.denied.locked` | Screen is locked and the player is not trusted |
| `minetv.denied.broadcast` | Pause/seek/speed in BROADCAST |
| `minetv.denied.local_mode` | Timeline control of a LOCAL screen from a command, by a player without the mod |
| `minetv.denied.rate_limited` | Too many `Control` / `QueueEdit` / `OpenMenuRequest` packets |
| `minetv.denied.unknown_screen` | No such screen |
| `minetv.denied.too_far` | Screen not in the player's tracking range |
| `minetv.denied.invalid_url` | Not http(s), or longer than 2048 characters |
| `minetv.denied.source_not_allowed` | Source type not allowed for the player |
| `minetv.denied.queue_full` | `playlistImportLimit` reached (the part of the batch that fits was added) |
| `minetv.denied.queue_empty` | PLAY/NEXT/PREV on an empty queue |
| `minetv.denied.invalid_index` | Index out of range (`JUMP_TO`, `MOVE`, negative insert index other than -1) |
| `minetv.denied.unknown_item` | `REMOVE`/`MOVE` of an unknown item |
| `minetv.denied.nothing_playing` | PAUSE/SEEK without a current item |
| `minetv.denied.live` | PAUSE, SEEK or SET_SPEED while the current item is live (`durationMs == -2` or `sourceType == TWITCH_LIVE`). Sent for `Control` packets in SHARED/BROADCAST, and for commands in every mode. `Control` packets in LOCAL are still silently ignored (§8): the mod itself blocks local pause, seek and speed on live items |
| `minetv.denied.invalid_value` | Speed outside 0.25..2.0, radius outside (0, maxRadius] |
| `minetv.denied.invalid_name` | Name blank, longer than 64 characters, or containing control characters |
| `minetv.denied.name_taken` | Another screen has this name |
| `minetv.denied.not_ready` | Server still loading screens after start-up |
| `minetv.selection.incomplete` | Point 1 or point 2 is missing |
| `minetv.selection.different_worlds` | Points are in different dimensions |
| `minetv.selection.not_flat` | Thicker than one block |
| `minetv.selection.too_large` | Larger than maxWidth × maxHeight |
| `minetv.selection.overlap` | Overlaps an existing screen |
| `minetv.selection.wrong_block` | (chat only) a block is not a screen material |
| `minetv.selection.limit_reached` | (chat only) the player's screen limit is reached |
| `minetv.selection.not_loaded` | (chat only) the area is not loaded |

`Selection.valid` covers only the geometric checks: completeness, world, thickness, size and overlap. Block materials and the player's limit are checked by `/mtv create`. The mod draws the outline green when `valid` is true and red when it is false, **without any text** (v2). The server itself shows the reason to every player, with details such as the maximum size, in the action bar or chat. `problem` stays in the packet for the debug overlay and logs.

Adding a key means appending a row here in both projects. A client that receives an unknown key shows the key itself.

### 10.2 `ClientSetting.value` formats

| Key | Value |
|---|---|
| `VOLUME` | integer `"0"`..`"200"` (percent) |
| `QUALITY` | `"auto"`, `"<height>p"` (e.g. `"1080p"`) or `"<height>p<fps>"` (e.g. `"720p60"`). Without fps, the client picks the highest fps at that height. If that height does not exist, it picks the nearest lower one; if there is no lower one, the lowest available |
| `SUBTITLES` | `"off"` or a lowercase BCP-47 language code (`"en"`, `"pt-br"`). Prefer manual tracks over auto-generated ones of the same language |
| `AUDIO_TRACK` | `"default"` (original track) or a lowercase language code |
| `LOCAL_PLAY`, `LOCAL_PAUSE` | `""` |
| `LOCAL_SEEK` | absolute milliseconds (`"90000"`), or a signed offset in milliseconds (`"+10000"` / `"-10000"`). The client clamps the result to [0, duration] |
| `LOCAL_SPEED` | decimal with a dot, `"0.25"`..`"2.0"` |

- `LOCAL_*` packets always carry the `screenId`; for the other keys it is optional, as in §5.
- Invalid values are ignored by the client, which shows `minetv.denied.invalid_value` locally.
- `LOCAL_*` packets received while the screen is not in LOCAL mode are ignored.

### 10.3 Behaviour rules

- **End of the queue with `LoopMode.NONE`:** see §11.3.
- **`PREV`:** replaced in v2 by §11.3.
- **`ADD` to a screen with nothing playing:** starts the first added item when `autoplay` is on. `REPLACE_ALL` always starts index 0.
- **Switching to BROADCAST:** resumes a paused timeline and resets the speed to 1.0, because nobody can change them afterwards.
- **Switching LOCAL → SHARED/BROADCAST:** replaced in v2 by §11.2.
- **Switching SHARED/BROADCAST → LOCAL:** the server sends `Playback` with `anchorPositionMs` = the current timeline position. When a LOCAL client receives a `Playback` whose `itemId` equals the item it is already playing, it keeps its own position. When it starts an item (a new `itemId`, or the first load), it starts at `anchorPositionMs`. For item changes inside LOCAL mode, the server always sends `anchorPositionMs = 0`.
- **ENDED plausibility in SHARED/BROADCAST:**
  - known duration: the report is accepted when the server timeline is within 5 s of the end;
  - unknown duration, or a live stream: the first ENDED for the current item is accepted, as long as it arrives at least 1 s after the item started.
- **ERROR skip:** if skipping would land on the same item again (single-item queue, or `LoopMode.ONE`), the screen stops (`ERROR` state, item kept) instead of retrying forever.

## 11. Changes in v2

v2 is not wire-compatible with v1: a v1 client gets the "outdated mod" message (§6.4) and the other way round. Everything not listed here is unchanged.

### 11.1 Screen rotation

- `ScreenData.rotation` (`Byte`, 0..3) turns the picture in quarter turns clockwise, as seen by a viewer looking at the `facing` side. Values outside 0..3 are rejected with `minetv.denied.invalid_value`.
- Rotation 0 on a horizontal screen (`facing` UP or DOWN): the picture's top edge points **north** (−Z). Each step turns it 90° clockwise as seen from the `facing` side: for UP the top goes N → E → S → W, for DOWN (seen from below, mirrored) N → W → S → E. This matches a vanilla item frame on the floor.
- With rotation 1 or 3 the picture's width runs along the screen's height, so the fit mode works with the swapped aspect ratio.
- Default at creation: vertical screens get 0 (picture top = up). Horizontal screens get the rotation for which the picture's top edge points away from the creator, along the horizontal direction the creator was looking (yaw rounded to the nearest of N/E/S/W), so the creator reads it upright from where they stood.
- `SET_ROTATION` needs `CAN_EDIT_SETTINGS`. Command: `/mtv rotate [0|90|180|270]`; without an argument it turns 90° clockwise. A change sends `ScreenFull`.
- `FLIP` keeps the rotation value; the picture is still seen upright from the new side for vertical screens.

### 11.2 Switching from LOCAL keeps the position

- `SET_MODE` carries `Long positionMs`. A mod client that switches a screen out of LOCAL sends its own local position of the current item; in any other case it sends -1.
- Switching LOCAL → SHARED/BROADCAST: if `positionMs >= 0` and the item is not live, the server re-anchors the current item at `positionMs` (clamped to [0, duration] when the duration is known) in state PLAYING, new revision. With -1 (console, a command, a player without the mod), it starts at 0 as before.
- Other switches ignore `positionMs`.

### 11.3 Watched items leave the queue

- When the screen moves forward from the current item (autoplay at its end, `NEXT`, `JUMP_TO`, ERROR skip), that item is **removed** from the queue, and the next one plays.
- `LoopMode.ALL`: the item is moved to the end of the queue instead of being removed, so the queue goes round. With `shuffle`, the next item is picked at random among the others.
- `LoopMode.ONE`: the item restarts and stays.
- `JUMP_TO` removes only the item that was playing; the items before the target stay.
- `PREV`: there is no history, so it always restarts the current item at 0 (SHARED/BROADCAST, not live) or locally (LOCAL). This replaces the `PREV` rule of §10.3.
- End of the queue with `LoopMode.NONE`: the last item is removed and the screen becomes `IDLE` with an empty queue (`itemId` absent, `queueIndex = -1`).
- In LOCAL mode the same happens when the item switches for everyone (§8).
- `LoopMode.ONE` affects only the natural end of the item. A manual `NEXT` or `JUMP_TO` under `LoopMode.ONE` removes the item as with `LoopMode.NONE`.
- With `LoopMode.NONE`, when the item that played was the last one but items remain earlier in the queue (after a `JUMP_TO`), the screen continues with index 0. It becomes `IDLE` only when the queue is empty.
- `PREV` while nothing is playing is denied with `minetv.denied.nothing_playing`.

### 11.4 After a server restart

- SHARED screens with a non-live item come back **PAUSED** at the saved position.
- BROADCAST screens and live items come back PLAYING (nobody could unpause a broadcast; live has no position).
- LOCAL screens keep their current item; clients start it at 0.

### 11.5 Reordering past the playing item switches without removing (v2, behaviour only)

- A `MOVE` switches the playing item only when the relative order of the playing item and an item **after** it changes:
  - an item that was after the playing item is moved to or above its position (moved "up past" it), or
  - the playing item itself is moved below one or more items that were after it (moved "down past" them).
- Then the server switches and starts the new item at 0 (SHARED/BROADCAST; in LOCAL it switches for everyone as in §8):
  - moved up past it → the **moved item** plays;
  - the playing item moved down → the item that now occupies the playing item's **previous index** plays.
- The previously playing item is **not removed**: it stays in the queue at its new position. This is the one exception to the removal rule of §11.3.
- No other move switches anything. In particular, moving an item that was **before** the playing item (up or down, even past it) or moving the playing item up never switches.
- Examples: `[A▶,B,C]` move C to 0 → `[C▶,A,B]`; `[A▶,B,C]` move A to 1 → `[B▶,A,C]`; `[A▶,B,C]` move A to 2 → `[B▶,C,A]`; `[X,A▶,B]` move X to 2 → `[A▶,B,X]` (no switch); `[X,A▶,B]` move X to 1 → `[A▶,X,B]` (no switch). `[X,A▶,B]` move B to 0 → `[B▶,X,A]`; `[X,A▶,B]` move A to 2 → `[X,B▶,A]`.
- The mod asks the player for confirmation before sending such a `MOVE` and sends only the `MOVE` (no `JUMP_TO`). Commands (`/mtv queue move`) follow the same rule without confirmation.
