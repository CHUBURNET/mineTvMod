package org.chubur.mineTV.platform.fabric.server;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.LevelResource;
import org.chubur.mineTV.platform.fabric.MineTvPayload;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.server.command.ConfirmationManager;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.config.ServerConfigLoader;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.MineTVCore;
import org.chubur.mineTV.server.core.ScreenPersistence;
import org.chubur.mineTV.server.net.PacketHandler;
import org.chubur.mineTV.server.permission.Nodes;
import org.chubur.mineTV.server.playback.PlaybackEngine;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.selection.SelectionManager;
import org.chubur.mineTV.server.session.ModState;
import org.chubur.mineTV.server.session.PlayerSession;
import org.chubur.mineTV.server.session.Position;
import org.chubur.mineTV.server.storage.JsonScreenStorage;
import org.chubur.mineTV.server.storage.ScreenJson;

/**
 * Everything MineTV keeps for one running server (dedicated or integrated): the platform-independent
 * {@link MineTVCore} wired to Fabric, plus the glue state the plugin kept in its main class, listeners and
 * per-player tasks. Created on {@code SERVER_STARTING}, closed on {@code SERVER_STOPPING}. All methods run
 * on the server thread unless stated otherwise.
 */
public final class ServerRuntime {

    /** Ticks between tracking updates (1 s), as the plugin's {@code PlayerTicker}. */
    public static final int TRACKING_PERIOD = 20;
    /** Ticks between playback-engine ticks (250 ms, as the plugin's {@code AutoplayService}). */
    public static final int ENGINE_PERIOD = 5;
    /** Movement within one tick beyond which a teleport is assumed and tracking is refreshed at once. */
    private static final double TELEPORT_DISTANCE_SQ = 8 * 8;

    /** Per-player glue state (the plugin's per-player entity-scheduler task). */
    private static final class Ticker {
        int counter;
        long detectAtTick;
        String lastWorld;
        double lastX;
        double lastY;
        double lastZ;
        boolean refreshNextTick;
        long permissionFingerprint = Long.MIN_VALUE;
    }

    private final MinecraftServer server;
    private final Logger logger;
    private final FabricNetwork network;
    private final FabricPermissions permissions;
    private final JsonScreenStorage storage;
    private final MineTVCore core;
    private final SelectionManager selections = new SelectionManager();
    private final ConfirmationManager confirmations;
    private final WandService wand;
    private final Map<UUID, Ticker> tickers = new HashMap<>();
    private volatile Localization messages;
    private long tick;

    /** @param server the starting server */
    public ServerRuntime(MinecraftServer server) {
        this.server = server;
        this.logger = JulBridge.logger("MineTV");
        ServerConfig config = loadConfig();
        this.messages = Localization.load(langDir(), config.language(), logger);
        this.network = new FabricNetwork(server, logger);
        MineTVCore[] holder = new MineTVCore[1];
        this.permissions = new FabricPermissions(server, () -> holder[0].config());
        Path file = server.getWorldPath(LevelResource.ROOT).resolve("minetv").resolve("screens.json").normalize();
        this.storage = new JsonScreenStorage(file, System::currentTimeMillis, logger);
        this.core = new MineTVCore(config, network, permissions, permissions, storage, System::currentTimeMillis,
                logger, bound -> ThreadLocalRandom.current().nextInt(bound));
        holder[0] = core;
        storage.attach(core.registry());
        this.confirmations = new ConfirmationManager(core::now);
        this.wand = new WandService(core::config, () -> messages);
        core.engine().onError((screen, item, message, viewers, skipping) ->
                server.execute(() -> notifyError(item, message, viewers, skipping)));
        core.packets().listener(new PacketHandler.Listener() {
            @Override
            public void onModded(PlayerSession session) {
                if (core.config().debug()) {
                    logger.info(session.name() + " uses MineTV mod " + session.modVersion());
                }
            }

            @Override
            public void onOutdated(PlayerSession session, int clientVersion) {
                outdated(session, clientVersion);
            }
        });
    }

    // ================================================================== lifecycle

