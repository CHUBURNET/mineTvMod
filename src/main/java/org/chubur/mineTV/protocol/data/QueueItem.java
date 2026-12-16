package org.chubur.mineTV.protocol.data;

import java.util.Objects;
import java.util.UUID;
import org.chubur.mineTV.protocol.PacketBuffer;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.type.SourceType;

/**
 * One entry of a screen queue (PROTOCOL.md §4).
 *
 * @param itemId     server-assigned id
 * @param url        media URL (max 2048 chars)
 * @param sourceType detected or client-reported source type
 * @param title      title, {@code ""} if unknown
 * @param durationMs duration, {@code -1} unknown, {@code -2} live
 * @param addedBy    player who added the item (nil UUID for the console)
 */
public record QueueItem(UUID itemId, String url, SourceType sourceType, String title, long durationMs, UUID addedBy) {

    /** Validates non-null fields. */
    public QueueItem {
        Objects.requireNonNull(itemId, "itemId");
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(sourceType, "sourceType");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(addedBy, "addedBy");
    }

    /** @return whether this item is a live stream (PROTOCOL.md §10.1: duration -2 or TWITCH_LIVE) */
    public boolean isLive() {
        return durationMs == Protocol.DURATION_LIVE || sourceType == SourceType.TWITCH_LIVE;
    }

    /** @return a copy with new metadata */
    public QueueItem withMetadata(String newTitle, long newDuration, SourceType newType) {
        return new QueueItem(itemId, url, newType, newTitle, newDuration, addedBy);
    }

    /** Encodes this item. */
    public void write(PacketBuffer buf) {
        buf.writeUuid(itemId)
                .writeString(url, Protocol.MAX_URL)
                .writeEnum(sourceType)
                .writeString(title, Protocol.MAX_TITLE)
                .writeLong(durationMs)
                .writeUuid(addedBy);
    }

    /** Decodes an item. */
    public static QueueItem read(PacketBuffer buf) {
        return new QueueItem(buf.readUuid(), buf.readString(Protocol.MAX_URL), buf.readEnum(SourceType.class),
                buf.readString(Protocol.MAX_TITLE), buf.readLong(), buf.readUuid());
    }
}
