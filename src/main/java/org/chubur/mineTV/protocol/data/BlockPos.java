package org.chubur.mineTV.protocol.data;

import org.chubur.mineTV.protocol.PacketBuffer;

/**
 * Integer block position, encoded as three {@code Int}s.
 *
 * @param x block x
 * @param y block y
 * @param z block z
 */
public record BlockPos(int x, int y, int z) {

    /** Encodes this position. */
    public void write(PacketBuffer buf) {
        buf.writeInt(x).writeInt(y).writeInt(z);
    }

    /** Decodes a position. */
    public static BlockPos read(PacketBuffer buf) {
        return new BlockPos(buf.readInt(), buf.readInt(), buf.readInt());
    }

    @Override
    public String toString() {
        return x + ", " + y + ", " + z;
    }
}
