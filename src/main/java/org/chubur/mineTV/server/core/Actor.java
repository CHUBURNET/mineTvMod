package org.chubur.mineTV.server.core;

import java.util.UUID;

/**
 * Who performs an operation.
 *
 * @param uuid    player UUID, or {@link #CONSOLE_UUID} for the console
 * @param name    display name
 * @param console whether this is the console (all permissions)
 */
public record Actor(UUID uuid, String name, boolean console) {

    /** UUID used for the console, e.g. in {@code QueueItem.addedBy}. */
    public static final UUID CONSOLE_UUID = new UUID(0L, 0L);

    /** The console actor. */
    public static final Actor CONSOLE = new Actor(CONSOLE_UUID, "Console", true);

    /** @return a player actor */
    public static Actor player(UUID uuid, String name) {
        return new Actor(uuid, name, false);
    }
}