    /** Loads stored screens off-thread, then restores them on the server thread. */
    public void start() {
        CompletableFuture.supplyAsync(() -> {
            try {
                return storage.loadAll();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }, storage.executor()).whenComplete((stored, error) -> server.execute(() -> restore(stored, error)));
    }

    private void restore(List<ScreenJson.Stored> stored, Throwable error) {
        if (error != null) {
            // Unlike the plugin (which disables itself), keep running without screens but never overwrite
            // the unreadable file: the core stays "not ready", so nothing can be created or saved.
            logger.log(Level.SEVERE, "Cannot read " + storage.file() + " - MineTV screens are unavailable until "
                    + "the file is fixed and the server restarted", error);
            return;
        }
        for (ScreenJson.Stored s : stored) {
            Screen screen = Screen.restore(s.snapshot());
            core.registry().add(screen);
            core.engine().resumeAfterRestart(screen, s.savedAt());
            storage.changed(screen, ScreenPersistence.PLAYBACK);
        }
        core.markReady();
        logger.info("Loaded " + stored.size() + " screen(s) from " + storage.file());
    }

    /** Final synchronous save (server stopping). */
    public void stop() {
        if (core.isReady()) {
            storage.shutdown();
        } else {
            storage.executor().shutdownNow();
        }
    }

    /** Reloads config and language; pushes new limits to mod players (plugin {@code reload()}). */
    public void reload() {
        ServerConfig config = loadConfig();
        core.config(config);
        messages = Localization.load(langDir(), config.language(), logger);
        for (PlayerSession session : core.sessions().modded()) {
            core.sender().send(session.uuid(), core.packets().helloAck(session));
        }
    }

    private static Path configDir() {
        return FabricLoader.getInstance().getConfigDir();
    }

    private static Path langDir() {
        return configDir().resolve("minetv").resolve("lang");
    }

    private ServerConfig loadConfig() {
        Path file = configDir().resolve(ServerConfigLoader.FILE_NAME);
        try {
            if (!Files.exists(file)) {
                Files.createDirectories(file.getParent());
                try (InputStream in = ServerRuntime.class.getResourceAsStream(
                        "/minetv-server/" + ServerConfigLoader.FILE_NAME)) {
                    if (in != null) {
                        Files.copy(in, file);
                    }
                }
            }
            JsonObject root;
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                root = ServerConfigLoader.parse(reader);
            }
            Consumer<String> warn = logger::warning;
            return ServerConfigLoader.load(root, ServerRuntime::isBlock, ServerRuntime::isItem, warn);
        } catch (IOException | RuntimeException e) {
            logger.log(Level.SEVERE, "Cannot read " + file + ", using the default configuration", e);
            return ServerConfig.defaults();
        }
    }

    private static boolean isBlock(String id) {
        Identifier key = Identifier.tryParse(id);
        return key != null && BuiltInRegistries.BLOCK.containsKey(key);
    }

    private static boolean isItem(String id) {
        Identifier key = Identifier.tryParse(id);
        return key != null && BuiltInRegistries.ITEM.containsKey(key)
                && BuiltInRegistries.ITEM.getValue(key) != Items.AIR;
    }

    // ================================================================== players

    /** Opens the session and schedules mod detection (plugin {@code ConnectionListener.handleJoin}). */
    public void join(ServerPlayer player) {
        PlayerSession session = core.sessions().open(player.getUUID(), name(player), core.now());
        session.position(position(player));
        core.screens().refreshOwnerName(player.getUUID(), name(player));
        Ticker t = new Ticker();
        t.detectAtTick = tick + core.config().modDetectionTimeoutSeconds() * 20L;
        t.lastWorld = worldKey(player.level());
        t.lastX = player.getX();
        t.lastY = player.getY();
        t.lastZ = player.getZ();
        tickers.put(player.getUUID(), t);
    }

    /** Cleans up (plugin {@code onQuit}). */
    public void leave(UUID player) {
        tickers.remove(player);
        core.sessions().close(player);
        selections.clear(player);
        confirmations.clear(player);
    }

    /**
     * Forgets a player's wand selection and removes its outline from their mod.
     *
     * @param player the player
     * @return whether there was anything selected
     */
    public boolean clearSelection(ServerPlayer player) {
        org.chubur.mineTV.server.selection.Selection previous = selections.get(player.getUUID());
        boolean had = previous.pos1() != null || previous.pos2() != null;
        selections.clear(player.getUUID());
        PlayerSession session = core.sessions().get(player.getUUID());
        if (session != null && session.isModded()) {
            core.sender().send(player.getUUID(), new org.chubur.mineTV.protocol.packet.S2CPacket.Selection(
                    worldKey(player.level()), null, null, false,
                    org.chubur.mineTV.server.core.ReasonKeys.SEL_INCOMPLETE));
        }
        return had;
    }

