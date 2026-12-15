package org.chubur.mineTV.platform.fabric.server;

import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.chubur.mineTV.platform.fabric.MineTvPayload;
import org.chubur.mineTV.protocol.ProtocolException;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.server.core.MineTVCore;
import org.chubur.mineTV.server.core.PacketSender;

/**
 * {@code minetv:main} I/O on Fabric. Fabric runs payload handlers on the server thread, which is also
 * where the core runs, so per-player order is the call order. Packets queued from another thread are
 * handed to the server thread first.
 *
 * <p>{@code ClockPing} is answered here instead of in the core: the reply carries the midpoint of the
 * wall-clock times at which the ping arrived (stamped by the payload decoder on the network thread) and
 * the pong leaves. This cancels the up-to-one-tick wait for the server thread from the client's RTT
 * estimate; the wire format is unchanged.
 */
public final class FabricNetwork implements PacketSender {

    private final MinecraftServer server;
    private final Logger logger;

    /**
     * @param server server
     * @param logger logger
     */
    public FabricNetwork(MinecraftServer server, Logger logger) {
        this.server = server;
        this.logger = logger;
    }

    /**
     * Handles an inbound payload (server thread).
     *
     * @param core    core
     * @param player  sender
     * @param payload payload
     */
    public void receive(MineTVCore core, ServerPlayer player, MineTvPayload payload) {
        byte[] data = payload.data();
        if (data.length > 0 && data[0] == C2SPacket.ClockPing.ID) {
            C2SPacket packet;
            try {
                packet = PacketCodec.decodeC2S(data);
            } catch (ProtocolException e) {
                core.packets().handle(player.getUUID(), player.getGameProfile().name(), data);
                return;
            }
            if (packet instanceof C2SPacket.ClockPing ping) {
                long sendWall = System.currentTimeMillis();
                long waitedMs = Math.max(0, (System.nanoTime() - payload.receivedNanos()) / 1_000_000L);
                long receiveWall = sendWall - waitedMs;
                sendNow(player.getUUID(), new S2CPacket.ClockPong(ping.clientMonotonicNanos(),
                        receiveWall + (sendWall - receiveWall) / 2));
                return;
            }
        }
        core.packets().handle(player.getUUID(), player.getGameProfile().name(), data);
    }

    private static byte[] encode(S2CPacket packet, Logger logger) {
        try {
            return PacketCodec.encode(packet);
        } catch (ProtocolException e) {
            logger.log(Level.SEVERE, "Cannot encode " + packet.getClass().getSimpleName(), e);
            return null;
        }
    }

    @Override
    public void send(UUID playerId, S2CPacket packet) {
        byte[] bytes = encode(packet, logger);
        if (bytes == null) {
            return;
        }
        if (server.isSameThread()) {
            write(playerId, bytes);
        } else {
            server.execute(() -> write(playerId, bytes));
        }
    }

    @Override
    public void sendNow(UUID playerId, S2CPacket packet) {
        send(playerId, packet);
    }

    private void write(UUID playerId, byte[] bytes) {
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        if (player != null && ServerPlayNetworking.canSend(player, MineTvPayload.TYPE)) {
            ServerPlayNetworking.send(player, new MineTvPayload(bytes));
        }
    }
}
