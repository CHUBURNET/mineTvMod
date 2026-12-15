package org.chubur.mineTV.media.player;

/**
 * Turns a stepwise clock source (OpenAL reports its play offset in mixer-period steps of 10–25 ms) into a
 * smooth, monotonic media clock: between samples it extrapolates with the monotonic system clock at the
 * playback speed; each new sample pulls the extrapolation towards it by a small fraction (slew), and a
 * difference larger than {@code hardResetUs} snaps to the measurement (seek, underrun, device change).
 * The returned value never goes backwards except on a snap.
 */
public final class SmoothedClock {

    /** "Not running" marker. */
    public static final long NONE = Long.MIN_VALUE;

    private final long hardResetUs;
    private final double gain;
    private long anchorUs = NONE;
    private long anchorNanos;
    private long lastReturned = NONE;
    private double speed = 1.0;
    private boolean frozen;

    /**
     * @param hardResetUs error above which the clock snaps to the measurement
     * @param gain        fraction of the error corrected per sample (0..1)
     */
    public SmoothedClock(long hardResetUs, double gain) {
        this.hardResetUs = hardResetUs;
        this.gain = gain;
    }

    /** Sets the playback speed used for extrapolation. */
    public void setSpeed(double speed) {
        this.speed = speed;
    }

    /**
     * Feeds a measurement and returns the smoothed clock.
     *
     * @param measuredUs measured media position, or {@link #NONE}
     * @param advancing  whether the source is currently advancing (playing, not starved, not paused)
     * @param nowNanos   {@link System#nanoTime()}
     * @return the clock in µs, or {@link #NONE}
     */
    public long update(long measuredUs, boolean advancing, long nowNanos) {
        if (measuredUs == NONE) {
            reset();
            return NONE;
        }
        if (!advancing) {
            // Frozen source: report the measurement itself and restart extrapolation from it later.
            anchorUs = measuredUs;
            anchorNanos = nowNanos;
            lastReturned = measuredUs;
            frozen = true;
            return measuredUs;
        }
        if (anchorUs == NONE || frozen) {
            frozen = false;
            anchorUs = measuredUs;
            anchorNanos = nowNanos;
            lastReturned = measuredUs;
            return measuredUs;
        }
        long predicted = predict(nowNanos);
        long error = measuredUs - predicted;
        if (Math.abs(error) > hardResetUs) {
            anchorUs = measuredUs;
            anchorNanos = nowNanos;
            lastReturned = measuredUs;
            return measuredUs;
        }
        anchorUs = predicted + Math.round(error * gain);
        anchorNanos = nowNanos;
        long value = Math.max(anchorUs, lastReturned);
        lastReturned = value;
        return value;
    }

    private long predict(long nowNanos) {
        return anchorUs + Math.round((nowNanos - anchorNanos) / 1000.0 * speed);
    }

    /** Forgets all state (seek, close). */
    public void reset() {
        anchorUs = NONE;
        lastReturned = NONE;
        frozen = false;
    }
}
