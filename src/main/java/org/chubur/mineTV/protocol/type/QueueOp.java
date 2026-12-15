package org.chubur.mineTV.protocol.type;

/**
 * Operations of the {@code QueueEdit} packet.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum QueueOp {
    ADD, REMOVE, MOVE, CLEAR, REPLACE_ALL
}
