package org.chubur.mineTV.media.resolve;

import java.io.IOException;

/**
 * A resolver failure the user should understand: a translation key ({@code minetv.error.*}) plus a technical
 * detail for logs and the error report.
 */
public final class ResolveException extends IOException {

    /** Generic: the source could not be resolved (network, parsing, changed site). */
    public static final String FAILED = "minetv.error.resolve_failed";
    public static final String AGE_RESTRICTED = "minetv.error.age_restricted";
    public static final String PRIVATE = "minetv.error.private";
    public static final String REGION = "minetv.error.region_blocked";
    public static final String MEMBERS_ONLY = "minetv.error.members_only";
    public static final String UNAVAILABLE = "minetv.error.unavailable";
    public static final String NOT_LIVE = "minetv.error.not_live";
    public static final String BOT_CHECK = "minetv.error.bot_check";
    public static final String NOTHING_PLAYABLE = "minetv.error.nothing_playable";
    /** Twitch: a subscriber-only stream or VOD. */
    public static final String SUBSCRIBERS_ONLY = "minetv.error.subscribers_only";
    /** Every video rendition uses a codec the loaded FFmpeg cannot decode. */
    public static final String UNSUPPORTED_CODEC = "minetv.error.unsupported_codec";

    private final String key;

    public ResolveException(String key, String detail) {
        super(detail);
        this.key = key;
    }

    public ResolveException(String key, String detail, Throwable cause) {
        super(detail, cause);
        this.key = key;
    }

    /** @return the translation key of the user-facing message */
    public String key() {
        return key;
    }
}
