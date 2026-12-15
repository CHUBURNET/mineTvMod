package org.chubur.mineTV.protocol.type;

/**
 * Media source kind of a queue item.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 * The ordinal is also the bit index in the source-permission bitmask.
 */
public enum SourceType {
    UNKNOWN, YOUTUBE, TWITCH_LIVE, TWITCH_VOD, TWITCH_CLIP, HLS, DIRECT;

    /** @return the bit of this source type in the source-permission bitmask */
    public int bit() {
        return 1 << ordinal();
    }
}
