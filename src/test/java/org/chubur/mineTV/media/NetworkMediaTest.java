package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.util.Map;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.player.AvSyncStats;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.VideoFrame;
import org.chubur.mineTV.media.resolve.HlsResolver;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.protocol.type.SourceType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Plays real network sources through resolver → plan → engine. Needs the internet; run with
 * {@code -Dminetv.test.network=true}. Every case prints one {@code [net]} line for the verification table.
 */
class NetworkMediaTest {

    static Ffmpeg ff;

    @BeforeAll
    static void load() throws Exception {
        assumeTrue(Boolean.getBoolean("minetv.test.network"), "network tests need -Dminetv.test.network=true");
        assumeTrue(FfmpegLibrary.usesBundled(), "bundled natives are windows-x86_64 only");
        ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
    }

    static final String APPLE_ADV =
            "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8";
    static final String ELEPHANTS = System.getProperty("minetv.test.scheme", "https") + "://playertest.longtailvideo.com/adaptive/elephants_dream_v4/index.m3u8";
    static final String MUX = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8";
    static final String LIVE_PDT = "https://demo.unified-streaming.com/k8s/live/stable/live.isml/.m3u8";

    /** Summary of one playback run. */
    record Run(long startupMs, int frames, long firstPtsUs, long lastClockUs, AvSyncStats.Total av, AvProbe probe,
               String size, String codecs) {
        String format() {
            return String.format("start %d ms, %d frames, %s, %s, A/V shown−clock %s", startupMs, frames, size, codecs,
                    av.format());
        }
    }

    /** Plays {@code source} for {@code ms} after the first frame, polling like a 60 Hz render loop. */
    static Run play(MediaPlayer.Source source, long startUs, boolean follow, long ms) throws Exception {
        AvProbe probe = new AvProbe();
        MediaPlayer p = new MediaPlayer(ff, source, MediaPlayer.Options.defaults(startUs, follow, 1.0),
                probe.factory());
        try {
            AvSyncStats.Total total = new AvSyncStats.Total();
            long t0 = System.nanoTime();
            long firstAt = 0;
            long firstPts = Long.MIN_VALUE;
            int frames = 0;
            long clock = Long.MIN_VALUE;
            while (true) {
                long now = System.nanoTime();
                assertTrue(p.state() != MediaPlayer.State.FAILED, () -> "failed: " + p.error());
                if (firstAt == 0 && now - t0 > 30_000_000_000L) {
                    throw new AssertionError("no frame within 30 s");
                }
                if (firstAt != 0 && now - firstAt > ms * 1_000_000L || p.state() == MediaPlayer.State.ENDED) {
                    break;
                }
                VideoFrame f = p.pollFrame(now);
                if (f != null) {
                    if (firstAt == 0) {
                        firstAt = now;
                        firstPts = f.ptsUs();
                        p.drainStats(); // count from the first frame on
                    }
                    probe.frame(f);
                    frames++;
                    p.releaseFrame(f);
                }
                long c = p.clockUs(now);
                if (c != Long.MIN_VALUE) {
                    clock = c;
                }
                Thread.sleep(16);
                if (firstAt != 0) {
                    AvSyncStats.Window w = p.drainStats();
                    if (w.maxAbsUs() > 100_000) {
                        long[] b = p.bufferLevels();
                        System.out.printf("[win] t=%.2fs %s buffers v=%.2f a=%.2f out=%.2f state=%s%n",
                                (now - firstAt) / 1e9, w.format(), b[0] / 1e6, b[1] / 1e6, b[2] / 1e6, p.state());
                    }
                    total.add(w);
                }
            }
            return new Run((firstAt - t0) / 1_000_000, frames, firstPts, clock, total, probe,
                    p.videoWidth() + "x" + p.videoHeight(), p.videoCodec() + "+" + p.audioCodec());
        } finally {
            p.close();
            Thread.sleep(Long.getLong("minetv.test.closePause", 0));
        }
    }

    static MediaPlayer.Source sourceOf(PlaybackPlan plan) {
        return new MediaPlayer.Source(plan.videoUrl(), plan.audioUrl(), false, 0, null, plan.headers());
    }

    static void report(String name, String result) {
        System.out.println("[net] " + name + " | " + result);
    }

