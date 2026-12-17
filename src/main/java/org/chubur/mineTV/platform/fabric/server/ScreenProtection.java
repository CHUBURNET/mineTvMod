package org.chubur.mineTV.platform.fabric.server;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import org.chubur.mineTV.server.screen.ScreenRegistry;

/**
 * Lookup used by the protection mixins: is a block part of a screen, so that explosions, pistons, fire,
 * fading, endermen, falling and any other non-command block change must leave it alone (the plugin
 * cancels the matching Bukkit events). Commands ({@code /setblock}, {@code /fill}, ...) bypass it, like
 * they bypass Bukkit events.
 */
public final class ScreenProtection {

    private static final ThreadLocal<int[]> COMMAND_DEPTH = ThreadLocal.withInitial(() -> new int[1]);
    private static final ThreadLocal<RecentRefusal> REFUSED = ThreadLocal.withInitial(RecentRefusal::new);

    private ScreenProtection() {
    }

    /** Marks the start of a command execution on this thread. */
    public static void enterCommand() {
        COMMAND_DEPTH.get()[0]++;
    }

    /** Marks the end of a command execution on this thread. */
    public static void exitCommand() {
        COMMAND_DEPTH.get()[0]--;
    }

    /**
     * @param level level
     * @param pos   block position
     * @return whether the block belongs to a screen and must not be changed by world mechanics
     */
    public static boolean isProtected(Level level, BlockPos pos) {
        if (level.isClientSide()) {
            return false;
        }
        ServerRuntime runtime = ServerBootstrap.runtime();
        if (runtime == null || runtime.server() != level.getServer()) {
            return false;
        }
        ScreenRegistry registry = runtime.core().registry();
        if (registry.size() == 0 || COMMAND_DEPTH.get()[0] > 0) {
            return false;
        }
        return registry.at(ServerRuntime.worldKey(level), pos.getX(), pos.getY(), pos.getZ()) != null;
    }

    /**
     * Remembers that a world mechanic was refused to replace a screen block.
     *
     * @param level level
     * @param pos   position of the screen block
     * @param block the screen block that stays
     */
    public static void refused(Level level, BlockPos pos, Block block) {
        REFUSED.get().refused(level, level.getGameTime(), block, pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * @param level  level of the entity picking up a block
     * @param entity position of that entity
     * @param block  block it is about to hold
     * @return whether this pickup belongs to a removal refused in this tick nearby, so must be refused too
     */
    public static boolean pickupOfRefusedBlock(Level level, BlockPos entity, Block block) {
        return REFUSED.get().consume(level, level.getGameTime(), block, entity.getX(), entity.getY(), entity.getZ());
    }
}
