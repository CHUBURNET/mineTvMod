package org.chubur.mineTV.platform.fabric.server;

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;
import org.chubur.mineTV.platform.fabric.MineTvPayload;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.permission.Nodes;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.selection.Selection;
import org.chubur.mineTV.server.selection.SelectionManager;
import org.chubur.mineTV.server.session.PlayerSession;

/**
 * Registers the server-side Fabric events once (common entrypoint) and owns the {@link ServerRuntime} of
 * the running server. Uses only common classes, so it is safe on a dedicated server.
 */
public final class ServerBootstrap {

    private static volatile ServerRuntime runtime;

    private ServerBootstrap() {
    }

    /** @return the runtime of the running server, or {@code null} */
    public static ServerRuntime runtime() {
        return runtime;
    }

    /** Registers every server-side event handler. */
    public static void init() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> runtime = new ServerRuntime(server));
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            ServerRuntime r = runtime;
            if (r != null) {
                r.start();
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            ServerRuntime r = runtime;
            if (r != null) {
                r.stop();
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> runtime = null);

        ServerPlayNetworking.registerGlobalReceiver(MineTvPayload.TYPE, (payload, context) -> {
            ServerRuntime r = runtime;
            if (r != null) {
                r.receive(context.player(), payload);
            }
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerRuntime r = runtime;
            if (r != null) {
                r.join(handler.player);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerRuntime r = runtime;
            if (r != null) {
                r.leave(handler.player.getUUID());
            }
        });
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            ServerRuntime r = runtime;
            if (r != null) {
                r.refreshLater(newPlayer);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            ServerRuntime r = runtime;
            if (r != null) {
                r.tick();
            }
        });

        AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) ->
                wandClick(player, level, hand, pos, true));
        UseBlockCallback.EVENT.register((player, level, hand, hit) ->
                wandClick(player, level, hand, hit.getBlockPos(), false));
        UseItemCallback.EVENT.register(ServerBootstrap::wandClearClick);
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) ->
                beforeBreak(level, player, pos));

        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) ->
                MtvCommand.register(dispatcher));
    }

    // ================================================================== wand (plugin WandListener)

    private static InteractionResult wandClick(Player p, Level level, InteractionHand hand, BlockPos pos,
                                               boolean first) {
        ServerRuntime r = runtime;
        if (r == null || level.isClientSide() || hand != InteractionHand.MAIN_HAND
                || !(p instanceof ServerPlayer player)) {
            return InteractionResult.PASS;
        }
        if (!r.wand().isWand(player.getMainHandItem()) || !r.permissions().has(player, Nodes.CREATE)) {
            return InteractionResult.PASS;
        }
        ServerConfig config = r.core().config();
        String blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
        InteractionResult result = config.screenMaterials().contains(blockId)
                ? InteractionResult.FAIL : InteractionResult.PASS;
        String world = ServerRuntime.worldKey(level);
        org.chubur.mineTV.protocol.data.BlockPos bp =
                new org.chubur.mineTV.protocol.data.BlockPos(pos.getX(), pos.getY(), pos.getZ());
        Selection previous = r.selections().get(player.getUUID());
        if (bp.equals(first ? previous.pos1() : previous.pos2())
                && world.equals(first ? previous.world1() : previous.world2())) {
            return result; // repeated click on the same block (e.g. holding the button)
        }
        Selection sel = r.selections().update(player.getUUID(),
                s -> first ? s.withPos1(world, bp) : s.withPos2(world, bp));

        S2CPacket.Selection packet = SelectionManager.packet(sel, config, r.core().registry(), world);
        PlayerSession session = r.core().sessions().get(player.getUUID());
        if (session != null && session.isModded()) {
            r.core().sender().send(player.getUUID(), packet);
        }
        Messages m = r.messages().of(player);
        player.sendSystemMessage(m.get(first ? "selection.pos1" : "selection.pos2",
                Messages.text("x", bp.x()), Messages.text("y", bp.y()), Messages.text("z", bp.z())));
        if (sel.pos1() != null && sel.pos2() != null) {
            if (packet.valid()) {
                Cuboid box = Cuboid.of(sel.pos1().x(), sel.pos1().y(), sel.pos1().z(), sel.pos2().x(),
                        sel.pos2().y(), sel.pos2().z());
                player.sendSystemMessage(m.get("selection.ready",
                        Messages.text("width", Math.max(box.sizeX(), box.sizeZ())),
                        Messages.text("height", box.sizeY() == 1 ? Math.min(box.sizeX(), box.sizeZ())
                                : box.sizeY())), true);
            } else {
                player.sendSystemMessage(m.reason(packet.problem(),
                        Messages.text("max_width", config.maxWidth()),
                        Messages.text("max_height", config.maxHeight())), true);
            }
        }
        return result;
    }

    /**
     * Shift + right click into the air with the wand clears the selection. A left click into the air never
     * reaches the server, and a right click on a block sets point 2, so only a click with no block in reach
     * clears.
     */
    private static InteractionResult wandClearClick(Player p, Level level, InteractionHand hand) {
        ServerRuntime r = runtime;
        if (r == null || level.isClientSide() || hand != InteractionHand.MAIN_HAND
                || !(p instanceof ServerPlayer player) || !player.isShiftKeyDown()) {
            return InteractionResult.PASS;
        }
        if (!r.wand().isWand(player.getMainHandItem()) || !r.permissions().has(player, Nodes.CREATE)) {
            return InteractionResult.PASS;
        }
        if (player.pick(player.blockInteractionRange(), 1.0f, false).getType() != HitResult.Type.MISS) {
            return InteractionResult.PASS;
        }
        if (r.clearSelection(player)) {
            player.sendSystemMessage(r.messages().of(player).get("selection.cleared"), true);
        }
        return InteractionResult.PASS;
    }

    // ================================================================== protection (plugin onBreak)

    private static boolean beforeBreak(Level level, Player p, BlockPos pos) {
        ServerRuntime r = runtime;
        if (r == null || level.isClientSide() || !(p instanceof ServerPlayer player)) {
            return true;
        }
        Screen screen = r.core().registry().at(ServerRuntime.worldKey(level), pos.getX(), pos.getY(), pos.getZ());
        if (screen == null) {
            return true;
        }
        boolean owner = screen.owner().equals(player.getUUID());
        if (!owner && !r.permissions().has(player, Nodes.ADMIN)) {
            player.sendSystemMessage(r.messages().of(player).get("protect.denied"), true);
            return false;
        }
        r.core().screens().forceDelete(screen);
        player.sendSystemMessage(r.messages().of(player).get("protect.deleted", Messages.text("name", screen.name())));
        r.logger().info(ServerRuntime.name(player) + " deleted screen " + screen.name() + " (" + screen.id()
                + ") by breaking a block");
        if (!owner) {
            r.notifyOwner(screen, ServerRuntime.actor(player));
        }
        return true;
    }
}
