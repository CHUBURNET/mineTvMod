package org.chubur.mineTV.protocol;

/** Constants of PROTOCOL.md v2. */
public final class Protocol {

    /** Protocol version sent in {@code Hello} / {@code HelloAck}. */
    public static final int VERSION = 2;
    /** The single plugin channel used in both directions. */
    public static final String CHANNEL = "minetv:main";
    /** Maximum size of a client-to-server payload. */
    public static final int MAX_C2S_BYTES = 32_000;
    /** Maximum size of a server-to-client payload. */
    public static final int MAX_S2C_BYTES = 1_000_000;

    /** {@code Hello.capabilities} bit: the client can decode video. */
    public static final int CAP_DECODE_VIDEO = 1;
    /** {@code Hello.capabilities} bit: the client can resolve YouTube. */
    public static final int CAP_YOUTUBE = 1 << 1;
    /** {@code Hello.capabilities} bit: the client can resolve Twitch. */
    public static final int CAP_TWITCH = 1 << 2;

    /** Duration value meaning "unknown". */
    public static final long DURATION_UNKNOWN = -1;
    /** Duration value meaning "live stream". */
    public static final long DURATION_LIVE = -2;

    /** Minimum playback speed. */
    public static final float MIN_SPEED = 0.25f;
    /** Highest {@code ScreenData.rotation} / {@code SET_ROTATION} value (quarter turns clockwise, §11.1). */
    public static final int MAX_ROTATION = 3;

    /** Maximum playback speed. */
    public static final float MAX_SPEED = 2.0f;

    /** String limits of the protocol. */
    public static final int MAX_URL = 2048;
    /** Max title length. */
    public static final int MAX_TITLE = 256;
    /** Max screen name length. */
    public static final int MAX_NAME = 64;
    /** Max player name length. */
    public static final int MAX_PLAYER_NAME = 16;
    /** Max dimension key length. */
    public static final int MAX_DIMENSION = 128;
    /** Max translation key length. */
    public static final int MAX_REASON = 128;
    /** Max client setting value length. */
    public static final int MAX_SETTING_VALUE = 64;
    /** Max mod version length. */
    public static final int MAX_MOD_VERSION = 32;
    /** Max error message length. */
    public static final int MAX_ERROR = 256;

    private Protocol() {
    }
}
