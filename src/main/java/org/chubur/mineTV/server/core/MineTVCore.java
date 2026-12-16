package org.chubur.mineTV.server.core;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.logging.Logger;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.net.Broadcaster;
import org.chubur.mineTV.server.net.PacketHandler;
import org.chubur.mineTV.server.net.TrackingService;
import org.chubur.mineTV.server.permission.PermissionService;
import org.chubur.mineTV.server.playback.PlaybackEngine;
import org.chubur.mineTV.server.screen.ScreenRegistry;
import org.chubur.mineTV.server.screen.ScreenService;
import org.chubur.mineTV.server.session.SessionManager;

/**
 * Platform-independent service container. The plugin builds it with Paper-backed implementations of
 * {@link PacketSender}, {@link PermissionChecker}, {@link LimitResolver} and {@link ScreenPersistence};
 * the fake-client tests build it with recording fakes.
 */
public final class MineTVCore {

    private final AtomicReference<ServerConfig> config;
    private final LongSupplier clock;
    private final Logger logger;
    private final ScreenRegistry registry = new ScreenRegistry();
    private final SessionManager sessions = new SessionManager();
    private final PermissionService permissions;
    private final Broadcaster broadcaster;
    private final TrackingService tracking;
    private final ScreenService screens;
    private final PlaybackEngine engine;
    private final PacketHandler packets;
    private final PacketSender sender;
    private volatile boolean ready;

    /**
     * @param initialConfig config
     * @param sender        packet sender
     * @param checker       permission lookup
     * @param limits        screen limits
     * @param persistence   persistence hook
     * @param clock         server wall clock in ms
     * @param logger        logger
     * @param random        randomness for shuffle
     */
    public MineTVCore(ServerConfig initialConfig, PacketSender sender, PermissionChecker checker, LimitResolver limits,
                      ScreenPersistence persistence, LongSupplier clock, Logger logger,
                      PlaybackEngine.RandomSource random) {
        this.config = new AtomicReference<>(Objects.requireNonNull(initialConfig));
        this.clock = clock;
        this.logger = logger;
        this.sender = sender;
        this.permissions = new PermissionService(checker);
        this.broadcaster = new Broadcaster(sessions, sender, permissions);
        this.tracking = new TrackingService(registry, broadcaster, sender, this::config);
        this.screens = new ScreenService(registry, permissions, broadcaster, tracking, sessions, persistence,
                this::config, limits);
        this.engine = new PlaybackEngine(this::config, permissions, broadcaster, sessions, persistence, clock, logger,
                random);
        this.packets = new PacketHandler(sessions, registry, screens, engine, permissions, tracking, sender,
                this::config, clock, logger, this::isReady);
    }

    /** @return current config */
    public ServerConfig config() {
        return config.get();
    }

    /** Replaces the config (reload). */
    public void config(ServerConfig value) {
        config.set(Objects.requireNonNull(value));
    }

    /** @return server wall clock */
    public long now() {
        return clock.getAsLong();
    }

    /** @return logger */
    public Logger logger() {
        return logger;
    }

    /** @return screens */
    public ScreenRegistry registry() {
        return registry;
    }

    /** @return sessions */
    public SessionManager sessions() {
        return sessions;
    }

    /** @return permission service */
    public PermissionService permissions() {
        return permissions;
    }

    /** @return broadcaster */
    public Broadcaster broadcaster() {
        return broadcaster;
    }

    /** @return tracking */
    public TrackingService tracking() {
        return tracking;
    }

    /** @return screen service */
    public ScreenService screens() {
        return screens;
    }

    /** @return playback engine */
    public PlaybackEngine engine() {
        return engine;
    }

    /** @return C2S packet handler */
    public PacketHandler packets() {
        return packets;
    }

    /** @return packet sender */
    public PacketSender sender() {
        return sender;
    }

    /** @return whether stored screens finished loading */
    public boolean isReady() {
        return ready;
    }

    /** Marks storage as loaded. */
    public void markReady() {
        this.ready = true;
    }
}
