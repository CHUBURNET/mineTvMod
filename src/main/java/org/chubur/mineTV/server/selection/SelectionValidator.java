package org.chubur.mineTV.server.selection;

import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.protocol.data.BlockPos;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.FacingResolver;
import org.chubur.mineTV.server.screen.ScreenRegistry;

/** Geometric checks of a selection that need no world access (PLUGIN_PROMPT §4). */
public final class SelectionValidator {

    private SelectionValidator() {
    }

    /**
     * @param world1   world of point 1 (dimension key) or {@code null}
     * @param pos1     point 1 or {@code null}
     * @param world2   world of point 2 or {@code null}
     * @param pos2     point 2 or {@code null}
     * @param config   config
     * @param registry screens (overlap check)
     * @return {@code ""} if valid, else the translation key of the first problem
     */
    public static String check(String world1, BlockPos pos1, String world2, BlockPos pos2, ServerConfig config,
                               ScreenRegistry registry) {
        if (pos1 == null || pos2 == null) {
            return ReasonKeys.SEL_INCOMPLETE;
        }
        if (!world1.equals(world2)) {
            return ReasonKeys.SEL_DIFFERENT_WORLDS;
        }
        Cuboid box = Cuboid.of(pos1.x(), pos1.y(), pos1.z(), pos2.x(), pos2.y(), pos2.z());
        if (!box.isFlat()) {
            return ReasonKeys.SEL_NOT_FLAT;
        }
        if (!fitsLimits(box, config)) {
            return ReasonKeys.SEL_TOO_LARGE;
        }
        if (registry.findOverlap(world1, box) != null) {
            return ReasonKeys.SEL_OVERLAP;
        }
        return "";
    }

    /** @return whether the picture rectangle fits {@code maxWidth × maxHeight} in some valid orientation */
    public static boolean fitsLimits(Cuboid box, ServerConfig config) {
        for (Facing f : candidateFacings(box)) {
            int[] size = FacingResolver.pictureSize(box, f);
            if (size[0] <= config.maxWidth() && size[1] <= config.maxHeight()) {
                return true;
            }
        }
        return false;
    }

    private static Facing[] candidateFacings(Cuboid box) {
        java.util.List<Facing> list = new java.util.ArrayList<>(3);
        if (box.sizeY() == 1) {
            list.add(Facing.UP);
        }
        if (box.sizeZ() == 1) {
            list.add(Facing.SOUTH);
        }
        if (box.sizeX() == 1) {
            list.add(Facing.EAST);
        }
        return list.toArray(new Facing[0]);
    }
}
