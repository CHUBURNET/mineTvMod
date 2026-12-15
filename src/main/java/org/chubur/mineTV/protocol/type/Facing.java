package org.chubur.mineTV.protocol.type;

/**
 * Side of a screen the picture is shown on. Same order as Minecraft {@code Direction}.
 * <p>The declaration order is the wire ordinal (PROTOCOL.md §3): never reorder, only append.
 */
public enum Facing {
    DOWN(0, -1, 0), UP(0, 1, 0), NORTH(0, 0, -1), SOUTH(0, 0, 1), WEST(-1, 0, 0), EAST(1, 0, 0);

    private final int dx;
    private final int dy;
    private final int dz;

    Facing(int dx, int dy, int dz) {
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
    }

    /** @return x component of the unit normal */
    public int dx() {
        return dx;
    }

    /** @return y component of the unit normal */
    public int dy() {
        return dy;
    }

    /** @return z component of the unit normal */
    public int dz() {
        return dz;
    }

    /** @return the facing pointing the other way */
    public Facing opposite() {
        return switch (this) {
            case DOWN -> UP;
            case UP -> DOWN;
            case NORTH -> SOUTH;
            case SOUTH -> NORTH;
            case WEST -> EAST;
            case EAST -> WEST;
        };
    }
}
