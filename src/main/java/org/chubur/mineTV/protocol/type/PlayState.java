package org.chubur.mineTV.protocol.type;

/**
 * Playback state of a screen's timeline.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum PlayState {
    IDLE, PLAYING, PAUSED, WAITING_NEXT, ERROR
}
