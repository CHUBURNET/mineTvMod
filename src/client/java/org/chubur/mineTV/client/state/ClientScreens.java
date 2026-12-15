package org.chubur.mineTV.client.state;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.packet.S2CPacket.QueueState;
import org.jspecify.annotations.Nullable;

/** All screens the server told us about in this session. Client thread only. */
public final class ClientScreens {
    /** Change notifications for later milestones (players, renderer, menu). */
    public interface Listener {
        default void onScreenUpdated(ClientScreen screen) {
        }

        default void onScreenRemoved(UUID screenId) {
        }

        default void onPlayback(ClientScreen screen) {
        }

        default void onQueue(ClientScreen screen) {
        }
    }

    private final Map<UUID, ClientScreen> screens = new LinkedHashMap<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public @Nullable ClientScreen get(UUID id) {
        return screens.get(id);
    }

    public Collection<ClientScreen> all() {
        return Collections.unmodifiableCollection(screens.values());
    }

    public void onScreenFull(ScreenData data) {
        ClientScreen screen = screens.get(data.screenId());
        if (screen == null) {
            screen = new ClientScreen(data);
            screens.put(data.screenId(), screen);
        } else {
            screen.setData(data);
        }
        for (Listener l : listeners) {
            l.onScreenUpdated(screen);
        }
    }

    public void onScreenRemove(UUID id) {
        if (screens.remove(id) != null) {
            for (Listener l : listeners) {
                l.onScreenRemoved(id);
            }
        }
    }

    public void onPlayback(UUID id, PlaybackState state) {
        ClientScreen screen = screens.get(id);
        if (screen != null && screen.applyPlayback(state)) {
            for (Listener l : listeners) {
                l.onPlayback(screen);
            }
        }
    }

    public void onQueueState(QueueState batch) {
        ClientScreen screen = screens.get(batch.screenId());
        if (screen != null && screen.queueAssembler().accept(batch).isPresent()) {
            for (Listener l : listeners) {
                l.onQueue(screen);
            }
        }
    }

    public void onPermissions(UUID id, int permissions) {
        ClientScreen screen = screens.get(id);
        if (screen != null) {
            screen.setPermissions(permissions);
            for (Listener l : listeners) {
                l.onScreenUpdated(screen);
            }
        }
    }

    public void clear() {
        for (UUID id : screens.keySet().toArray(UUID[]::new)) {
            onScreenRemove(id);
        }
    }
}
