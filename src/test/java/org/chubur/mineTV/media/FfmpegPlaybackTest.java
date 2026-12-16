package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.player.AvSyncStats;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.chubur.mineTV.media.player.VideoFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Loads the bundled FFmpeg DLLs (validating versions and struct offsets) and plays a real MP4 through the
 * engine with a silent, real-time audio output, rendering at 60 Hz. Needs windows-x86_64; the media file is
 * passed with {@code -Dminetv.test.media=<path>} (otherwise the playback part is skipped).
 */
class FfmpegPlaybackTest {

    private static Ffmpeg ff;

    @BeforeAll
    static void load() throws Exception {
        assumeTrue(FfmpegLibrary.usesBundled(), "bundled natives are windows-x86_64 only");
        ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
    }

    @Test
    void loadsAndPassesLayoutCheck() {
        String d = FfmpegLibrary.describe(ff);
        assertTrue(d.startsWith("avutil 60."), d);
        assertTrue(ff.pixFmtRgba >= 0 && ff.sampleFmtS16 >= 0);
    }

    @Test
    void missingFileFails() throws Exception {
        MediaPlayer p = new MediaPlayer(ff, "C:/definitely/missing.mp4", MediaPlayer.Options.defaults(0),
                (rate, ch, gen) -> new SilentAudioOutput(rate, 1_000_000, System::nanoTime, gen));
        long end = System.nanoTime() + 5_000_000_000L;
        while (p.state() == MediaPlayer.State.OPENING && System.nanoTime() < end) {
            Thread.sleep(20);
        }
        assertEquals(MediaPlayer.State.FAILED, p.state());
        p.close();
    }

    @Test
    void playsMp4InSyncWithTheAudioClock() throws Exception {
        String media = System.getProperty("minetv.test.media", "");
        assumeTrue(!media.isEmpty() && Files.isRegularFile(Path.of(media)), "no -Dminetv.test.media");
        playAndCheck(media, 0, 4_000);
        playAndCheck(media, 5_000_000, 3_000); // start in the middle: accurate seek
    }

    private static void playAndCheck(String media, long startUs, long seconds) throws Exception {
        MediaPlayer p = new MediaPlayer(ff, media, MediaPlayer.Options.defaults(startUs),
                (rate, ch, gen) -> new SilentAudioOutput(rate, 1_000_000, System::nanoTime, gen));
        AvSyncStats.Total total = new AvSyncStats.Total();
        long first = Long.MIN_VALUE;
        long t0 = System.nanoTime();
        long lastWindow = t0;
        int uploads = 0;
        while (System.nanoTime() - t0 < seconds * 1_000_000L && p.state() != MediaPlayer.State.ENDED) {
            assertTrue(p.state() != MediaPlayer.State.FAILED, p.error());
            long now = System.nanoTime();
            VideoFrame f = p.pollFrame(now);
            if (f != null) {
                if (first == Long.MIN_VALUE) {
                    first = f.ptsUs();
                }
                assertEquals(f.width() * f.height() * 4, f.pixels().remaining());
                uploads++;
                p.releaseFrame(f);
            }
            if (now - lastWindow >= 1_000_000_000L) {
                AvSyncStats.Window w = p.drainStats();
                total.add(w);
                System.out.println("[test A/V] start=" + startUs / 1000 + "ms " + w.format());
                lastWindow = now;
            }
            Thread.sleep(16);
        }
        total.add(p.drainStats());
        System.out.println("[test A/V] start=" + startUs / 1000 + "ms TOTAL " + total.format()
                + " size=" + p.videoWidth() + "x" + p.videoHeight());
        p.close();
        assertTrue(p.hasVideo() && p.hasAudio());
        assertTrue(uploads > seconds / 1000 * 15, "uploads " + uploads);
        assertTrue(Math.abs(first - startUs) <= 100_000, "first frame " + first + " for start " + startUs);
        // 60 Hz polling of a 1 ms-resolution silent clock: every frame must be shown within one interval
        assertTrue(total.maxAbsUs() <= 45_000, total.format());
    }

