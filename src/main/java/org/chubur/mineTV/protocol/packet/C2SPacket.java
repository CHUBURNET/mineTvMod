package org.chubur.mineTV.protocol.packet;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.chubur.mineTV.protocol.PacketBuffer;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.ProtocolException;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.ControlAction;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.QueueOp;
import org.chubur.mineTV.protocol.type.ReportEvent;
import org.chubur.mineTV.protocol.type.SourceType;

/** Client-to-server packets (PROTOCOL.md §5). */
public sealed interface C2SPacket {

    /** @return the packet id */
    int id();

    /** Writes the fields (without the packet id). */
    void write(PacketBuffer buf);

    /**
     * {@code 0x00 Hello}.
     *
     * @param protocolVersion protocol version of the client
     * @param modVersion      mod version string
     * @param capabilities    capability bits
     */
    record Hello(int protocolVersion, String modVersion, int capabilities) implements C2SPacket {
        /** Packet id. */
        public static final int ID = 0x00;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeVarInt(protocolVersion).writeString(modVersion, Protocol.MAX_MOD_VERSION).writeInt(capabilities);
        }

        static Hello read(PacketBuffer buf) {
            return new Hello(buf.readVarInt(), buf.readString(Protocol.MAX_MOD_VERSION), buf.readInt());
        }
    }

    /**
     * {@code 0x01 ClockPing}.
     *
     * @param clientMonotonicNanos client timestamp echoed by the server
     */
    record ClockPing(long clientMonotonicNanos) implements C2SPacket {
        /** Packet id. */
        public static final int ID = 0x01;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeLong(clientMonotonicNanos);
        }

        static ClockPing read(PacketBuffer buf) {
            return new ClockPing(buf.readLong());
        }
    }

    /**
     * {@code 0x02 OpenMenuRequest}.
     *
     * @param screenId screen the player shift + right-clicked
     */
    record OpenMenuRequest(UUID screenId) implements C2SPacket {
        /** Packet id. */
        public static final int ID = 0x02;

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId);
        }

        static OpenMenuRequest read(PacketBuffer buf) {
            return new OpenMenuRequest(buf.readUuid());
        }
    }

    /**
     * {@code 0x03 Control}. The argument depends on the action; unused argument fields are zero/empty.
     *
     * @param screenId target screen
     * @param action   action
     * @param longArg    {@code SEEK} position (ms), {@code JUMP_TO} index, {@code SET_ROTATION} quarter turns, or
     *                   the enum ordinal of {@code SET_MODE}/{@code SET_LOOP}/{@code SET_AUDIO_MODE}/{@code SET_FIT}
     * @param floatArg   {@code SET_SPEED} / {@code SET_RADIUS} value
     * @param boolArg    {@code SET_SHUFFLE} / {@code SET_LOCKED} / {@code SET_AUTOPLAY} value
     * @param textArg    {@code SET_NAME} value
     * @param positionMs {@code SET_MODE} (v2, §11.2): the sender's local position when it leaves LOCAL, else -1
     */
    record Control(UUID screenId, ControlAction action, long longArg, float floatArg, boolean boolArg,
                   String textArg, long positionMs) implements C2SPacket {
        /** Packet id. */
        public static final int ID = 0x03;

        /** An action without a {@code SET_MODE} position. */
        public Control(UUID screenId, ControlAction action, long longArg, float floatArg, boolean boolArg,
                       String textArg) {
            this(screenId, action, longArg, floatArg, boolArg, textArg, -1);
        }

        /** Validates non-null fields. */
        public Control {
            Objects.requireNonNull(screenId, "screenId");
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(textArg, "textArg");
        }

        /** Creates an action without argument (PLAY, PAUSE, NEXT, PREV, FLIP). */
        public static Control simple(UUID screen, ControlAction action) {
            return new Control(screen, action, 0, 0, false, "");
        }

        /** Creates a SEEK. */
        public static Control seek(UUID screen, long positionMs) {
            return new Control(screen, ControlAction.SEEK, positionMs, 0, false, "");
        }

        /** Creates a JUMP_TO. */
        public static Control jumpTo(UUID screen, int index) {
            return new Control(screen, ControlAction.JUMP_TO, index, 0, false, "");
        }

        /** Creates SET_SPEED or SET_RADIUS. */
        public static Control withFloat(UUID screen, ControlAction action, float value) {
            return new Control(screen, action, 0, value, false, "");
        }

        /** Creates SET_MODE / SET_LOOP / SET_AUDIO_MODE / SET_FIT. */
        public static Control withEnum(UUID screen, ControlAction action, Enum<?> value) {
            return new Control(screen, action, value.ordinal(), 0, false, "");
        }

        /** Creates SET_MODE with the sender's local position ({@code -1} = none, §11.2). */
        public static Control setMode(UUID screen, PlaybackMode mode, long positionMs) {
            return new Control(screen, ControlAction.SET_MODE, mode.ordinal(), 0, false, "", positionMs);
        }

        /** Creates SET_ROTATION (quarter turns clockwise; the server accepts 0..3). */
        public static Control rotation(UUID screen, int quarterTurns) {
            return new Control(screen, ControlAction.SET_ROTATION, quarterTurns, 0, false, "");
        }

        /** Creates SET_SHUFFLE / SET_LOCKED / SET_AUTOPLAY. */
        public static Control withBool(UUID screen, ControlAction action, boolean value) {
            return new Control(screen, action, 0, 0, value, "");
        }

        /** Creates SET_NAME. */
        public static Control setName(UUID screen, String name) {
            return new Control(screen, ControlAction.SET_NAME, 0, 0, false, name);
        }

        /** @return the SET_MODE argument */
        public PlaybackMode mode() {
            return PlaybackMode.values()[(int) longArg];
        }

        /** @return the SET_LOOP argument */
        public LoopMode loop() {
            return LoopMode.values()[(int) longArg];
        }

        /** @return the SET_AUDIO_MODE argument */
        public AudioMode audioMode() {
            return AudioMode.values()[(int) longArg];
        }

        /** @return the SET_FIT argument */
        public FitMode fit() {
            return FitMode.values()[(int) longArg];
        }

        /** @return the SET_ROTATION argument as received (may be out of 0..3) */
        public int rotation() {
            return (int) longArg;
        }

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId).writeEnum(action);
            switch (action) {
                case SEEK -> buf.writeLong(longArg);
                case JUMP_TO -> buf.writeVarInt((int) longArg);
                case SET_SPEED, SET_RADIUS -> buf.writeFloat(floatArg);
                case SET_MODE -> {
                    buf.writeVarInt((int) longArg);
                    buf.writeLong(positionMs);
                }
                case SET_LOOP, SET_AUDIO_MODE, SET_FIT -> buf.writeVarInt((int) longArg);
                case SET_ROTATION -> buf.writeByte((int) longArg);
                case SET_SHUFFLE, SET_LOCKED, SET_AUTOPLAY -> buf.writeBool(boolArg);
                case SET_NAME -> buf.writeString(textArg, Protocol.MAX_NAME);
                case PLAY, PAUSE, NEXT, PREV, FLIP -> {
                }
            }
        }

        static Control read(PacketBuffer buf) {
            UUID screen = buf.readUuid();
            ControlAction action = buf.readEnum(ControlAction.class);
            return switch (action) {
                case SEEK -> seek(screen, buf.readLong());
                case JUMP_TO -> jumpTo(screen, buf.readVarInt());
                case SET_SPEED, SET_RADIUS -> withFloat(screen, action, buf.readFloat());
                case SET_MODE -> setMode(screen, buf.readEnum(PlaybackMode.class), buf.readLong());
                case SET_ROTATION -> rotation(screen, buf.readByte());
                case SET_LOOP -> withEnum(screen, action, buf.readEnum(LoopMode.class));
                case SET_AUDIO_MODE -> withEnum(screen, action, buf.readEnum(AudioMode.class));
                case SET_FIT -> withEnum(screen, action, buf.readEnum(FitMode.class));
                case SET_SHUFFLE, SET_LOCKED, SET_AUTOPLAY -> withBool(screen, action, buf.readBool());
                case SET_NAME -> setName(screen, buf.readString(Protocol.MAX_NAME));
                case PLAY, PAUSE, NEXT, PREV, FLIP -> simple(screen, action);
            };
        }
    }

    /**
     * {@code 0x04 QueueEdit}. Unused fields are {@code null}/empty/zero depending on the op.
     *
     * @param screenId target screen
     * @param op       operation
     * @param index    ADD/REPLACE_ALL insert index ({@code -1} = end) or MOVE new index
     * @param items    ADD/REPLACE_ALL items
     * @param itemId   REMOVE/MOVE item id
     */
    record QueueEdit(UUID screenId, QueueOp op, int index, List<QueueItem> items, UUID itemId) implements C2SPacket {
        /** Packet id. */
        public static final int ID = 0x04;

        /** Validates and copies. */
        public QueueEdit {
            Objects.requireNonNull(screenId, "screenId");
            Objects.requireNonNull(op, "op");
            items = List.copyOf(items);
            if ((op == QueueOp.REMOVE || op == QueueOp.MOVE) && itemId == null) {
                throw new ProtocolException(op + " needs an itemId");
            }
        }

        /** Creates ADD. */
        public static QueueEdit add(UUID screen, int insertIndex, List<QueueItem> items) {
            return new QueueEdit(screen, QueueOp.ADD, insertIndex, items, null);
        }

        /** Creates REPLACE_ALL. */
        public static QueueEdit replaceAll(UUID screen, int insertIndex, List<QueueItem> items) {
            return new QueueEdit(screen, QueueOp.REPLACE_ALL, insertIndex, items, null);
        }

        /** Creates REMOVE. */
        public static QueueEdit remove(UUID screen, UUID item) {
            return new QueueEdit(screen, QueueOp.REMOVE, 0, List.of(), item);
        }

        /** Creates MOVE. */
        public static QueueEdit move(UUID screen, UUID item, int newIndex) {
            return new QueueEdit(screen, QueueOp.MOVE, newIndex, List.of(), item);
        }

        /** Creates CLEAR. */
        public static QueueEdit clear(UUID screen) {
            return new QueueEdit(screen, QueueOp.CLEAR, 0, List.of(), null);
        }

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId).writeEnum(op);
            switch (op) {
                case ADD, REPLACE_ALL -> buf.writeVarInt(index).writeList(items, (b, item) -> item.write(b));
                case REMOVE -> buf.writeUuid(itemId);
                case MOVE -> buf.writeUuid(itemId).writeVarInt(index);
                case CLEAR -> {
                }
            }
        }

        static QueueEdit read(PacketBuffer buf) {
            UUID screen = buf.readUuid();
            QueueOp op = buf.readEnum(QueueOp.class);
            return switch (op) {
                case ADD -> add(screen, buf.readVarInt(), buf.readList(QueueItem::read));
                case REPLACE_ALL -> replaceAll(screen, buf.readVarInt(), buf.readList(QueueItem::read));
                case REMOVE -> remove(screen, buf.readUuid());
                case MOVE -> move(screen, buf.readUuid(), buf.readVarInt());
                case CLEAR -> clear(screen);
            };
        }
    }

    /**
     * {@code 0x05 Report}. Unused fields are empty/zero depending on the event.
     *
     * @param screenId   screen
     * @param itemId     item the report is about
     * @param event      event
     * @param text       ERROR message or METADATA title
     * @param durationMs METADATA duration
     * @param sourceType METADATA source type ({@code UNKNOWN} otherwise)
     */
    record Report(UUID screenId, UUID itemId, ReportEvent event, String text, long durationMs,
                  SourceType sourceType) implements C2SPacket {
        /** Packet id. */
        public static final int ID = 0x05;

        /** Validates non-null fields. */
        public Report {
            Objects.requireNonNull(screenId, "screenId");
            Objects.requireNonNull(itemId, "itemId");
            Objects.requireNonNull(event, "event");
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(sourceType, "sourceType");
        }

        /** Creates ENDED. */
        public static Report ended(UUID screen, UUID item) {
            return new Report(screen, item, ReportEvent.ENDED, "", 0, SourceType.UNKNOWN);
        }

        /** Creates ERROR. */
        public static Report error(UUID screen, UUID item, String message) {
            return new Report(screen, item, ReportEvent.ERROR, message, 0, SourceType.UNKNOWN);
        }

        /** Creates METADATA. */
        public static Report metadata(UUID screen, UUID item, String title, long durationMs, SourceType type) {
            return new Report(screen, item, ReportEvent.METADATA, title, durationMs, type);
        }

        @Override
        public int id() {
            return ID;
        }

        @Override
        public void write(PacketBuffer buf) {
            buf.writeUuid(screenId).writeUuid(itemId).writeEnum(event);
            switch (event) {
                case ENDED -> {
                }
                case ERROR -> buf.writeString(text, Protocol.MAX_ERROR);
                case METADATA -> buf.writeString(text, Protocol.MAX_TITLE).writeLong(durationMs).writeEnum(sourceType);
            }
        }

        static Report read(PacketBuffer buf) {
            UUID screen = buf.readUuid();
            UUID item = buf.readUuid();
            ReportEvent event = buf.readEnum(ReportEvent.class);
            return switch (event) {
                case ENDED -> ended(screen, item);
                case ERROR -> error(screen, item, buf.readString(Protocol.MAX_ERROR));
                case METADATA -> metadata(screen, item, buf.readString(Protocol.MAX_TITLE), buf.readLong(),
                        buf.readEnum(SourceType.class));
            };
        }
    }
}
