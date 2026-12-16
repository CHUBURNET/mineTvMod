package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.core.ScreenPersistence;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.screen.ScreenRegistry;
import org.chubur.mineTV.server.screen.ScreenSnapshot;
import org.chubur.mineTV.server.storage.JsonScreenStorage;
import org.chubur.mineTV.server.storage.ScreenJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** JSON world storage: round trip and the plugin's debouncing rules. */
class StorageTest {

    @TempDir
    Path dir;

    private static Screen screen() {
        Screen s = new Screen(UUID.randomUUID(), "Cinema \"1\"", UUID.randomUUID(), "Alice", "minecraft:the_nether",
                Cuboid.of(-5, 60, 3, 4, 70, 3), Facing.NORTH, 24f);
        s.trust(UUID.randomUUID());
        s.locked(true);
        s.loop(LoopMode.ALL);
        s.rotation(3);
        s.queueUnsafe().add(new QueueItem(UUID.randomUUID(), "https://example.com/a.mp4", SourceType.DIRECT,
                "A", 120_000, s.owner()));
        s.queueUnsafe().add(new QueueItem(UUID.randomUUID(), "https://twitch.tv/x", SourceType.TWITCH_LIVE,
                "", -1, s.owner()));
        s.setItem(1000, 0, PlayState.PLAYING);
        return s;
    }

    @Test
    void snapshotRoundTrip() {
        ScreenSnapshot snap = screen().snapshot();
        ScreenJson.Stored stored = ScreenJson.read(ScreenJson.write(snap, 4242));
        assertEquals(snap, stored.snapshot());
        assertEquals(4242, stored.savedAt());
        assertEquals(3, stored.snapshot().rotation());
    }

    @Test
    void savesWithoutRotationLoadUnrotated() {
        // screens.json written by 1.0.0-beta.1 (protocol v1) has no "rotation" key
        com.google.gson.JsonObject json = ScreenJson.write(screen().snapshot(), 1);
        json.remove("rotation");
        assertEquals(0, ScreenJson.read(json).snapshot().rotation());
    }

    @Test
    void flushLoadDelete() throws Exception {
        AtomicLong clock = new AtomicLong(10_000);
        Path file = dir.resolve("minetv/screens.json");
        JsonScreenStorage storage = new JsonScreenStorage(file, clock::get, Logger.getAnonymousLogger());
        ScreenRegistry registry = new ScreenRegistry();
        storage.attach(registry);
        Screen a = screen();
        Screen b = screen();
        registry.add(a);
        registry.add(b);
        storage.changed(a, ScreenPersistence.ALL);
        storage.changed(b, ScreenPersistence.ALL);
        storage.flush(false);
        assertTrue(Files.exists(file));

        List<ScreenJson.Stored> loaded = new JsonScreenStorage(file, clock::get, Logger.getAnonymousLogger())
                .loadAll();
        assertEquals(2, loaded.size());
        ScreenJson.Stored first = loaded.stream().filter(x -> x.snapshot().id().equals(a.id())).findFirst()
                .orElseThrow();
        assertEquals(a.snapshot(), first.snapshot());
        assertEquals(10_000, first.savedAt());

        registry.remove(a.id());
        storage.deleted(a.id());
        storage.flush(false);
        loaded = new JsonScreenStorage(file, clock::get, Logger.getAnonymousLogger()).loadAll();
        assertEquals(1, loaded.size());
        assertEquals(b.id(), loaded.get(0).snapshot().id());
        storage.executor().shutdownNow();
    }

    @Test
    void playbackOnlyWritesAreDebounced() throws Exception {
        AtomicLong clock = new AtomicLong(10_000);
        Path file = dir.resolve("screens.json");
        JsonScreenStorage storage = new JsonScreenStorage(file, clock::get, Logger.getAnonymousLogger());
        ScreenRegistry registry = new ScreenRegistry();
        storage.attach(registry);
        Screen a = screen();
        registry.add(a);
        storage.changed(a, ScreenPersistence.ALL);
        storage.flush(false);

        clock.set(12_000);
        storage.changed(a, ScreenPersistence.PLAYBACK);
        storage.flush(false);
        assertEquals(10_000, savedAt(file));

        clock.set(15_001);
        storage.flush(false);
        assertEquals(15_001, savedAt(file));

        // queue-only change keeps the timeline anchor time
        clock.set(16_000);
        storage.changed(a, ScreenPersistence.QUEUE);
        storage.flush(false);
        assertEquals(15_001, savedAt(file));

        // shutdown writes everything regardless of the debounce
        clock.set(16_500);
        storage.shutdown();
        assertEquals(16_500, savedAt(file));
    }

    private static long savedAt(Path file) throws Exception {
        return new JsonScreenStorage(file, () -> 0, Logger.getAnonymousLogger()).loadAll().get(0).savedAt();
    }
}
