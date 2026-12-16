package org.chubur.mineTV.server.harness;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.LimitResolver;
import org.chubur.mineTV.server.core.MineTVCore;
import org.chubur.mineTV.server.core.PacketSender;
import org.chubur.mineTV.server.core.ScreenPersistence;
import org.chubur.mineTV.server.permission.Nodes;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.session.Position;

/**
 * In-memory server for protocol tests: a real {@link MineTVCore} with a controllable clock, a
 * permission table and a packet sender that round-trips every S2C packet through the byte codec
 * before handing it to the {@link FakeClient}.
 */
public final class FakeServer {

    /** Default world of tests. */
    public static final String WORLD = "minecraft:overworld";

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final Map<UUID, Set<String>> permissions = new HashMap<>();
    private final Map<UUID, FakeClient> clients = new HashMap<>();
    private final Map<UUID, Integer> limits = new HashMap<>();
    private final MineTVCore core;
    private int shuffleCounter;

    /** Creates a server with the default test config. */
    public FakeServer() {
        this(ServerConfig.testDefaults());
    }

    /** Creates a server with a specific config. */
    public FakeServer(ServerConfig config) {
        PacketSender sender = new PacketSender() {
            @Override
            public void send(UUID player, S2CPacket packet) {
                deliver(player, packet);
            }

            @Override
            public void sendNow(UUID player, S2CPacket packet) {
                deliver(player, packet);
            }
        };
        LimitResolver limitResolver = uuid -> limits.getOrDefault(uuid, config.defaultScreenLimit());
        core = new MineTVCore(config, sender, (uuid, node) -> permissions.getOrDefault(uuid, Set.of()).contains(node),
                limitResolver, ScreenPersistence.NONE, clock::get, Logger.getLogger("MineTV-test"),
                bound -> (shuffleCounter++) % bound);
        core.markReady();
    }

    private void deliver(UUID player, S2CPacket packet) {
        byte[] bytes = PacketCodec.encode(packet);
        FakeClient client = clients.get(player);
        if (client != null) {
            client.receive(bytes);
        }
    }

    /** @return the core */
    public MineTVCore core() {
        return core;
    }

    /** @return current server time */
    public long now() {
        return clock.get();
    }

    /** Advances the server clock. */
    public void advance(long ms) {
        clock.addAndGet(ms);
    }

    /** Runs one autoplay tick. */
    public void tick() {
        core.engine().tick(core.registry().all());
    }

    /** Sets a screen limit for a player. */
    public void limit(UUID player, int limit) {
        limits.put(player, limit);
    }

    /**
     * Joins a player at a position (without sending Hello).
     *
     * @param name  name
     * @param x     x
     * @param y     y
     * @param z     z
     * @param nodes granted permission nodes
     * @return client
     */
    public FakeClient join(String name, double x, double y, double z, String... nodes) {
        UUID uuid = UUID.nameUUIDFromBytes(name.getBytes());
        permissions.put(uuid, new HashSet<>(Set.of(nodes)));
        FakeClient client = new FakeClient(this, uuid, name);
        clients.put(uuid, client);
        core.sessions().open(uuid, name, now()).position(new Position(WORLD, x, y, z));
        return client;
    }

    /** Joins a default player with use/create and all sources, and completes the handshake. */
    public FakeClient joinModded(String name, double x, double y, double z) {
        FakeClient c = join(name, x, y, z, Nodes.USE, Nodes.CREATE, Nodes.MODE_BROADCAST,
                "minetv.source.youtube", "minetv.source.twitch", "minetv.source.hls", "minetv.source.direct");
        c.hello();
        return c;
    }

    /** Grants a node. */
    public void grant(FakeClient client, String node) {
        permissions.get(client.uuid()).add(node);
    }

    /** Revokes a node. */
    public void revoke(FakeClient client, String node) {
        permissions.get(client.uuid()).remove(node);
    }

    /** Moves a player and runs tracking. */
    public void move(FakeClient client, double x, double y, double z) {
        core.tracking().update(core.sessions().get(client.uuid()), new Position(WORLD, x, y, z));
    }

    /** Creates a 4×3 wall at z = 10 (x 0..3, y 64..66) facing south, owned by the client. */
    public Screen createWall(FakeClient owner) {
        return createScreen(owner, Cuboid.of(0, 64, 10, 3, 66, 10), Facing.SOUTH);
    }

    /** Creates a screen owned by the client. */
    public Screen createScreen(FakeClient owner, Cuboid box, Facing facing) {
        var result = core.screens().create(Actor.player(owner.uuid(), owner.name()), null, WORLD, box, facing, 0);
        if (!result.result().success()) {
            throw new IllegalStateException(result.result().reason());
        }
        return result.screen();
    }
}
