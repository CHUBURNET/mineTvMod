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
import org.chubur.mineTV.client.debug.AutoTest;
import org.chubur.mineTV.client.debug.DebugOverlay;
import org.chubur.mineTV.client.debug.SyncTestClient;
import org.chubur.mineTV.client.ffmpeg.NativeFfmpeg;
import org.chubur.mineTV.client.player.PlaybackTarget;
import org.chubur.mineTV.client.player.ScreenPlayers;
import org.chubur.mineTV.client.player.ScreenTargets;
import org.chubur.mineTV.client.MineTVClient;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.platform.fabric.MineTvPayload;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket.HelloAck;

/** Fabric client wiring: connection lifecycle, payload receiver, tick, rendering hooks, client commands. */
public final class FabricClientHooks {
    private static final ScreenPlayers PLAYERS = new ScreenPlayers();
    private static final AutoTest AUTO_TEST = AutoTest.fromSystemProperties();
    private static final SyncTestClient SYNC_TEST = SyncTestClient.fromSystemProperties();
    private static final DebugOverlay DEBUG = new DebugOverlay(PLAYERS);

    private FabricClientHooks() {
    }

    public static void init() {
        NativeFfmpeg.start(FabricLoader.getInstance().getGameDir());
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
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            MineTVClient.setSession(null);
            PLAYERS.closeAll();
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> PLAYERS.closeAll());

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            ClientSession session = MineTVClient.session();
            if (session != null) {
                session.tick();
            }
            updatePlayers(client, session);
        });

        // Texture uploads happen after extraction, before the frame graph opens any render pass.
        LevelExtractionEvents.END_EXTRACTION.register(context -> PLAYERS.uploadFrames());
        LevelRenderEvents.COLLECT_SUBMITS.register(context -> PLAYERS.submit(context.submitNodeCollector(),
                context.poseStack(), context.levelState().cameraRenderState.pos));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> registerCommands(dispatcher));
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
        if (PLAYERS.takeUnavailableWarning(!targets.isEmpty())) {
            client.player.sendSystemMessage(Component.translatable("minetv.ffmpeg.unavailable"));
        }
        PLAYERS.update(targets, serverNow, client.player.getEyePosition(),
                client.options.getFinalSoundSourceVolume(SoundSource.MASTER));
    }

    private static void registerCommands(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(literal("mtvclient")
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
                        src.sendFeedback(Component.literal("HelloAck: max " + ack.maxWidth() + "x" + ack.maxHeight()
                                + ", radius " + ack.maxRadius() + ", sources 0x" + Integer.toHexString(ack.allowedSources())
                                + ", playlist " + ack.playlistImportLimit()));
                    }
                    if (session.clock().isSynced()) {
                        src.sendFeedback(Component.translatable("minetv.status.clock",
                                String.format("%.1f", session.clock().offsetMs() - (System.currentTimeMillis() - org.chubur.mineTV.sync.ClockSync.monotonicMs())),
                                String.format("%.1f", session.clock().bestRttMs())));
                    } else {
                        src.sendFeedback(Component.translatable("minetv.status.clock_pending"));
                    }
                    src.sendFeedback(Component.translatable("minetv.status.screens", session.screens().all().size()));
                    src.sendFeedback(Component.literal("FFmpeg: " + (NativeFfmpeg.get() != null ? "loaded"
                            : NativeFfmpeg.done() ? "unavailable (" + NativeFfmpeg.failure() + ")" : "loading")));
                    for (String line : PLAYERS.describe()) {
                        src.sendFeedback(Component.literal(line));
                    }
                    return 1;
                })));
    }
}
