package org.chubur.mineTV.server.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.ScreenSnapshot;

/**
 * JSON form of a {@link ScreenSnapshot} plus the time its timeline anchor was written (the counterpart of
 * the plugin's {@code pb_saved_at} column). Enums are stored by name, so the file survives reordering.
 */
public final class ScreenJson {

    /** File format version. */
    public static final int FORMAT = 1;

    private ScreenJson() {
    }

    /**
     * A stored screen.
     *
     * @param snapshot snapshot
     * @param savedAt  server time the timeline anchor was written
     */
    public record Stored(ScreenSnapshot snapshot, long savedAt) {
    }

    /** @return JSON of a snapshot */
    public static JsonObject write(ScreenSnapshot s, long savedAt) {
        JsonObject o = new JsonObject();
        o.addProperty("id", s.id().toString());
        o.addProperty("name", s.name());
        o.addProperty("owner", s.owner().toString());
        o.addProperty("ownerName", s.ownerName());
        o.addProperty("world", s.world());
        JsonArray box = new JsonArray();
        Cuboid b = s.bounds();
        for (int v : new int[] {b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()}) {
            box.add(v);
        }
        o.add("bounds", box);
        o.addProperty("facing", s.facing().name());
        o.addProperty("locked", s.locked());
        JsonArray trusted = new JsonArray();
        s.trusted().forEach(u -> trusted.add(u.toString()));
        o.add("trusted", trusted);
        o.addProperty("mode", s.mode().name());
        o.addProperty("loop", s.loop().name());
        o.addProperty("shuffle", s.shuffle());
        o.addProperty("autoplay", s.autoplay());
        o.addProperty("audioMode", s.audioMode().name());
        o.addProperty("radius", s.radius());
        o.addProperty("fit", s.fit().name());
        o.addProperty("rotation", s.rotation());
        JsonArray queue = new JsonArray();
        for (QueueItem q : s.queue()) {
            JsonObject item = new JsonObject();
            item.addProperty("id", q.itemId().toString());
            item.addProperty("url", q.url());
            item.addProperty("source", q.sourceType().name());
            item.addProperty("title", q.title());
            item.addProperty("duration", q.durationMs());
            item.addProperty("addedBy", q.addedBy().toString());
            queue.add(item);
        }
        o.add("queue", queue);
        o.addProperty("queueRevision", s.queueRevision());
        PlaybackState p = s.playback();
        JsonObject pb = new JsonObject();
        pb.addProperty("revision", p.revision());
        if (p.itemId() != null) {
            pb.addProperty("item", p.itemId().toString());
        }
        pb.addProperty("index", p.queueIndex());
        pb.addProperty("state", p.state().name());
        pb.addProperty("anchorTime", p.anchorServerTimeMs());
        pb.addProperty("anchorPos", p.anchorPositionMs());
        pb.addProperty("speed", p.speed());
        pb.addProperty("savedAt", savedAt);
        o.add("playback", pb);
        return o;
    }

    /**
     * Reads a screen.
     *
     * @param o JSON
     * @return stored screen
     * @throws RuntimeException on missing or malformed fields
     */
    public static Stored read(JsonObject o) {
        JsonArray box = o.getAsJsonArray("bounds");
        Cuboid bounds = Cuboid.of(box.get(0).getAsInt(), box.get(1).getAsInt(), box.get(2).getAsInt(),
                box.get(3).getAsInt(), box.get(4).getAsInt(), box.get(5).getAsInt());
        Set<UUID> trusted = new LinkedHashSet<>();
        for (JsonElement e : o.getAsJsonArray("trusted")) {
            trusted.add(UUID.fromString(e.getAsString()));
        }
        List<QueueItem> queue = new ArrayList<>();
        for (JsonElement e : o.getAsJsonArray("queue")) {
            JsonObject q = e.getAsJsonObject();
            queue.add(new QueueItem(UUID.fromString(q.get("id").getAsString()), q.get("url").getAsString(),
                    enumOf(SourceType.class, q.get("source").getAsString()),
                    q.get("title").getAsString(), q.get("duration").getAsLong(),
                    UUID.fromString(q.get("addedBy").getAsString())));
        }
        JsonObject pb = o.getAsJsonObject("playback");
        PlaybackState playback = new PlaybackState(pb.get("revision").getAsLong(),
                pb.has("item") ? UUID.fromString(pb.get("item").getAsString()) : null, pb.get("index").getAsInt(),
                enumOf(PlayState.class, pb.get("state").getAsString()),
                pb.get("anchorTime").getAsLong(), pb.get("anchorPos").getAsLong(), pb.get("speed").getAsFloat());
        ScreenSnapshot snap = new ScreenSnapshot(UUID.fromString(o.get("id").getAsString()),
                o.get("name").getAsString(), UUID.fromString(o.get("owner").getAsString()),
                o.get("ownerName").getAsString(), o.get("world").getAsString(), bounds,
                Facing.valueOf(o.get("facing").getAsString()), o.get("locked").getAsBoolean(), Set.copyOf(trusted),
                enumOf(PlaybackMode.class, o.get("mode").getAsString()),
                enumOf(LoopMode.class, o.get("loop").getAsString()),
                o.get("shuffle").getAsBoolean(), o.get("autoplay").getAsBoolean(),
                enumOf(AudioMode.class, o.get("audioMode").getAsString()),
                o.get("radius").getAsFloat(), enumOf(FitMode.class, o.get("fit").getAsString()),
                o.has("rotation") ? Math.floorMod(o.get("rotation").getAsInt(), 4) : 0,
                List.copyOf(queue), o.get("queueRevision").getAsLong(), playback);
        return new Stored(snap, pb.get("savedAt").getAsLong());
    }

    /** Unknown names (a newer file) fall back to the first constant instead of dropping the screen. */
    private static <E extends Enum<E>> E enumOf(Class<E> type, String name) {
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException e) {
            return type.getEnumConstants()[0];
        }
    }
}
