package org.chubur.mineTV.server.permission;

import org.chubur.mineTV.protocol.type.SourceType;

/** Permission node names (PLUGIN_PROMPT §7). */
public final class Nodes {

    /** Open menus, watch, control unlocked screens. */
    public static final String USE = "minetv.use";
    /** Use the wand and create screens. */
    public static final String CREATE = "minetv.create";
    /** Prefix of numeric limits, e.g. {@code minetv.limit.5}. */
    public static final String LIMIT_PREFIX = "minetv.limit.";
    /** No screen limit. */
    public static final String LIMIT_UNLIMITED = "minetv.limit.unlimited";
    /** Switch a screen to BROADCAST. */
    public static final String MODE_BROADCAST = "minetv.mode.broadcast";
    /** Control locked screens. */
    public static final String BYPASS_LOCK = "minetv.bypass.lock";
    /** Everything on any screen. */
    public static final String ADMIN = "minetv.admin";
    /** Reload the config. */
    public static final String RELOAD = "minetv.reload";
    /** LuckPerms meta key for the screen limit. */
    public static final String META_LIMIT = "minetv-limit";

    private Nodes() {
    }

    /** @return the permission node that allows a source type */
    public static String source(SourceType type) {
        return switch (type) {
            case YOUTUBE -> "minetv.source.youtube";
            case TWITCH_LIVE, TWITCH_VOD, TWITCH_CLIP -> "minetv.source.twitch";
            case HLS -> "minetv.source.hls";
            case DIRECT, UNKNOWN -> "minetv.source.direct";
        };
    }
}
