package org.chubur.mineTV.server.net;

import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.OpResult;
import org.chubur.mineTV.server.core.PacketSender;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.server.permission.Nodes;
import org.chubur.mineTV.server.permission.PermissionService;
import org.chubur.mineTV.server.playback.PlaybackEngine;
import org.chubur.mineTV.protocol.Bits;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.ProtocolException;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.ControlAction;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.screen.ScreenRegistry;
import org.chubur.mineTV.server.screen.ScreenService;
import org.chubur.mineTV.server.session.ModState;
import org.chubur.mineTV.server.session.PlayerSession;
import org.chubur.mineTV.server.session.SessionManager;

/**
 * Handles every client-to-server packet. Re-checks permissions for every packet and never trusts
 * the client's bitmask (PROTOCOL.md §9). Thread-safe: it may be called from netty, region or
 * global threads.
 */
public final class PacketHandler {

    /** Callbacks into the platform layer for messages that are not packets. */
    public interface Listener {
        /** A compatible mod completed the handshake. */
        void onModded(PlayerSession session);

        /** A mod with another protocol version sent {@code Hello}. */
        void onOutdated(PlayerSession session, int clientVersion);
    }

    private final SessionManager sessions;
    private final ScreenRegistry registry;
    private final ScreenService screens;
    private final PlaybackEngine engine;
    private final PermissionService permissions;
    private final TrackingService tracking;
    private final PacketSender sender;
    private final Supplier<ServerConfig> config;
    private final LongSupplier clock;
    private final Logger logger;
    private final java.util.function.BooleanSupplier ready;
    private volatile Listener listener = new Listener() {
        @Override
        public void onModded(PlayerSession session) {
        }

        @Override
        public void onOutdated(PlayerSession session, int clientVersion) {
        }
    };

    /**
     * @param sessions    sessions
     * @param registry    screens
     * @param screens     screen service
     * @param engine      playback engine
     * @param permissions permission service
     * @param tracking    tracking service
     * @param sender      packet sender
     * @param config      config supplier
     * @param clock       server wall clock
     * @param logger      logger
     * @param ready       whether storage finished loading
     */
    public PacketHandler(SessionManager sessions, ScreenRegistry registry, ScreenService screens,
                         PlaybackEngine engine, PermissionService permissions, TrackingService tracking,
                         PacketSender sender, Supplier<ServerConfig> config, LongSupplier clock, Logger logger,
                         java.util.function.BooleanSupplier ready) {
        this.sessions = sessions;
        this.registry = registry;
        this.screens = screens;
        this.engine = engine;
        this.permissions = permissions;
        this.tracking = tracking;
        this.sender = sender;
        this.config = config;
        this.clock = clock;
        this.logger = logger;
        this.ready = ready;
    }

    /** Sets the platform listener. */
    public void listener(Listener value) {
        this.listener = value;
    }

    /**
     * Decodes and handles one payload of the {@code minetv:main} channel.
     *
     * @param player  sender UUID
     * @param name    sender name
     * @param payload raw bytes
     */
    public void handle(UUID player, String name, byte[] payload) {
        PlayerSession session = sessions.open(player, name, clock.getAsLong());
        C2SPacket packet;
        try {
            packet = PacketCodec.decodeC2S(payload);
        } catch (PacketCodec.UnknownPacketException e) {
            if (session.firstUnknownPacket()) {
                logger.fine("Ignoring unknown MineTV packet id " + e.packetId() + " from " + name);
            }
            return;
        } catch (ProtocolException e) {
            if (session.firstBadPacket()) {
                logger.warning("Malformed MineTV packet from " + name + ": " + e.getMessage());
            }
            return;
        }
        try {
            dispatch(session, packet);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Error handling " + packet.getClass().getSimpleName() + " from " + name, e);
        }
    }

    private void dispatch(PlayerSession session, C2SPacket packet) {
        switch (packet) {
            case C2SPacket.Hello hello -> onHello(session, hello);
            case C2SPacket.ClockPing ping ->
                    sender.sendNow(session.uuid(), new S2CPacket.ClockPong(ping.clientMonotonicNanos(),
                            clock.getAsLong()));
            default -> {
                if (!session.isModded()) {
                    return;
                }
                switch (packet) {
                    case C2SPacket.OpenMenuRequest req -> onOpenMenu(session, req);
                    case C2SPacket.Control control -> onControl(session, control);
                    case C2SPacket.QueueEdit edit -> onQueueEdit(session, edit);
                    case C2SPacket.Report report -> onReport(session, report);
                    default -> {
                    }
                }
            }
        }
    }

    /** Builds the {@code HelloAck} for a player. */
    public S2CPacket.HelloAck helloAck(PlayerSession session) {
        ServerConfig c = config.get();
        return new S2CPacket.HelloAck(Protocol.VERSION, c.maxWidth(), c.maxHeight(), c.maxRadius(),
                permissions.sourceMask(Broadcaster.actor(session)), c.playlistImportLimit());
    }

    private void onHello(PlayerSession session, C2SPacket.Hello hello) {
        session.hello(hello.modVersion(), hello.capabilities());
        if (hello.protocolVersion() != Protocol.VERSION) {
            session.modState(ModState.OUTDATED);
            listener.onOutdated(session, hello.protocolVersion());
            return;
        }
        session.modState(ModState.MODDED);
        session.tracked().clear();
        sender.send(session.uuid(), helloAck(session));
        tracking.update(session, null);
        listener.onModded(session);
    }

    private Screen screenFor(PlayerSession session, UUID screenId) {
        Screen screen = registry.get(screenId);
        if (screen == null) {
            sender.send(session.uuid(), new S2CPacket.Denied(screenId, ReasonKeys.UNKNOWN_SCREEN));
            return null;
        }
        if (!session.tracked().contains(screenId)) {
            sender.send(session.uuid(), new S2CPacket.Denied(screenId, ReasonKeys.TOO_FAR));
            return null;
        }
        return screen;
    }

