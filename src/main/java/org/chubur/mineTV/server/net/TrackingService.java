package org.chubur.mineTV.server.net;

import java.util.Iterator;
import java.util.UUID;
import java.util.function.Supplier;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.PacketSender;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.screen.ScreenRegistry;
import org.chubur.mineTV.server.session.PlayerSession;
import org.chubur.mineTV.server.session.Position;

/**
 * Decides which screens each mod player knows about: screens in the same world within
 * {@code trackingRange} blocks of the nearest point of the screen (PLUGIN_PROMPT §11).
 * Thread-safe; called from each player's own entity-scheduler task.
 */
public final class TrackingService {

    private final ScreenRegistry registry;
    private final Broadcaster broadcaster;
    private final PacketSender sender;
    private final Supplier<ServerConfig> config;

    /**
     * @param registry    screens
     * @param broadcaster broadcaster
     * @param sender      packet sender
     * @param config      config supplier
     */
    public TrackingService(ScreenRegistry registry, Broadcaster broadcaster, PacketSender sender,
                           Supplier<ServerConfig> config) {
        this.registry = registry;
        this.broadcaster = broadcaster;
        this.sender = sender;
        this.config = config;
    }

    /** @return whether the screen is within tracking range of the position */
    public boolean inRange(Screen screen, Position pos) {
        if (pos == null || !screen.world().equals(pos.world())) {
            return false;
        }
        double range = config.get().trackingRange();
        return screen.bounds().distanceSquared(pos.x(), pos.y(), pos.z()) <= range * range;
    }

    /**
     * Updates the session's position and re-evaluates its tracked screens: sends
     * {@code ScreenFull} + {@code QueueState} for screens entering range and {@code ScreenRemove}
     * for screens leaving it (or deleted meanwhile).
     *
     * @param session  session
     * @param position current position (may be {@code null} to re-use the last known one)
     */
    public void update(PlayerSession session, Position position) {
        if (position != null) {
            session.position(position);
        }
        if (!session.isModded()) {
            return;
        }
        Position pos = session.position();
        for (Screen screen : registry.all()) {
            boolean in = inRange(screen, pos);
            if (in) {
                if (session.tracked().add(screen.id())) {
                    broadcaster.sendFull(session, screen);
                }
            } else if (session.tracked().remove(screen.id())) {
                sender.send(session.uuid(), new S2CPacket.ScreenRemove(screen.id()));
            }
        }
        for (Iterator<UUID> it = session.tracked().iterator(); it.hasNext(); ) {
            UUID id = it.next();
            if (registry.get(id) == null) {
                it.remove();
                sender.send(session.uuid(), new S2CPacket.ScreenRemove(id));
            }
        }
    }

    /**
     * Makes a new screen known to every mod player in range (after creation).
     *
     * @param screen   new screen
     * @param sessions all sessions
     */
    public void announce(Screen screen, Iterable<PlayerSession> sessions) {
        for (PlayerSession s : sessions) {
            if (s.isModded() && inRange(screen, s.position()) && s.tracked().add(screen.id())) {
                broadcaster.sendFull(s, screen);
            }
        }
    }
}
