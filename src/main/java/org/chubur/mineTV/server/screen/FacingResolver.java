package org.chubur.mineTV.server.screen;

import org.chubur.mineTV.protocol.type.Facing;

/** Determines the picture side of a new screen from the creator's position (PLUGIN_PROMPT §4). */
public final class FacingResolver {

    private FacingResolver() {
    }

    /**
     * For a vertical plane the picture faces the half-space the player stands in; for a horizontal
     * plane it faces {@code UP} if the player's eyes are above the plane, otherwise {@code DOWN}.
     * When several axes are one block thick (e.g. a 1×N column or 1×1), the thin axis along which
     * the player is farthest from the centre is taken as the plane normal.
     *
     * @param box  screen box (must be flat)
     * @param eyeX player eye x
     * @param eyeY player eye y
     * @param eyeZ player eye z
     * @return the facing
     */
    public static Facing resolve(Cuboid box, double eyeX, double eyeY, double eyeZ) {
        double rx = eyeX - box.centerX();
        double ry = eyeY - box.centerY();
        double rz = eyeZ - box.centerZ();
        double best = -1;
        Facing result = Facing.UP;
        if (box.sizeY() == 1) {
            best = Math.abs(ry);
            result = ry >= 0 ? Facing.UP : Facing.DOWN;
        }
        if (box.sizeX() == 1 && Math.abs(rx) > best) {
            best = Math.abs(rx);
            result = rx >= 0 ? Facing.EAST : Facing.WEST;
        }
        if (box.sizeZ() == 1 && Math.abs(rz) > best) {
            result = rz >= 0 ? Facing.SOUTH : Facing.NORTH;
        }
        return result;
    }

    /**
     * Width and height of the picture rectangle for limit checks: for walls the horizontal extent
     * and the vertical extent, for floors/ceilings the x and z extents.
     *
     * @param box    screen box
     * @param facing facing
     * @return {@code [width, height]}
     */
    public static int[] pictureSize(Cuboid box, Facing facing) {
        return switch (facing) {
            case UP, DOWN -> new int[] {box.sizeX(), box.sizeZ()};
            case NORTH, SOUTH -> new int[] {box.sizeX(), box.sizeY()};
            case EAST, WEST -> new int[] {box.sizeZ(), box.sizeY()};
        };
    }
}