    private void deny(PlayerSession session, UUID screenId, OpResult result) {
        if (!result.reason().isEmpty()) {
            sender.send(session.uuid(), new S2CPacket.Denied(screenId, result.reason()));
        }
    }

    private void onOpenMenu(PlayerSession session, C2SPacket.OpenMenuRequest req) {
        if (!session.otherLimiter().tryAcquire(config.get().otherPerSecond(), System.nanoTime())) {
            sender.send(session.uuid(), new S2CPacket.Denied(req.screenId(), ReasonKeys.RATE_LIMITED));
            return;
        }
        Screen screen = screenFor(session, req.screenId());
        if (screen == null) {
            return;
        }
        Actor actor = Broadcaster.actor(session);
        int mask = permissions.mask(screen, actor);
        if (mask == 0 && !permissions.has(actor, Nodes.USE)) {
            sender.send(session.uuid(), new S2CPacket.Denied(screen.id(), ReasonKeys.NO_PERMISSION));
            return;
        }
        sender.send(session.uuid(), new S2CPacket.OpenMenu(screen.id(), mask));
    }

    private void onControl(PlayerSession session, C2SPacket.Control c) {
        if (!session.controlLimiter().tryAcquire(config.get().controlPerSecond(), System.nanoTime())) {
            sender.send(session.uuid(), new S2CPacket.Denied(c.screenId(), ReasonKeys.RATE_LIMITED));
            return;
        }
        Screen s = screenFor(session, c.screenId());
        if (s == null) {
            return;
        }
        if (!ready.getAsBoolean()) {
            deny(session, s.id(), OpResult.fail(ReasonKeys.NOT_READY));
            return;
        }
        Actor a = Broadcaster.actor(session);
        boolean timeline = c.action() == ControlAction.PLAY || c.action() == ControlAction.PAUSE
                || c.action() == ControlAction.SEEK || c.action() == ControlAction.SET_SPEED;
        if (timeline && s.mode() == PlaybackMode.LOCAL) {
            // LOCAL: position, pause, seek and speed are client-side; the server ignores them.
            return;
        }
        OpResult result = switch (c.action()) {
            case PLAY -> engine.play(a, s);
            case PAUSE -> engine.pause(a, s);
            case SEEK -> engine.seek(a, s, c.longArg(), false);
            case NEXT -> engine.next(a, s);
            case PREV -> engine.prev(a, s);
            case JUMP_TO -> engine.jump(a, s, (int) c.longArg());
            case SET_SPEED -> engine.setSpeed(a, s, c.floatArg());
            case SET_MODE -> engine.setMode(a, s, c.mode(), c.positionMs());
            case SET_ROTATION -> screens.setRotation(a, s, c.rotation());
            case SET_LOOP -> screens.setLoop(a, s, c.loop());
            case SET_SHUFFLE -> screens.setShuffle(a, s, c.boolArg());
            case SET_AUDIO_MODE -> screens.setAudioMode(a, s, c.audioMode());
            case SET_RADIUS -> screens.setRadius(a, s, c.floatArg());
            case SET_LOCKED -> screens.setLocked(a, s, c.boolArg());
            case FLIP -> screens.flip(a, s);
            case SET_NAME -> screens.rename(a, s, c.textArg());
            case SET_FIT -> screens.setFit(a, s, c.fit());
            case SET_AUTOPLAY -> screens.setAutoplay(a, s, c.boolArg());
        };
        deny(session, s.id(), result);
    }

    private void onQueueEdit(PlayerSession session, C2SPacket.QueueEdit e) {
        if (!session.queueLimiter().tryAcquire(config.get().queueEditPerSecond(), System.nanoTime())) {
            sender.send(session.uuid(), new S2CPacket.Denied(e.screenId(), ReasonKeys.RATE_LIMITED));
            return;
        }
        Screen s = screenFor(session, e.screenId());
        if (s == null) {
            return;
        }
        if (!ready.getAsBoolean()) {
            deny(session, s.id(), OpResult.fail(ReasonKeys.NOT_READY));
            return;
        }
        Actor a = Broadcaster.actor(session);
        OpResult result = switch (e.op()) {
            case ADD, REPLACE_ALL -> engine.add(a, s, e.index(), e.items().stream()
                    .map(i -> new PlaybackEngine.NewItem(i.url(), i.sourceType(), i.title(), i.durationMs()))
                    .toList(), e.op() == org.chubur.mineTV.protocol.type.QueueOp.REPLACE_ALL);
            case REMOVE -> engine.remove(a, s, e.itemId());
            case MOVE -> engine.move(a, s, e.itemId(), e.index());
            case CLEAR -> engine.clear(a, s);
        };
        deny(session, s.id(), result);
    }

    private void onReport(PlayerSession session, C2SPacket.Report r) {
        if (!session.otherLimiter().tryAcquire(config.get().otherPerSecond(), System.nanoTime())) {
            return;
        }
        Screen s = registry.get(r.screenId());
        if (s == null || !session.tracked().contains(s.id())) {
            return;
        }
        switch (r.event()) {
            case ENDED -> engine.reportEnded(session.uuid(), s, r.itemId());
            case ERROR -> engine.reportError(session.uuid(), session.name(), s, r.itemId(), r.text());
            case METADATA -> engine.reportMetadata(s, r.itemId(), r.text(), r.durationMs(), r.sourceType());
        }
    }

    /** @return whether a bitmask allows an action (exposed for commands) */
    public static boolean allows(int mask, int bit) {
        return Bits.has(mask, bit);
    }
}
