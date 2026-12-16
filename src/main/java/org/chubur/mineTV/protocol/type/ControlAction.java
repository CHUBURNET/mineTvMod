package org.chubur.mineTV.protocol.type;

/**
 * Actions of the {@code Control} packet.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum ControlAction {
    PLAY, PAUSE, SEEK, NEXT, PREV, JUMP_TO, SET_SPEED, SET_MODE, SET_LOOP, SET_SHUFFLE, SET_AUDIO_MODE, SET_RADIUS, SET_LOCKED, FLIP, SET_NAME, SET_FIT, SET_AUTOPLAY,
    /** v2 (PROTOCOL §11.1). */
    SET_ROTATION
}
