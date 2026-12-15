package org.chubur.mineTV.server.core;

import java.util.UUID;

/** Resolves the effective screen limit of a player (see README for the chain). */
@FunctionalInterface
public interface LimitResolver {

    /** Value meaning "no limit". */
    int UNLIMITED = Integer.MAX_VALUE;

    /**
     * @param player online player
     * @return the screen limit, {@link #UNLIMITED} for none
     */
    int limitFor(UUID player);
}
