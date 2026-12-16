package org.chubur.mineTV.protocol.packet;

import org.chubur.mineTV.protocol.PacketBuffer;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.ProtocolException;

/**
 * Encodes and decodes complete payloads ({@code VarInt packetId} + fields) in both directions.
 * The server only needs {@link #encode(S2CPacket)} and {@link #decodeC2S(byte[])}; the other
 * direction exists for the fake-client test harness and keeps both sides symmetric.
 */
public final class PacketCodec {

    private PacketCodec() {
    }

    /** Result of decoding a payload whose packet id is not part of the protocol. */
    public static final class UnknownPacketException extends ProtocolException {
        private static final long serialVersionUID = 1L;
        private final int packetId;

        UnknownPacketException(int packetId) {
            super("Unknown packet id " + packetId);
            this.packetId = packetId;
        }

        /** @return the unknown id */
        public int packetId() {
            return packetId;
        }
    }

    /**
     * Encodes a server-to-client packet.
     *
     * @throws ProtocolException if the payload exceeds {@link Protocol#MAX_S2C_BYTES}
     */
    public static byte[] encode(S2CPacket packet) {
        PacketBuffer buf = new PacketBuffer();
        buf.writeVarInt(packet.id());
        packet.write(buf);
        if (buf.size() > Protocol.MAX_S2C_BYTES) {
            throw new ProtocolException("S2C payload too large: " + buf.size());
        }
        return buf.toByteArray();
    }

    /**
     * Encodes a client-to-server packet (used by the fake client).
     *
     * @throws ProtocolException if the payload exceeds {@link Protocol#MAX_C2S_BYTES}
     */
    public static byte[] encode(C2SPacket packet) {
        PacketBuffer buf = new PacketBuffer();
        buf.writeVarInt(packet.id());
        packet.write(buf);
        if (buf.size() > Protocol.MAX_C2S_BYTES) {
            throw new ProtocolException("C2S payload too large: " + buf.size());
        }
        return buf.toByteArray();
    }

    /**
     * Decodes a client-to-server payload.
     *
     * @throws UnknownPacketException for an id not in PROTOCOL.md
     * @throws ProtocolException      for malformed, oversized or trailing data
     */
    public static C2SPacket decodeC2S(byte[] payload) {
        if (payload.length > Protocol.MAX_C2S_BYTES) {
            throw new ProtocolException("C2S payload too large: " + payload.length);
        }
        PacketBuffer buf = PacketBuffer.wrap(payload);
        int id = buf.readVarInt();
        C2SPacket packet = switch (id) {
            case C2SPacket.Hello.ID -> C2SPacket.Hello.read(buf);
            case C2SPacket.ClockPing.ID -> C2SPacket.ClockPing.read(buf);
            case C2SPacket.OpenMenuRequest.ID -> C2SPacket.OpenMenuRequest.read(buf);
            case C2SPacket.Control.ID -> C2SPacket.Control.read(buf);
            case C2SPacket.QueueEdit.ID -> C2SPacket.QueueEdit.read(buf);
            case C2SPacket.Report.ID -> C2SPacket.Report.read(buf);
            default -> throw new UnknownPacketException(id);
        };
        requireFullyRead(buf, id);
        return packet;
    }

    /**
     * Decodes a server-to-client payload (used by the fake client).
     *
     * @throws ProtocolException for unknown ids, malformed or trailing data
     */
    public static S2CPacket decodeS2C(byte[] payload) {
        PacketBuffer buf = PacketBuffer.wrap(payload);
        int id = buf.readVarInt();
        S2CPacket packet = switch (id) {
            case S2CPacket.HelloAck.ID -> S2CPacket.HelloAck.read(buf);
            case S2CPacket.ClockPong.ID -> S2CPacket.ClockPong.read(buf);
            case S2CPacket.ScreenFull.ID -> S2CPacket.ScreenFull.read(buf);
            case S2CPacket.ScreenRemove.ID -> S2CPacket.ScreenRemove.read(buf);
            case S2CPacket.Playback.ID -> S2CPacket.Playback.read(buf);
            case S2CPacket.QueueState.ID -> S2CPacket.QueueState.read(buf);
            case S2CPacket.OpenMenu.ID -> S2CPacket.OpenMenu.read(buf);
            case S2CPacket.Selection.ID -> S2CPacket.Selection.read(buf);
            case S2CPacket.ClientSetting.ID -> S2CPacket.ClientSetting.read(buf);
            case S2CPacket.Denied.ID -> S2CPacket.Denied.read(buf);
            case S2CPacket.PermissionsUpdate.ID -> S2CPacket.PermissionsUpdate.read(buf);
            default -> throw new UnknownPacketException(id);
        };
        requireFullyRead(buf, id);
        return packet;
    }

    private static void requireFullyRead(PacketBuffer buf, int id) {
        if (buf.readableBytes() != 0) {
            throw new ProtocolException(buf.readableBytes() + " trailing bytes after packet " + id);
        }
    }
}
