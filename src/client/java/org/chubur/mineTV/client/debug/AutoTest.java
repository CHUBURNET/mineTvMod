package org.chubur.mineTV.client.debug;

import java.util.List;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.chubur.mineTV.client.ffmpeg.NativeFfmpeg;
import org.chubur.mineTV.client.player.PlaybackTarget;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.render.ScreenGeometry;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Development auto-test (PLAN.md §8 M3), active only with {@code -Dminetv.autotest=<file or URL>}: once a
 * world is loaded it places a client-only 8×5 screen 6 blocks in front of the player, plays the media through
 * the normal player/renderer path, logs the A/V statistics every second (with {@code minetv.syncLog}
 * semantics), takes a screenshot after {@code minetv.autotest.shot} seconds (default 6) and quits the game
 * after {@code minetv.autotest.seconds} (default 30). Playback starts at {@code minetv.autotest.start} seconds
 * (default 0, exercising the accurate seek). Audio gain is scaled by {@code minetv.autotest.gain}.
 *
 * <p>With {@code -Dminetv.autotest.server=true} (singleplayer, http(s) URL) the screen is instead created on
 * the integrated server exactly as a player would: a black concrete wall is placed, the wand selection is set and
 * {@code /mtv create} and {@code /mtv url} run as the player. Playback then reaches the client through the
 * protocol (ScreenFull, QueueState, Playback, clock sync) and the normal screen path plays it.
 *
 * <p>With {@code -Dminetv.autotest.menu=<playlist URL>} (server mode) a menu tour follows the first screenshot:
 * the menu is requested with {@code OpenMenuRequest} exactly as Shift + right-click does, each tab is
 * screenshotted ({@code screenshots/minetv-menu-N-<tab>.png}); on the way the playlist is imported with
 * "Append", the subtitles are set to {@code minetv.autotest.subs} (default {@code ru}) and the quality to
 * {@code minetv.autotest.quality} (default {@code 480p}, a seamless switch); after the menu closes a final
 * screenshot shows the picture with subtitles ({@code minetv-menu-6-world.png}).
 *
 * <p>With {@code -Dminetv.autotest.protect=true} (server mode) the screen protection is checked 3 s after the
 * screen was created: an enderman's take-block sequence on a screen block and, as a control, on a plain block
 * next to it, then an explosion right behind the wall. Results are logged as {@code Auto-test protection}.
 *
 * <p>With {@code -Dminetv.autotest.replace=<seconds>} (server mode) {@code /mtv url} replaces the queue every that
 * many seconds, alternating between the auto-test URL and {@code minetv.autotest.replaceUrl} (default: the same
 * URL): the playing item is removed while it plays, again and again (beta.6 crash, scenario 3).
 */
public final class AutoTest {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/autotest");
    private static final UUID SCREEN_ID = new UUID(0x4d696e6554564154L, 1L);

    private final String url;
    private final int seconds;
    private final int shotAt;
    private long worldTicks;
    private @Nullable PlaybackTarget target;
    private long startNanos;
    private boolean shot;
    private boolean stopping;
    private final boolean viaServer = Boolean.getBoolean("minetv.autotest.server");
    private final @Nullable String menuPlaylist = System.getProperty("minetv.autotest.menu");
    private int tourStep = -1;
    private final boolean protect = Boolean.getBoolean("minetv.autotest.protect");
    private final int replaceEvery = Integer.getInteger("minetv.autotest.replace", 0);
    private final String replaceUrl = System.getProperty("minetv.autotest.replaceUrl", "");
    private final boolean occlude = Boolean.getBoolean("minetv.autotest.occlude");
    private int occludeStep;
    private Direction look = Direction.NORTH;
    private BlockPos feet = BlockPos.ZERO;
    private int replaces;
    private boolean protectDone;
    private double tourAt;

    private AutoTest(String url, int seconds, int shotAt) {
        this.url = url;
        this.seconds = seconds;
        this.shotAt = shotAt;
    }

