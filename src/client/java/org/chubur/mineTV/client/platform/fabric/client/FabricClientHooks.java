package org.chubur.mineTV.platform.fabric.client;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;
import java.util.UUID;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.chubur.mineTV.client.config.MineTvSettings;
import org.chubur.mineTV.config.ClientConfig;
import org.chubur.mineTV.render.ViewCone;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.chubur.mineTV.client.gui.MineTvMenuScreen;
import org.chubur.mineTV.client.gui.MineTvOptionsScreen;
import org.chubur.mineTV.client.render.SelectionOutline;
import org.chubur.mineTV.client.state.ClientScreen;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.jspecify.annotations.Nullable;
import org.chubur.mineTV.client.audio.OpenAlAudioOutput;
import org.chubur.mineTV.client.debug.AutoTest;
import org.chubur.mineTV.client.debug.DebugOverlay;
import org.chubur.mineTV.client.debug.SyncTestClient;
import org.chubur.mineTV.client.ffmpeg.NativeFfmpeg;
import org.chubur.mineTV.client.player.PlaybackTarget;
import org.chubur.mineTV.client.player.ScreenPlayers;
import org.chubur.mineTV.client.player.ScreenActivity;
import org.chubur.mineTV.client.player.ScreenTargets;
import org.chubur.mineTV.client.MineTVClient;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.platform.fabric.MineTvPayload;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket.HelloAck;

/** Fabric client wiring: connection lifecycle, payload receiver, tick, rendering hooks, client commands. */
public final class FabricClientHooks {
    private static final ScreenPlayers PLAYERS = new ScreenPlayers();
    private static final ScreenActivity ACTIVITY = new ScreenActivity();
    private static final org.chubur.mineTV.client.debug.@Nullable M7Test M7 =
            org.chubur.mineTV.client.debug.M7Test.fromSystemProperties(PLAYERS);

    /** @return the client's screen players (debug and auto-test use) */
    public static ScreenPlayers players() {
        return PLAYERS;
    }
    private static final AutoTest AUTO_TEST = AutoTest.fromSystemProperties();
    private static final SyncTestClient SYNC_TEST = SyncTestClient.fromSystemProperties();
    private static final DebugOverlay DEBUG = new DebugOverlay(PLAYERS);
    /** set by {@code /mtvclient options}; opened on the next tick, after the chat screen has closed */
    private static volatile boolean openOptions;
    /** set by DISCONNECT (any thread), handled by the next client tick */
    private static volatile boolean releaseRequested;

    private FabricClientHooks() {
    }

