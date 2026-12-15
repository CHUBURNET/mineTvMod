package org.chubur.mineTV.server.command;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Pending {@code /mtv delete} confirmations (valid for 15 s). Thread-safe. */
public final class ConfirmationManager {

    /** Validity of a confirmation. */
    public static final long TIMEOUT_MS = 15_000;

    private record Pending(UUID screenId, long expiresAt) {
    }

    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    /** @param clock wall clock */
    public ConfirmationManager(LongSupplier clock) {
        this.clock = clock;
    }

    /** Registers a pending deletion for a sender. */
    public void request(UUID sender, UUID screenId) {
        pending.put(sender, new Pending(screenId, clock.getAsLong() + TIMEOUT_MS));
    }

    /** @return the screen to delete, or {@code null} if none / expired */
    public UUID consume(UUID sender) {
        Pending p = pending.remove(sender);
        if (p == null || clock.getAsLong() > p.expiresAt()) {
            return null;
        }
        return p.screenId();
    }

    /** Forgets a sender. */
    public void clear(UUID sender) {
        pending.remove(sender);
    }
}