    /** @return the auto-test configured by system properties, or {@code null} */
    public static @Nullable AutoTest fromSystemProperties() {
        String url = System.getProperty("minetv.autotest");
        if (url == null || url.isBlank()) {
            return null;
        }
        return new AutoTest(url, Integer.getInteger("minetv.autotest.seconds", 30),
                Integer.getInteger("minetv.autotest.shot", 6));
    }

    /** Client tick: sets up the screen, takes the screenshot and quits when done. */
    public List<PlaybackTarget> tick(Minecraft mc) {
        if (mc.level == null || mc.player == null || stopping) {
            return List.of();
        }
        if (target == null) {
            if (++worldTicks < 60 || !NativeFfmpeg.done()) {
                return List.of(); // let chunks load and FFmpeg finish loading
            }
            if (NativeFfmpeg.get() == null) {
                LOG.error("Auto-test: FFmpeg unavailable ({}), quitting", NativeFfmpeg.failure());
                stopping = true;
                mc.stop();
                return List.of();
            }
            target = place(mc);
            startNanos = System.nanoTime();
            if (viaServer) {
                createOnServer(mc, target);
                LOG.info("Auto-test: playing {} for {} s on a server screen", url, seconds);
            } else {
                LOG.info("Auto-test: playing {} for {} s on a client-only screen", url, seconds);
            }
        }
        double elapsed = (System.nanoTime() - startNanos) / 1e9;
        if (!shot && elapsed >= shotAt) {
            shot = true;
            Screenshot.grab(mc.gameDirectory, mc.gameRenderer.mainRenderTarget(),
                    msg -> LOG.info("Auto-test screenshot: {}", msg.getString()));
            if (viaServer && menuPlaylist != null) {
                tourStep = 0;
                tourAt = elapsed + 1;
            }
        }
        if (viaServer && protect && !protectDone && elapsed >= 3) {
            protectDone = true;
            checkProtection(mc);
        }
        if (viaServer && replaceEvery > 0 && elapsed >= (replaces + 1) * (double) replaceEvery
                && elapsed < seconds - 2) {
            replaces++;
            String next = (replaces & 1) == 1 && !replaceUrl.isBlank() ? replaceUrl : url;
            runOnServer(mc, "mtv url " + next + " --screen autotest");
            LOG.info("Auto-test replace #{}: {}", replaces, next);
        }
        if (viaServer && occlude) {
            occlusionTour(mc, elapsed);
        }
        if (tourStep >= 0 && elapsed >= tourAt) {
            menuTour(mc, elapsed);
        }
        if (elapsed >= seconds) {
            LOG.info("Auto-test finished after {} s, quitting", seconds);
            stopping = true;
            mc.stop();
            return List.of();
        }
        return viaServer ? List.of() : List.of(target);
    }

    private static final String[] RAPID = {"360p", "240p", "144p", "720p"};
    private static final String[] TAB_NAMES = {"playback", "queue", "video", "audio", "screen"};
    private double tourDeadline;

