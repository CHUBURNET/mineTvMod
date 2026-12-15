package org.chubur.mineTV.media.player;

/** Timestamp conversion between stream time bases and microseconds. */
public final class TimeBase {

    private TimeBase() {
    }

    /**
     * Converts {@code ts × num/den} seconds to microseconds, rounding to nearest, without overflow for any
     * realistic timestamp (falls back to floating point only when the exact product would overflow).
     */
    public static long toMicros(long ts, int num, int den) {
        if (den == 0) {
            return 0;
        }
        long factor = 1_000_000L * num;
        long hi = Math.multiplyHigh(ts, factor);
        long lo = ts * factor;
        if ((hi == 0 && lo >= 0) || (hi == -1 && lo < 0)) {
            long half = den / 2;
            return lo >= 0 ? (lo + half) / den : -((-lo + half) / den);
        }
        return Math.round(ts * (double) factor / den);
    }
}