    /** Re-evaluates tracking one tick later (respawn; the plugin waits one tick for teleports too). */
    public void refreshLater(ServerPlayer player) {
        Ticker t = tickers.get(player.getUUID());
        if (t != null) {
            t.refreshNextTick = true;
        }
    }

    /** Handles a payload (server thread). */
    public void receive(ServerPlayer player, MineTvPayload payload) {
        network.receive(core, player, payload);
    }

    private void detect(ServerPlayer player, PlayerSession session) {
        if (session.modState() != ModState.UNKNOWN) {
            return;
        }
        session.modState(ModState.VANILLA);
        ServerConfig.NonModded nm = core.config().nonModded();
        if (!nm.joinMessageEnabled()) {
            return;
        }
        Messages m = messages.of(player);
        player.sendSystemMessage(m.get("join.no-mod", Messages.component("download_link", downloadLink(m, nm))));
    }

    private static Component downloadLink(Messages m, ServerConfig.NonModded nm) {
        return nm.showDownloadLink() && !nm.downloadUrl().isBlank()
                ? m.get("join.download-link", Messages.text("url", nm.downloadUrl())) : Component.empty();
    }

    /** Shows the "outdated mod" message (called by the packet handler). */
    private void outdated(PlayerSession session, int clientVersion) {
        ServerPlayer player = server.getPlayerList().getPlayer(session.uuid());
        if (player == null) {
            return;
        }
        Messages m = messages.of(player);
        tell(player, m.get("join.outdated", Messages.text("client", clientVersion),
                Messages.text("server", Protocol.VERSION),
                Messages.component("download_link", downloadLink(m, core.config().nonModded()))));
    }

    // ================================================================== tick

