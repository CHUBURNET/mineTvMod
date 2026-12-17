package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.hls.HlsPlaylist;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.chubur.mineTV.media.player.VideoFrame;
import org.chubur.mineTV.media.resolve.HlsResolver;
import org.chubur.mineTV.media.resolve.Http;
import org.chubur.mineTV.media.resolve.LiveLatency;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A live HLS whose newest segment's PDT lags the clock by 25 s (seen on the Twitch channel stintik, fMP4): at the
 * default 8 s latency the target is past the playlist edge and no frame ever shows; the edge-lag-aware latency
 * ({@link LiveLatency#required} from {@link HlsResolver#publishDelayMs}) plays. Needs the FFmpeg CLI ({@code -Dminetv.test.ffmpegCli}, default
 * {@code C:/ffmpeg/bin/ffmpeg.exe}) to make the segments; skipped without it.
 */
class LiveEdgeLagTest {

    private static final int SEGMENTS = 40;
    private static final long SEGMENT_MS = 2_000;
    private static final long LAG_MS = 25_000;
    private static final int WINDOW = 6;

    private static Ffmpeg ff;
    private static HttpServer server;
    private static Path dir;
    private static long t0Ms;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(FfmpegLibrary.usesBundled(), "bundled natives are windows-x86_64 only");
        Path cli = Path.of(System.getProperty("minetv.test.ffmpegCli", "C:/ffmpeg/bin/ffmpeg.exe"));
        assumeTrue(Files.isExecutable(cli), "no FFmpeg CLI");
        ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
        dir = Path.of(System.getProperty("java.io.tmpdir"), "minetv-edge-lag-media");
        if (!Files.isRegularFile(dir.resolve("seg" + (SEGMENTS - 1) + ".ts"))) {
            Files.createDirectories(dir);
            Process p = new ProcessBuilder(cli.toString(), "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30", "-f", "lavfi", "-i",
                    "sine=f=440:sample_rate=48000", "-t", String.valueOf(SEGMENTS * SEGMENT_MS / 1000),
                    "-c:v", "libx264", "-g", "60", "-keyint_min", "60", "-sc_threshold", "0", "-c:a", "aac",
                    "-f", "segment", "-segment_time", "2", "-segment_format", "mpegts",
                    dir.resolve("seg%d.ts").toString()).inheritIO().start();
            assertTrue(p.waitFor(3, TimeUnit.MINUTES) && p.exitValue() == 0, "ffmpeg CLI");
        }
        // segment i covers [t0 + 2i, t0 + 2i + 2) s; it is published LAG_MS after its end (the stintik edge)
        t0Ms = System.currentTimeMillis() - LAG_MS - 12 * SEGMENT_MS;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] body;
            String type;
            if (path.endsWith(".m3u8")) {
                body = playlist(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8);
                type = "application/vnd.apple.mpegurl";
            } else {
                body = Files.readAllBytes(dir.resolve(path.substring(1)));
                type = "video/mp2t";
            }
            ex.getResponseHeaders().add("Content-Type", type);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
    }

    @AfterAll
    static void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** The live window at {@code nowMs}: the newest segment ended {@link #LAG_MS} before now. */
    static String playlist(long nowMs) {
        int newest = (int) Math.min(SEGMENTS - 1, (nowMs - LAG_MS - t0Ms) / SEGMENT_MS - 1);
        int first = Math.max(0, newest - WINDOW + 1);
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n")
                .append("#EXT-X-MEDIA-SEQUENCE:").append(first).append('\n');
        for (int i = first; i <= newest; i++) {
            b.append("#EXT-X-PROGRAM-DATE-TIME:").append(Instant.ofEpochMilli(t0Ms + i * SEGMENT_MS)).append('\n')
                    .append("#EXTINF:2.000,\nseg").append(i).append(".ts\n");
        }
        return b.toString();
    }

    private static String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/live.m3u8";
    }

    @Test
    void playsAtTheLatencyThatCoversThePublishDelay() throws Exception {
        long delay = measure();
        long latency = LiveLatency.required(8_000, SEGMENT_MS, delay);
        System.out.println("[edge-lag] publish delay " + delay + " ms, latency " + latency + " ms");

        int before = frames(8_000, 10_000);
        System.out.println("[edge-lag] latency 8000 ms: " + before + " frames in 10 s");
        int after = frames(latency, 10_000);
        System.out.println("[edge-lag] latency " + latency + " ms: " + after + " frames in 10 s");
        assertEquals(0, before, "the old behaviour: the target is past the edge");
        assertTrue(after > 120, "plays: " + after + " frames");
    }

    /**
     * Clients resolving at different moments of the segment cadence: a snapshot's lag varies by a segment (and
     * would put them on different 5 s steps), the publication delay does not.
     */
    @Test
    void everyPhaseGivesTheSameLatency() throws Exception {
        java.util.Set<Long> latencies = new java.util.TreeSet<>();
        java.util.Set<Long> snapshotLatencies = new java.util.TreeSet<>();
        long minLag = Long.MAX_VALUE;
        long maxLag = 0;
        for (int i = 0; i < 8; i++) {
            // each measurement ends just after a segment appeared: wait 0.1…1.9 s more to start at another phase
            Thread.sleep(100 + (i * 1_800L / 7));
            long at = System.currentTimeMillis();
            HlsPlaylist.Media m = HlsPlaylist.parseMedia(Http.getText(url(), Map.of()), URI.create(url()));
            long lag = HlsResolver.liveEdgeLagMs(m, at);
            minLag = Math.min(minLag, lag);
            maxLag = Math.max(maxLag, lag);
            snapshotLatencies.add(LiveLatency.required(8_000, SEGMENT_MS, lag));
            long delay = HlsResolver.publishDelayMs(url(), Map.of(), m, at);
            assertTrue(Math.abs(delay - LAG_MS) <= 400, "publish delay " + delay);
            latencies.add(LiveLatency.required(8_000, SEGMENT_MS, delay));
        }
        System.out.println("[edge-lag] snapshot lag " + minLag + "…" + maxLag + " ms → latencies "
                + snapshotLatencies + "; publish delay → " + latencies);
        assertEquals(java.util.Set.of(30_000L), latencies);
    }

    private static long measure() throws Exception {
        long at = System.currentTimeMillis();
        HlsPlaylist.Media m = HlsPlaylist.parseMedia(Http.getText(url(), Map.of()), URI.create(url()));
        return HlsResolver.publishDelayMs(url(), Map.of(), m, at);
    }

    /** Opens the live source at {@code now - latency} and counts the frames shown in {@code ms}. */
    private static int frames(long latencyMs, long ms) throws Exception {
        long epoch = System.currentTimeMillis() / 3_600_000 * 3_600_000 - 3_600_000;
        long start = (System.currentTimeMillis() - latencyMs - epoch) * 1000;
        MediaPlayer p = new MediaPlayer(ff, new MediaPlayer.Source(url(), null, true, epoch,
                System::currentTimeMillis, Map.of()), MediaPlayer.Options.defaults(start, true, 1.0),
                (rate, ch, gen) -> new SilentAudioOutput(rate, 1_000_000, System::nanoTime, gen));
        try {
            int frames = 0;
            long end = System.nanoTime() + ms * 1_000_000;
            while (System.nanoTime() < end) {
                assertTrue(p.state() != MediaPlayer.State.FAILED, p::error);
                VideoFrame f = p.pollFrame(System.nanoTime());
                if (f != null) {
                    frames++;
                    p.releaseFrame(f);
                }
                Thread.sleep(16);
            }
            return frames;
        } finally {
            p.close();
        }
    }
}
