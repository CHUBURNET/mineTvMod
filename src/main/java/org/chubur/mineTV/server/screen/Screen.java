package org.chubur.mineTV.server.screen;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;

/**
 * A screen with its settings, queue and timeline.
 *
 * <p><b>Thread-safety.</b> Every field is guarded by this object's monitor. Single reads and writes
 * use the synchronized accessors; compound operations (compute position, re-anchor, bump revision,
 * edit the queue) wrap their whole sequence in {@code synchronized (screen) { ... }}. A per-screen
 * lock was chosen instead of copy-on-write snapshots because playback operations are
 * read-modify-write sequences that must be atomic per screen while different screens never
 * contend. Nothing does I/O or takes another screen's lock while holding it. Data leaves the lock
 * only as immutable records ({@link ScreenSnapshot}, {@link ScreenData}, {@link PlaybackState}).
 */
public final class Screen {

    private final UUID id;
    private final String world;
    private final Cuboid bounds;

    private String name;
    private UUID owner;
    private String ownerName;
    private Facing facing;
    private boolean locked;
    private final Set<UUID> trusted = new HashSet<>();
    private PlaybackMode mode = PlaybackMode.SHARED;
    private LoopMode loop = LoopMode.NONE;
    private boolean shuffle;
    private boolean autoplay = true;
    private AudioMode audioMode = AudioMode.SPATIAL;
    private float radius;
    private FitMode fit = FitMode.LETTERBOX;
    private int rotation;

    private final List<QueueItem> queue = new ArrayList<>();
    private long queueRevision;

    private long revision;
    private UUID currentItem;
    private int queueIndex = -1;
    private PlayState state = PlayState.IDLE;
    private long anchorTime;
    private long anchorPosition;
    private float speed = 1f;

    // Transient runtime state (not persisted).
    private final Set<UUID> endedViewers = new HashSet<>();
    private final Map<UUID, String> errorViewers = new HashMap<>();
    private long pendingSkipAt;
    private UUID pendingSkipItem;
    private long itemStartedAt;

    /**
     * Creates a screen.
     *
     * @param id        id
     * @param name      name
     * @param owner     owner UUID
     * @param ownerName owner name
     * @param world     dimension key, e.g. {@code minecraft:overworld}
     * @param bounds    block box
     * @param facing    picture side
     * @param radius    audio radius
     */
    public Screen(UUID id, String name, UUID owner, String ownerName, String world, Cuboid bounds, Facing facing,
                  float radius) {
        this.id = Objects.requireNonNull(id);
        this.name = Objects.requireNonNull(name);
        this.owner = Objects.requireNonNull(owner);
        this.ownerName = Objects.requireNonNull(ownerName);
        this.world = Objects.requireNonNull(world);
        this.bounds = Objects.requireNonNull(bounds);
        this.facing = Objects.requireNonNull(facing);
        this.radius = radius;
    }

    /** Restores a screen from a persisted snapshot. */
    public static Screen restore(ScreenSnapshot s) {
        Screen screen = new Screen(s.id(), s.name(), s.owner(), s.ownerName(), s.world(), s.bounds(), s.facing(),
                s.radius());
        screen.locked = s.locked();
        screen.trusted.addAll(s.trusted());
        screen.mode = s.mode();
        screen.loop = s.loop();
        screen.shuffle = s.shuffle();
        screen.autoplay = s.autoplay();
        screen.audioMode = s.audioMode();
        screen.fit = s.fit();
        screen.rotation = s.rotation();
        screen.queue.addAll(s.queue());
        screen.queueRevision = s.queueRevision();
        PlaybackState p = s.playback();
        screen.revision = p.revision();
        screen.currentItem = p.itemId();
        screen.queueIndex = p.queueIndex();
        screen.state = p.state();
        screen.anchorTime = p.anchorServerTimeMs();
        screen.anchorPosition = p.anchorPositionMs();
        screen.speed = p.speed();
        return screen;
    }

    // ------------------------------------------------------------------ immutable

    /** @return id */
    public UUID id() {
        return id;
    }

    /** @return dimension key */
    public String world() {
        return world;
    }

    /** @return block box */
    public Cuboid bounds() {
        return bounds;
    }

    // ------------------------------------------------------------------ settings

