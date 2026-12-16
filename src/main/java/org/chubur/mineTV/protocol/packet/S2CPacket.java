package org.chubur.mineTV.protocol.packet;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.chubur.mineTV.protocol.PacketBuffer;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.data.BlockPos;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.type.ClientSettingKey;

/** Server-to-client packets (PROTOCOL.md §5). */
public sealed interface S2CPacket {

    /** @return the packet id */
    int id();

    /** Writes the fields (without the packet id). */
    void write(PacketBuffer buf);

    /**
     * {@code 0x00 HelloAck}.
     *
     * @param protocolVersion     server protocol version
     * @param maxWidth            max screen width
     * @param maxHeight           max screen height
     * @param maxRadius           max audio radius
     * @param allowedSources      source bitmask for this player
     * @param playlistImportLimit max queue size per screen
     */
    record HelloAck(int protocolVersion, int maxWidth, int maxHeight, float maxRadius, int allowedSources,
                    int playlistImportLimit) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x00;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeVarInt(protocolVersion).writeInt(maxWidth).writeInt(maxHeight).writeFloat(maxRadius)
                    .writeInt(allowedSources).writeInt(playlistImportLimit);
        }

        static HelloAck read(PacketBuffer buf) {
            return new HelloAck(buf.readVarInt(), buf.readInt(), buf.readInt(), buf.readFloat(), buf.readInt(),
                    buf.readInt());
        }
    }

    /**
     * {@code 0x01 ClockPong}.
     *
     * @param clientMonotonicNanos echoed client timestamp
     * @param serverTimeMs         server wall clock when answering
     */
    record ClockPong(long clientMonotonicNanos, long serverTimeMs) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x01;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeLong(clientMonotonicNanos).writeLong(serverTimeMs);
        }

        static ClockPong read(PacketBuffer buf) {
            return new ClockPong(buf.readLong(), buf.readLong());
        }
    }

    /**
     * {@code 0x02 ScreenFull}.
     *
     * @param screen full screen data for the receiving player
     */
    record ScreenFull(ScreenData screen) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x02;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            screen.write(buf);
        }

        static ScreenFull read(PacketBuffer buf) {
            return new ScreenFull(ScreenData.read(buf));
        }
    }

    /**
     * {@code 0x03 ScreenRemove}.
     *
     * @param screenId removed screen
     */
    record ScreenRemove(UUID screenId) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x03;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId);
        }

        static ScreenRemove read(PacketBuffer buf) {
            return new ScreenRemove(buf.readUuid());
        }
    }

    /**
     * {@code 0x04 Playback}.
     *
     * @param screenId screen
     * @param state    new timeline anchor
     */
    record Playback(UUID screenId, PlaybackState state) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x04;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId);
            state.write(buf);
        }

        static Playback read(PacketBuffer buf) {
            return new Playback(buf.readUuid(), PlaybackState.read(buf));
        }
    }

    /**
     * {@code 0x05 QueueState} — one batch of the full queue.
     *
     * @param screenId   screen
     * @param revision   queue revision shared by all batches
     * @param totalCount total queue size
     * @param offset     index of the first item of this batch
     * @param items      items of this batch
     */
    record QueueState(UUID screenId, long revision, int totalCount, int offset, List<QueueItem> items)
            implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x05;

        /** Copies the item list. */
        public QueueState {
            items = List.copyOf(items);
        }

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId).writeVarLong(revision).writeVarInt(totalCount).writeVarInt(offset)
                    .writeList(items, (b, item) -> item.write(b));
        }

        static QueueState read(PacketBuffer buf) {
            return new QueueState(buf.readUuid(), buf.readVarLong(), buf.readVarInt(), buf.readVarInt(),
                    buf.readList(QueueItem::read));
        }
    }

    /**
     * {@code 0x06 OpenMenu}.
     *
     * @param screenId    screen
     * @param permissions bitmask of the receiving player
     */
    record OpenMenu(UUID screenId, int permissions) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x06;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId).writeInt(permissions);
        }

        static OpenMenu read(PacketBuffer buf) {
            return new OpenMenu(buf.readUuid(), buf.readInt());
        }
    }

    /**
     * {@code 0x07 Selection}.
     *
     * @param dimension dimension key of the selection
     * @param pos1      point 1, {@code null} if unset
     * @param pos2      point 2, {@code null} if unset
     * @param valid     whether {@code /mtv create} would pass the geometric checks
     * @param problem   translation key of the first problem, or {@code ""}
     */
    record Selection(String dimension, BlockPos pos1, BlockPos pos2, boolean valid, String problem)
            implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x07;

        /** Validates non-null fields. */
        public Selection {
            Objects.requireNonNull(dimension, "dimension");
            Objects.requireNonNull(problem, "problem");
        }

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeString(dimension, Protocol.MAX_DIMENSION)
                    .writeOptional(pos1, (b, p) -> p.write(b))
                    .writeOptional(pos2, (b, p) -> p.write(b))
                    .writeBool(valid)
                    .writeString(problem, Protocol.MAX_REASON);
        }

        static Selection read(PacketBuffer buf) {
            return new Selection(buf.readString(Protocol.MAX_DIMENSION), buf.readOptional(BlockPos::read),
                    buf.readOptional(BlockPos::read), buf.readBool(), buf.readString(Protocol.MAX_REASON));
        }
    }

    /**
     * {@code 0x08 ClientSetting}.
     *
     * @param screenId screen, {@code null} = the screen the player is looking at
     * @param key      setting key
     * @param value    setting value
     */
    record ClientSetting(UUID screenId, ClientSettingKey key, String value) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x08;

        /** Validates non-null fields. */
        public ClientSetting {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeOptional(screenId, PacketBuffer::writeUuid).writeEnum(key)
                    .writeString(value, Protocol.MAX_SETTING_VALUE);
        }

        static ClientSetting read(PacketBuffer buf) {
            return new ClientSetting(buf.readOptional(PacketBuffer::readUuid), buf.readEnum(ClientSettingKey.class),
                    buf.readString(Protocol.MAX_SETTING_VALUE));
        }
    }

    /**
     * {@code 0x09 Denied}.
     *
     * @param screenId             screen
     * @param reasonTranslationKey translation key of the reason
     */
    record Denied(UUID screenId, String reasonTranslationKey) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x09;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId).writeString(reasonTranslationKey, Protocol.MAX_REASON);
        }

        static Denied read(PacketBuffer buf) {
            return new Denied(buf.readUuid(), buf.readString(Protocol.MAX_REASON));
        }
    }

    /**
     * {@code 0x0A PermissionsUpdate}.
     *
     * @param screenId    screen
     * @param permissions new bitmask of the receiving player
     */
    record PermissionsUpdate(UUID screenId, int permissions) implements S2CPacket {
        /** Packet id. */
        public static final int ID = 0x0A;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId).writeInt(permissions);
        }

        static PermissionsUpdate read(PacketBuffer buf) {
            return new PermissionsUpdate(buf.readUuid(), buf.readInt());
        }
    }
}