    @Test
    void appleMultiQualityWithAlternateAudio() throws Exception {
        ResolvedMedia m = HlsResolver.resolve(APPLE_ADV, null, SourceType.HLS, Map.of(), 0);
        report("Apple fMP4: master", m.variants().size() + " variants, " + m.audioTracks().size()
                + " audio renditions, " + m.subtitles().size() + " subtitle tracks, duration " + m.durationMs() / 1000
                + " s");
        for (String q : new String[] {"auto", "480p"}) {
            PlaybackPlan plan = PlaybackPlan.choose(m, q, "default", 1080);
            assertNotNull(plan);
            Run r = play(sourceOf(plan), 0, false, 8_000);
            report("Apple fMP4 quality=" + q, plan.variant().label() + " " + plan.variant().codec() + ", audio "
                    + (plan.audio() == null ? "muxed" : plan.audio().id() + " (separate input)") + "; " + r.format());
            assertTrue(r.frames() > 200, "frames " + r.frames());
            assertTrue(r.av().maxAbsUs() <= 45_000, r.av().format());
        }
        PlaybackPlan plan = PlaybackPlan.choose(m, "auto", "default", 1080);
        Run r = play(sourceOf(plan), 60_000_000, false, 5_000);
        report("Apple fMP4 start at 1:00", "first frame " + r.firstPtsUs() / 1000 + " ms; " + r.format());
        assertTrue(Math.abs(r.firstPtsUs() - 60_000_000) < 150_000, "first " + r.firstPtsUs());
    }

    @Test
    void elephantsDreamLanguages() throws Exception {
        ResolvedMedia m = HlsResolver.resolve(ELEPHANTS, null, SourceType.HLS, Map.of(), 0);
        for (String lang : new String[] {"default", "sp"}) {
            PlaybackPlan plan = PlaybackPlan.choose(m, "auto", lang, 1080);
            assertNotNull(plan);
            Run r = play(sourceOf(plan), 30_000_000, false, 6_000);
            report("Elephants Dream audio=" + lang, plan.variant().label() + ", audio " + plan.audio().name()
                    + " [" + plan.audio().language() + "]; " + r.format());
            assertEquals(lang.equals("sp") ? "Spanish" : "English", plan.audio().name());
            assertTrue(r.frames() > 100);
        }
    }

    @Test
    void muxQualities() throws Exception {
        ResolvedMedia m = HlsResolver.resolve(MUX, null, SourceType.HLS, Map.of(), 0);
        StringBuilder qs = new StringBuilder();
        m.variants().forEach(v -> qs.append(v.label()).append(' '));
        for (String q : new String[] {"auto", "360p"}) {
            PlaybackPlan plan = PlaybackPlan.choose(m, q, "default", 1080);
            Run r = play(sourceOf(plan), 0, false, 6_000);
            report("Mux x36xhzz quality=" + q, "variants " + qs.toString().strip() + " → " + plan.variant().label()
                    + "; " + r.format());
            assertTrue(r.frames() > 100);
        }
    }

    @Test
    void liveHlsOnTheProgramDateTimeTimeline() throws Exception {
        ResolvedMedia m = HlsResolver.resolve(LIVE_PDT, null, SourceType.HLS, Map.of(), 0);
        assertTrue(m.live());
        PlaybackPlan plan = PlaybackPlan.choose(m, "auto", "default", 1080);
        long epoch = System.currentTimeMillis() / 3_600_000 * 3_600_000 - 3_600_000;
        MediaPlayer.Source src = new MediaPlayer.Source(plan.videoUrl(), plan.audioUrl(), true, epoch,
                System::currentTimeMillis, plan.headers());
        for (long behindMs : new long[] {8_000, 60_000}) {
            long target = (System.currentTimeMillis() - behindMs - epoch) * 1000;
            Run r = play(src, target, true, 10_000);
            // where the clock is against where a following target should be now
            long expected = (System.currentTimeMillis() - behindMs - epoch) * 1000;
            long errMs = (r.lastClockUs() - expected) / 1000;
            report("Live PDT " + behindMs / 1000 + " s behind", plan.variant().label() + "; first frame PDT "
                    + java.time.Instant.ofEpochMilli(epoch + r.firstPtsUs() / 1000) + ", clock vs target "
                    + errMs + " ms; " + r.format());
            assertTrue(r.frames() > 150);
            // raw engine start, before the drift controller of the client corrects it
            assertTrue(Math.abs(errMs) < 1500, "clock error " + errMs);
        }
    }
}
