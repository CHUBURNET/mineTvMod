package org.chubur.mineTV.server.core;

import java.util.UUID;
import org.chubur.mineTV.protocol.packet.S2CPacket;

/** Delivers server-to-client packets. Implementations must be thread-safe. */
public interface PacketSender {

    /**
     * Queues a packet for a player. Packets to one player are delivered in call order.
     *
     * @param player recipient
     * @param packet packet
     */
    void send(UUID player, S2CPacket packet);

    /**
     * Sends a packet on the calling thread without waiting for a tick (used for {@code ClockPong}).
     *
     * @param player recipient
     * @param packet packet
     */
    void sendNow(UUID player, S2CPacket packet);
}
