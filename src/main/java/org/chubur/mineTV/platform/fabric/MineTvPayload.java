package org.chubur.mineTV.platform.fabric;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.chubur.mineTV.protocol.Protocol;

/**
 * The single {@code minetv:main} payload (PROTOCOL.md §1), registered in both directions with a raw-bytes
 * codec. All MineTV encoding happens on top of the raw bytes in {@link org.chubur.mineTV.protocol.PacketCodec}.
 *
 * <p>{@code receivedNanos} is stamped on the network thread when the payload is decoded, so clock-sync RTTs do
 * not include the delay until the main thread processes it. It is 0 for outgoing payloads.
 */
public record MineTvPayload(byte[] data, long receivedNanos) implements CustomPacketPayload {
    public static final Type<MineTvPayload> TYPE = new Type<>(
            Identifier.parse(Protocol.CHANNEL));

    public static final StreamCodec<ByteBuf, MineTvPayload> CODEC = StreamCodec.of(
            (buf, payload) -> buf.writeBytes(payload.data),
            buf -> {
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                return new MineTvPayload(bytes, System.nanoTime());
            });

    public MineTvPayload(byte[] data) {
        this(data, 0L);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
