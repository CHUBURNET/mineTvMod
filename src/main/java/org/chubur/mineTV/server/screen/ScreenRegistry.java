package org.chubur.mineTV.server.screen;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * All screens of the server.
 *
 * <p>Thread-safe: a {@link ConcurrentHashMap} of screens plus a concurrent chunk index
 * ({@code world + chunk -> screen ids}) for O(1) block lookups from protection listeners, which
 * run on many region threads at once on Folia. Geometry of a screen is immutable, so the index
 * never has to be updated except on add/remove. Add and remove are serialised by a small lock so
 * the overlap check of {@link #addIfFree(Screen)} is atomic.
 */
public final class ScreenRegistry {

    private record ChunkKey(String world, int x, int z) {
    }

    private final Map<UUID, Screen> screens = new ConcurrentHashMap<>();
    private final Map<ChunkKey, Set<UUID>> chunkIndex = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    /** @return a screen by id */
    public Screen get(UUID id) {
        return screens.get(id);
    }

    /** @return a weakly consistent view of all screens */
    public Collection<Screen> all() {
        return screens.values();
    }

    /** @return number of screens */
    public int size() {
        return screens.size();
    }

    /**
     * Adds a screen unless it overlaps another one.
     *
     * @return whether it was added
     */
    public boolean addIfFree(Screen screen) {
        synchronized (writeLock) {
            if (findOverlap(screen.world(), screen.bounds()) != null) {
                return false;
            }
            add(screen);
            return true;
        }
    }

    /** Adds a screen without checks (loading from storage). */
    public void add(Screen screen) {
        synchronized (writeLock) {
            screens.put(screen.id(), screen);
            Cuboid b = screen.bounds();
            for (int cx = b.minChunkX(); cx <= b.maxChunkX(); cx++) {
                for (int cz = b.minChunkZ(); cz <= b.maxChunkZ(); cz++) {
                    chunkIndex.computeIfAbsent(new ChunkKey(screen.world(), cx, cz), k -> ConcurrentHashMap.newKeySet())
                            .add(screen.id());
                }
            }
        }
    }

    /** @return the removed screen, or {@code null} */
    public Screen remove(UUID id) {
        synchronized (writeLock) {
            Screen screen = screens.remove(id);
            if (screen == null) {
                return null;
            }
            Cuboid b = screen.bounds();
            for (int cx = b.minChunkX(); cx <= b.maxChunkX(); cx++) {
                for (int cz = b.minChunkZ(); cz <= b.maxChunkZ(); cz++) {
                    ChunkKey key = new ChunkKey(screen.world(), cx, cz);
                    chunkIndex.computeIfPresent(key, (k, set) -> {
                        set.remove(id);
                        return set.isEmpty() ? null : set;
                    });
                }
            }
            return screen;
        }
    }

    /** @return the screen containing the block, or {@code null} */
    public Screen at(String world, int x, int y, int z) {
        Set<UUID> ids = chunkIndex.get(new ChunkKey(world, x >> 4, z >> 4));
        if (ids == null) {
            return null;
        }
        for (UUID id : ids) {
            Screen s = screens.get(id);
            if (s != null && s.bounds().contains(x, y, z)) {
                return s;
            }
        }
        return null;
    }

    /** @return the first screen overlapping the box, or {@code null} */
    public Screen findOverlap(String world, Cuboid box) {
        for (int cx = box.minChunkX(); cx <= box.maxChunkX(); cx++) {
            for (int cz = box.minChunkZ(); cz <= box.maxChunkZ(); cz++) {
                Set<UUID> ids = chunkIndex.get(new ChunkKey(world, cx, cz));
                if (ids == null) {
                    continue;
                }
                for (UUID id : ids) {
                    Screen s = screens.get(id);
                    if (s != null && s.bounds().intersects(box)) {
                        return s;
                    }
                }
            }
        }
        return null;
    }

    /** @return screens owned by a player */
    public List<Screen> ownedBy(UUID owner) {
        List<Screen> list = new ArrayList<>();
        for (Screen s : screens.values()) {
            if (s.owner().equals(owner)) {
                list.add(s);
            }
        }
        return list;
    }

    /** @return number of screens owned by a player */
    public int countOwnedBy(UUID owner) {
        int n = 0;
        for (Screen s : screens.values()) {
            if (s.owner().equals(owner)) {
                n++;
            }
        }
        return n;
    }

    /** @return the screen with this name (case-insensitive), or {@code null} */
    public Screen byName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (Screen s : screens.values()) {
            if (s.name().toLowerCase(Locale.ROOT).equals(lower)) {
                return s;
            }
        }
        return null;
    }

    /**
     * Resolves an argument that is either a UUID or a name.
     *
     * @param idOrName text
     * @return screen or {@code null}
     */
    public Screen resolve(String idOrName) {
        try {
            Screen s = screens.get(UUID.fromString(idOrName));
            if (s != null) {
                return s;
            }
        } catch (IllegalArgumentException ignored) {
            // not a UUID: fall through to name lookup
        }
        return byName(idOrName);
    }

    /**
     * Finds the nearest screen hit by a ray.
     *
     * @param world   dimension key
     * @param ox      origin x
     * @param oy      origin y
     * @param oz      origin z
     * @param dx      normalised direction x
     * @param dy      normalised direction y
     * @param dz      normalised direction z
     * @param maxDist max distance
     * @return screen or {@code null}
     */
    public Screen rayCast(String world, double ox, double oy, double oz, double dx, double dy, double dz,
                          double maxDist) {
        Screen best = null;
        double bestDist = Double.MAX_VALUE;
        for (Screen s : screens.values()) {
            if (!s.world().equals(world)) {
                continue;
            }
            double d = RayCaster.intersect(s.bounds(), ox, oy, oz, dx, dy, dz, maxDist);
            if (d >= 0 && d < bestDist) {
                bestDist = d;
                best = s;
            }
        }
        return best;
    }

    /** Removes everything (reload of storage in tests). */
    public void clear() {
        synchronized (writeLock) {
            screens.clear();
            chunkIndex.clear();
        }
    }
}
