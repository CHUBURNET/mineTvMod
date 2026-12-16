package org.chubur.mineTV.server.session;

/** Mod detection state of a player (PROTOCOL.md §6). */
public enum ModState {
    /** Joined, waiting for {@code Hello}. */
    UNKNOWN,
    /** Sent a compatible {@code Hello}. */
    MODDED,
    /** Sent {@code Hello} with another protocol version. */
    OUTDATED,
    /** No {@code Hello} within the timeout. */
    VANILLA
}