    /** One step of the menu tour; sets {@link #tourAt} to when the next step runs. */
    private void menuTour(Minecraft mc, double now) {
        org.chubur.mineTV.client.net.ClientSession session = org.chubur.mineTV.client.MineTVClient.session();
        org.chubur.mineTV.client.gui.MineTvMenuScreen menu =
                mc.gui.screen() instanceof org.chubur.mineTV.client.gui.MineTvMenuScreen m ? m : null;
        switch (tourStep) {
            case 0 -> { // the same request Shift + right-click sends
                // The integrated server is authoritative: the client may still hold a deleted screen of the same name.
                org.chubur.mineTV.server.screen.Screen live =
                        org.chubur.mineTV.platform.fabric.server.ServerBootstrap.runtime().core().registry().byName("autotest");
                UUID id = live == null || session == null ? null : live.id();
                if (id == null) {
                    LOG.error("Auto-test menu tour: no 'autotest' screen");
                    tourStep = -1;
                    return;
                }
                session.send(new org.chubur.mineTV.protocol.packet.C2SPacket.OpenMenuRequest(id));
                LOG.info("Auto-test menu tour: OpenMenuRequest sent");
                tourDeadline = now + 10;
                next(now, 1);
            }
            case 1 -> {
                if (menu == null) {
                    if (now < tourDeadline) {
                        tourAt = now + 0.25; // poll: the integrated server may be busy for a moment
                        return;
                    }
                    LOG.error("Auto-test menu tour: the server did not open the menu");
                    tourStep = -1;
                    return;
                }
                menu.selectTab(0);
                next(now, 2);
            }
            case 2 -> shotTab(mc, menu, 0, now);
            case 3 -> { // queue: import the playlist with "Append"
                menu.selectTab(1);
                menu.submitForTest(menuPlaylist);
                tourDeadline = now + 60;
                next(now, 1);
            }
            case 4 -> {
                if (menu.playlistPending()) {
                    menu.importForTest(false);
                    LOG.info("Auto-test menu tour: playlist appended");
                    next(now, 3);
                } else if (now > tourDeadline) {
                    LOG.warn("Auto-test menu tour: the playlist did not resolve in time");
                    next(now, 0);
                } else {
                    tourAt = now + 0.5;
                }
            }
            case 5 -> shotTab(mc, menu, 1, now);
            case 6 -> { // video: personal subtitles and quality (a seamless switch while SHARED playback runs)
                menu.selectTab(2);
                String subs = System.getProperty("minetv.autotest.subs", "ru");
                String quality = System.getProperty("minetv.autotest.quality", "480p");
                menu.personalForTest(e -> {
                    e.subtitles = subs;
                    e.quality = quality;
                });
                menu.selectTab(2);
                LOG.info("Auto-test menu tour: subtitles {} and quality {} chosen", subs, quality);
                next(now, 3);
            }
            case 7 -> shotTab(mc, menu, 2, now);
            case 8 -> {
                menu.selectTab(3);
                next(now, 1.5);
            }
            case 9 -> shotTab(mc, menu, 3, now);
            case 10 -> {
                menu.selectTab(4);
                next(now, 1.5);
            }
            case 11 -> shotTab(mc, menu, 4, now);
            case 12 -> {
                menu.onClose();
                next(now, 8);
            }
            case 13 -> {
                shot(mc, "minetv-menu-6-world.png");
                next(now, 0.5);
            }
            case 14 -> { // wand selection overlapping the screen: red outline + problem text
                serverSelection(mc, 0);
                next(now, 1.5);
            }
            case 15 -> {
                shot(mc, "minetv-selection-1-red.png");
                next(now, 0.5);
            }
            case 16 -> { // a free area above the screen: green outline
                serverSelection(mc, 6);
                next(now, 1.5);
            }
            case 17 -> {
                shot(mc, "minetv-selection-2-green.png");
                next(now, 0.5);
            }
            case 18 -> {
                mc.gui.setScreen(new org.chubur.mineTV.client.gui.MineTvOptionsScreen(null));
                next(now, 1.5);
            }
            case 19 -> {
                shot(mc, "minetv-options.png");
                mc.gui.setScreen(null);
                if (Boolean.getBoolean("minetv.autotest.rapid")) {
                    next(now, 3);
                } else {
                    tourStep = -1;
                }
            }
            case 20, 21, 22, 23 -> { // rapid switches: each one replaces a candidate that is still opening
                String quality = RAPID[tourStep - 20];
                UUID id = org.chubur.mineTV.platform.fabric.server.ServerBootstrap.runtime().core().registry()
                        .byName("autotest").id();
                org.chubur.mineTV.config.PersonalSettings.Entry e =
                        org.chubur.mineTV.client.config.MineTvSettings.personal(id);
                e.quality = quality;
                org.chubur.mineTV.client.config.MineTvSettings.setPersonal(id, e);
                org.chubur.mineTV.platform.fabric.client.FabricClientHooks.players().applyPersonal(id);
                LOG.info("Auto-test rapid switch: quality {}", quality);
                next(now, tourStep == 23 ? 10 : 0.5);
            }
            case 24 -> {
                LOG.info("Auto-test rapid switches: the client kept running");
                tourStep = -1;
            }
            default -> tourStep = -1;
        }
    }

