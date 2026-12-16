package org.chubur.mineTV.sync;

/**
 * Client-side server-clock estimate (PROTOCOL.md §7).
 *
 * <p>The client clock is a monotonic millisecond clock (never wall time). For each pong:
 * {@code rtt = now - echoed}, {@code offset = serverTimeMs + rtt/2 - now}. The last {@value #WINDOW}
 * samples are kept; the offset of the sample with the lowest RTT is the target. The applied offset moves
 * towards the target by {@value #SMOOTHING} of the error, at most {@value #MAX_STEP_MS} ms per update, unless the error exceeds
 * {@value #JUMP_THRESHOLD_MS} ms, in which case it jumps.
 *
 * <p>Thread-safe: pongs arrive on the network thread, readers are media threads.
 */
public final class ClockSync {
    public static final int WINDOW = 8;
    public static final double MAX_STEP_MS = 50.0;
    public static final double JUMP_THRESHOLD_MS = 1000.0;
    /**
     * Fraction of the remaining error applied per update. The min-RTT sample changes as the window slides,
     * and each change carries that sample's path asymmetry; low-pass filtering keeps that noise out of the
     * playback timeline while still converging in a few pings.
     */
    public static final double SMOOTHING = 0.25;

    private final double[] offsets = new double[WINDOW];
    private final double[] rtts = new double[WINDOW];
    private int count;
    private int next;

    private volatile boolean synced;
    private volatile double offsetMs;
    private volatile double bestRttMs = Double.NaN;

    /** Monotonic client clock in milliseconds (with sub-millisecond precision). */
    public static double monotonicMs() {
        return System.nanoTime() / 1_000_000.0;
    }

    /**
     * Processes a pong.
     *
     * @param echoedNanos {@code clientMonotonicNanos} echoed by the server
     * @param serverTimeMs server wall clock at the time it answered
     * @param nowNanos client monotonic nanos when the pong was received
     */
    public synchronized void onPong(long echoedNanos, long serverTimeMs, long nowNanos) {
        double rttMs = (nowNanos - echoedNanos) / 1_000_000.0;
        if (rttMs < 0 || rttMs > 60_000) {
            return; // corrupted or ancient echo
        }
        double nowMs = nowNanos / 1_000_000.0;
        double sampleOffset = serverTimeMs + rttMs / 2.0 - nowMs;
        offsets[next] = sampleOffset;
        rtts[next] = rttMs;
        next = (next + 1) % WINDOW;
        count = Math.min(count + 1, WINDOW);

        int best = 0;
        for (int i = 1; i < count; i++) {
            if (rtts[i] < rtts[best]) {
                best = i;
            }
        }
        double target = offsets[best];
        bestRttMs = rtts[best];

        if (!synced) {
            offsetMs = target;
            synced = true;
            return;
        }
        double error = target - offsetMs;
        if (Math.abs(error) > JUMP_THRESHOLD_MS) {
            offsetMs = target;
        } else {
            offsetMs += Math.max(-MAX_STEP_MS, Math.min(MAX_STEP_MS, error * SMOOTHING));
        }
    }

    public boolean isSynced() {
        return synced;
    }

    /** Current applied offset: {@code serverNow = clientNow + offset}. */
    public double offsetMs() {
        return offsetMs;
    }

    /** RTT of the sample the offset is derived from; NaN before the first sample. */
    public double bestRttMs() {
        return bestRttMs;
    }

    public double serverNowMs(double clientNowMs) {
        return clientNowMs + offsetMs;
    }

    public double serverNowMs() {
        return serverNowMs(monotonicMs());
    }

    public synchronized void reset() {
        count = 0;
        next = 0;
        synced = false;
        offsetMs = 0;
        bestRttMs = Double.NaN;
    }
}
