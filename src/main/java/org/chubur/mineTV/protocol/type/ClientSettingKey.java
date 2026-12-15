package org.chubur.mineTV.protocol.type;

/**
 * Keys of the {@code ClientSetting} packet.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum ClientSettingKey {
    VOLUME, QUALITY, SUBTITLES, AUDIO_TRACK, LOCAL_PLAY, LOCAL_PAUSE, LOCAL_SEEK, LOCAL_SPEED
}
