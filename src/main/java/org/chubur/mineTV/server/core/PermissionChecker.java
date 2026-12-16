package org.chubur.mineTV.server.core;

import java.util.UUID;

/** Permission lookup for online players. Implementations must be thread-safe. */
@FunctionalInterface
public interface PermissionChecker {

    /**
     * @param player player UUID
     * @param node   permission node
     * @return whether the online player has the node; {@code false} for offline players
     */
    boolean has(UUID player, String node);
}
