package org.chubur.mineTV.media.player;

import java.util.Arrays;

/**
 * A/V offset statistics. For every newly presented video frame the render thread records
 * {@code frame PTS − master clock} at the moment of presentation (positive = video early). A window is
 * summarised (mean, p95 of |offset|, max |offset|) and reset, normally once per second, for the debug log
 * and the debug overlay. Thread-confined to the render thread.
 */
public final class AvSyncStats {

    /** Summary of one window, all times in µs. */
    public record Window(int frames, long meanUs, long p95AbsUs, long maxAbsUs, long dropped) {
        /** @return a compact log form in milliseconds */
        public String format() {
            return String.format(java.util.Locale.ROOT, "frames=%d drop=%d offset mean=%+.1fms p95|.|=%.1fms max|.|=%.1fms",
                    frames, dropped, meanUs / 1000.0, p95AbsUs / 1000.0, maxAbsUs / 1000.0);
        }
    }

    private long[] samples = new long[128];
    private int count;
    private long droppedAtStart;

    /** Records the offset of one presented frame. */
    public void record(long offsetUs) {
        if (count == samples.length) {
            samples = Arrays.copyOf(samples, count * 2);
        }
        samples[count++] = offsetUs;
    }

    /**
     * Summarises and resets the window.
     *
     * @param droppedTotal running total of dropped frames (from the frame queue)
     */
    public Window drain(long droppedTotal) {
        long dropped = droppedTotal - droppedAtStart;
        droppedAtStart = droppedTotal;
        if (count == 0) {
            return new Window(0, 0, 0, 0, dropped);
        }
        long sum = 0;
        long[] abs = new long[count];
        long max = 0;
        for (int i = 0; i < count; i++) {
            sum += samples[i];
            abs[i] = Math.abs(samples[i]);
            max = Math.max(max, abs[i]);
        }
        Arrays.sort(abs);
        int idx = (int) Math.ceil(0.95 * count) - 1;
        Window w = new Window(count, Math.round((double) sum / count), abs[Math.max(0, idx)], max, dropped);
        count = 0;
        return w;
    }

    /**
     * Accumulates windows into a whole-run summary (used by the auto-test report).
     */
    public static final class Total {
        private long frames;
        private double weightedMean;
        private long maxAbs;
        private long dropped;
        private final long[] p95s = new long[4096];
        private int windows;

        /** Adds one window. */
        public void add(Window w) {
            if (w.frames() > 0) {
                weightedMean = (weightedMean * frames + (double) w.meanUs() * w.frames()) / (frames + w.frames());
                frames += w.frames();
                maxAbs = Math.max(maxAbs, w.maxAbsUs());
                if (windows < p95s.length) {
                    p95s[windows++] = w.p95AbsUs();
                }
            }
            dropped += w.dropped();
        }

        /** @return a one-line summary in milliseconds */
        public String format() {
            long[] sorted = Arrays.copyOf(p95s, windows);
            Arrays.sort(sorted);
            long worstP95 = windows == 0 ? 0 : sorted[windows - 1];
            long medianP95 = windows == 0 ? 0 : sorted[windows / 2];
            return String.format(java.util.Locale.ROOT,
                    "frames=%d drop=%d offset mean=%+.1fms max|.|=%.1fms window-p95 median=%.1fms worst=%.1fms",
                    frames, dropped, weightedMean / 1000.0, maxAbs / 1000.0, medianP95 / 1000.0, worstP95 / 1000.0);
        }

        public long maxAbsUs() {
            return maxAbs;
        }

        /** @return frame-weighted mean offset in µs */
        public long meanUs() {
            return Math.round(weightedMean);
        }

        public long frames() {
            return frames;
        }
    }
}