    public static void init() {
        MineTvSettings.load(FabricLoader.getInstance().getConfigDir());
        NativeFfmpeg.start(FabricLoader.getInstance().getGameDir(), MineTvSettings.config().ffmpegLibraryPath);
        PLAYERS.setReporter(packet -> {
            ClientSession session = MineTVClient.session();
            if (session != null) {
                session.send(packet);
            }
        });
        PLAYERS.setNotifier(key -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                mc.player.sendOverlayMessage(Component.translatableWithFallback(key, key));
            }
        });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("minetv", "debug"), DEBUG::extract);
        if (Boolean.getBoolean("minetv.autotest.debug")) {
            DEBUG.toggle(); // auto-test screenshots of the debug HUD (same as /mtvclient debug)
        }
        ClientPlayNetworking.registerGlobalReceiver(MineTvPayload.TYPE, (payload, context) -> {
            ClientSession session = MineTVClient.session();
            if (session != null) {
                session.onPayload(payload.data(), payload.receivedNanos());
            }
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            ClientSession session = new ClientSession(
                    packet -> ClientPlayNetworking.send(new MineTvPayload(PacketCodec.encode(packet))),
                    MineTVClient.capabilities());
            session.setSettingHandler(setting -> PLAYERS.onClientSetting(session, setting, DEBUG.lookedAt(client)));
            session.setMenuHandler(open -> {
                if (session.screens().get(open.screenId()) != null) {
                    org.slf4j.LoggerFactory.getLogger("MineTV/menu").info("Menu opened for screen {}", open.screenId());
                    client.gui.setScreen(new MineTvMenuScreen(open.screenId(), session, PLAYERS));
                }
            });
            MineTVClient.setSession(session);
            // Fabric servers announce channels during configuration; Paper announces them via
            // minecraft:register after join, handled by the REGISTER event below.
            if (ClientPlayNetworking.canSend(MineTvPayload.TYPE)) {
                session.onChannelAvailable();
            }
        });
        ServerboundPlayChannelEvents.REGISTER.register((handler, sender, client, channels) -> {
            ClientSession session = MineTVClient.session();
            if (session != null && channels.contains(MineTvPayload.TYPE.id())) {
                session.onChannelAvailable();
            }
        });
        // Any disconnect (leaving a server or a world, kick, lost connection): silence at once on the calling
        // thread, release the players on the next client tick. Not through client.execute(): the event may come
        // on the network thread, and Minecraft.disconnect() drops every queued task (dropAllTasks), so a queued
        // cleanup could be lost and the audio threads would keep playing in the title screen.
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            MineTVClient.setSession(null);
            int silenced = OpenAlAudioOutput.closeAllNow();
            releaseRequested = true;
            org.slf4j.LoggerFactory.getLogger("MineTV/client").info(
                    "Disconnected: {} audio source(s) stopped, players are released on the next tick", silenced);
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            OpenAlAudioOutput.closeAllNow();
            releasePlayers();
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // Also the safety net for any exit path without a DISCONNECT event: no world, no players.
            if (releaseRequested || client.level == null && !PLAYERS.isEmpty()) {
                releasePlayers();
            }
            if (openOptions && client.gui.screen() == null) {
                openOptions = false;
                client.gui.setScreen(new MineTvOptionsScreen(null));
            }
            ClientSession session = MineTVClient.session();
            if (session != null) {
                session.tick();
            }
            updatePlayers(client, session);
            if (M7 != null) {
                M7.tick(client);
            }
        });

        // Texture uploads happen after extraction, before the frame graph opens any render pass.
        LevelExtractionEvents.END_EXTRACTION.register(context -> PLAYERS.uploadFrames());
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> {
            PLAYERS.submit(context.submitNodeCollector(), context.poseStack(), context.levelState().cameraRenderState.pos);
            ClientSession session = MineTVClient.session();
            Minecraft mc = Minecraft.getInstance();
            if (session != null && mc.level != null) {
                SelectionOutline.submit(context.submitNodeCollector(), context.poseStack(),
                        context.levelState().cameraRenderState.pos, session.selection(),
                        mc.level.dimension().identifier().toString());
            }
        });
        UseBlockCallback.EVENT.register(FabricClientHooks::onUseBlock);

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> registerCommands(dispatcher));
    }

    /**
     * Shift + right-click on any block of a screen (MOD_PROMPT §7): cancelled on the client (FAIL sends no
     * packet, so nothing is placed or used) and answered by the server's {@code OpenMenu}.
     */
    private static InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!level.isClientSide() || !player.isShiftKeyDown()) {
            return InteractionResult.PASS;
        }
        ClientSession session = MineTVClient.session();
        if (session == null || !session.isActive()) {
            return InteractionResult.PASS;
        }
        UUID id = screenAt(session, level.dimension().identifier().toString(), hit.getBlockPos());
        if (id == null) {
            return InteractionResult.PASS;
        }
        if (hand == InteractionHand.MAIN_HAND) {
            session.send(new C2SPacket.OpenMenuRequest(id));
        }
        return InteractionResult.FAIL;
    }

    /** @return the screen whose block box contains {@code pos}, or null */
    static @Nullable UUID screenAt(ClientSession session, String dimension, net.minecraft.core.BlockPos pos) {
        for (ClientScreen s : session.screens().all()) {
            ScreenData d = s.data();
            if (d.dimension().equals(dimension) && pos.getX() >= d.minX() && pos.getX() <= d.maxX()
                    && pos.getY() >= d.minY() && pos.getY() <= d.maxY() && pos.getZ() >= d.minZ() && pos.getZ() <= d.maxZ()) {
                return d.screenId();
            }
        }
        return null;
    }

    /** Releases every player and its GPU texture. Client thread only. */
    private static void releasePlayers() {
        if (!Minecraft.getInstance().isSameThread()) {
            releaseRequested = true; // the audio is already stopped; the next client tick releases the rest
            return;
        }
        releaseRequested = false;
        PLAYERS.closeAll();
        ACTIVITY.reset();
    }

    private static void updatePlayers(Minecraft client, ClientSession session) {
        if (client.level == null || client.player == null) {
            return;
        }
        List<PlaybackTarget> targets = new ArrayList<>();
        double serverNow = Double.NaN;
        if (session != null && session.clock().isSynced()) {
            serverNow = session.clock().serverNowMs();
            targets.addAll(ScreenTargets.fromSession(session, serverNow,
                    client.level.dimension().identifier().toString(), client.player.getEyePosition(),
                    client.isPaused()));
        }
        if (AUTO_TEST != null) {
            targets.addAll(AUTO_TEST.tick(client));
        }
        if (SYNC_TEST != null) {
            SYNC_TEST.tick(client, session);
        }
        // MOD_PROMPT §6: which screens decode video, which only audio, which are released
        Camera camera = client.gameRenderer.mainCamera();
        if (camera.isInitialized()) {
            Vec3 eye = camera.position();
            Vector3fc fwd = camera.forwardVector();
            double aspect = client.getWindow().getHeight() > 0
                    ? (double) client.getWindow().getWidth() / client.getWindow().getHeight() : 16 / 9.0;
            double[] e = {eye.x, eye.y, eye.z};
            ViewCone cone = ViewCone.of(e, new double[] {fwd.x(), fwd.y(), fwd.z()}, camera.getFov(), aspect,
                    ScreenActivity.VIEW_MARGIN_DEG);
            ClientConfig cfg = MineTvSettings.config();
            targets = ACTIVITY.apply(targets, cone, e, cfg.maxActiveScreens, cfg.maxRenderDistance, System.nanoTime());
        }
        if (PLAYERS.takeUnavailableWarning(!targets.isEmpty())) {
            client.player.sendSystemMessage(Component.translatable("minetv.ffmpeg.unavailable"));
        }
        PLAYERS.update(targets, serverNow, client.player.getEyePosition(),
                client.options.getFinalSoundSourceVolume(SoundSource.MASTER));
    }

    private static void registerCommands(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(literal("mtvclient")
                .then(literal("options").executes(ctx -> {
                    openOptions = true;
                    return 1;
                }))
                .then(literal("debug").executes(ctx -> {
                    boolean on = DEBUG.toggle();
                    ctx.getSource().sendFeedback(Component.translatable(on ? "minetv.debug.on" : "minetv.debug.off"));
                    return 1;
                }))
                .then(literal("status").executes(ctx -> {
                    ClientSession session = MineTVClient.session();
                    FabricClientCommandSource src = ctx.getSource();
                    if (session == null) {
                        src.sendFeedback(Component.translatable("minetv.status.not_connected"));
                        return 0;
                    }
                    src.sendFeedback(Component.translatable("minetv.status.state", session.state().name()));
                    HelloAck ack = session.helloAck();
                    if (ack != null) {
                        src.sendFeedback(Component.translatable("minetv.status.limits", ack.maxWidth(), ack.maxHeight(),
                                ack.maxRadius(), "0x" + Integer.toHexString(ack.allowedSources()),
                                ack.playlistImportLimit()));
                    }
                    if (session.clock().isSynced()) {
                        src.sendFeedback(Component.translatable("minetv.status.clock",
                                String.format("%.1f", session.clock().offsetMs() - (System.currentTimeMillis() - org.chubur.mineTV.sync.ClockSync.monotonicMs())),
                                String.format("%.1f", session.clock().bestRttMs())));
                    } else {
                        src.sendFeedback(Component.translatable("minetv.status.clock_pending"));
                    }
                    src.sendFeedback(Component.translatable("minetv.status.screens", session.screens().all().size()));
                    src.sendFeedback(NativeFfmpeg.get() != null ? Component.translatable("minetv.status.ffmpeg_loaded")
                            : NativeFfmpeg.done()
                            ? Component.translatable("minetv.status.ffmpeg_unavailable", NativeFfmpeg.failure())
                            : Component.translatable("minetv.status.ffmpeg_loading"));
                    for (String line : PLAYERS.describe()) {
                        src.sendFeedback(Component.literal(line));
                    }
                    return 1;
                })));
    }
}
