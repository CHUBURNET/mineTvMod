package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.io.FfmpegHttpIo;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.chubur.mineTV.media.player.VideoFrame;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * The client side of a queue jump, a NEXT and a quality switch with a pause arriving right behind it, many
 * times over, on HLS (one MPEG-TS stream, video=0 audio=1) and MP4, both served over HTTP from a local server
 * so every read goes through {@link FfmpegHttpIo}. One "client thread" does what {@code ScreenPlayers} does in
 * the game: it releases the old player (non-blocking {@link MediaPlayer#close}), opens the new one, applies the
 * pause (and the seek a PAUSED {@code Playback} causes) after a random 0–500 ms, and polls and "uploads" frames
 * every 16 ms (copies the pixels as {@code writeToTexture} does). It also holds a frame across the close of its
 * player and uploads it afterwards.
 *
 * <p>A native use-after-free here kills the JVM, so running through is the main check; afterwards no player may
 * have failed, every MineTV thread must be gone and no HTTP stream may be left open.
 *
 * <p>Needs the bundled natives and an FFmpeg command line to make the media
 * ({@code -Dminetv.test.stress=true}, {@code -Dminetv.test.ffmpegCli=C:/ffmpeg/bin/ffmpeg.exe}); the cycle count
 * is {@code -Dminetv.test.stressCycles} (500).
 */
class PlayerChurnStressTest {

    private static final long TICK_MS = 16;
    /** The HLS cases still kill the JVM on beta.3 (I/O upcalls from FFmpeg's HLS demuxer): PLAN.md, beta.3. */
    static final String HLS_CRASH = "crashes the JVM: FFmpeg HLS demuxer + Java I/O upcalls (PLAN.md, beta.3)";
    private static Ffmpeg ff;
    private static LocalMediaServer server;
    private static String base;
    private static Path dir;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(Boolean.getBoolean("minetv.test.stress"), "stress tests need -Dminetv.test.stress=true");
        assumeTrue(FfmpegLibrary.usesBundled(), "bundled natives are windows-x86_64 only");
        Path cli = Path.of(System.getProperty("minetv.test.ffmpegCli", "C:/ffmpeg/bin/ffmpeg.exe"));
        assumeTrue(Files.isRegularFile(cli), "no FFmpeg command line at " + cli);
        ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
        dir = Path.of(System.getProperty("java.io.tmpdir"), "minetv-stress-media");
        makeMedia(cli, dir);
        server = new LocalMediaServer(dir);
        base = "http://127.0.0.1:" + server.port() + "/";
    }

    @AfterAll
    static void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    // ================================================================== scenarios

    @Test
    @Disabled(HLS_CRASH)
    void jumpThenPauseHls() throws Exception {
        churn("JUMP_TO+pause HLS", Scenario.JUMP, base + "master.m3u8", base + "v360/index.m3u8");
    }

    @Test
    void jumpThenPauseMp4() throws Exception {
        churn("JUMP_TO+pause MP4", Scenario.JUMP, base + "a720.mp4", base + "a360.mp4");
    }

    @Test
    @Disabled(HLS_CRASH)
    void nextThenPauseHls() throws Exception {
        churn("NEXT+pause HLS", Scenario.NEXT, base + "v720/index.m3u8", base + "master.m3u8");
    }

    @Test
    void nextThenPauseMp4() throws Exception {
        churn("NEXT+pause MP4", Scenario.NEXT, base + "a360.mp4", base + "a720.mp4");
    }

    @Test
    @Disabled(HLS_CRASH)
    void qualitySwitchThenPauseHls() throws Exception {
        churn("quality+pause HLS", Scenario.QUALITY, base + "v720/index.m3u8", base + "v360/index.m3u8");
    }

    @Test
    void qualitySwitchThenPauseMp4() throws Exception {
        churn("quality+pause MP4", Scenario.QUALITY, base + "a720.mp4", base + "a360.mp4");
    }

    private enum Scenario {
        /** JUMP_TO (§11.3): a new QueueState and a playing Playback, then a PAUSED Playback 0–500 ms later */
        JUMP,
        /** NEXT: the pause may land before the old player is released, and the new one may open paused */
        NEXT,
        /** quality switch: a candidate starts on the other variant, then the screen is paused */
        QUALITY
    }

    /** What the client thread runs: the current player, a switch candidate and a retiring player. */
    private static final class Screen {
        MediaPlayer player;
        MediaPlayer candidate;
        MediaPlayer retiring;
        long retireAtNanos;
        boolean paused;
        long timelineUs;
        long timelineAtNanos;
        final ByteBuffer texture = ByteBuffer.allocateDirect(1280 * 4 * 736 + 64);
        long uploads;
        int failures;
        final List<String> errors = new ArrayList<>();

        long timelineUs(long now) {
            return paused ? timelineUs : timelineUs + (now - timelineAtNanos) / 1000;
        }

        void setTimeline(long us, boolean pausedNow, long now) {
            timelineUs = us;
            timelineAtNanos = now;
            paused = pausedNow;
        }

        /** {@code ScreenPlayers.release}: closes without waiting; a FAILED player counts as a failure. */
        void release(MediaPlayer p) {
            if (p == null) {
                return;
            }
            if (p.state() == MediaPlayer.State.FAILED) {
                failures++;
                if (errors.size() < 10) {
                    errors.add(p.error());
                }
            }
            p.close();
        }
    }

    private static MediaPlayer open(String url, long startUs, boolean follow) {
        return new MediaPlayer(ff, MediaPlayer.Source.of(url), MediaPlayer.Options.defaults(startUs, follow, 1.0),
                (rate, ch, gen) -> new SilentAudioOutput(rate, 1_000_000, System::nanoTime, gen));
    }

    private void churn(String name, Scenario scenario, String urlA, String urlB) throws Exception {
        int cycles = Integer.getInteger("minetv.test.stressCycles", 500);
        Random rnd = new Random(Long.getLong("minetv.test.stressSeed", name.hashCode()));
        Screen s = new Screen();
        long t0 = System.nanoTime();
        int heldAcrossClose = 0;
        long now = System.nanoTime();
        s.setTimeline(rnd.nextInt(20_000) * 1000L, false, now);
        s.player = open(urlA, s.timelineUs(now), true);
        try {
            for (int i = 0; i < cycles; i++) {
                String url = (i & 1) == 0 ? urlB : urlA;
                now = System.nanoTime();
                VideoFrame held = s.player == null ? null : s.player.pollFrame(now);
                MediaPlayer heldFrom = s.player;
                switch (scenario) {
                    case JUMP -> {
                        // QueueState + Playback(PLAYING, new item): release, open the new item at its start
                        s.release(s.player);
                        s.release(s.candidate);
                        s.candidate = null;
                        s.setTimeline(rnd.nextInt(3) == 0 ? 0 : rnd.nextInt(20_000) * 1000L, false, now);
                        s.player = open(url, s.timelineUs(now), true);
                        tick(s, rnd.nextInt(501));
                        pause(s, rnd);                         // Playback(PAUSED) 0–500 ms later
                        if (rnd.nextInt(4) == 0) {
                            tick(s, rnd.nextInt(60));
                            pause(s, rnd);                     // and once more (revision bump, same state)
                        }
                    }
                    case NEXT -> {
                        boolean pauseFirst = rnd.nextBoolean();
                        if (pauseFirst) {
                            pause(s, rnd);                     // PAUSED lands on the old item first
                            tick(s, rnd.nextInt(40));
                        }
                        s.release(s.player);
                        s.release(s.candidate);
                        s.candidate = null;
                        boolean openPaused = rnd.nextBoolean();
                        s.setTimeline(0, openPaused, now);
                        s.player = open(url, 0, !openPaused);
                        if (openPaused) {
                            s.player.setPaused(true);
                        }
                        tick(s, rnd.nextInt(501));
                        pause(s, rnd);
                    }
                    case QUALITY -> {
                        if (s.player == null || s.player.state() == MediaPlayer.State.FAILED
                                || s.player.state() == MediaPlayer.State.ENDED) {
                            s.release(s.player);
                            s.setTimeline(rnd.nextInt(20_000) * 1000L, false, now);
                            s.player = open(url, s.timelineUs(now), true);
                        }
                        if (s.paused && rnd.nextBoolean()) {
                            s.setTimeline(s.timelineUs(now), false, now); // resume before the next switch
                        }
                        s.release(s.candidate);
                        MediaPlayer c = open(url, s.timelineUs(now), !s.paused);
                        c.setGain(0f);
                        s.candidate = c;
                        tick(s, rnd.nextInt(501));
                        pause(s, rnd);
                        tick(s, rnd.nextInt(200));
                        if (s.candidate != null && rnd.nextBoolean()) {
                            swap(s, rnd);                      // the candidate takes over
                        } else {
                            s.release(s.candidate);            // abandoned
                            s.candidate = null;
                        }
                    }
                }
                if (held != null) {
                    upload(s, held);                           // a frame of a player that may be closed now
                    heldFrom.releaseFrame(held);
                    heldAcrossClose++;
                }
                tick(s, rnd.nextInt(201));
                if (i % 50 == 49) {
                    Runtime rt = Runtime.getRuntime();
                    System.out.printf("[churn] %s: %d/%d cycles, %d uploads, %d failed, %d HTTP streams open, "
                                    + "%d MineTV threads, heap %d MB, player %s, %.0f s%n", name, i + 1, cycles,
                            s.uploads, s.failures, FfmpegHttpIo.openStreams(), mineTvThreads(),
                            (rt.totalMemory() - rt.freeMemory()) >> 20,
                            s.player == null ? "-" : s.player.state(), (System.nanoTime() - t0) / 1e9);
                }
            }
        } finally {
            s.release(s.player);
            s.release(s.candidate);
            s.release(s.retiring);
        }
        long deadline = System.nanoTime() + 20_000_000_000L;
        while ((mineTvThreads() > 0 || FfmpegHttpIo.openStreams() > 0) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        System.out.printf("[churn] %s done: %d cycles in %.0f s, %d uploads, %d frames held across a close, "
                        + "%d failed%s%n", name, cycles, (System.nanoTime() - t0) / 1e9, s.uploads, heldAcrossClose,
                s.failures, s.errors.isEmpty() ? "" : " " + s.errors);
        assertEquals(0, s.failures, () -> "players failed: " + s.errors);
        assertEquals(0, mineTvThreads(), "MineTV threads left: " + threadNames());
        assertEquals(0, FfmpegHttpIo.openStreams(), "HTTP streams left open");
        assertTrue(s.uploads > cycles / 4, "too few frames shown: " + s.uploads);
    }

    /** {@code tickTimeline} on a PAUSED Playback: hold, and seek to the server position if it is off. */
    private static void pause(Screen s, Random rnd) {
        long now = System.nanoTime();
        long target = s.timelineUs(now) + (rnd.nextInt(3) == 0 ? rnd.nextInt(2_000_000) - 1_000_000 : 0);
        s.setTimeline(Math.max(0, target), true, now);
        for (MediaPlayer p : new MediaPlayer[] {s.player, s.candidate}) {
            if (p == null) {
                continue;
            }
            p.setPaused(true);
            if (rnd.nextBoolean()) {
                p.seek(s.timelineUs, false);
            }
        }
    }

    /** {@code ScreenPlayers.swap}: the old player fades out and is closed 0–300 ms later. */
    private static void swap(Screen s, Random rnd) {
        s.release(s.retiring);
        s.retiring = s.player;
        s.retiring.setGain(0f);
        s.retireAtNanos = System.nanoTime() + rnd.nextInt(301) * 1_000_000L;
        s.player = s.candidate;
        s.candidate = null;
    }

    /** Runs the client thread for {@code ms}: one tick every 16 ms. */
    private static void tick(Screen s, long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1_000_000L;
        do {
            long now = System.nanoTime();
            if (s.retiring != null && now >= s.retireAtNanos) {
                s.release(s.retiring);
                s.retiring = null;
            }
            for (MediaPlayer p : new MediaPlayer[] {s.player, s.candidate}) {
                if (p == null) {
                    continue;
                }
                p.setPaused(s.paused);
                p.setGain(p == s.candidate ? 0f : 1f);
                p.positionUs(now);
                p.buffering();
                VideoFrame f = p.pollFrame(now);
                if (f != null) {
                    if (p == s.player) {
                        upload(s, f);
                    }
                    p.releaseFrame(f);
                }
            }
            long left = end - System.nanoTime();
            if (left > 0) {
                Thread.sleep(Math.min(TICK_MS, Math.max(1, left / 1_000_000L)));
            }
        } while (System.nanoTime() < end);
    }

    /** What {@code VideoTexture.upload} does with the frame: a plain copy of the rows. */
    private static void upload(Screen s, VideoFrame f) {
        ByteBuffer src = f.pixels().duplicate();
        int bytes = Math.min(src.remaining(), s.texture.capacity());
        src.limit(src.position() + bytes);
        s.texture.clear();
        s.texture.put(src);
        s.uploads++;
    }

    /** A player's thread; the shared HTTP watchdog lives for the whole process. */
    private static boolean playerThread(Thread t) {
        return t.getName().startsWith("MineTV") && !t.getName().equals("MineTV HTTP watchdog") && t.isAlive();
    }

    private static int mineTvThreads() {
        int n = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (playerThread(t)) {
                n++;
            }
        }
        return n;
    }

    private static String threadNames() {
        List<String> out = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (playerThread(t)) {
                out.add(t.getName());
            }
        }
        return out.toString();
    }

    // ================================================================== media and server

    /** 60 s of 720p and 360p H.264 + AAC: as MP4, and as HLS (MPEG-TS, 2 s segments, video=0 audio=1). */
    private static void makeMedia(Path cli, Path dir) throws Exception {
        if (Files.isRegularFile(dir.resolve("master.m3u8"))) {
            return;
        }
        Files.createDirectories(dir);
        for (int h : new int[] {720, 360}) {
            int w = h * 16 / 9;
            run(cli, "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=30",
                    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                    "-t", "60", "-map", "0:v", "-map", "1:a", "-c:v", "libx264", "-preset", "ultrafast",
                    "-g", "60", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "128k", "-ac", "2",
                    "-movflags", "+faststart", dir.resolve("a" + h + ".mp4").toString());
            Path v = dir.resolve("v" + h);
            Files.createDirectories(v);
            run(cli, "-y", "-hide_banner", "-loglevel", "error", "-i", dir.resolve("a" + h + ".mp4").toString(),
                    "-map", "0:v", "-map", "0:a", "-c", "copy", "-f", "hls", "-hls_time", "2",
                    "-hls_playlist_type", "vod", "-hls_segment_filename", v.resolve("seg%03d.ts").toString(),
                    v.resolve("index.m3u8").toString());
        }
        Files.writeString(dir.resolve("master.m3u8"), """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
                v720/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
                v360/index.m3u8
                """);
    }

    private static void run(Path cli, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(cli.toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).inheritIO().start();
        assertEquals(0, p.waitFor(), "ffmpeg failed: " + cmd);
    }
}