    /** @return name */
    public synchronized String name() {
        return name;
    }

    /** Sets the name. */
    public synchronized void name(String value) {
        this.name = value;
    }

    /** @return owner UUID */
    public synchronized UUID owner() {
        return owner;
    }

    /** @return last known owner name */
    public synchronized String ownerName() {
        return ownerName;
    }

    /** Updates the last known owner name. */
    public synchronized void ownerName(String value) {
        this.ownerName = value;
    }

    /** @return facing */
    public synchronized Facing facing() {
        return facing;
    }

    /** Sets the facing. */
    public synchronized void facing(Facing value) {
        this.facing = value;
    }

    /** @return locked flag */
    public synchronized boolean locked() {
        return locked;
    }

    /** Sets the locked flag. */
    public synchronized void locked(boolean value) {
        this.locked = value;
    }

    /** @return whether the player is trusted */
    public synchronized boolean isTrusted(UUID player) {
        return trusted.contains(player);
    }

    /** @return a copy of the trusted players */
    public synchronized Set<UUID> trusted() {
        return Set.copyOf(trusted);
    }

    /** @return whether the set changed */
    public synchronized boolean trust(UUID player) {
        return trusted.add(player);
    }

    /** @return whether the set changed */
    public synchronized boolean untrust(UUID player) {
        return trusted.remove(player);
    }

    /** @return playback mode */
    public synchronized PlaybackMode mode() {
        return mode;
    }

    /** Sets the playback mode (the caller re-anchors). */
    public synchronized void mode(PlaybackMode value) {
        this.mode = value;
    }

    /** @return loop mode */
    public synchronized LoopMode loop() {
        return loop;
    }

    /** Sets the loop mode. */
    public synchronized void loop(LoopMode value) {
        this.loop = value;
    }

    /** @return shuffle flag */
    public synchronized boolean shuffle() {
        return shuffle;
    }

    /** Sets shuffle. */
    public synchronized void shuffle(boolean value) {
        this.shuffle = value;
    }

    /** @return autoplay flag */
    public synchronized boolean autoplay() {
        return autoplay;
    }

    /** Sets autoplay. */
    public synchronized void autoplay(boolean value) {
        this.autoplay = value;
    }

    /** @return audio mode */
    public synchronized AudioMode audioMode() {
        return audioMode;
    }

    /** Sets the audio mode. */
    public synchronized void audioMode(AudioMode value) {
        this.audioMode = value;
    }

    /** @return audio radius */
    public synchronized float radius() {
        return radius;
    }

    /** Sets the audio radius. */
    public synchronized void radius(float value) {
        this.radius = value;
    }

    /** @return fit mode */
    public synchronized FitMode fit() {
        return fit;
    }

    /** Sets the fit mode. */
    public synchronized void fit(FitMode value) {
        this.fit = value;
    }

    /** @return picture rotation in clockwise quarter turns, 0..3 (PROTOCOL.md §11.1) */
    public synchronized int rotation() {
        return rotation;
    }

    /** Sets the picture rotation; the value is reduced modulo 4. */
    public synchronized void rotation(int quarterTurns) {
        this.rotation = Math.floorMod(quarterTurns, 4);
    }

    // ------------------------------------------------------------------ queue (caller holds the lock)

    /** @return the live queue list; only use while holding this screen's monitor */
    public List<QueueItem> queueUnsafe() {
        return queue;
    }

    /** @return an immutable copy of the queue */
    public synchronized List<QueueItem> queue() {
        return List.copyOf(queue);
    }

    /** @return the queue revision */
    public synchronized long queueRevision() {
        return queueRevision;
    }

    /** Increments the queue revision. */
    public synchronized void bumpQueueRevision() {
        queueRevision++;
    }