    private void shotTab(Minecraft mc, org.chubur.mineTV.client.gui.@Nullable MineTvMenuScreen menu, int tab,
                         double now) {
        if (menu == null) {
            LOG.error("Auto-test menu tour: the menu closed");
            tourStep = -1;
            return;
        }
        String name = "minetv-menu-" + (tab + 1) + "-" + TAB_NAMES[tab] + ".png";
        Screenshot.grab(mc.gameDirectory, name, mc.gameRenderer.mainRenderTarget(), 1,
                msg -> LOG.info("Auto-test screenshot: {}", msg.getString()));
        next(now, 1);
    }

    private static void shot(Minecraft mc, String name) {
        Screenshot.grab(mc.gameDirectory, name, mc.gameRenderer.mainRenderTarget(), 1,
                msg -> LOG.info("Auto-test screenshot: {}", msg.getString()));
    }

    /**
     * Sets the player's wand selection on the integrated server to the auto-test wall shifted up by {@code dy}
     * blocks and sends the server's own {@code Selection} packet, as a wand click does.
     */
    private void serverSelection(Minecraft mc, int dy) {
        net.minecraft.client.server.IntegratedServer server = mc.getSingleplayerServer();
        UUID player = mc.player.getUUID();
        int[] b = box;
        if (server == null) {
            return;
        }
        server.execute(() -> {
            net.minecraft.server.level.ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp == null) {
                return;
            }
            var rt = org.chubur.mineTV.platform.fabric.server.ServerBootstrap.runtime();
            String world = org.chubur.mineTV.platform.fabric.server.ServerRuntime.worldKey(sp.level());
            var sel = rt.selections().update(player,
                    s -> s.withPos1(world, new org.chubur.mineTV.protocol.data.BlockPos(b[0], b[1] + dy, b[2]))
                            .withPos2(world, new org.chubur.mineTV.protocol.data.BlockPos(b[3], b[4] + dy, b[5])));
            rt.core().sender().send(player, org.chubur.mineTV.server.selection.SelectionManager.packet(sel,
                    rt.core().config(), rt.core().registry(), world));
        });
    }

    private void next(double now, double delay) {
        tourStep++;
        tourAt = now + delay;
    }

    private int[] box = new int[6];

    /** Runs on the integrated server thread: wall, selection, {@code /mtv create}, {@code /mtv url}. */
    private void createOnServer(Minecraft mc, PlaybackTarget t) {
        net.minecraft.client.server.IntegratedServer server = mc.getSingleplayerServer();
        UUID player = mc.player.getUUID();
        int[] b = box;
        if (server == null) {
            LOG.error("Auto-test server mode needs singleplayer");
            return;
        }
        server.execute(() -> {
            net.minecraft.server.level.ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp == null) {
                return;
            }
            net.minecraft.server.level.ServerLevel level = sp.level();
            // The save keeps walls of earlier runs (built wherever the player stood): clear the view first.
            for (int x = b[0] - 12; x <= b[3] + 12; x++) {
                for (int y = b[1]; y <= b[4] + 6; y++) {
                    for (int z = b[2] - 12; z <= b[5] + 12; z++) {
                        BlockPos p = new BlockPos(x, y, z);
                        if (!level.getBlockState(p).isAir()) {
                            level.setBlockAndUpdate(p, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                        }
                    }
                }
            }
            for (int x = b[0]; x <= b[3]; x++) {
                for (int y = b[1]; y <= b[4]; y++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        level.setBlockAndUpdate(new BlockPos(x, y, z),
                                net.minecraft.world.level.block.Blocks.CONCRETE.black().defaultBlockState());
                    }
                }
            }
            String world = org.chubur.mineTV.platform.fabric.server.ServerRuntime.worldKey(level);
            org.chubur.mineTV.platform.fabric.server.ServerBootstrap.runtime().selections().update(player,
                    s -> s.withPos1(world, new org.chubur.mineTV.protocol.data.BlockPos(b[0], b[1], b[2]))
                            .withPos2(world, new org.chubur.mineTV.protocol.data.BlockPos(b[3], b[4], b[5])));
            server.setDifficulty(net.minecraft.world.Difficulty.PEACEFUL, true); // no mobs attacking the test player
            // The save keeps screens between runs: drop the previous one so the new wall gets the picture.
            if (org.chubur.mineTV.platform.fabric.server.ServerBootstrap.runtime().core().registry().byName("autotest") != null) {
                server.getCommands().performPrefixedCommand(sp.createCommandSourceStack(), "mtv delete --screen autotest");
                server.getCommands().performPrefixedCommand(sp.createCommandSourceStack(), "mtv confirm");
            }
            server.getCommands().performPrefixedCommand(sp.createCommandSourceStack(), "mtv create autotest");
            server.getCommands().performPrefixedCommand(sp.createCommandSourceStack(), "mtv url " + url + " --screen autotest");
        });
    }

    /**
     * Runs on the integrated server thread: the enderman take-block sequence (as the vanilla goal does it:
     * {@code removeBlock}, then {@code setCarriedBlock} without checking the result) on a screen block and on a
     * plain block, then an explosion behind the wall; logs whether the screen survived.
     */
    private void checkProtection(Minecraft mc) {
        net.minecraft.client.server.IntegratedServer server = mc.getSingleplayerServer();
        UUID player = mc.player.getUUID();
        int[] b = box;
        if (server == null) {
            return;
        }
        server.execute(() -> {
            net.minecraft.server.level.ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp == null || org.chubur.mineTV.platform.fabric.server.ServerBootstrap.runtime().core().registry()
                    .byName("autotest") == null) {
                LOG.error("Auto-test protection: no 'autotest' screen on the server");
                return;
            }
            net.minecraft.server.level.ServerLevel level = sp.level();
            net.minecraft.world.level.block.state.BlockState screenBlock =
                    net.minecraft.world.level.block.Blocks.CONCRETE.black().defaultBlockState();
            BlockPos onScreen = new BlockPos(b[0], b[1] + 1, b[2]);
            BlockPos plain = new BlockPos(b[0], b[4] + 2, b[2]); // above the wall, not part of the screen
            level.setBlockAndUpdate(plain, net.minecraft.world.level.block.Blocks.GRASS_BLOCK.defaultBlockState());

            // The constructor: EntityType.create refuses monsters on Peaceful, which the auto-test world uses.
            net.minecraft.world.entity.monster.EnderMan enderman = new net.minecraft.world.entity.monster.EnderMan(
                    net.minecraft.world.entity.EntityTypes.ENDERMAN, level);
            enderman.setPos(onScreen.getX() + 0.5, onScreen.getY() - 1, onScreen.getZ() + 0.5);
            net.minecraft.world.level.block.state.BlockState[] carried = new net.minecraft.world.level.block.state.BlockState[2];
            BlockPos[] positions = {onScreen, plain};
            for (int i = 0; i < positions.length; i++) {
                BlockPos pos = positions[i];
                net.minecraft.world.level.block.state.BlockState before = level.getBlockState(pos);
                enderman.setCarriedBlock(null);
                level.removeBlock(pos, false);
                enderman.setCarriedBlock(before.getBlock().defaultBlockState());
                carried[i] = enderman.getCarriedBlock();
                LOG.info("Auto-test protection: enderman at {} ({}): block now {}, carried {}",
                        pos == onScreen ? "screen block" : "plain block", before.getBlock(),
                        level.getBlockState(pos).getBlock(), enderman.getCarriedBlock());
            }
            boolean endermanOk = level.getBlockState(onScreen).is(screenBlock.getBlock()) && carried[0] == null
                    && carried[1] != null && level.getBlockState(plain).isAir(); // the plain block: no false refusal

            int count = 0;
            int total = (b[3] - b[0] + 1) * (b[4] - b[1] + 1) * (b[5] - b[2] + 1);
            Direction away = mc.player.getDirection();
            double cx = (b[0] + b[3]) / 2.0 + 0.5 + away.getStepX() * 2;
            double cz = (b[2] + b[5]) / 2.0 + 0.5 + away.getStepZ() * 2;
            level.explode(null, cx, b[1] + 2.5, cz, 4f, net.minecraft.world.level.Level.ExplosionInteraction.TNT);
            for (int x = b[0]; x <= b[3]; x++) {
                for (int y = b[1]; y <= b[4]; y++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        if (level.getBlockState(new BlockPos(x, y, z)).is(screenBlock.getBlock())) {
                            count++;
                        }
                    }
                }
            }
            LOG.info("Auto-test protection: explosion behind the wall left {}/{} screen blocks", count, total);
            if (endermanOk && count == total) {
                LOG.info("Auto-test protection: OK");
            } else {
                LOG.error("Auto-test protection: FAILED (enderman {}, explosion {}/{})", endermanOk, count, total);
            }
        });
    }

    /**
     * Depth check of the screen (beta.7): blocks right in front of the picture and flush beside it, then
     * screenshots straight on, at a grazing angle nearby and at a grazing angle from afar. The picture must stay
     * hidden behind the blocks in front, and the blocks beside it must not flicker.
     */
    private void occlusionTour(Minecraft mc, double elapsed) {
        double[] at = {4, 5.5, 6, 7.5, 8, 9.5, 10, 11.5};
        if (occludeStep >= at.length || elapsed < at[occludeStep]) {
            return;
        }
        Direction side = look.getClockWise();
        BlockPos centre = feet.relative(look, 6);
        switch (occludeStep) {
            case 0 -> onServerLevel(mc, level -> {
                BlockPos front = centre.relative(look.getOpposite());
                for (int y = 0; y <= 4; y++) {
                    // flush against the face: a stone column and a fence column in front of the picture
                    level.setBlockAndUpdate(front.relative(side, -2).above(y),
                            net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
                    level.setBlockAndUpdate(front.relative(side, 1).above(y),
                            net.minecraft.world.level.block.Blocks.OAK_FENCE.defaultBlockState());
                    // flush beside it, in the plane of the picture
                    int[] b = box;
                    boolean alongZ = b[0] == b[3];
                    BlockPos low = alongZ ? new BlockPos(b[0], b[1] + y, b[2] - 1) : new BlockPos(b[0] - 1, b[1] + y, b[2]);
                    BlockPos high = alongZ ? new BlockPos(b[0], b[1] + y, b[5] + 1) : new BlockPos(b[3] + 1, b[1] + y, b[2]);
                    level.setBlockAndUpdate(low, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
                    level.setBlockAndUpdate(high, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
                }
                // tinted glass in front of the picture, and two entities standing right against it
                level.setBlockAndUpdate(front.relative(side, 2).above(2),
                        net.minecraft.world.level.block.Blocks.STAINED_GLASS.red().defaultBlockState());
                var server = level.getServer();
                for (int k : new int[] {-1, 3}) {
                    BlockPos e = front.relative(side, k);
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),
                            (k < 0 ? "summon minecraft:armor_stand " : "summon minecraft:villager ")
                                    + (e.getX() + 0.5) + " " + e.getY() + " " + (e.getZ() + 0.5)
                                    + (k < 0 ? "" : " {NoAI:1b,Silent:1b}"));
                }
                LOG.info("Auto-test occlusion: blocks and entities placed in front of and beside the screen");
            });
            case 1 -> shot(mc, "minetv-occlude-1-front.png");
            case 2 -> viewFrom(mc, feet.relative(look, 3).relative(side, -10), centre);
            case 3 -> shot(mc, "minetv-occlude-2-grazing.png");
            case 4 -> viewFrom(mc, feet.relative(look, 5).relative(side, -28), centre);
            case 5 -> shot(mc, "minetv-occlude-3-far.png");
            case 6 -> viewFrom(mc, feet.relative(look, -50), centre);
            case 7 -> shot(mc, "minetv-occlude-4-far-front.png");
            default -> { }
        }
        occludeStep++;
    }

    /** Puts the player at {@code pos} (feet) looking at the middle of the screen block {@code target}. */
    private static void viewFrom(Minecraft mc, BlockPos pos, BlockPos target) {
        double x = pos.getX() + 0.5;
        double y = pos.getY();
        double z = pos.getZ() + 0.5;
        double dx = target.getX() + 0.5 - x;
        double dy = target.getY() + 2.5 - (y + mc.player.getEyeHeight());
        double dz = target.getZ() + 0.5 - z;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        // The server moves the player (a client-side jump of many blocks is refused as moving too quickly).
        onServerLevel(mc, level -> {
            net.minecraft.server.level.ServerPlayer sp = level.getServer().getPlayerList().getPlayer(mc.player.getUUID());
            if (sp != null) {
                sp.connection.teleport(x, y, z, yaw, pitch);
            }
        });
    }

    private static void onServerLevel(Minecraft mc, java.util.function.Consumer<net.minecraft.server.level.ServerLevel> task) {
        net.minecraft.client.server.IntegratedServer server = mc.getSingleplayerServer();
        UUID player = mc.player.getUUID();
        if (server == null) {
            return;
        }
        server.execute(() -> {
            net.minecraft.server.level.ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp != null) {
                task.accept(sp.level());
            }
        });
    }

    /** Runs a command as the player on the integrated server. */
    private static void runOnServer(Minecraft mc, String command) {
        net.minecraft.client.server.IntegratedServer server = mc.getSingleplayerServer();
        UUID player = mc.player.getUUID();
        if (server == null) {
            return;
        }
        server.execute(() -> {
            net.minecraft.server.level.ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp != null) {
                server.getCommands().performPrefixedCommand(sp.createCommandSourceStack(), command);
            }
        });
    }

    private PlaybackTarget place(Minecraft mc) {
        look = mc.player.getDirection();
        feet = mc.player.blockPosition();
        mc.player.setYRot(look.toYRot()); // face the wall squarely so the screenshots show the whole picture
        mc.player.setXRot(0);
        // Screen plane 6 blocks ahead, 8 wide and 5 high, its picture facing the player.
        BlockPos center = feet.relative(look, 6);
        Facing facing = Facing.valueOf(look.getOpposite().name());
        int minY = feet.getY();
        int maxY = minY + 4;
        int minX;
        int maxX;
        int minZ;
        int maxZ;
        if (look.getAxis() == Direction.Axis.X) {
            minX = maxX = center.getX();
            minZ = center.getZ() - 4;
            maxZ = center.getZ() + 3;
        } else {
            minZ = maxZ = center.getZ();
            minX = center.getX() - 4;
            maxX = center.getX() + 3;
        }
        box = new int[] {minX, minY, minZ, maxX, maxY, maxZ};
        // The picture sits on the face towards the player; the auto-test screen floats in the air on purpose.
        ScreenGeometry g = ScreenGeometry.of(minX, minY, minZ, maxX, maxY, maxZ, facing);
        long startUs = Integer.getInteger("minetv.autotest.start", 0) * 1_000_000L;
        // A client-only LOCAL screen: plays from startUs on its own clock, reports nothing.
        return new PlaybackTarget(SCREEN_ID, "autotest", g, FitMode.LETTERBOX, PlaybackMode.LOCAL, PlayState.PLAYING,
                new UUID(0, 1), url, "autotest", -1, SourceType.DIRECT, 0, startUs, startUs, 1f, false,
                AudioMode.NORMAL, 64f, true, PlaybackTarget.UNPLANNED);
    }
}
