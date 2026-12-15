package org.chubur.mineTV.server.selection;

import org.chubur.mineTV.protocol.data.BlockPos;

/**
 * Immutable two-point selection of a player.
 *
 * @param world1     dimension of point 1
 * @param pos1       point 1
 * @param world2     dimension of point 2
 * @param pos2       point 2
 * @param lastWorld  dimension of the most recent click
 */
public record Selection(String world1, BlockPos pos1, String world2, BlockPos pos2, String lastWorld) {

    /** Empty selection. */
    public static final Selection EMPTY = new Selection(null, null, null, null, null);

    /** @return a copy with point 1 set */
    public Selection withPos1(String world, BlockPos pos) {
        return new Selection(world, pos, world2, pos2, world);
    }

    /** @return a copy with point 2 set */
    public Selection withPos2(String world, BlockPos pos) {
        return new Selection(world1, pos1, world, pos, world);
    }
}
