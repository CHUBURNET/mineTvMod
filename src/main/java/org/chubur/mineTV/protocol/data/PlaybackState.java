package org.chubur.mineTV.protocol.data;

import java.util.Objects;
import java.util.UUID;
import org.chubur.mineTV.protocol.PacketBuffer;
import org.chubur.mineTV.protocol.type.PlayState;

/**
 * Timeline anchor of a screen (PROTOCOL.md §4).
 *
 * @param revision           monotonically increasing per screen
 * @param itemId             current queue item, {@code null} if nothing is playing
 * @param queueIndex         index of the current item, {@code -1} if none
 * @param state              play state
 * @param anchorServerTimeMs server wall clock at which {@code anchorPositionMs} was valid
 * @param anchorPositionMs   media position at the anchor
 * @param speed              playback speed (0.25..2.0)
 */
public record PlaybackState(long revision, UUID itemId, int queueIndex, PlayState state,
                            long anchorServerTimeMs, long anchorPositionMs, float speed) {

    /** Validates non-null fields. */
    public PlaybackState {
        Objects.requireNonNull(state, "state");
    }

    /**
     * Position formula of PROTOCOL.md §4.
     *
     * @param serverNowMs current server wall clock
     * @return media position at {@code serverNowMs}
     */
    public long positionAt(long serverNowMs) {
        if (state == PlayState.PLAYING) {
            return anchorPositionMs + (long) ((serverNowMs - anchorServerTimeMs) * (double) speed);
        }
        return anchorPositionMs;
    }

    /**
     * The same formula in microseconds with a fractional server time, without the millisecond truncation
     * (client-side sync needs sub-millisecond targets).
     *
     * @param serverNowMs current server wall clock, fractional
     * @return media position in µs
     */
    public long positionUsAt(double serverNowMs) {
        if (state == PlayState.PLAYING) {
            return Math.round((anchorPositionMs + (serverNowMs - anchorServerTimeMs) * speed) * 1000.0);
        }
        return anchorPositionMs * 1000;
    }

    /** Encodes this state. */
    public void write(PacketBuffer buf) {
        buf.writeVarLong(revision)
                .writeOptional(itemId, PacketBuffer::writeUuid)
                .writeVarInt(queueIndex)
                .writeEnum(state)
                .writeLong(anchorServerTimeMs)
                .writeLong(anchorPositionMs)
                .writeFloat(speed);
    }

    /** Decodes a state. */
    public static PlaybackState read(PacketBuffer buf) {
        return new PlaybackState(buf.readVarLong(), buf.readOptional(PacketBuffer::readUuid), buf.readVarInt(),
                buf.readEnum(PlayState.class), buf.readLong(), buf.readLong(), buf.readFloat());
    }
}
