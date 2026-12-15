package org.chubur.mineTV.render;

/**
 * The camera's view volume as a pyramid (MOD_PROMPT §6, frustum culling for decoding): a screen is in view
 * when its picture side faces the camera and part of its rectangle lies inside the pyramid, widened by a
 * margin so a screen at the edge of the view is not toggled by small head movements.
 *
 * @param ex   eye x
 * @param ey   eye y
 * @param ez   eye z
 * @param f    unit forward vector
 * @param r    unit right vector
 * @param u    unit up vector
 * @param tanH tangent of half the horizontal opening, margin included
 * @param tanV tangent of half the vertical opening, margin included
 */
public record ViewCone(double ex, double ey, double ez, double[] f, double[] r, double[] u, double tanH,
                       double tanV) {

    /** Sample positions on the rectangle (a 5×5 grid: corners, edges, inside), as fractions. */
    private static final double[] SAMPLES = {0, 0.25, 0.5, 0.75, 1};

    /**
     * @param eye       eye position
     * @param forward   view direction (need not be unit length)
     * @param vfovDeg   vertical field of view in degrees
     * @param aspect    viewport width / height
     * @param marginDeg extra degrees added to each half-opening
     */
    public static ViewCone of(double[] eye, double[] forward, double vfovDeg, double aspect, double marginDeg) {
        double[] f = normalize(forward);
        double[] worldUp = Math.abs(f[1]) > 0.999 ? new double[] {0, 0, 1} : new double[] {0, 1, 0};
        double[] r = normalize(cross(f, worldUp));
        double[] u = cross(r, f);
        double halfV = Math.toRadians(vfovDeg / 2);
        double halfH = Math.atan(Math.tan(halfV) * aspect);
        double m = Math.toRadians(marginDeg);
        return new ViewCone(eye[0], eye[1], eye[2], f, r, u, Math.tan(Math.min(halfH + m, Math.toRadians(89))),
                Math.tan(Math.min(halfV + m, Math.toRadians(89))));
    }

    /** @return whether a world point lies inside the view pyramid */
    public boolean contains(double x, double y, double z) {
        double dx = x - ex;
        double dy = y - ey;
        double dz = z - ez;
        double depth = dx * f[0] + dy * f[1] + dz * f[2];
        if (depth <= 0.05) {
            return false;
        }
        double side = dx * r[0] + dy * r[1] + dz * r[2];
        double up = dx * u[0] + dy * u[1] + dz * u[2];
        return Math.abs(side) <= depth * tanH && Math.abs(up) <= depth * tanV;
    }

    /** @return whether the picture of {@code g} can be seen: it faces the eye and part of it is in view */
    public boolean sees(ScreenGeometry g) {
        if (!g.inFront(ex, ey, ez)) {
            return false;
        }
        if (g.rayHit(ex, ey, ez, f[0], f[1], f[2]) >= 0) {
            return true; // looking straight at it (a wall seen from close by has all samples outside)
        }
        for (double s : SAMPLES) {
            for (double t : SAMPLES) {
                double[] p = g.point(s, t, 0);
                if (contains(p[0], p[1], p[2])) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static double[] normalize(double[] v) {
        double l = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return l == 0 ? new double[] {0, 0, 1} : new double[] {v[0] / l, v[1] / l, v[2] / l};
    }
}
