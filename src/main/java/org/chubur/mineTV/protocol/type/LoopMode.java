package org.chubur.mineTV.protocol.type;

/**
 * What happens when the current item ends.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum LoopMode {
    NONE, ONE, ALL
}
