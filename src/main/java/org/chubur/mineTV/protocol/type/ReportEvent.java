package org.chubur.mineTV.protocol.type;

/**
 * Events of the {@code Report} packet.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum ReportEvent {
    ENDED, ERROR, METADATA
}
