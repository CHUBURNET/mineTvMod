package org.chubur.mineTV.sync;

/** §7 ping cadence: every 2 s for the first 10 s after join, then every 15 s. */
public final class ClockPingSchedule {
    public static final long FAST_INTERVAL_MS = 2_000;
    public static final long FAST_PHASE_MS = 10_000;
    public static final long SLOW_INTERVAL_MS = 15_000;

    private final double startMs;
    private double nextPingMs;

    public ClockPingSchedule(double startMs) {
        this.startMs = startMs;
        this.nextPingMs = startMs;
    }

    /** Returns true when a ping is due at {@code nowMs} and schedules the following one. */
    public boolean poll(double nowMs) {
        if (nowMs < nextPingMs) {
            return false;
        }
        long interval = (nowMs - startMs) < FAST_PHASE_MS ? FAST_INTERVAL_MS : SLOW_INTERVAL_MS;
        nextPingMs = nowMs + interval;
        return true;
    }
}
