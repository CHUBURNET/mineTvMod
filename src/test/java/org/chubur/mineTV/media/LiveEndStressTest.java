package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.io.FfmpegHttpIo;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.chubur.mineTV.media.player.VideoFrame;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The end of an item while it plays, many times over: a live stream that ends ({@code #EXT-X-ENDLIST}; the client
 * reports it and the server moves on, so the player is released right after it ends) or is removed from the queue
 * (the player is released at a random moment). The client's drift control restarts a live feed with a following
 * seek, which reopens the input, so every cycle also seeks 0–3 times at random moments first.
 *
 * <p>Sources: live HLS with video and audio in one stream (Twitch), live HLS with separate video and audio
 * renditions (YouTube live), and separate video and audio files over HTTP (YouTube DASH). All of it comes from a
 * local server, so every read goes through MineTV's own I/O. A context freed twice kills the JVM (the crash of
 * beta.5: {@code avformat_close_input} on a context a live reopen had already closed), so running through is the
 * main check; afterwards no second close may have been refused, no player may have failed, every MineTV thread
 * must be gone and no HTTP stream left open.
 *
 * <p>Needs the bundled natives and an FFmpeg command line to make the media
 * ({@code -Dminetv.test.ffmpegCli=C:/ffmpeg/bin/ffmpeg.exe}). A normal build runs {@value #QUICK_CYCLES} cycles per
 * source as a regression test of the three scenarios; {@code -Dminetv.test.stress=true} runs
 * {@code -Dminetv.test.stressCycles} (500).
 */
class LiveEndStressTest {

    static final int QUICK_CYCLES = 10;
    private static final long TICK_MS = 16;
    private static final int SEGMENT_MS = 1000;
    private static final long LIVE_LATENCY_MS = 4000;
    private static Ffmpeg ff;
    private static LocalMediaServer server;
    private static String base;
    private static int segments;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(FfmpegLibrary.usesBundled(), "bundled natives are windows-x86_64 only");
        Path cli = Path.of(System.getProperty("minetv.test.ffmpegCli", "C:/ffmpeg/bin/ffmpeg.exe"));
        assumeTrue(Files.isRegularFile(cli), "no FFmpeg command line at " + cli);
        ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
        Path dir = Path.of(System.getProperty("java.io.tmpdir"), "minetv-live-end-media");
        segments = makeMedia(cli, dir);
        server = new LocalMediaServer(dir);
        base = "http://127.0.0.1:" + server.port() + "/";
    }

    @AfterAll
    static void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void liveHlsMuxedEndsOrIsRemoved() throws Exception {
        run("live HLS (muxed)", Kind.LIVE_MUXED);
    }

    @Test
    void liveHlsSeparateVideoAndAudioEndsOrIsRemoved() throws Exception {
        run("live HLS (video + audio)", Kind.LIVE_SPLIT);
    }

    @Test
    void dashVideoAndAudioEndsOrIsRemoved() throws Exception {
        run("DASH (video + audio)", Kind.DASH);
    }

    private enum Kind { LIVE_MUXED, LIVE_SPLIT, DASH }

    private void run(String name, Kind kind) throws Exception {
        int cycles = Boolean.getBoolean("minetv.test.stress") ? Integer.getInteger("minetv.test.stressCycles", 500)
                : QUICK_CYCLES;
        Random rnd = new Random(Long.getLong("minetv.test.stressSeed", name.hashCode()));
        int before = MediaPlayer.secondCloses();
        int failures = 0;
        int ended = 0;
        int endCycles = 0;
        int seeks = 0;
        long frames = 0;
        List<String> errors = new ArrayList<>();
        long t0 = System.nanoTime();
        for (int i = 0; i < cycles; i++) {
            boolean end = rnd.nextBoolean();
            endCycles += end ? 1 : 0;
            long epochMs = (System.currentTimeMillis() / 3_600_000L - 1) * 3_600_000L;
            long liveId = kind == Kind.DASH ? -1 : server.startLive(10_000, SEGMENT_MS, segments);
            MediaPlayer p = open(kind, liveId, epochMs, end, rnd);
            long endAt = end ? System.nanoTime() + (300 + rnd.nextInt(2200)) * 1_000_000L : Long.MAX_VALUE;
            long releaseAt = end ? Long.MAX_VALUE : System.nanoTime() + rnd.nextInt(2500) * 1_000_000L;
            long giveUp = System.nanoTime() + 12_000_000_000L;
            int seeksLeft = rnd.nextInt(4);
            long nextSeek = System.nanoTime() + rnd.nextInt(800) * 1_000_000L;
            boolean liveEnded = false;
            while (true) {
                long now = System.nanoTime();
                if (now >= releaseAt || now >= giveUp) {
                    break;
                }
                if (!liveEnded && now >= endAt && liveId >= 0) {
                    server.endLive(liveId); // the playlist gets #EXT-X-ENDLIST
                    liveEnded = true;
                }
                if (seeksLeft > 0 && now >= nextSeek && p.state() != MediaPlayer.State.ENDED) {
                    // the drift controller's SEEK: live restarts the feed at the target, which reopens the input
                    p.seek(kind == Kind.DASH ? Math.max(0, p.positionUs(now) - rnd.nextInt(1_000_000))
                            : liveTargetUs(epochMs), true);
                    seeksLeft--;
                    seeks++;
                    nextSeek = now + (100 + rnd.nextInt(700)) * 1_000_000L;
                }
                p.positionUs(now);
                p.buffering();
                VideoFrame f = p.pollFrame(now);
                if (f != null) {
                    frames++;
                    p.releaseFrame(f);
                }
                if (end && p.state() == MediaPlayer.State.ENDED && releaseAt == Long.MAX_VALUE) {
                    ended++;
                    // Report(ENDED) → the server moves the queue on → the next state releases the player
                    releaseAt = now + rnd.nextInt(200) * 1_000_000L;
                }
                if (p.state() == MediaPlayer.State.FAILED) {
                    break;
                }
                Thread.sleep(TICK_MS);
            }
            if (p.state() == MediaPlayer.State.FAILED) {
                failures++;
                if (errors.size() < 10) {
                    errors.add(p.error());
                }
            }
            p.close(); // ScreenPlayers.release: does not wait
            if (liveId >= 0) {
                server.dropLive(liveId);
            }
            if (i % 50 == 49) {
                System.out.printf("[live-end] %s: %d/%d cycles, %d ended of %d, %d seeks, %d frames, %d failed, "
                                + "%d HTTP streams open, %d MineTV threads, %.0f s%n", name, i + 1, cycles, ended,
                        endCycles, seeks, frames, failures, FfmpegHttpIo.openStreams(), mineTvThreads(),
                        (System.nanoTime() - t0) / 1e9);
            }
        }
        long deadline = System.nanoTime() + 20_000_000_000L;
        while ((mineTvThreads() > 0 || FfmpegHttpIo.openStreams() > 0) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        System.out.printf("[live-end] %s done: %d cycles in %.0f s, %d ended of %d, %d seeks, %d frames, %d failed%s%n",
                name, cycles, (System.nanoTime() - t0) / 1e9, ended, endCycles, seeks, frames, failures,
                errors.isEmpty() ? "" : " " + errors);
        assertEquals(0, MediaPlayer.secondCloses() - before, "second closes of a format context");
        assertEquals(0, failures, () -> "players failed: " + errors);
        assertEquals(0, mineTvThreads(), "MineTV threads left: " + threadNames());
        assertEquals(0, FfmpegHttpIo.openStreams(), "HTTP streams left open");
        assertTrue(ended >= endCycles * 9 / 10, "items that should have ended: " + ended + " of " + endCycles);
        assertTrue(frames > cycles, "too few frames: " + frames);
    }

    private static long liveTargetUs(long epochMs) {
        return (System.currentTimeMillis() - LIVE_LATENCY_MS - epochMs) * 1000;
    }

    private static MediaPlayer open(Kind kind, long liveId, long epochMs, boolean end, Random rnd) {
        MediaPlayer.Source source = switch (kind) {
            case LIVE_MUXED -> new MediaPlayer.Source(base + "live/" + liveId + "/mux.m3u8", null, true, epochMs,
                    System::currentTimeMillis, Map.of());
            case LIVE_SPLIT -> new MediaPlayer.Source(base + "live/" + liveId + "/video.m3u8",
                    base + "live/" + liveId + "/audio.m3u8", true, epochMs, System::currentTimeMillis, Map.of());
            case DASH -> new MediaPlayer.Source(base + "dash-video.mp4", base + "dash-audio.mp4", false, 0, null,
                    Map.of());
        };
        // DASH: an item that ends starts near its end; one that is removed starts anywhere
        long startUs = kind != Kind.DASH ? liveTargetUs(epochMs)
                : end ? DASH_SECONDS * 1_000_000L - 300_000L - rnd.nextInt(1_500_000)
                : rnd.nextInt(DASH_SECONDS * 1_000_000 - 1_000_000);
        return new MediaPlayer(ff, source, MediaPlayer.Options.defaults(startUs, true, 1.0),
                (rate, ch, gen) -> new SilentAudioOutput(rate, 1_000_000, System::nanoTime, gen));
    }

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

    // ================================================================== media

    private static final int DASH_SECONDS = 6;

    /**
     * 12 s of 640×360 H.264 (a keyframe every second) and AAC, cut into 1 s MPEG-TS segments three ways: muxed,
     * video only and audio only; and 6 s of separate video-only and audio-only MP4 files.
     *
     * @return segments per folder
     */
    private static int makeMedia(Path cli, Path dir) throws Exception {
        Path src = dir.resolve("src.mp4");
        if (!Files.isRegularFile(dir.resolve("dash-audio.mp4"))) {
            Files.createDirectories(dir);
            run(cli, "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30",
                    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                    "-t", "12", "-map", "0:v", "-map", "1:a", "-c:v", "libx264", "-preset", "ultrafast",
                    "-g", "30", "-keyint_min", "30", "-sc_threshold", "0", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", "96k", "-ac", "2", src.toString());
            String[][] cuts = {{"mux", "-map", "0:v", "-map", "0:a"}, {"video", "-map", "0:v"}, {"audio", "-map", "0:a"}};
            for (String[] cut : cuts) {
                Path out = dir.resolve(cut[0]);
                Files.createDirectories(out);
                List<String> args = new ArrayList<>(List.of("-y", "-hide_banner", "-loglevel", "error",
                        "-i", src.toString()));
                args.addAll(List.of(cut).subList(1, cut.length));
                args.addAll(List.of("-c", "copy", "-f", "hls", "-hls_time", "1", "-hls_list_size", "0",
                        "-hls_segment_filename", out.resolve("%d.ts").toString(), out.resolve("index.m3u8").toString()));
                run(cli, args.toArray(String[]::new));
            }
            run(cli, "-y", "-hide_banner", "-loglevel", "error", "-i", src.toString(), "-t", String.valueOf(DASH_SECONDS),
                    "-map", "0:v", "-c", "copy", "-movflags", "+faststart", dir.resolve("dash-video.mp4").toString());
            run(cli, "-y", "-hide_banner", "-loglevel", "error", "-i", src.toString(), "-t", String.valueOf(DASH_SECONDS),
                    "-map", "0:a", "-c", "copy", "-movflags", "+faststart", dir.resolve("dash-audio.mp4").toString());
        }
        int n = Integer.MAX_VALUE;
        for (String folder : new String[] {"mux", "video", "audio"}) {
            int count = 0;
            while (Files.isRegularFile(dir.resolve(folder).resolve(count + ".ts"))) {
                count++;
            }
            n = Math.min(n, count);
        }
        assertTrue(n >= 10, "segments: " + n);
        return n;
    }

    private static void run(Path cli, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(cli.toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).inheritIO().start();
        assertEquals(0, p.waitFor(), "ffmpeg failed: " + cmd);
    }
}
