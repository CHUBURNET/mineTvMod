package org.chubur.mineTV.protocol.type;

/**
 * How the client mixes a screen's audio.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum AudioMode {
    NORMAL, SPATIAL
}