    /** Called at the end of every server tick. */
    public void tick() {
        tick++;
        if (core.isReady() && tick % ENGINE_PERIOD == 0) {
            try {
                core.engine().tick(core.registry().all());
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, "Autoplay tick failed", e);
            }
        }
        ServerConfig config = core.config();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            Ticker t = tickers.get(player.getUUID());
            PlayerSession session = core.sessions().get(player.getUUID());
            if (t == null || session == null) {
                continue;
            }
            tickPlayer(player, t, session, config);
        }
        if (tick % 20 == 0) {
            storage.requestFlush();
        }
    }

    private void tickPlayer(ServerPlayer player, Ticker t, PlayerSession session, ServerConfig config) {
        t.counter++;
        String world = worldKey(player.level());
        double dx = player.getX() - t.lastX;
        double dy = player.getY() - t.lastY;
        double dz = player.getZ() - t.lastZ;
        boolean jumped = !world.equals(t.lastWorld) || dx * dx + dy * dy + dz * dz > TELEPORT_DISTANCE_SQ;
        t.lastWorld = world;
        t.lastX = player.getX();
        t.lastY = player.getY();
        t.lastZ = player.getZ();
        if (jumped || t.refreshNextTick || t.counter % TRACKING_PERIOD == 0) {
            t.refreshNextTick = false;
            core.tracking().update(session, position(player));
        }
        if (tick >= t.detectAtTick && session.modState() == ModState.UNKNOWN) {
            detect(player, session);
        }
        ModState state = session.modState();
        if (config.nonModded().particlesEnabled() && (state == ModState.VANILLA || state == ModState.OUTDATED)
                && t.counter % config.nonModded().particleIntervalTicks() == 0) {
            ParticleOutline.draw(player, core.registry(), config);
        }
        if (t.counter % TRACKING_PERIOD == 0) {
            checkPermissions(player, t, session);
        }
    }

    /**
     * Replaces the plugin's LuckPerms recalculation events: once a second the relevant permission values are
     * compared with the previous ones; on a change the HelloAck, the per-screen bitmasks and the command tree
     * are sent again. Only cheap boolean nodes are read here; the screen limit (a probe over
     * {@code minetv.limit.<n>}) is deliberately not part of it and is computed only by {@code /mtv create}.
     */
    private void checkPermissions(ServerPlayer player, Ticker t, PlayerSession session) {
        long fp = permissions.isOp(player) ? 1 : 0;
        String[] nodes = {Nodes.USE, Nodes.CREATE, Nodes.ADMIN, Nodes.RELOAD, Nodes.BYPASS_LOCK,
                Nodes.MODE_BROADCAST, Nodes.LIMIT_UNLIMITED};
        for (int i = 0; i < nodes.length; i++) {
            if (permissions.has(player, nodes[i])) {
                fp |= 2L << i;
            }
        }
        fp |= (long) core.permissions().sourceMask(actor(player)) << 16;
        if (t.permissionFingerprint == Long.MIN_VALUE) {
            t.permissionFingerprint = fp;
            return;
        }
        if (fp == t.permissionFingerprint) {
            return;
        }
        t.permissionFingerprint = fp;
        server.getCommands().sendCommands(player);
        if (session.isModded()) {
            core.sender().send(player.getUUID(), core.packets().helloAck(session));
            core.broadcaster().permissionsOf(session, core.registry()::get);
        }
    }

    // ================================================================== helpers

    /** Sends a chat message to a player. */
    public void tell(ServerPlayer player, Component message) {
        player.sendSystemMessage(message);
    }

    /**
     * Tells the players around a screen why its video was skipped or stopped (the error a viewer's mod
     * reported, translated for each of them).
     */
    private void notifyError(QueueItem item, String message, List<UUID> viewers, boolean skipping) {
        String title = item.title().isEmpty() ? item.url() : item.title();
        String shown = title.length() > 64 ? title.substring(0, 61) + "..." : title;
        String key = PlaybackEngine.reportedKey(message);
        for (UUID uuid : viewers) {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player == null) {
                continue;
            }
            Messages m = messages.of(player);
            tell(player, m.get(skipping ? "playback.skipped" : "playback.stopped", Messages.text("title", shown),
                    Messages.component("reason", m.playbackError(key))));
        }
    }

    /** Tells the owner (if online) that someone else deleted their screen. */
    public void notifyOwner(Screen screen, Actor by) {
        ServerPlayer owner = server.getPlayerList().getPlayer(screen.owner());
        if (owner != null) {
            tell(owner, messages.of(owner).get("protect.deleted-by", Messages.text("name", screen.name()),
                    Messages.text("player", by.name())));
        }
    }

    /**
     * Looks a player up by name: online players first, then the server's name cache. A cache miss may ask
     * the profile service, so the lookup runs off the server thread and completes on it.
     *
     * @param name     player name
     * @param callback receives the player, or empty if unknown (server thread)
     */
    public void lookupPlayer(String name, Consumer<Optional<NameAndId>> callback) {
        ServerPlayer online = server.getPlayerList().getPlayerByName(name);
        if (online != null) {
            callback.accept(Optional.of(online.nameAndId()));
            return;
        }
        CompletableFuture.supplyAsync(() -> server.services().nameToIdCache().get(name))
                .exceptionally(e -> Optional.empty())
                .thenAccept(result -> server.execute(() -> callback.accept(result)));
    }

    /** @return the dimension key of a level, e.g. {@code minecraft:overworld} */
    public static String worldKey(net.minecraft.world.level.Level level) {
        return level.dimension().identifier().toString();
    }

    /** @return the level of a dimension key, or {@code null} */
    public ServerLevel level(String key) {
        for (ServerLevel level : server.getAllLevels()) {
            if (worldKey(level).equals(key)) {
                return level;
            }
        }
        return null;
    }

    /** @return the session position of a player */
    public static Position position(ServerPlayer player) {
        return new Position(worldKey(player.level()), player.getX(), player.getY(), player.getZ());
    }

    /** @return the player's name */
    public static String name(ServerPlayer player) {
        return player.getGameProfile().name();
    }

    /** @return actor of a player */
    public static Actor actor(ServerPlayer player) {
        return Actor.player(player.getUUID(), name(player));
    }

    /** @return server */
    public MinecraftServer server() {
        return server;
    }

    /** @return core */
    public MineTVCore core() {
        return core;
    }

    /** @return the server messages of every language */
    public Localization messages() {
        return messages;
    }

    /** @return logger */
    public Logger logger() {
        return logger;
    }

    /** @return permissions */
    public FabricPermissions permissions() {
        return permissions;
    }

    /** @return selections */
    public SelectionManager selections() {
        return selections;
    }

    /** @return confirmations */
    public ConfirmationManager confirmations() {
        return confirmations;
    }

    /** @return wand */
    public WandService wand() {
        return wand;
    }
}
