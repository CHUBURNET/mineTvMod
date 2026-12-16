package org.chubur.mineTV.server.selection;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.protocol.data.BlockPos;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.server.screen.ScreenRegistry;

/** Wand selections of online players. Thread-safe. */
public final class SelectionManager {

    private final Map<UUID, Selection> selections = new ConcurrentHashMap<>();

    /** @return the player's selection (never {@code null}) */
    public Selection get(UUID player) {
        return selections.getOrDefault(player, Selection.EMPTY);
    }

    /** Atomically updates a selection. */
    public Selection update(UUID player, UnaryOperator<Selection> op) {
        return selections.compute(player, (k, v) -> op.apply(v == null ? Selection.EMPTY : v));
    }

    /** Clears a selection. */
    public void clear(UUID player) {
        selections.remove(player);
    }

    /**
     * Builds the {@code Selection} packet for the mod's outline renderer.
     *
     * @param sel      selection
     * @param config   config
     * @param registry screens
     * @return packet; points in another dimension than the last click are omitted
     */
    public static S2CPacket.Selection packet(Selection sel, ServerConfig config, ScreenRegistry registry,
                                             String fallbackWorld) {
        String dim = sel.lastWorld() != null ? sel.lastWorld() : fallbackWorld;
        BlockPos p1 = dim.equals(sel.world1()) ? sel.pos1() : null;
        BlockPos p2 = dim.equals(sel.world2()) ? sel.pos2() : null;
        String problem = SelectionValidator.check(sel.world1(), sel.pos1(), sel.world2(), sel.pos2(), config,
                registry);
        return new S2CPacket.Selection(dim, p1, p2, problem.isEmpty(), problem);
    }
}
