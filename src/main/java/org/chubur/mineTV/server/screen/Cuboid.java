package org.chubur.mineTV.server.screen;

/**
 * Inclusive integer block box, normalised so that min &lt;= max on every axis.
 *
 * @param minX min x
 * @param minY min y
 * @param minZ min z
 * @param maxX max x
 * @param maxY max y
 * @param maxZ max z
 */
public record Cuboid(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {

    /** Normalises the bounds. */
    public Cuboid {
        if (minX > maxX) {
            int t = minX;
            minX = maxX;
            maxX = t;
        }
        if (minY > maxY) {
            int t = minY;
            minY = maxY;
            maxY = t;
        }
        if (minZ > maxZ) {
            int t = minZ;
            minZ = maxZ;
            maxZ = t;
        }
    }

    /** @return the box spanned by two corner blocks */
    public static Cuboid of(int x1, int y1, int z1, int x2, int y2, int z2) {
        return new Cuboid(x1, y1, z1, x2, y2, z2);
    }

    /** @return extent along x in blocks */
    public int sizeX() {
        return maxX - minX + 1;
    }

    /** @return extent along y in blocks */
    public int sizeY() {
        return maxY - minY + 1;
    }

    /** @return extent along z in blocks */
    public int sizeZ() {
        return maxZ - minZ + 1;
    }

    /** @return number of blocks */
    public long volume() {
        return (long) sizeX() * sizeY() * sizeZ();
    }

    /** @return whether at least one axis is exactly one block thick */
    public boolean isFlat() {
        return sizeX() == 1 || sizeY() == 1 || sizeZ() == 1;
    }

    /** @return whether the block is inside */
    public boolean contains(int x, int y, int z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    /** @return whether the boxes share at least one block */
    public boolean intersects(Cuboid o) {
        return minX <= o.maxX && maxX >= o.minX && minY <= o.maxY && maxY >= o.minY && minZ <= o.maxZ
                && maxZ >= o.minZ;
    }

    /** @return squared distance from a point to the nearest point of the box's outer surface (0 inside) */
    public double distanceSquared(double x, double y, double z) {
        double dx = axisDistance(x, minX, maxX + 1);
        double dy = axisDistance(y, minY, maxY + 1);
        double dz = axisDistance(z, minZ, maxZ + 1);
        return dx * dx + dy * dy + dz * dz;
    }

    private static double axisDistance(double v, double min, double max) {
        if (v < min) {
            return min - v;
        }
        if (v > max) {
            return v - max;
        }
        return 0;
    }

    /** @return min chunk x */
    public int minChunkX() {
        return minX >> 4;
    }

    /** @return max chunk x */
    public int maxChunkX() {
        return maxX >> 4;
    }

    /** @return min chunk z */
    public int minChunkZ() {
        return minZ >> 4;
    }

    /** @return max chunk z */
    public int maxChunkZ() {
        return maxZ >> 4;
    }

    /** @return centre x of the box (block-space, double) */
    public double centerX() {
        return (minX + maxX + 1) / 2.0;
    }

    /** @return centre y */
    public double centerY() {
        return (minY + maxY + 1) / 2.0;
    }

    /** @return centre z */
    public double centerZ() {
        return (minZ + maxZ + 1) / 2.0;
    }
}
