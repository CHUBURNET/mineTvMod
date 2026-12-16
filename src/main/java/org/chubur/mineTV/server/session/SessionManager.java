package org.chubur.mineTV.server.session;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Online player sessions. Thread-safe ({@link ConcurrentHashMap}). */
public final class SessionManager {

    private final Map<UUID, PlayerSession> sessions = new ConcurrentHashMap<>();

    /** Returns the session of a player, creating it if needed (join, or a packet racing the join event). */
    public PlayerSession open(UUID uuid, String name, long nowMs) {
        return sessions.computeIfAbsent(uuid, id -> new PlayerSession(id, name, nowMs));
    }

    /** Removes the session of a leaving player. */
    public PlayerSession close(UUID uuid) {
        return sessions.remove(uuid);
    }

    /** @return session or {@code null} */
    public PlayerSession get(UUID uuid) {
        return sessions.get(uuid);
    }

    /** @return all sessions */
    public Collection<PlayerSession> all() {
        return sessions.values();
    }

    /** @return sessions of mod players that currently track the screen */
    public List<PlayerSession> trackers(UUID screenId) {
        List<PlayerSession> list = new ArrayList<>();
        for (PlayerSession s : sessions.values()) {
            if (s.isModded() && s.tracked().contains(screenId)) {
                list.add(s);
            }
        }
        return list;
    }

    /** @return sessions of mod players */
    public List<PlayerSession> modded() {
        List<PlayerSession> list = new ArrayList<>();
        for (PlayerSession s : sessions.values()) {
            if (s.isModded()) {
                list.add(s);
            }
        }
        return list;
    }
}
