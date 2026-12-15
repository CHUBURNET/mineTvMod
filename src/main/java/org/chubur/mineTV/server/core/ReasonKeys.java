package org.chubur.mineTV.server.core;

/**
 * Translation keys sent in {@code Denied.reasonTranslationKey} and {@code Selection.problem}.
 * They are documented in README so the mod can translate them; the plugin's own lang files
 * contain the same keys for chat output.
 */
public final class ReasonKeys {

    /** The player lacks the required permission. */
    public static final String NO_PERMISSION = "minetv.denied.no_permission";
    /** The screen is locked and the player is not trusted. */
    public static final String LOCKED = "minetv.denied.locked";
    /** The action is not available in BROADCAST mode. */
    public static final String BROADCAST = "minetv.denied.broadcast";
    /** The action is handled client-side in LOCAL mode. */
    public static final String LOCAL_MODE = "minetv.denied.local_mode";
    /** Too many packets. */
    public static final String RATE_LIMITED = "minetv.denied.rate_limited";
    /** The screen does not exist. */
    public static final String UNKNOWN_SCREEN = "minetv.denied.unknown_screen";
    /** The player is not within tracking range of the screen. */
    public static final String TOO_FAR = "minetv.denied.too_far";
    /** URL too long or not http(s). */
    public static final String INVALID_URL = "minetv.denied.invalid_url";
    /** The player may not use this source type. */
    public static final String SOURCE_NOT_ALLOWED = "minetv.denied.source_not_allowed";
    /** The queue reached {@code playlistImportLimit}. */
    public static final String QUEUE_FULL = "minetv.denied.queue_full";
    /** The queue is empty. */
    public static final String QUEUE_EMPTY = "minetv.denied.queue_empty";
    /** Queue index out of range. */
    public static final String INVALID_INDEX = "minetv.denied.invalid_index";
    /** The queue item does not exist. */
    public static final String UNKNOWN_ITEM = "minetv.denied.unknown_item";
    /** Nothing is playing. */
    public static final String NOTHING_PLAYING = "minetv.denied.nothing_playing";
    /** Seeking is impossible in a live stream. */
    public static final String LIVE = "minetv.denied.live";
    /** A numeric argument is out of range. */
    public static final String INVALID_VALUE = "minetv.denied.invalid_value";
    /** Invalid or duplicate screen name. */
    public static final String INVALID_NAME = "minetv.denied.invalid_name";
    /** The name is used by another screen. */
    public static final String NAME_TAKEN = "minetv.denied.name_taken";
    /** Data is still loading after a start-up. */
    public static final String NOT_READY = "minetv.denied.not_ready";

    /** Point 1 or 2 is missing. */
    public static final String SEL_INCOMPLETE = "minetv.selection.incomplete";
    /** The points are in different worlds. */
    public static final String SEL_DIFFERENT_WORLDS = "minetv.selection.different_worlds";
    /** The rectangle is thicker than one block. */
    public static final String SEL_NOT_FLAT = "minetv.selection.not_flat";
    /** Width or height above the limit. */
    public static final String SEL_TOO_LARGE = "minetv.selection.too_large";
    /** Overlaps an existing screen. */
    public static final String SEL_OVERLAP = "minetv.selection.overlap";
    /** A block is not the screen material. */
    public static final String SEL_WRONG_BLOCK = "minetv.selection.wrong_block";
    /** The player reached the screen limit. */
    public static final String SEL_LIMIT = "minetv.selection.limit_reached";
    /** The area is not loaded / not owned by one region. */
    public static final String SEL_NOT_LOADED = "minetv.selection.not_loaded";

    private ReasonKeys() {
    }
}
