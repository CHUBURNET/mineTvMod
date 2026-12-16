package org.chubur.mineTV.server.harness;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;

/** A fake mod client: encodes C2S packets to raw bytes and decodes the raw S2C bytes it receives. */
public final class FakeClient {

    private final FakeServer server;
    private final UUID uuid;
    private final String name;
    private final List<S2CPacket> inbox = new ArrayList<>();

    FakeClient(FakeServer server, UUID uuid, String name) {
        this.server = server;
        this.uuid = uuid;
        this.name = name;
    }

    /** @return UUID */
    public UUID uuid() {
        return uuid;
    }

    /** @return name */
    public String name() {
        return name;
    }

    void receive(byte[] bytes) {
        inbox.add(PacketCodec.decodeS2C(bytes));
    }

    /** Sends raw bytes. */
    public void sendRaw(byte[] bytes) {
        server.core().packets().handle(uuid, name, bytes);
    }

    /** Encodes and sends a packet. */
    public void send(C2SPacket packet) {
        sendRaw(PacketCodec.encode(packet));
    }

    /** Sends {@code Hello} with the current protocol version. */
    public void hello() {
        send(new C2SPacket.Hello(Protocol.VERSION, "test", Protocol.CAP_DECODE_VIDEO));
    }

    /** @return all received packets */
    public List<S2CPacket> inbox() {
        return inbox;
    }

    /** @return received packets of a type */
    public <T extends S2CPacket> List<T> all(Class<T> type) {
        return inbox.stream().filter(type::isInstance).map(type::cast).toList();
    }

    /** @return the last received packet of a type, or {@code null} */
    public <T extends S2CPacket> T last(Class<T> type) {
        List<T> list = all(type);
        return list.isEmpty() ? null : list.getLast();
    }

    /** Clears the inbox. */
    public void clear() {
        inbox.clear();
    }
}
