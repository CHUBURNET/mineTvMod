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
        }
        if (elapsed >= seconds) {
            LOG.info("Auto-test finished after {} s, quitting", seconds);
            stopping = true;
            mc.stop();
            return List.of();
        }
        return viaServer ? List.of() : List.of(target);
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

    private PlaybackTarget place(Minecraft mc) {
        Direction look = mc.player.getDirection();
        BlockPos feet = mc.player.blockPosition();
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
                AudioMode.NORMAL, 64f, true);
    }
}
