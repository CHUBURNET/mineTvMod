package org.chubur.mineTV.server.config;

/** What a LOCAL-mode screen does when its owner is not watching (PROTOCOL.md §8). */
public enum LocalAutoplayFallback {
    /** Advance once every mod viewer in range reported {@code ENDED}. */
    ALL_VIEWERS_ENDED,
    /** Advance on the first {@code ENDED} report. */
    FIRST_VIEWER_ENDED,
    /** Never advance automatically without the owner. */
    NEVER
}
