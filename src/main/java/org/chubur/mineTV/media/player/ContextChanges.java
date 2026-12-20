package org.chubur.mineTV.media.player;

import java.util.concurrent.atomic.AtomicLong;

/**
 * One log line per audio context change (OpenAL), however many MineTV sources notice it and however often they look:
 * every source checks the current context before each write, and a device switch passes through "no context".
 */
public final class ContextChanges {

    private final AtomicLong lastSeen = new AtomicLong();

    /**
     * @param context the context current now (0: none)
     * @return whether this is the first report of {@code context} since another one was current
     */
    public boolean firstToSee(long context) {
        return lastSeen.getAndSet(context) != context;
    }
}
