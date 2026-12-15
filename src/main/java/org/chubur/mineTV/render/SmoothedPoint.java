package org.chubur.mineTV.render;

/**
 * Time-smoothed position of a SPATIAL screen's sound source (MOD_PROMPT §5: the nearest point of the screen,
 * smoothed, so a large screen sounds like a wall and walking along it does not make the sound jump). An
 * exponential follower with time constant {@value #TAU_SECONDS} s; a jump larger than {@value #SNAP_BLOCKS}
 * blocks (teleport, first sample) is taken at once.
 */
public final class SmoothedPoint {

    static final double TAU_SECONDS = 0.15;
    static final double SNAP_BLOCKS = 8.0;

    private double x;
    private double y;
    private double z;
    private long lastNanos;
    private boolean valid;

    /**
     * @param tx, ty, tz target point
     * @param nowNanos   monotonic time
     * @return the smoothed point {x, y, z}
     */
    public double[] update(double tx, double ty, double tz, long nowNanos) {
        double ex = tx - x;
        double ey = ty - y;
        double ez = tz - z;
        if (!valid || ex * ex + ey * ey + ez * ez > SNAP_BLOCKS * SNAP_BLOCKS) {
            x = tx;
            y = ty;
            z = tz;
            valid = true;
        } else {
            double dt = Math.max(0, (nowNanos - lastNanos) / 1e9);
            double a = 1 - Math.exp(-dt / TAU_SECONDS);
            x += ex * a;
            y += ey * a;
            z += ez * a;
        }
        lastNanos = nowNanos;
        return new double[] {x, y, z};
    }
}
