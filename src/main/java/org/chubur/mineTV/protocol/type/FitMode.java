package org.chubur.mineTV.protocol.type;

/**
 * How the video is fitted into the screen rectangle.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum FitMode {
    LETTERBOX, STRETCH, CROP
}
