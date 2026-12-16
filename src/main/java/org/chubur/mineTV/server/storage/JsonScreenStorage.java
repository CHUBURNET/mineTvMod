package org.chubur.mineTV.server.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.chubur.mineTV.server.core.ScreenPersistence;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.screen.ScreenRegistry;

/**
 * The mod's counterpart of the plugin's {@code StorageService}: write-through persistence with the same
 * debouncing, stored as one JSON file in the world folder ({@code <world>/minetv/screens.json}).
 *
 * <p>Everything lives in memory; changes only mark a screen dirty. {@link #requestFlush()} (called every
 * second from the server tick) schedules a flush on a single background thread. Timeline anchors are
 * written at most once per 5 s per screen; {@link #shutdown()} flushes everything synchronously. The file
 * is written to a temporary file and moved over the old one, so a crash never leaves a half-written file.
 */
public final class JsonScreenStorage implements ScreenPersistence {

    /** Minimum interval between two timeline-only writes of one screen (same as the plugin). */
    public static final long PLAYBACK_DEBOUNCE_MS = 5000;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;
    private final LongSupplier clock;
    private final Logger logger;
    private volatile ScreenRegistry registry;
    private final Map<UUID, Integer> dirty = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastPlaybackWrite = new ConcurrentHashMap<>();
    private final Queue<UUID> deletions = new ConcurrentLinkedQueue<>();
    /** Last written JSON per screen, in file order; guarded by {@link #flushLock}. */
    private final Map<UUID, JsonObject> written = new LinkedHashMap<>();
    private final ReentrantLock flushLock = new ReentrantLock();
    /** The last write failed, so the file is behind {@link #written}; guarded by {@link #flushLock}. */
    private volatile boolean stale;
    private final AtomicBoolean flushQueued = new AtomicBoolean();
    private final ExecutorService executor;

    /**
     * @param file   storage file
     * @param clock  server wall clock
     * @param logger logger
     */
    public JsonScreenStorage(Path file, LongSupplier clock, Logger logger) {
        this.file = file;
        this.clock = clock;
        this.logger = logger;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MineTV storage");
            t.setDaemon(true);
            return t;
        });
    }

    /** Attaches the registry whose screens are persisted. */
    public void attach(ScreenRegistry value) {
        this.registry = value;
    }

    /** @return the storage file */
    public Path file() {
        return file;
    }

    /** @return the background executor (loading at start-up) */
    public ExecutorService executor() {
        return executor;
    }

    /**
     * Reads every stored screen (call off the server thread). Broken entries are logged and skipped; a
     * missing file means no screens.
     *
     * @return stored screens
     * @throws IOException if the file exists but cannot be read or parsed
     */
    public List<ScreenJson.Stored> loadAll() throws IOException {
        List<ScreenJson.Stored> out = new ArrayList<>();
        if (!Files.exists(file)) {
            return out;
        }
        JsonElement root;
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            root = JsonParser.parseReader(reader);
        } catch (RuntimeException e) {
            throw new IOException("Cannot parse " + file, e);
        }
        if (!root.isJsonObject() || !root.getAsJsonObject().has("screens")) {
            throw new IOException(file + " has no \"screens\" array");
        }
        flushLock.lock();
        try {
            for (JsonElement e : root.getAsJsonObject().getAsJsonArray("screens")) {
                try {
                    ScreenJson.Stored stored = ScreenJson.read(e.getAsJsonObject());
                    out.add(stored);
                    written.put(stored.snapshot().id(), e.getAsJsonObject());
                    lastPlaybackWrite.put(stored.snapshot().id(), stored.savedAt());
                } catch (RuntimeException ex) {
                    logger.log(Level.SEVERE, "Skipping a broken screen entry in " + file + ": " + e, ex);
                }
            }
        } finally {
            flushLock.unlock();
        }
        return out;
    }

    @Override
    public void changed(Screen screen, int flags) {
        dirty.merge(screen.id(), flags, (a, b) -> a | b);
    }

    @Override
    public void deleted(UUID screenId) {
        dirty.remove(screenId);
        deletions.add(screenId);
    }

    /** Schedules an asynchronous flush unless one is already queued (call every second). */
    public void requestFlush() {
        if (executor.isShutdown() || (dirty.isEmpty() && deletions.isEmpty() && !stale)) {
            return;
        }
        if (flushQueued.compareAndSet(false, true)) {
            executor.execute(() -> {
                flushQueued.set(false);
                flush(false);
            });
        }
    }

    /** Stops the background thread and writes everything synchronously (server stop). */
    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                logger.warning("MineTV storage thread did not finish in 10 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        ScreenRegistry reg = registry;
        if (reg != null) {
            for (Screen s : reg.all()) {
                changed(s, PLAYBACK);
            }
        }
        flush(true);
    }

    /**
     * Writes pending changes.
     *
     * @param force ignore the timeline debounce
     */
    public void flush(boolean force) {
        if (!force && !flushLock.tryLock()) {
            return;
        }
        if (force) {
            flushLock.lock();
        }
        try {
            long now = clock.getAsLong();
            boolean changedAny = stale;
            for (UUID id; (id = deletions.poll()) != null; ) {
                changedAny |= written.remove(id) != null;
                lastPlaybackWrite.remove(id);
            }
            ScreenRegistry reg = registry;
            for (UUID id : List.copyOf(dirty.keySet())) {
                Integer flags = dirty.remove(id);
                if (flags == null) {
                    continue;
                }
                if (!force && flags == PLAYBACK
                        && now - lastPlaybackWrite.getOrDefault(id, 0L) < PLAYBACK_DEBOUNCE_MS) {
                    dirty.merge(id, flags, (a, b) -> a | b);
                    continue;
                }
                Screen screen = reg == null ? null : reg.get(id);
                if (screen == null) {
                    continue;
                }
                long savedAt;
                if ((flags & (META | PLAYBACK)) != 0 || !written.containsKey(id)) {
                    savedAt = now;
                } else {
                    // Only queue / trust changed: keep the anchor time of the last timeline write, like the
                    // plugin, which leaves pb_saved_at untouched in that case.
                    savedAt = lastPlaybackWrite.getOrDefault(id, now);
                }
                JsonObject json = ScreenJson.write(screen.snapshot(), savedAt);
                if ((flags & (META | PLAYBACK)) == 0 && written.containsKey(id)) {
                    // Keep the stored timeline: the plugin writes only the queue / trust tables here.
                    json.add("playback", written.get(id).get("playback"));
                }
                written.put(id, json);
                lastPlaybackWrite.put(id, savedAt);
                changedAny = true;
            }
            if (changedAny) {
                stale = true;
                writeFile();
                stale = false;
            }
        } catch (IOException | RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to save MineTV screens to " + file + ", will retry", e);
            // written already holds the new state; stale makes the next flush rewrite the file.
        } finally {
            flushLock.unlock();
        }
    }

    private void writeFile() throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("format", ScreenJson.FORMAT);
        JsonArray screens = new JsonArray();
        written.values().forEach(screens::add);
        root.add("screens", screens);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            GSON.toJson(root, w);
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
