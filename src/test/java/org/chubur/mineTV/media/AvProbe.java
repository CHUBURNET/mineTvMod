package org.chubur.mineTV.media;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.chubur.mineTV.media.player.AudioOutput;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.chubur.mineTV.media.player.VideoFrame;

/**
 * Measures content A/V alignment as the engine delivers it: the brightness of every shown frame against its
 * pts, and the loudness of every 5 ms of decoded audio against its media time. For sync-test material (a white
 * flash together with a beep) the offset of matching onsets is the A/V offset the viewer gets, not counting
 * the display lateness the player reports separately in its A/V statistics.
 */
final class AvProbe {

    private static final long BLOCK_US = 5_000;

    private final List<long[]> luma = new ArrayList<>(); // {ptsUs, mean luma 0..255}
    private final List<long[]> loud = new ArrayList<>(); // {mediaUs, rms}

    /** Output factory: a silent real-time output that also records loudness. */
    AudioOutput.Factory factory() {
        return (rate, channels, gen) -> new Recording(new SilentAudioOutput(rate, 1_000_000, System::nanoTime, gen),
                rate, channels);
    }

    /** @return the mean luma (0..255) over all probed frames, 0 when none */
    double meanLuma() {
        synchronized (luma) {
            return luma.stream().mapToLong(e -> e[1]).average().orElse(0);
        }
    }

    /** Writes the luma/white/loudness series as CSV (diagnostics). */
    void dump(java.nio.file.Path file) throws java.io.IOException {
        StringBuilder sb = new StringBuilder("kind,t_us,value\n");
        synchronized (luma) {
            for (long[] e : luma) {
                sb.append("luma,").append(e[0]).append(',').append(e[1]).append('\n');
            }
            for (long[] e : white) {
                sb.append("white,").append(e[0]).append(',').append(e[1]).append('\n');
            }
        }
        synchronized (loud) {
            for (long[] e : loud) {
                sb.append("rms,").append(e[0]).append(',').append(e[1]).append('\n');
            }
        }
        java.nio.file.Files.writeString(file, sb);
    }

    private final List<long[]> white = new ArrayList<>(); // {ptsUs, permille of near-white pixels}

    void frame(VideoFrame f) {
        ByteBuffer px = f.pixels();
        int w = f.width();
        int h = f.height();
        long sum = 0;
        int n = 0;
        int bright = 0;
        int base = px.position();
        for (int y = 0; y < h; y += 8) {
            for (int x = 0; x < w; x += 8) {
                int i = base + y * f.stride() + x * 4;
                int r = px.get(i) & 0xFF;
                int g = px.get(i + 1) & 0xFF;
                int b = px.get(i + 2) & 0xFF;
                int y8 = (r * 299 + g * 587 + b * 114) / 1000;
                sum += y8;
                if (y8 >= 200) {
                    bright++;
                }
                n++;
            }
        }
        synchronized (luma) {
            luma.add(new long[] {f.ptsUs(), n == 0 ? 0 : sum / n});
            white.add(new long[] {f.ptsUs(), n == 0 ? 0 : bright * 1000L / n});
        }
    }

    /** Result of matching flash onsets to beep onsets. */
    record Offsets(int flashes, int beeps, int matched, double medianMs, double minMs, double maxMs) {
        String format() {
            return matched == 0 ? "no matching flash/beep (" + flashes + " flashes, " + beeps + " beeps)"
                    : String.format("%d pairs, video−audio median %+.1f ms (min %+.1f, max %+.1f)", matched,
                    medianMs, minMs, maxMs);
        }
    }

    /** Matches each flash onset to the nearest beep onset within ±400 ms. */
    Offsets offsets() {
        List<Long> flashes;
        List<Long> beeps;
        synchronized (luma) {
            flashes = onsets(white, 300_000); // near-white area: also catches a flashing box, not only full frames
        }
        synchronized (loud) {
            beeps = onsets(loud, 300_000);
        }
        List<Double> d = new ArrayList<>();
        for (long f : flashes) {
            long best = Long.MAX_VALUE;
            for (long b : beeps) {
                if (Math.abs(f - b) < Math.abs(best)) {
                    best = f - b;
                }
            }
            if (Math.abs(best) <= 400_000) {
                d.add(best / 1000.0);
            }
        }
        if (d.isEmpty()) {
            return new Offsets(flashes.size(), beeps.size(), 0, 0, 0, 0);
        }
        double[] a = d.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return new Offsets(flashes.size(), beeps.size(), a.length, a[a.length / 2], a[0], a[a.length - 1]);
    }

    /** Upward crossings of the midpoint between the 10th and 99th percentile, at least {@code gapUs} apart. */
    static List<Long> onsets(List<long[]> series, long gapUs) {
        List<Long> out = new ArrayList<>();
        if (series.size() < 10) {
            return out;
        }
        List<long[]> s = new ArrayList<>(series);
        s.sort((x, y) -> Long.compare(x[0], y[0]));
        long[] v = s.stream().mapToLong(e -> e[1]).sorted().toArray();
        long lo = v[v.length / 10];
        long hi = v[Math.min(v.length - 1, v.length * 99 / 100)];
        if (hi - lo < Math.max(10, hi / 5)) {
            return out; // no distinct events
        }
        long mid = (lo + hi) / 2;
        boolean above = true;
        long last = Long.MIN_VALUE / 2;
        for (long[] e : s) {
            if (!above && e[1] >= mid && e[0] - last >= gapUs) {
                out.add(e[0]);
                last = e[0];
            }
            above = e[1] >= mid;
        }
        return out;
    }

    private final class Recording implements AudioOutput {
        private final AudioOutput out;
        private final int rate;
        private final int channels;

        Recording(AudioOutput out, int rate, int channels) {
            this.out = out;
            this.rate = rate;
            this.channels = channels;
        }

        @Override
        public boolean write(ByteBuffer pcm, int frames, long ptsUs, long mediaUs, int generation)
                throws InterruptedException {
            ByteBuffer b = pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            int blockFrames = (int) (rate * BLOCK_US / 1_000_000);
            int start = b.position();
            List<long[]> add = new ArrayList<>();
            for (int f0 = 0; f0 + blockFrames <= frames; f0 += blockFrames) {
                double sq = 0;
                for (int f = f0; f < f0 + blockFrames; f++) {
                    int s = b.getShort(start + (f * channels) * 2);
                    sq += (double) s * s;
                }
                long t = ptsUs + Math.round(f0 * (double) mediaUs / frames);
                add.add(new long[] {t, Math.round(Math.sqrt(sq / blockFrames))});
            }
            synchronized (loud) {
                loud.addAll(add);
            }
            return out.write(pcm, frames, ptsUs, mediaUs, generation);
        }

        @Override
        public void endOfStream(int generation) {
            out.endOfStream(generation);
        }

        @Override
        public Position position() {
            return out.position();
        }

        @Override
        public long bufferedUs() {
            return out.bufferedUs();
        }

        @Override
        public void setPaused(boolean paused) {
            out.setPaused(paused);
        }

        @Override
        public void flush(int generation) {
            out.flush(generation);
        }

        @Override
        public void setGain(float gain) {
            out.setGain(gain);
        }

        @Override
        public boolean drained() {
            return out.drained();
        }

        @Override
        public void close() {
            out.close();
        }
    }

    @Override
    public String toString() {
        return Arrays.toString(new int[] {luma.size(), loud.size()});
    }
}
