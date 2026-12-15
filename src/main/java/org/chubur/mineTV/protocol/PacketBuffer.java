package org.chubur.mineTV.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Growable big-endian byte buffer implementing the primitive encodings of PROTOCOL.md §2.
 * <p>A buffer is either written ({@link #PacketBuffer()}) or read ({@link #wrap(byte[])});
 * it is not thread-safe and is meant to live for the encoding/decoding of one payload.
 */
public final class PacketBuffer {

    private byte[] data;
    private int writerIndex;
    private int readerIndex;

    /** Creates an empty buffer for writing. */
    public PacketBuffer() {
        this.data = new byte[64];
    }

    private PacketBuffer(byte[] data) {
        this.data = data;
        this.writerIndex = data.length;
    }

    /**
     * Wraps received bytes for reading. The array is not copied.
     *
     * @param bytes payload bytes
     * @return a buffer positioned at the first byte
     */
    public static PacketBuffer wrap(byte[] bytes) {
        return new PacketBuffer(bytes);
    }

    /** @return number of bytes not read yet */
    public int readableBytes() {
        return writerIndex - readerIndex;
    }

    /** @return number of bytes written so far */
    public int size() {
        return writerIndex;
    }

    /** @return a copy of the written bytes */
    public byte[] toByteArray() {
        return Arrays.copyOf(data, writerIndex);
    }

    // ------------------------------------------------------------------ writing

    private void ensure(int extra) {
        int needed = writerIndex + extra;
        if (needed > data.length) {
            data = Arrays.copyOf(data, Math.max(needed, data.length * 2));
        }
    }

    /** Writes a {@code Bool}. */
    public PacketBuffer writeBool(boolean value) {
        return writeByte(value ? 1 : 0);
    }

    /** Writes a signed {@code Byte}. */
    public PacketBuffer writeByte(int value) {
        ensure(1);
        data[writerIndex++] = (byte) value;
        return this;
    }

    /** Writes raw bytes without a length prefix. */
    public PacketBuffer writeBytes(byte[] bytes) {
        ensure(bytes.length);
        System.arraycopy(bytes, 0, data, writerIndex, bytes.length);
        writerIndex += bytes.length;
        return this;
    }

    /** Writes a big-endian 4-byte {@code Int}. */
    public PacketBuffer writeInt(int value) {
        ensure(4);
        data[writerIndex++] = (byte) (value >>> 24);
        data[writerIndex++] = (byte) (value >>> 16);
        data[writerIndex++] = (byte) (value >>> 8);
        data[writerIndex++] = (byte) value;
        return this;
    }

    /** Writes a big-endian 8-byte {@code Long}. */
    public PacketBuffer writeLong(long value) {
        writeInt((int) (value >>> 32));
        return writeInt((int) value);
    }

    /** Writes an IEEE-754 {@code Float}. */
    public PacketBuffer writeFloat(float value) {
        return writeInt(Float.floatToIntBits(value));
    }

    /** Writes a Minecraft-style {@code VarInt} (LEB128, low groups first, negatives use 5 bytes). */
    public PacketBuffer writeVarInt(int value) {
        while ((value & ~0x7F) != 0) {
            writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        return writeByte(value);
    }

    /** Writes a Minecraft-style {@code VarLong}. */
    public PacketBuffer writeVarLong(long value) {
        while ((value & ~0x7FL) != 0) {
            writeByte((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        return writeByte((int) value);
    }

    /**
     * Writes a {@code String(max)}.
     *
     * @throws ProtocolException if the string violates the limits of PROTOCOL.md §2
     */
    public PacketBuffer writeString(String value, int max) {
        if (value.length() > max) {
            throw new ProtocolException("String longer than " + max + " chars");
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > max * 4) {
            throw new ProtocolException("String longer than " + (max * 4) + " bytes");
        }
        writeVarInt(bytes.length);
        return writeBytes(bytes);
    }

    /** Writes a {@code UUID} as two longs. */
    public PacketBuffer writeUuid(UUID value) {
        writeLong(value.getMostSignificantBits());
        return writeLong(value.getLeastSignificantBits());
    }

    /** Writes an {@code Enum} as its VarInt ordinal. */
    public PacketBuffer writeEnum(Enum<?> value) {
        return writeVarInt(value.ordinal());
    }

    /** Writes an {@code Optional<T>}; {@code null} means absent. */
    public <T> PacketBuffer writeOptional(T value, BiConsumer<PacketBuffer, T> writer) {
        writeBool(value != null);
        if (value != null) {
            writer.accept(this, value);
        }
        return this;
    }

    /** Writes a {@code List<T>}. */
    public <T> PacketBuffer writeList(List<T> values, BiConsumer<PacketBuffer, T> writer) {
        writeVarInt(values.size());
        for (T value : values) {
            writer.accept(this, value);
        }
        return this;
    }

    // ------------------------------------------------------------------ reading

    private void need(int count) {
        if (readableBytes() < count) {
            throw new ProtocolException("Unexpected end of payload");
        }
    }

    /** Reads a {@code Bool}; any value other than 0 or 1 is rejected. */
    public boolean readBool() {
        int b = readByte();
        if (b != 0 && b != 1) {
            throw new ProtocolException("Invalid boolean " + b);
        }
        return b == 1;
    }

    /** Reads a signed {@code Byte}. */
    public byte readByte() {
        need(1);
        return data[readerIndex++];
    }

    /** Reads a big-endian {@code Int}. */
    public int readInt() {
        need(4);
        int v = (data[readerIndex] & 0xFF) << 24
                | (data[readerIndex + 1] & 0xFF) << 16
                | (data[readerIndex + 2] & 0xFF) << 8
                | (data[readerIndex + 3] & 0xFF);
        readerIndex += 4;
        return v;
    }

    /** Reads a big-endian {@code Long}. */
    public long readLong() {
        long high = readInt() & 0xFFFFFFFFL;
        long low = readInt() & 0xFFFFFFFFL;
        return high << 32 | low;
    }

    /** Reads a {@code Float}. */
    public float readFloat() {
        return Float.intBitsToFloat(readInt());
    }

    /** Reads a {@code VarInt}; more than 5 bytes is rejected. */
    public int readVarInt() {
        int value = 0;
        for (int i = 0; i < 5; i++) {
            byte b = readByte();
            value |= (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new ProtocolException("VarInt too long");
    }

    /** Reads a {@code VarLong}; more than 10 bytes is rejected. */
    public long readVarLong() {
        long value = 0;
        for (int i = 0; i < 10; i++) {
            byte b = readByte();
            value |= (long) (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new ProtocolException("VarLong too long");
    }

    /**
     * Reads a {@code String(max)}.
     *
     * @throws ProtocolException if the byte length exceeds {@code max*4} or the char length exceeds {@code max}
     */
    public String readString(int max) {
        int length = readVarInt();
        if (length < 0 || length > max * 4) {
            throw new ProtocolException("String byte length " + length + " exceeds " + (max * 4));
        }
        need(length);
        String value = new String(data, readerIndex, length, StandardCharsets.UTF_8);
        readerIndex += length;
        if (value.length() > max) {
            throw new ProtocolException("String char length " + value.length() + " exceeds " + max);
        }
        return value;
    }

    /** Reads a {@code UUID}. */
    public UUID readUuid() {
        long most = readLong();
        long least = readLong();
        return new UUID(most, least);
    }

    /** Reads an {@code Enum} ordinal and maps it to a constant of {@code type}. */
    public <E extends Enum<E>> E readEnum(Class<E> type) {
        int ordinal = readVarInt();
        E[] values = type.getEnumConstants();
        if (ordinal < 0 || ordinal >= values.length) {
            throw new ProtocolException("Invalid " + type.getSimpleName() + " ordinal " + ordinal);
        }
        return values[ordinal];
    }

    /** Reads an {@code Optional<T>}; returns {@code null} when absent. */
    public <T> T readOptional(Function<PacketBuffer, T> reader) {
        return readBool() ? reader.apply(this) : null;
    }

    /** Reads a {@code List<T>} into an immutable list. */
    public <T> List<T> readList(Function<PacketBuffer, T> reader) {
        int count = readVarInt();
        // Every element takes at least one byte: a larger count is necessarily malformed.
        if (count < 0 || count > readableBytes()) {
            throw new ProtocolException("Invalid list size " + count);
        }
        List<T> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(reader.apply(this));
        }
        return List.copyOf(list);
    }
}