    /** @return index of the item, or -1 */
    public synchronized int indexOf(UUID itemId) {
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).itemId().equals(itemId)) {
                return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ timeline (caller holds the lock)

    /** @return current timeline anchor */
    public synchronized PlaybackState playback() {
        return new PlaybackState(revision, currentItem, queueIndex, state, anchorTime, anchorPosition, speed);
    }

    /** @return current item id or {@code null} */
    public synchronized UUID currentItem() {
        return currentItem;
    }

    /** @return the current queue item or {@code null} */
    public synchronized QueueItem currentQueueItem() {
        return queueIndex >= 0 && queueIndex < queue.size() ? queue.get(queueIndex) : null;
    }

    /** @return current queue index */
    public synchronized int queueIndex() {
        return queueIndex;
    }

    /** Updates the queue index without changing the item (after queue edits). */
    public synchronized void queueIndex(int index) {
        this.queueIndex = index;
    }

    /** @return play state */
    public synchronized PlayState state() {
        return state;
    }

    /** @return speed */
    public synchronized float speed() {
        return speed;
    }

    /** @return position at {@code now} following PROTOCOL.md §4 */
    public synchronized long positionAt(long now) {
        if (state == PlayState.PLAYING) {
            return anchorPosition + (long) ((now - anchorTime) * (double) speed);
        }
        return anchorPosition;
    }

    /**
     * Re-anchors the timeline and increments the revision.
     *
     * @param now      server time
     * @param newState new state
     * @param position anchor position
     * @param newSpeed new speed
     */
    public synchronized void reanchor(long now, PlayState newState, long position, float newSpeed) {
        this.state = newState;
        this.anchorTime = now;
        this.anchorPosition = Math.max(0, position);
        this.speed = newSpeed;
        this.revision++;
    }

    /**
     * Switches to a queue item at position 0 (or clears the item if {@code index < 0}), increments
     * the revision and resets per-item runtime state.
     *
     * @param now      server time
     * @param index    queue index or -1
     * @param newState new state
     */
    public synchronized void setItem(long now, int index, PlayState newState) {
        if (index < 0 || index >= queue.size()) {
            currentItem = null;
            queueIndex = -1;
        } else {
            currentItem = queue.get(index).itemId();
            queueIndex = index;
        }
        endedViewers.clear();
        errorViewers.clear();
        pendingSkipAt = 0;
        pendingSkipItem = null;
        itemStartedAt = now;
        reanchor(now, newState, 0, speed);
    }

    /** Increments the revision without other changes (e.g. after the queue index moved). */
    public synchronized void bumpRevision() {
        revision++;
    }

    /** Records that the current item was restarted from 0 (for ENDED plausibility). */
    public synchronized void markItemStarted(long now) {
        itemStartedAt = now;
    }

    /** @return time the current item was (re)started */
    public synchronized long itemStartedAt() {
        return itemStartedAt;
    }

    /** @return viewers that reported ENDED for the current item (live; caller holds the lock) */
    public Set<UUID> endedViewersUnsafe() {
        return endedViewers;
    }

    /** @return viewers that reported ERROR for the current item (live; caller holds the lock) */
    public Map<UUID, String> errorViewersUnsafe() {
        return errorViewers;
    }

    /** @return time of a scheduled error skip, 0 if none */
    public synchronized long pendingSkipAt() {
        return pendingSkipAt;
    }

    /** @return item of a scheduled error skip */
    public synchronized UUID pendingSkipItem() {
        return pendingSkipItem;
    }

    /** Schedules or clears ({@code at == 0}) an error skip. */
    public synchronized void pendingSkip(long at, UUID item) {
        this.pendingSkipAt = at;
        this.pendingSkipItem = item;
    }

    // ------------------------------------------------------------------ snapshots

    /** @return an immutable snapshot of every persisted field */
    public synchronized ScreenSnapshot snapshot() {
        return new ScreenSnapshot(id, name, owner, ownerName, world, bounds, facing, locked, Set.copyOf(trusted),
                mode, loop, shuffle, autoplay, audioMode, radius, fit, rotation, List.copyOf(queue), queueRevision,
                playback());
    }

    /**
     * Builds the protocol representation for one receiving player.
     *
     * @param permissions bitmask of the receiving player
     * @return screen data
     */
    public synchronized ScreenData toData(int permissions) {
        return new ScreenData(id, name, owner, ownerName, world, bounds.minX(), bounds.minY(), bounds.minZ(),
                bounds.maxX(), bounds.maxY(), bounds.maxZ(), facing, locked, mode, loop, shuffle, autoplay,
                audioMode, radius, fit, rotation, permissions, playback());
    }

    @Override
    public String toString() {
        return "Screen[" + id + "]";
    }
}
