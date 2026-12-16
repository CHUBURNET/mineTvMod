package org.chubur.mineTV.protocol.type;

/**
 * How a screen's timeline is shared between viewers.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum PlaybackMode {
    LOCAL, SHARED, BROADCAST
}
