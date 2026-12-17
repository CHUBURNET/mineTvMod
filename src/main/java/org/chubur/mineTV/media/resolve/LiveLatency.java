package org.chubur.mineTV.media.resolve;

/**
 * The latency a live HLS stream is shown at ({@code PDT = serverNow − latency}). Every client computes it on its
 * own, so the rule is built to give the same value on all of them:
 * <ul>
 *   <li>the input is the stream's <em>publication delay</em> (how long after its PDT end a segment appears in the
 *       playlist, {@link HlsResolver#publishDelayMs}) measured against server time — not the lag of one playlist
 *       snapshot, which also holds the 0…1 segment phase of the moment it was fetched;</li>
 *   <li>when the delay matters at all, the result is rounded up to a multiple of {@link #STEP_MS}, so small
 *       measurement differences between clients land on the same value;</li>
 *   <li>once chosen for a stream, a value only grows when it must (the target would leave the playlist) and only
 *       shrinks when the new requirement is at least {@link #SHRINK_MS} lower ({@link #sticky}).</li>
 * </ul>
 * Streams whose playlist is not late keep the configured target.
 */
public final class LiveLatency {

    /** Grid of latencies that cover a publication delay. */
    public static final long STEP_MS = 5_000;
    /** Room for download and decoder start on top of delay + one segment. */
    public static final long MARGIN_MS = 1_500;
    /** A chosen latency shrinks only when the requirement fell by at least this much. */
    public static final long SHRINK_MS = 10_000;

    private LiveLatency() {
    }

    /**
     * @param targetMs       the minimum: 8 s on SHARED and BROADCAST screens, the client's {@code liveLatencyTarget} on LOCAL ones
     * @param segmentMs      typical segment duration (0 unknown)
     * @param publishDelayMs publication delay on the server clock (≤ 0: none or unknown)
     * @return the configured target and at least three segments; if the newest segment can be older than that
     *         ({@code delay + segment + margin}), that requirement rounded up to {@link #STEP_MS}
     */
    public static long required(long targetMs, long segmentMs, long publishDelayMs) {
        long base = Math.max(targetMs, 3 * segmentMs);
        if (publishDelayMs <= 0) {
            return base;
        }
        // the newest segment ends `delay` before now just after it appears and `delay + segment` just before
        // the next one does: the target must stay behind that
        long need = publishDelayMs + Math.max(segmentMs, 1000) + MARGIN_MS;
        if (need <= base) {
            return base;
        }
        return Math.max(base, (need + STEP_MS - 1) / STEP_MS * STEP_MS);
    }

    /**
     * @param previous the latency chosen for this stream before (≤ 0: none)
     * @param required {@link #required} now
     * @return {@code previous} unless the requirement exceeds it or fell by at least {@link #SHRINK_MS}
     */
    public static long sticky(long previous, long required) {
        if (previous <= 0 || required > previous || required <= previous - SHRINK_MS) {
            return required;
        }
        return previous;
    }
}
