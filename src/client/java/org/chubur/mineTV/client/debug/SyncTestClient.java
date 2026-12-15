package org.chubur.mineTV.client.debug;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.client.state.ClientScreen;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client half of the two-client synchronisation test ({@code ./gradlew syncTest}, PLAN.md §8 M4). Active only
 * with {@code -Dminetv.synctest=setup}: once connected (and made operator by the test orchestrator), the
 * client builds a 4×3 black concrete wall 3 blocks ahead with {@code /fill}, takes the wand with
 * {@code /mtv wand}, selects the wall's corners exactly like a player (left click = point 1, right click =
 * point 2), runs {@code /mtv create sync} and {@code /mtv url <minetv.synctest.url> --screen sync}. Everything
 * goes through normal commands and interactions, so the same client works against the Fabric server and the
 * Paper plugin. The other client ({@code -Dminetv.synctest=watch}) only watches; both log {@code [SYNC]}
 * lines ({@code -Dminetv.syncLog=true}) that the orchestrator evaluates.
 */
public final class SyncTestClient {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/synctest");
    /** Screen name used by the test. */
    public static final String SCREEN = "sync";
    private static final int RETRY_TICKS = 60;

    private enum Step { WAIT, FILL, WAND, SELECT, CREATE, URL, DONE }

    private final String url;
    private Step step = Step.WAIT;
    private int ticks;
    private int stepTicks;
    private BlockPos pos1;
    private BlockPos pos2;
    private Direction face;

    private SyncTestClient(String url) {
        this.url = url;
    }

    /** @return the setup driver when {@code minetv.synctest=setup}, else {@code null} */
    public static @Nullable SyncTestClient fromSystemProperties() {
        if (!"setup".equals(System.getProperty("minetv.synctest"))) {
            return null;
        }
        String url = System.getProperty("minetv.synctest.url", "");
        if (url.isBlank()) {
            LOG.error("-Dminetv.synctest=setup needs -Dminetv.synctest.url");
            return null;
        }
        return new SyncTestClient(url);
    }

    /** Client tick. */
    public void tick(Minecraft mc, @Nullable ClientSession session) {
        var player = mc.player;
        var level = mc.level;
        if (player == null || level == null || mc.gameMode == null || session == null || !session.isActive()
                || step == Step.DONE) {
            return;
        }
        ticks++;
        stepTicks++;
        switch (step) {
            case WAIT -> {
                if (ticks < 100) {
                    return; // chunks, handshake
                }
                Direction look = player.getDirection();
                BlockPos feet = player.blockPosition();
                BlockPos center = feet.relative(look, 3);
                Direction right = look.getClockWise();
                pos1 = center.relative(right, -2);                 // bottom left
                pos2 = center.relative(right, 1).above(2);         // top right
                face = look.getOpposite();
                next(Step.FILL);
            }
            case FILL -> {
                if (wallBuilt(mc)) {
                    next(Step.WAND);
                } else if (stepTicks % RETRY_TICKS == 1) {
                    // Needs operator rights, which the orchestrator grants after the join: retry until done.
                    command(mc, String.format("fill %d %d %d %d %d %d minecraft:black_concrete", pos1.getX(),
                            pos1.getY(), pos1.getZ(), pos2.getX(), pos2.getY(), pos2.getZ()));
                }
            }
            case WAND -> {
                int slot = wandSlot(mc);
                if (slot >= 0) {
                    player.getInventory().setSelectedSlot(slot);
                    next(Step.SELECT);
                } else if (stepTicks % RETRY_TICKS == 1) {
                    command(mc, "mtv wand");
                }
            }
            case SELECT -> {
                if (stepTicks == 5) {
                    mc.gameMode.startDestroyBlock(pos1, face);
                } else if (stepTicks == 6) {
                    mc.gameMode.stopDestroyBlock();
                } else if (stepTicks == 15) {
                    Vec3 hit = Vec3.atCenterOf(pos2).relative(face, 0.5);
                    mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, new BlockHitResult(hit, face, pos2, false));
                } else if (stepTicks == 30) {
                    next(Step.CREATE);
                }
            }
            case CREATE -> {
                if (screenExists(session)) {
                    next(Step.URL);
                } else if (stepTicks % (RETRY_TICKS * 2) == 1) {
                    if (stepTicks > 1) {
                        next(Step.SELECT); // selection did not take: click again
                        return;
                    }
                    command(mc, "mtv create " + SCREEN);
                }
            }
            case URL -> {
                command(mc, "mtv url " + url + " --screen " + SCREEN);
                LOG.info("[SYNCTEST] setup done: screen '{}' at {}..{} playing {}", SCREEN, pos1, pos2, url);
                next(Step.DONE);
            }
            default -> {
            }
        }
    }

    private void next(Step s) {
        LOG.info("[SYNCTEST] step {}", s);
        step = s;
        stepTicks = 0;
    }

    private static void command(Minecraft mc, String command) {
        LOG.info("[SYNCTEST] /{}", command);
        mc.player.connection.sendCommand(command);
    }

    private boolean wallBuilt(Minecraft mc) {
        for (BlockPos p : BlockPos.betweenClosed(pos1, pos2)) {
            if (!mc.level.getBlockState(p).is(Blocks.CONCRETE.black())) {
                return false;
            }
        }
        return true;
    }

    private static int wandSlot(Minecraft mc) {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            var tag = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
            // built-in server: top-level tag; Paper plugin: PersistentDataContainer under PublicBukkitValues
            if (tag.contains("minetv:wand") || tag.getCompoundOrEmpty("PublicBukkitValues").contains("minetv:wand")) {
                return i;
            }
        }
        return -1;
    }

    private static boolean screenExists(ClientSession session) {
        for (ClientScreen s : session.screens().all()) {
            if (SCREEN.equals(s.data().name())) {
                return true;
            }
        }
        return false;
    }
}
