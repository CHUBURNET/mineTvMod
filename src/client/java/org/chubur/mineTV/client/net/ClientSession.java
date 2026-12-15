package org.chubur.mineTV.client.net;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.chubur.mineTV.MineTV;
import org.chubur.mineTV.client.state.ClientScreens;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.ProtocolException;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.packet.S2CPacket.*;
import org.chubur.mineTV.sync.ClockPingSchedule;
import org.chubur.mineTV.sync.ClockSync;
import org.jspecify.annotations.Nullable;

/**
 * MineTV state of one connection to a server: handshake, clock synchronisation and packet dispatch.
 * Created on join, discarded on disconnect. Methods are called on the client thread, except where noted.
 */
public final class ClientSession {
    public enum State {
        /** Server has not announced {@code minetv:main}: the mod stays dormant. */
        DORMANT,
        HELLO_SENT,
        ACTIVE,
        /** Protocol mismatch: MineTV is disabled for this session. */
        INCOMPATIBLE
    }

    private final Consumer<C2SPacket> sender;
    private final int capabilities;
    private final ClockSync clock = new ClockSync();
    private final ClientScreens screens = new ClientScreens();
    private final Set<Integer> loggedUnknownIds = ConcurrentHashMap.newKeySet();
    private volatile State state = State.DORMANT;
    private @Nullable ClockPingSchedule pingSchedule;
    private volatile @Nullable HelloAck helloAck;
    private volatile Consumer<ClientSetting> settingHandler = setting -> { };
    private volatile Consumer<OpenMenu> menuHandler = open -> { };
    private volatile @Nullable Selection selection;

    public ClientSession(Consumer<C2SPacket> sender, int capabilities) {
        this.sender = sender;
        this.capabilities = capabilities;
    }

    public State state() {
        return state;
    }

    public boolean isActive() {
        return state == State.ACTIVE;
    }

    public ClockSync clock() {
        return clock;
    }

    public ClientScreens screens() {
        return screens;
    }

    public @Nullable HelloAck helloAck() {
        return helloAck;
    }

    public int capabilities() {
        return capabilities;
    }

    /** @param handler applies {@code ClientSetting} packets (players, later the per-screen settings) */
    public void setSettingHandler(Consumer<ClientSetting> handler) {
        this.settingHandler = handler;
    }

    /** @param handler opens the screen menu on the server's {@code OpenMenu} reply */
    public void setMenuHandler(Consumer<OpenMenu> handler) {
        this.menuHandler = handler;
    }

    /** @return the wand selection the server reported last (MOD_PROMPT §6 outline), or null */
    public @Nullable Selection selection() {
        return selection;
    }

    /** Called once the server can receive {@code minetv:main} (on join, or when it registers the channel). */
    public void onChannelAvailable() {
        if (state != State.DORMANT) {
            return;
        }
        state = State.HELLO_SENT;
        sender.accept(new C2SPacket.Hello(Protocol.VERSION, MineTV.modVersion(), capabilities));
        // §7: pings start right after join; the server answers them regardless of the handshake.
        pingSchedule = new ClockPingSchedule(ClockSync.monotonicMs());
    }

    public void tick() {
        ClockPingSchedule schedule = pingSchedule;
        if (schedule != null && state != State.INCOMPATIBLE && schedule.poll(ClockSync.monotonicMs())) {
            sender.accept(new C2SPacket.ClockPing(System.nanoTime()));
        }
    }

    public void onPayload(byte[] data, long receivedNanos) {
        S2CPacket packet;
        try {
            packet = PacketCodec.decodeS2C(data);
        } catch (PacketCodec.UnknownPacketException e) {
            if (loggedUnknownIds.add(e.packetId())) {
                MineTV.LOG.debug("Ignoring unknown MineTV packet id {}", e.packetId());
            }
            return;
        } catch (ProtocolException e) {
            MineTV.LOG.warn("Malformed MineTV packet from server: {}", e.getMessage());
            return;
        }
        if (state == State.INCOMPATIBLE) {
            return;
        }
        try {
            dispatch(packet, receivedNanos);
        } catch (RuntimeException e) {
            MineTV.LOG.error("Error handling {}", packet.getClass().getSimpleName(), e);
        }
    }

    private void dispatch(S2CPacket packet, long receivedNanos) {
        if (packet instanceof ClockPong pong) {
            clock.onPong(pong.clientMonotonicNanos(), pong.serverTimeMs(), receivedNanos > 0 ? receivedNanos : System.nanoTime());
            return;
        }
        if (packet instanceof HelloAck ack) {
            onHelloAck(ack);
            return;
        }
        if (state != State.ACTIVE) {
            MineTV.LOG.debug("Dropping {} received before HelloAck", packet.getClass().getSimpleName());
            return;
        }
        switch (packet) {
            case ScreenFull full -> screens.onScreenFull(full.screen());
            case ScreenRemove remove -> screens.onScreenRemove(remove.screenId());
            case Playback update -> screens.onPlayback(update.screenId(), update.state());
            case QueueState batch -> screens.onQueueState(batch);
            case PermissionsUpdate perms -> screens.onPermissions(perms.screenId(), perms.permissions());
            case Denied denied -> showDenied(denied.reasonTranslationKey());
            case ClientSetting setting -> settingHandler.accept(setting);
            case OpenMenu open -> {
                screens.onPermissions(open.screenId(), open.permissions());
                menuHandler.accept(open);
            }
            case Selection sel -> selection = sel.pos1() == null && sel.pos2() == null ? null : sel;
            default -> MineTV.LOG.debug("Unexpected {} from the server", packet.getClass().getSimpleName());
        }
    }

    private void onHelloAck(HelloAck ack) {
        if (ack.protocolVersion() != Protocol.VERSION) {
            state = State.INCOMPATIBLE;
            MineTV.LOG.warn("Server speaks MineTV protocol v{}, this mod v{}: MineTV disabled for this session",
                    ack.protocolVersion(), Protocol.VERSION);
            Minecraft mc = Minecraft.getInstance();
            mc.gui.hud.getChat().addClientSystemMessage(Component.translatable("minetv.chat.incompatible_server",
                    ack.protocolVersion(), Protocol.VERSION));
            return;
        }
        helloAck = ack;
        state = State.ACTIVE;
        org.chubur.mineTV.media.resolve.ResolverService.setPlaylistLimit(ack.playlistImportLimit());
        MineTV.LOG.info("MineTV handshake complete (max {}x{}, radius {}, sources 0x{}, playlist limit {})",
                ack.maxWidth(), ack.maxHeight(), ack.maxRadius(), Integer.toHexString(ack.allowedSources()),
                ack.playlistImportLimit());
    }

    private void showDenied(String key) {
        Minecraft mc = Minecraft.getInstance();
        // Unknown keys fall back to the key itself, as §10.1 requires.
        Component reason = Component.translatableWithFallback(key, key);
        if (org.chubur.mineTV.client.gui.MineTvMenuScreen.isOpen()) {
            org.chubur.mineTV.client.gui.MineTvMenuScreen.toast(reason); // §10.1: a menu toast while the menu is open
        } else if (mc.player != null) {
            mc.player.sendOverlayMessage(reason);
        }
    }

    public void send(C2SPacket packet) {
        if (state == State.ACTIVE) {
            sender.accept(packet);
        }
    }

    public void close() {
        screens.clear();
        selection = null;
        state = State.DORMANT;
        pingSchedule = null;
    }
}
