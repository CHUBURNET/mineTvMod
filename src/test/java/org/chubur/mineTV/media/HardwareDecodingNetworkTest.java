package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.ffmpeg.HardwareDecoder;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.VideoFrame;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolverService;
import org.chubur.mineTV.media.resolve.Http;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * d3d11va decoding and the audio-only mode through resolver → plan → engine (M7). Needs the internet
 * ({@code -Dminetv.test.network=true}) and a D3D11 GPU.
 *
 * <p>The GPU runs happen in a child JVM: creating a D3D11 device inside Gradle's test worker process aborts it
 * (0xC0000409 in {@code av_hwdevice_ctx_create}), while the same code works in the game, in a plain JVM and in a
 * JVM started by the worker. The child prints one {@code RESULT} line that the test parses.
 */
class HardwareDecodingNetworkTest {

    @BeforeAll
    static void load() throws Exception {
        NetworkMediaTest.load();
    }

    static MediaPlayer open(MediaPlayer.Source source, long startUs, boolean follow, boolean hardware) {
        return new MediaPlayer(NetworkMediaTest.ff, source,
                MediaPlayer.Options.defaults(startUs, follow, 1.0).withHardwareDecoding(hardware),
                new AvProbe().factory());
    }

    /** Polls like a 60 Hz render loop for {@code ms}; @return frames shown */
    static int poll(MediaPlayer p, long ms, AvProbe probe) throws InterruptedException {
        int frames = 0;
        long end = System.nanoTime() + ms * 1_000_000;
        while (System.nanoTime() < end) {
            assertTrue(p.state() != MediaPlayer.State.FAILED, () -> "failed: " + p.error());
            VideoFrame f = p.pollFrame(System.nanoTime());
            if (f != null) {
                if (probe != null) {
                    probe.frame(f);
                }
                frames++;
                p.releaseFrame(f);
            }
            Thread.sleep(16);
        }
        return frames;
    }

    // ---------------------------------------------------------------------------------------------- child JVM

    /**
     * Child entry: {@code <url> <quality> <seconds> <hardware> <live>}. Plays after a 3 s warm-up and prints
     * {@code RESULT key=value ...}.
     */
    public static void main(String[] args) throws Exception {
        NetworkMediaTest.ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
        String url = args[0];
        String quality = args[1];
        int seconds = Integer.parseInt(args[2]);
        boolean hardware = Boolean.parseBoolean(args[3]);
        boolean live = Boolean.parseBoolean(args[4]);
        ResolvedMedia m = ResolverService.resolveNow(url);
        PlaybackPlan plan = PlaybackPlan.choose(m, quality, "default", 1080);
        MediaPlayer.Source source;
        long start;
        long epoch = System.currentTimeMillis() / 3_600_000 * 3_600_000 - 3_600_000;
        if (live) {
            source = new MediaPlayer.Source(plan.videoUrl(), plan.audioUrl(), true, epoch, System::currentTimeMillis,
                    plan.headers());
            start = (System.currentTimeMillis() - 8_000 - epoch) * 1000;
        } else {
            source = NetworkMediaTest.sourceOf(plan);
            start = 30_000_000;
        }
        MediaPlayer p = open(source, start, live, hardware);
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        try {
            poll(p, 3000, null);
            long dropped0 = p.droppedFrames();
            long decoded0 = p.decodedVideoFrames();
            long cpu0 = os.getProcessCpuTime();
            long t0 = System.nanoTime();
            AvProbe probe = new AvProbe();
            int shown = poll(p, seconds * 1000L, probe);
            double wall = (System.nanoTime() - t0) / 1e9;
            double cpu = (os.getProcessCpuTime() - cpu0) / 1e9;
            System.out.printf(java.util.Locale.ROOT,
                    "RESULT variant=%s codec=%s size=%dx%d decoder=%s gpuFrames=%d shown=%d decoded=%d dropped=%d"
                            + " seconds=%.1f cpu=%.1f cores=%d luma=%.1f%n",
                    plan.variant().label().replace(' ', '_'), p.videoCodec(), p.videoWidth(), p.videoHeight(),
                    p.videoDecoder().isEmpty() ? "software" : p.videoDecoder().replace(' ', '_'), p.hardwareFrames(),
                    shown, p.decodedVideoFrames() - decoded0, p.droppedFrames() - dropped0, wall, cpu,
                    Runtime.getRuntime().availableProcessors(), probe.meanLuma());
        } finally {
            p.close();
        }
        System.exit(0);
    }

