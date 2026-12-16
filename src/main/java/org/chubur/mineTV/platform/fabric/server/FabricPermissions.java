package org.chubur.mineTV.platform.fabric.server;

import java.util.UUID;
import java.util.function.Supplier;
import me.lucko.fabric.api.permissions.v0.Options;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.LimitResolver;
import org.chubur.mineTV.server.core.PermissionChecker;
import org.chubur.mineTV.server.permission.DefaultPermissions;
import org.chubur.mineTV.server.permission.Nodes;

/**
 * Permission lookup through fabric-permissions-api (LuckPerms or another provider), with the plugin's
 * {@code plugin.yml} defaults when no provider sets a node; "op" means op level 2 or the singleplayer host.
 * Must be called on the server thread (the player list is not thread-safe).
 */
public final class FabricPermissions implements PermissionChecker, LimitResolver {

    private final MinecraftServer server;
    private final Supplier<ServerConfig> config;
    /** Limits computed during {@link #memoTick}; one {@code /mtv create} asks up to three times. */
    private final java.util.Map<UUID, Integer> memo = new java.util.HashMap<>();
    private int memoTick = -1;

    /**
     * @param server server
     * @param config config supplier
     */
    public FabricPermissions(MinecraftServer server, Supplier<ServerConfig> config) {
        this.server = server;
        this.config = config;
    }

    /** @return whether a player counts as an operator for {@code op} defaults */
    public boolean isOp(ServerPlayer player) {
        return player.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER)
                || server.isSingleplayerOwner(player.nameAndId());
    }

    private static Boolean explicit(ServerPlayer player, String node) {
        TriState value = Permissions.getPermissionValue(player, node);
        return value == TriState.DEFAULT ? null : value.get();
    }

    /**
     * @param player online player
     * @param node   node
     * @return effective value
     */
    public boolean has(ServerPlayer player, String node) {
        return DefaultPermissions.has(node, n -> explicit(player, n), isOp(player));
    }

    @Override
    public boolean has(UUID uuid, String node) {
        ServerPlayer player = server.getPlayerList().getPlayer(uuid);
        return player != null && has(player, node);
    }

    /**
     * Effective screen limit. Only {@code /mtv create} needs it (HelloAck carries no limit), never the
     * periodic permission check: the {@code minetv.limit.<n>} probe runs from the top down and stops at the
     * first granted node, and its result is reused within the same server tick.
     */
    @Override
    public int limitFor(UUID uuid) {
        int tick = server.getTickCount();
        if (tick != memoTick) {
            memo.clear();
            memoTick = tick;
        }
        return memo.computeIfAbsent(uuid, this::computeLimit);
    }

    private int computeLimit(UUID uuid) {
        ServerPlayer player = server.getPlayerList().getPlayer(uuid);
        if (player == null) {
            return config.get().defaultScreenLimit();
        }
        if (has(player, Nodes.LIMIT_UNLIMITED)) {
            return UNLIMITED;
        }
        Integer meta = DefaultPermissions.metaLimit(Options.get(player, Nodes.META_LIMIT).orElse(null));
        if (meta != null) {
            return meta;
        }
        int best = DefaultPermissions.highestLimitNode(n -> explicit(player, Nodes.LIMIT_PREFIX + n) == Boolean.TRUE);
        return best >= 0 ? best : config.get().defaultScreenLimit();
    }
}
