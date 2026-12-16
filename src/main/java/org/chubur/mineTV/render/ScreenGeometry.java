package org.chubur.mineTV.render;

import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.type.Facing;

/**
 * World-space rectangle of a screen's picture side. {@code origin} is the bottom-left corner as seen by a
 * viewer standing in front of the {@code facing} side, {@code right}/{@code up} are unit axes and
 * {@code width}/{@code height} the size in blocks. For floor and ceiling screens the picture's top points north.
 * A rotation (PROTOCOL.md §11.1) turns this frame in quarter turns clockwise as seen by the viewer, so after
 * one turn the picture's top lies along the former right axis and {@code width}/{@code height} swap; fit,
 * overlays and hit tests then work in the turned frame without knowing about the rotation.
 */
public record ScreenGeometry(double ox, double oy, double oz,
                             int rx, int ry, int rz,
                             int ux, int uy, int uz,
                             int nx, int ny, int nz,
                             double width, double height) {

    /** Builds the unrotated rectangle of a screen's block box (inclusive block coordinates). */
    public static ScreenGeometry of(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, Facing facing) {
        return of(minX, minY, minZ, maxX, maxY, maxZ, facing, 0);
    }

    /**
     * Builds the rectangle of a screen's block box (inclusive block coordinates).
     *
     * @param rotation picture rotation in quarter turns clockwise, seen from the {@code facing} side
     */
    public static ScreenGeometry of(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, Facing facing,
                                    int rotation) {
        int nx = facing.dx();
        int ny = facing.dy();
        int nz = facing.dz();
        // Picture "up": world up for walls, north for floors and ceilings.
        int ux = 0;
        int uy = ny == 0 ? 1 : 0;
        int uz = ny == 0 ? 0 : -1;
        // right = forward × up, forward = −normal (the viewer looks at the face).
        int fx = -nx;
        int fy = -ny;
        int fz = -nz;
        int rx = fy * uz - fz * uy;
        int ry = fz * ux - fx * uz;
        int rz = fx * uy - fy * ux;
        // Clockwise quarter turn: the top moves onto the right axis, the right axis onto the old bottom.
        for (int k = Math.floorMod(rotation, 4); k > 0; k--) {
            int tx = ux;
            int ty = uy;
            int tz = uz;
            ux = rx;
            uy = ry;
            uz = rz;
            rx = -tx;
            ry = -ty;
            rz = -tz;
        }
        double[] lo = {minX, minY, minZ};
        double[] hi = {maxX + 1, maxY + 1, maxZ + 1};
        int[] r = {rx, ry, rz};
        int[] u = {ux, uy, uz};
        int[] n = {nx, ny, nz};
        double[] o = new double[3];
        double width = 0;
        double height = 0;
        for (int a = 0; a < 3; a++) {
            if (r[a] != 0) {
                o[a] = r[a] > 0 ? lo[a] : hi[a];
                width = hi[a] - lo[a];
            } else if (u[a] != 0) {
                o[a] = u[a] > 0 ? lo[a] : hi[a];
                height = hi[a] - lo[a];
            } else {
                o[a] = n[a] > 0 ? hi[a] : lo[a]; // the face plane on the picture side
            }
        }
        return new ScreenGeometry(o[0], o[1], o[2], rx, ry, rz, ux, uy, uz, nx, ny, nz, width, height);
    }

    /** Builds the rectangle of a screen. */
    public static ScreenGeometry of(ScreenData d) {
        return of(d.minX(), d.minY(), d.minZ(), d.maxX(), d.maxY(), d.maxZ(), d.facing(), d.rotation());
    }

    /**
     * @param s      0..1 from left to right
     * @param t      0..1 from bottom to top
     * @param offset distance in front of the face
     * @return world coordinates {x, y, z}
     */
    public double[] point(double s, double t, double offset) {
        return new double[] {
                ox + rx * s * width + ux * t * height + nx * offset,
                oy + ry * s * width + uy * t * height + ny * offset,
                oz + rz * s * width + uz * t * height + nz * offset};
    }

    /** @return the point of the picture rectangle nearest to {@code x, y, z} (world coordinates) */
    public double[] nearestPoint(double x, double y, double z) {
        double dx = x - ox;
        double dy = y - oy;
        double dz = z - oz;
        double s = Math.clamp((dx * rx + dy * ry + dz * rz) / width, 0, 1);
        double t = Math.clamp((dx * ux + dy * uy + dz * uz) / height, 0, 1);
        return point(s, t, 0);
    }

    /** @return squared distance from a point to the nearest point of the picture rectangle */
    public double distanceSq(double x, double y, double z) {
        double[] p = nearestPoint(x, y, z);
        double ex = x - p[0];
        double ey = y - p[1];
        double ez = z - p[2];
        return ex * ex + ey * ey + ez * ez;
    }

    /** @return whether the point is on the picture side of the face plane */
    public boolean inFront(double x, double y, double z) {
        return (x - ox) * nx + (y - oy) * ny + (z - oz) * nz > 0;
    }

    /**
     * Intersects a ray with the picture rectangle, from the front side only.
     *
     * @return distance along the (unit) direction to the hit, or {@code -1} when the ray misses
     */
    public double rayHit(double x, double y, double z, double dx, double dy, double dz) {
        double denom = dx * nx + dy * ny + dz * nz;
        if (denom >= 0 || !inFront(x, y, z)) {
            return -1; // parallel, looking away from the face, or behind it
        }
        double dist = -((x - ox) * nx + (y - oy) * ny + (z - oz) * nz) / denom;
        double hx = x + dx * dist - ox;
        double hy = y + dy * dist - oy;
        double hz = z + dz * dist - oz;
        double s = (hx * rx + hy * ry + hz * rz) / width;
        double t = (hx * ux + hy * uy + hz * uz) / height;
        return s >= 0 && s <= 1 && t >= 0 && t <= 1 ? dist : -1;
    }
}