    /** Runs {@link #main} in a child JVM; @return the parsed RESULT line */
    static Map<String, String> child(String url, String quality, int seconds, boolean hardware, boolean live)
            throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElseThrow());
        cmd.add("--enable-native-access=ALL-UNNAMED");
        System.getProperties().forEach((k, v) -> {
            String key = k.toString();
            if (key.startsWith("minetv.")) {
                cmd.add("-D" + key + "=" + v);
            }
        });
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), HardwareDecodingNetworkTest.class.getName(),
                url, quality, String.valueOf(seconds), String.valueOf(hardware), String.valueOf(live)));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        Map<String, String> result = new HashMap<>();
        try (var r = proc.inputReader()) {
            String line;
            while ((line = r.readLine()) != null) {
                out.append(line).append('\n');
                if (line.startsWith("RESULT ")) {
                    for (String kv : line.substring(7).split(" ")) {
                        int eq = kv.indexOf('=');
                        result.put(kv.substring(0, eq), kv.substring(eq + 1));
                    }
                }
            }
        }
        assertTrue(proc.waitFor(5, TimeUnit.MINUTES), "child finished");
        assertEquals(0, proc.exitValue(), () -> "child exit 0x" + Integer.toHexString(proc.exitValue()) + "\n" + out);
        assertTrue(!result.isEmpty(), () -> "no RESULT line:\n" + out);
        return result;
    }

    static String row(String name, Map<String, String> r) {
        double s = Double.parseDouble(r.get("seconds"));
        double cpu = Double.parseDouble(r.get("cpu"));
        return String.format(java.util.Locale.ROOT,
                "%-9s | %-10s %s %-9s | %-36s | shown %5.1f/s | decoded %5.1f/s | dropped %4s (%4.1f%%) | CPU %5.1f%% of one core",
                name, r.get("variant"), r.get("size"), r.get("codec"), r.get("decoder"),
                Integer.parseInt(r.get("shown")) / s, Integer.parseInt(r.get("decoded")) / s, r.get("dropped"),
                100.0 * Integer.parseInt(r.get("dropped")) / Math.max(1, Integer.parseInt(r.get("decoded"))),
                100 * cpu / s);
    }

    // ---------------------------------------------------------------------------------------------- tests

    @Test
    void youtube1080pDecodesOnTheGpu() throws Exception {
        assumeTrue(HardwareDecoder.api() != null, "hardware decoding is Windows-only");
        Map<String, String> r = child(YoutubeNetworkTest.url("plain", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                "1080p", 8, true, false);
        System.out.println("[hw] " + row("youtube", r));
        assertEquals("d3d11va", r.get("decoder"));
        assertTrue(Long.parseLong(r.get("gpuFrames")) > 100, "GPU frames " + r.get("gpuFrames"));
        assertTrue(Integer.parseInt(r.get("shown")) > 150, "frames shown " + r.get("shown"));
        assertTrue(Double.parseDouble(r.get("luma")) > 10, "picture not black: mean luma " + r.get("luma"));
    }

    /** MOD_PROMPT §4/§10: frame loss of a 1080p60 Twitch live stream, software against d3d11va, 30 s each. */
    @Test
    void twitch1080p60SoftwareAgainstGpu() throws Exception {
        assumeTrue(HardwareDecoder.api() != null, "hardware decoding is Windows-only");
        String url = System.getProperty("minetv.tw.hd60");
        if (url == null) {
            url = live1080p60();
        }
        assumeTrue(url != null, "no 1080p60 live stream found");
        int seconds = Integer.getInteger("minetv.test.hwSeconds", 30);
        Map<String, String> sw = child(url, "1080p60", seconds, false, true);
        Map<String, String> hw = child(url, "1080p60", seconds, true, true);
        System.out.println("[hw] Twitch " + Http.shorten(url));
        System.out.println("[hw] " + row("software", sw));
        System.out.println("[hw] " + row("d3d11va", hw));
        assertEquals("d3d11va", hw.get("decoder"));
        assertTrue(Integer.parseInt(hw.get("shown")) > seconds * 50, "GPU run plays 60 fps: " + hw.get("shown"));
    }

    /** A live channel among the 20 most watched whose master playlist offers 1080p60 (test fixture only). */
    private static String live1080p60() throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("query", "query { streams(first: 20) { edges { node { broadcaster { login } } } } }");
        String text = Http.postJson("https://gql.twitch.tv/gql", body.toString(),
                Map.of("Client-ID", "kimne78kx3ncx6brgo4mv6wki5h1ko"));
        for (var e : JsonParser.parseString(text).getAsJsonObject().getAsJsonObject("data")
                .getAsJsonObject("streams").getAsJsonArray("edges")) {
            String login = e.getAsJsonObject().getAsJsonObject("node").getAsJsonObject("broadcaster").get("login")
                    .getAsString();
            String url = "https://www.twitch.tv/" + login;
            try {
                ResolvedMedia m = ResolverService.resolveNow(url);
                if (m.variants().stream().anyMatch(v -> v.label().equals("1080p60"))) {
                    return url;
                }
            } catch (Exception ignored) {
                // offline or restricted: try the next one
            }
        }
        return null;
    }

    @Test
    void audioOnlyKeepsTheClockAndVideoResumesAtOnce() throws Exception {
        long firstBackMs = audioOnlyThenBack(MediaPlayer.Options.DEFAULT_RESUME_KEEP_BYTES,
                MediaPlayer.Options.DEFAULT_RESUME_KEEP_US, "32 MB / 10 s");
        assertTrue(firstBackMs < 1500, "video resumes at once from the kept packets: first after " + firstBackMs + " ms");
    }

    @Test
    void audioOnlyOverTheKeepLimitWaitsForTheNextKeyframe() throws Exception {
        // 0.2 s is shorter than the groups of pictures of the test video (about 1 s): the kept packets are dropped
        // and the picture returns at the next keyframe (§6)
        long firstBackMs = audioOnlyThenBack(MediaPlayer.Options.DEFAULT_RESUME_KEEP_BYTES, 200_000, "32 MB / 0.2 s");
        assertTrue(firstBackMs < 8000, "the next keyframe brings the picture back: first after " + firstBackMs + " ms");
    }

    /** Plays, switches video off for 6 s, back on; @return ms until the first frame after the switch */
    private static long audioOnlyThenBack(long keepBytes, long keepUs, String name) throws Exception {
        ResolvedMedia m = ResolverService.resolveNow(
                YoutubeNetworkTest.url("plain", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        PlaybackPlan plan = PlaybackPlan.choose(m, "720p", "default", 1080);
        MediaPlayer p = new MediaPlayer(NetworkMediaTest.ff, NetworkMediaTest.sourceOf(plan),
                MediaPlayer.Options.defaults(20_000_000, false, 1.0).withResumeKeep(keepBytes, keepUs),
                new AvProbe().factory());
        try {
            assertTrue(poll(p, 4000, null) > 60, "plays before the switch");
            long decodedBefore = p.decodedVideoFrames();
            long clockBefore = p.clockUs(System.nanoTime());
            p.setVideoEnabled(false);
            int shownWhileOff = poll(p, 6000, null);
            long decodedOff = p.decodedVideoFrames() - decodedBefore;
            long clockAdvance = p.clockUs(System.nanoTime()) - clockBefore;
            long[] queues = p.bufferLevels();
            System.out.printf("[audio-only] 6 s: clock +%.2f s, decoded %d frames, shown %d, queued v %.1f s a %.1f s%n",
                    clockAdvance / 1e6, decodedOff, shownWhileOff, queues[0] / 1e6, queues[1] / 1e6);
            assertTrue(clockAdvance > 5_500_000 && clockAdvance < 6_500_000, "audio clock runs on: " + clockAdvance);
            // up to the frames that were already queued/decoding when video was switched off
            assertTrue(decodedOff < 30, "video is not decoded while off: " + decodedOff);
            assertTrue(queues[1] < 6_000_000, "the demuxer keeps its usual lead: audio queued " + queues[1]);
            p.setVideoEnabled(true);
            long t0 = System.nanoTime();
            int back = 0;
            long firstBackMs = -1;
            long firstLagMs = 0;
            while (System.nanoTime() - t0 < 8_000_000_000L) {
                VideoFrame f = p.pollFrame(System.nanoTime());
                if (f != null) {
                    if (firstBackMs < 0) {
                        firstBackMs = (System.nanoTime() - t0) / 1_000_000;
                        firstLagMs = (p.clockUs(System.nanoTime()) - f.ptsUs()) / 1000;
                    }
                    back++;
                    p.releaseFrame(f);
                }
                Thread.sleep(16);
            }
            System.out.printf("[audio-only %s] video back after %d ms (clock − frame %d ms), %d frames in 8 s, "
                    + "replayed %d kept packets%n", name, firstBackMs, firstLagMs, back, p.lastResumeReplayed());
            if (keepUs < 2_000_000) {
                assertEquals(-1, p.lastResumeReplayed(), "over the limit nothing is kept");
            } else {
                assertTrue(p.lastResumeReplayed() > 0, "the kept group is replayed");
            }
            assertTrue(firstBackMs >= 0, "video comes back");
            assertTrue(Math.abs(firstLagMs) < 200, "the first frame is on time: clock − frame " + firstLagMs + " ms");
            assertTrue(back > 100, "then plays on: " + back);
            return firstBackMs;
        } finally {
            p.close();
        }
    }
}
