package org.chubur.mineTV.server.session;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-player runtime state. Thread-safe: simple fields are volatile, the tracked set is concurrent.
 */
public final class PlayerSession {

    private final UUID uuid;
    private volatile String name;
    private volatile ModState modState = ModState.UNKNOWN;
    private volatile String modVersion = "";
    private volatile int capabilities;
    private volatile Position position;
    private final long joinedAtMs;
    private final Set<UUID> tracked = ConcurrentHashMap.newKeySet();
    private final RateLimiter controlLimiter = new RateLimiter();
    private final RateLimiter queueLimiter = new RateLimiter();
    private final RateLimiter otherLimiter = new RateLimiter();
    private final AtomicBoolean loggedUnknownPacket = new AtomicBoolean();
    private final AtomicBoolean loggedBadPacket = new AtomicBoolean();

    /**
     * @param uuid       player
     * @param name       player name
     * @param joinedAtMs join time
     */
    public PlayerSession(UUID uuid, String name, long joinedAtMs) {
        this.uuid = uuid;
        this.name = name;
        this.joinedAtMs = joinedAtMs;
    }

    /** @return player UUID */
    public UUID uuid() {
        return uuid;
    }

    /** @return player name */
    public String name() {
        return name;
    }

    /** @return mod state */
    public ModState modState() {
        return modState;
    }

    /** Sets the mod state. */
    public void modState(ModState state) {
        this.modState = state;
    }

    /** @return whether the player has a compatible mod */
    public boolean isModded() {
        return modState == ModState.MODDED;
    }

    /** @return reported mod version */
    public String modVersion() {
        return modVersion;
    }

    /** @return reported capabilities */
    public int capabilities() {
        return capabilities;
    }

    /** Records the {@code Hello} data. */
    public void hello(String version, int caps) {
        this.modVersion = version;
        this.capabilities = caps;
    }

    /** @return last known position or {@code null} */
    public Position position() {
        return position;
    }

    /** Updates the last known position. */
    public void position(Position value) {
        this.position = value;
    }

    /** @return join time */
    public long joinedAtMs() {
        return joinedAtMs;
    }

    /** @return ids of screens this client currently knows about (live concurrent set) */
    public Set<UUID> tracked() {
        return tracked;
    }

    /** @return limiter for {@code Control} */
    public RateLimiter controlLimiter() {
        return controlLimiter;
    }

    /** @return limiter for {@code QueueEdit} */
    public RateLimiter queueLimiter() {
        return queueLimiter;
    }

    /** @return limiter for other packets */
    public RateLimiter otherLimiter() {
        return otherLimiter;
    }

    /** @return true the first time it is called */
    public boolean firstUnknownPacket() {
        return loggedUnknownPacket.compareAndSet(false, true);
    }

    /** @return true the first time it is called */
    public boolean firstBadPacket() {
        return loggedBadPacket.compareAndSet(false, true);
    }
}
