package org.chubur.mineTV.server.screen;

/** Pure ray / box intersection used to find the screen a player is looking at, without world access. */
public final class RayCaster {

    private RayCaster() {
    }

    /**
     * Slab test of a ray against the outer surface of a block box.
     *
     * @param box     box
     * @param ox      origin x
     * @param oy      origin y
     * @param oz      origin z
     * @param dx      direction x (need not be normalised; distance is in units of the direction length)
     * @param dy      direction y
     * @param dz      direction z
     * @param maxDist max distance along the ray
     * @return distance to the entry point, or {@code -1} if there is no hit within {@code maxDist}
     */
    public static double intersect(Cuboid box, double ox, double oy, double oz, double dx, double dy, double dz,
                                   double maxDist) {
        double tMin = 0;
        double tMax = maxDist;
        double[] o = {ox, oy, oz};
        double[] d = {dx, dy, dz};
        double[] min = {box.minX(), box.minY(), box.minZ()};
        double[] max = {box.maxX() + 1, box.maxY() + 1, box.maxZ() + 1};
        for (int i = 0; i < 3; i++) {
            if (Math.abs(d[i]) < 1e-12) {
                if (o[i] < min[i] || o[i] > max[i]) {
                    return -1;
                }
                continue;
            }
            double t1 = (min[i] - o[i]) / d[i];
            double t2 = (max[i] - o[i]) / d[i];
            if (t1 > t2) {
                double t = t1;
                t1 = t2;
                t2 = t;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) {
                return -1;
            }
        }
        return tMin;
    }
}
