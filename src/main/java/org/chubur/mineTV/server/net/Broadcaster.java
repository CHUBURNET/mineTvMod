package org.chubur.mineTV.server.net;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.PacketSender;
import org.chubur.mineTV.server.permission.PermissionService;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.session.PlayerSession;
import org.chubur.mineTV.server.session.SessionManager;

/**
 * Sends screen state to the mod players that track a screen. Thread-safe; must be called without
 * holding a screen lock (it takes the lock briefly to snapshot).
 */
public final class Broadcaster {

    /** Byte budget of one {@code QueueState} batch, well below the 1 000 000 byte S2C limit. */
    static final int QUEUE_BATCH_BYTES = 900_000;

    private final SessionManager sessions;
    private final PacketSender sender;
    private final PermissionService permissions;

    /**
     * @param sessions    sessions
     * @param sender      packet sender
     * @param permissions permission service
     */
    public Broadcaster(SessionManager sessions, PacketSender sender, PermissionService permissions) {
        this.sessions = sessions;
        this.sender = sender;
        this.permissions = permissions;
    }

    /** @return the actor of a session */
    public static Actor actor(PlayerSession session) {
        return Actor.player(session.uuid(), session.name());
    }

    /** Sends {@code ScreenFull} + {@code QueueState} to one player. */
    public void sendFull(PlayerSession session, Screen screen) {
        sender.send(session.uuid(), new S2CPacket.ScreenFull(screen.toData(permissions.mask(screen, actor(session)))));
        sendQueue(session.uuid(), screen);
    }

    /** Sends {@code ScreenFull} to every tracker (non-playback field changed). */
    public void full(Screen screen) {
        for (PlayerSession s : sessions.trackers(screen.id())) {
            sender.send(s.uuid(), new S2CPacket.ScreenFull(screen.toData(permissions.mask(screen, actor(s)))));
        }
    }

    /** Sends {@code Playback} to every tracker. */
    public void playback(Screen screen) {
        S2CPacket packet = new S2CPacket.Playback(screen.id(), screen.playback());
        for (PlayerSession s : sessions.trackers(screen.id())) {
            sender.send(s.uuid(), packet);
        }
    }

    /** Sends the queue to every tracker. */
    public void queue(Screen screen) {
        List<S2CPacket.QueueState> batches = queueBatches(screen);
        for (PlayerSession s : sessions.trackers(screen.id())) {
            for (S2CPacket.QueueState batch : batches) {
                sender.send(s.uuid(), batch);
            }
        }
    }

    /** Sends {@code PermissionsUpdate} to every tracker. */
    public void permissions(Screen screen) {
        for (PlayerSession s : sessions.trackers(screen.id())) {
            sender.send(s.uuid(), new S2CPacket.PermissionsUpdate(screen.id(), permissions.mask(screen, actor(s))));
        }
    }

    /** Sends {@code PermissionsUpdate} for every tracked screen of one player (their permissions changed). */
    public void permissionsOf(PlayerSession session, java.util.function.Function<UUID, Screen> lookup) {
        for (UUID id : session.tracked()) {
            Screen screen = lookup.apply(id);
            if (screen != null) {
                sender.send(session.uuid(),
                        new S2CPacket.PermissionsUpdate(id, permissions.mask(screen, actor(session))));
            }
        }
    }

    /** Sends {@code ScreenRemove} to every tracker and forgets the screen. */
    public void remove(UUID screenId) {
        for (PlayerSession s : sessions.all()) {
            if (s.tracked().remove(screenId) && s.isModded()) {
                sender.send(s.uuid(), new S2CPacket.ScreenRemove(screenId));
            }
        }
    }

    private void sendQueue(UUID player, Screen screen) {
        for (S2CPacket.QueueState batch : queueBatches(screen)) {
            sender.send(player, batch);
        }
    }

    /**
     * Splits the queue into {@code QueueState} packets that stay under the S2C size limit.
     *
     * @param screen screen
     * @return at least one batch (an empty queue is one batch with no items)
     */
    public static List<S2CPacket.QueueState> queueBatches(Screen screen) {
        List<QueueItem> items;
        long revision;
        synchronized (screen) {
            items = screen.queue();
            revision = screen.queueRevision();
        }
        List<S2CPacket.QueueState> batches = new ArrayList<>();
        int total = items.size();
        int start = 0;
        int bytes = 0;
        for (int i = 0; i < total; i++) {
            int size = encodedSize(items.get(i));
            if (i > start && bytes + size > QUEUE_BATCH_BYTES) {
                batches.add(new S2CPacket.QueueState(screen.id(), revision, total, start, items.subList(start, i)));
                start = i;
                bytes = 0;
            }
            bytes += size;
        }
        batches.add(new S2CPacket.QueueState(screen.id(), revision, total, start, items.subList(start, total)));
        return batches;
    }

    static int encodedSize(QueueItem item) {
        int url = item.url().getBytes(StandardCharsets.UTF_8).length;
        int title = item.title().getBytes(StandardCharsets.UTF_8).length;
        // uuid + (varint + url) + enum + (varint + title) + long + uuid
        return 16 + 3 + url + 1 + 2 + title + 8 + 16;
    }
}