    /** Polls like a 100 Hz render loop for {@code ms}; returns the pts of the first frame shown, or MIN. */
    private static long pump(MediaPlayer p, long ms) throws InterruptedException {
        long first = Long.MIN_VALUE;
        long end = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < end) {
            assertTrue(p.state() != MediaPlayer.State.FAILED, p.error());
            VideoFrame f = p.pollFrame(System.nanoTime());
            if (f != null) {
                if (first == Long.MIN_VALUE) {
                    first = f.ptsUs();
                }
                p.releaseFrame(f);
            }
            Thread.sleep(10);
        }
        return first;
    }

    /** Pumps until the clock runs after a seek; returns {clock at start, first frame pts, wait ms}. */
    private static long[] awaitRunning(MediaPlayer p) throws InterruptedException {
        long t0 = System.nanoTime();
        long first = Long.MIN_VALUE;
        while (System.nanoTime() - t0 < 5_000_000_000L) {
            assertTrue(p.state() != MediaPlayer.State.FAILED, p.error());
            long now = System.nanoTime();
            VideoFrame f = p.pollFrame(now);
            if (f != null) {
                if (first == Long.MIN_VALUE) {
                    first = f.ptsUs();
                }
                p.releaseFrame(f);
            }
            long c = p.clockUs(now);
            if (c != Long.MIN_VALUE && !p.seeking() && (first != Long.MIN_VALUE || !p.hasVideo())) {
                return new long[] {c, first, (now - t0) / 1_000_000};
            }
            Thread.sleep(2);
        }
        throw new AssertionError("clock did not start after the seek");
    }

    @Test
    void seeksInPlaceChangesSpeedAndCompensates() throws Exception {
        String media = System.getProperty("minetv.test.media", "");
        assumeTrue(!media.isEmpty() && Files.isRegularFile(Path.of(media)), "no -Dminetv.test.media");
        MediaPlayer p = new MediaPlayer(ff, media, MediaPlayer.Options.defaults(0),
                (rate, ch, gen) -> new SilentAudioOutput(rate, 300_000, System::nanoTime, gen));
        try {
            awaitRunning(p);
            pump(p, 800);

            // Forward and backward accurate seeks on the open input.
            for (long target : new long[] {6_000_000, 1_000_000}) {
                int gen = p.generation();
                p.seek(target, false);
                assertEquals(gen + 1, p.generation());
                long[] r = awaitRunning(p);
                System.out.printf("[test seek] target=%dms clock=%dms firstFrame=%dms latency=%dms%n",
                        target / 1000, r[0] / 1000, r[1] / 1000, r[2]);
                assertTrue(Math.abs(r[0] - target) < 60_000, "clock after seek " + r[0]);
                assertTrue(r[1] != Long.MIN_VALUE && Math.abs(r[1] - target) < 100_000, "frame after seek " + r[1]);
                pump(p, 300);
            }

            // Speeds through atempo (0.25 needs two chained instances).
            for (double speed : new double[] {2.0, 0.5, 0.25, 1.0}) {
                p.setSpeed(speed, false);
                awaitRunning(p);
                long c0 = p.clockUs(System.nanoTime());
                long w0 = System.nanoTime();
                pump(p, 1500);
                long c1 = p.clockUs(System.nanoTime());
                double wall = (System.nanoTime() - w0) / 1000.0;
                double rate = (c1 - c0) / wall;
                System.out.printf("[test speed] %.2f → measured %.3f%n", speed, rate);
                assertEquals(speed, rate, 0.05 * speed + 0.02, "clock rate at speed " + speed);
            }

            // Rate compensation: +4 % for 3 s; the first ~0.3 s (queued audio) still plays at 1.0.
            p.seek(1_000_000, false);
            awaitRunning(p);
            pump(p, 500);
            long c0 = p.clockUs(System.nanoTime());
            long w0 = System.nanoTime();
            p.setCompensation(1.04);
            pump(p, 3000);
            long c1 = p.clockUs(System.nanoTime());
            double extraMs = ((c1 - c0) - (System.nanoTime() - w0) / 1000.0) / 1000.0;
            System.out.printf("[test compensation] +4%% for 3 s → %+.1f ms%n", extraMs);
            assertTrue(extraMs > 70 && extraMs < 140, "compensation gained " + extraMs + " ms");
            p.setCompensation(1.0);

            // Play to the end, then seek back: the decoders survive end of stream.
            p.seek(p.durationUs() - 400_000, false);
            awaitRunning(p);
            long end = System.nanoTime() + 3_000_000_000L;
            while (p.state() != MediaPlayer.State.ENDED && System.nanoTime() < end) {
                pump(p, 50);
            }
            assertEquals(MediaPlayer.State.ENDED, p.state());
            p.seek(2_000_000, false);
            long[] r = awaitRunning(p);
            assertEquals(MediaPlayer.State.PLAYING, p.state());
            assertTrue(Math.abs(r[0] - 2_000_000) < 60_000, "after end: " + r[0]);

            // A following seek lands on target + elapsed time.
            long req = System.nanoTime();
            p.seek(4_000_000, true);
            r = awaitRunning(p);
            long expected = 4_000_000 + (System.nanoTime() - req) / 1000;
            System.out.printf("[test follow] clock=%dms expected=%dms latency=%dms%n", r[0] / 1000,
                    expected / 1000, r[2]);
            assertTrue(Math.abs(p.clockUs(System.nanoTime()) - expected) < 40_000, "follow seek");
        } finally {
            p.close();
        }
    }
}
