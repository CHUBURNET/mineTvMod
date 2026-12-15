package org.chubur.mineTV.sync;

/**
 * Keeps one player on the server timeline (MOD_PROMPT §4). Fed with {@code drift = playerPosition − target}
 * every client tick, it decides between doing nothing, a smooth rate correction and a re-seek:
 *
 * <ul>
 *   <li>|drift| &lt; 30 ms: nothing (ratio 1);</li>
 *   <li>30 ms ≤ |drift| &lt; 1 s: rate compensation {@code ratio = 1 − drift / 1.5 s}, clamped to ±4 %,
 *       until |drift| &lt; 10 ms (hysteresis, so it does not hunt around the threshold);</li>
 *   <li>|drift| ≥ 1 s: seek (at most once per {@link #SEEK_COOLDOWN_NANOS});</li>
 *   <li>paused: hold; re-seek when off by more than 30 ms (a seek while paused is exact and silent).</li>
 * </ul>
 *
 * The drift is low-pass filtered (τ = 0.25 s) and the ratio is slew-limited (5 % per second), so the
 * correction is click-free and stable despite the ~0.35 s between a ratio change and its effect on the
 * audible clock (the audio already queued in the output). Pure logic, no clocks of its own.
 */
public final class DriftController {

    /** "No measurement" marker (clock not running, e.g. while seeking). */
    public static final long NONE = Long.MIN_VALUE;
    /** Below this, nothing is corrected. */
    public static final long DEAD_BAND_US = 30_000;
    /** A running correction stops below this. */
    public static final long SETTLED_US = 10_000;
    /** At or above this, the player seeks. */
    public static final long SEEK_US = 1_000_000;
    /** Paused players re-seek when off by more than this. */
    public static final long PAUSED_SEEK_US = 30_000;
    /** Rate compensation limit. */
    public static final double MAX_COMPENSATION = 0.04;
    /** Drift that is corrected within one second by the proportional term: ratio deviation = drift / this. */
    public static final double CORRECTION_TIME_US = 1_500_000;
    /** Maximum ratio change per second. */
    public static final double SLEW_PER_SECOND = 0.05;
    /** Minimum time between two seeks. */
    public static final long SEEK_COOLDOWN_NANOS = 2_000_000_000L;
    private static final double FILTER_TAU_S = 0.25;
    private static final double MAX_STEP_S = 0.5;

    /** What the caller has to do. */
    public enum Action { NONE, SEEK }

    /**
     * Result of one update.
     *
     * @param action          NONE or SEEK (to the current target)
     * @param ratio           rate compensation to apply (1 = none)
     * @param filteredDriftUs low-passed drift, {@link #NONE} without measurement
     * @param correcting      whether a rate correction is running
     */
    public record Decision(Action action, double ratio, long filteredDriftUs, boolean correcting) {
    }

    private double filtered = Double.NaN;
    private double ratio = 1.0;
    private boolean correcting;
    private long lastNanos;
    private boolean hasLast;
    private long lastSeekNanos;
    private boolean seeked;

    /**
     * @param driftUs  player position minus target in µs, or {@link #NONE}
     * @param playing  whether the timeline is playing (false = paused: hold position)
     * @param nowNanos monotonic time
     * @return the decision
     */
    public Decision update(long driftUs, boolean playing, long nowNanos) {
        double dt = hasLast ? Math.clamp((nowNanos - lastNanos) / 1e9, 0, MAX_STEP_S) : 0;
        lastNanos = nowNanos;
        hasLast = true;
        if (driftUs == NONE) {
            reset();
            return new Decision(Action.NONE, ratio, NONE, false);
        }
        boolean cooled = !seeked || nowNanos - lastSeekNanos >= SEEK_COOLDOWN_NANOS;
        long abs = Math.abs(driftUs);
        if (!playing) {
            reset();
            if (abs > PAUSED_SEEK_US && cooled) {
                return seek(nowNanos);
            }
            return new Decision(Action.NONE, ratio, driftUs, false);
        }
        if (abs >= SEEK_US && cooled) {
            return seek(nowNanos);
        }
        filtered = Double.isNaN(filtered) ? driftUs : filtered + (driftUs - filtered) * (dt / (FILTER_TAU_S + dt));
        double f = filtered;
        if (!correcting && Math.abs(f) >= DEAD_BAND_US) {
            correcting = true;
        } else if (correcting && Math.abs(f) < SETTLED_US) {
            correcting = false;
        }
        double desired = correcting ? 1.0 - Math.clamp(f / CORRECTION_TIME_US, -MAX_COMPENSATION, MAX_COMPENSATION)
                : 1.0;
        double step = SLEW_PER_SECOND * dt;
        ratio += Math.clamp(desired - ratio, -step, step);
        return new Decision(Action.NONE, ratio, Math.round(f), correcting);
    }

    private Decision seek(long nowNanos) {
        reset();
        seeked = true;
        lastSeekNanos = nowNanos;
        return new Decision(Action.SEEK, ratio, NONE, false);
    }

    /** Forgets the filter and the running correction (seek, pause, new item). */
    public void reset() {
        filtered = Double.NaN;
        ratio = 1.0;
        correcting = false;
    }

    /** @return the current ratio */
    public double ratio() {
        return ratio;
    }
}
