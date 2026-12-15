package org.chubur.mineTV.platform.fabric.server;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.chubur.mineTV.server.screen.ScreenRegistry;

/**
 * Lookup used by the protection mixins: is a block part of a screen, so that explosions, pistons, fire,
 * fading, endermen, falling and any other non-command block change must leave it alone (the plugin
 * cancels the matching Bukkit events). Commands ({@code /setblock}, {@code /fill}, ...) bypass it, like
 * they bypass Bukkit events.
 */
public final class ScreenProtection {

    private static final ThreadLocal<int[]> COMMAND_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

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
}
