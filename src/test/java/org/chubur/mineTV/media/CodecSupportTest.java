package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.ffmpeg.VideoDecoders;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.chubur.mineTV.media.player.VideoFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Which video codecs the bundled FFmpeg decodes in software ({@link VideoDecoders}), and real playback of HEVC
 * and AV1 files when {@code -Dminetv.test.codecMedia=<dir>} holds {@code hevc.mp4}, {@code av1.mp4} and
 * {@code hlshevc/index.m3u8} (fMP4 HLS, the Twitch Enhanced Broadcasting container). The hardware runs happen in
 * a child JVM, as in {@link HardwareDecodingNetworkTest}: a D3D11 device aborts Gradle's test worker.
 */
class CodecSupportTest {

    private static Ffmpeg ff;

    @BeforeAll
    static void load() throws Exception {
        assumeTrue(FfmpegLibrary.usesBundled(), "bundled natives are windows-x86_64 only");
        ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
    }

    @Test
    void bundledBuildDecodesH264HevcVp9AndAv1InSoftware() {
        VideoDecoders d = VideoDecoders.probe(ff);
        System.out.println("[codecs] " + d.describe());
        assertTrue(d.decodes("avc1.64002a"));
        assertTrue(d.decodes("hvc1.1.6.L120.90"));
        assertTrue(d.decodes("vp09.00.40.08"));
        assertTrue(d.decodes("av01.0.08M.08"));
        assertTrue(d.decodes("")); // unknown: left to FFmpeg
    }

    @Test
    void playsHevcAndAv1() throws Exception {
        String dir = System.getProperty("minetv.test.codecMedia", "");
        assumeTrue(!dir.isEmpty() && Files.isDirectory(Path.of(dir)), "no -Dminetv.test.codecMedia");
        check(play(ff, Path.of(dir, "hevc.mp4").toString(), false), "hevc");
        check(play(ff, Path.of(dir, "av1.mp4").toString(), false), "libaom-av1");
        check(play(ff, Path.of(dir, "hlshevc", "index.m3u8").toString(), false), "hevc");
        // hardware decoding on (the client default): HEVC on the GPU; AV1 on the GPU or, without a GPU AV1
        // decoder, in libaom (FFmpeg's own av1 decoder is hardware-only)
        check(child(Path.of(dir, "hevc.mp4").toString()), "hevc");
        check(child(Path.of(dir, "av1.mp4").toString()), null);
    }

    private static void check(String result, String codec) {
        System.out.println("[codecs] " + result);
        String[] f = result.split("\\|");
        if (codec != null) {
            assertEquals(codec, f[1].strip(), result);
        }
        assertTrue(Integer.parseInt(f[4].strip()) > 60, result);
    }

    /** @return {@code file | codec | decoder | size | frames} after 4 s of playback */
    static String play(Ffmpeg ff, String media, boolean hardware) throws Exception {
        MediaPlayer p = new MediaPlayer(ff, media, MediaPlayer.Options.defaults(0).withHardwareDecoding(hardware),
                (rate, ch, gen) -> new SilentAudioOutput(rate, 1_000_000, System::nanoTime, gen));
        try {
            int frames = 0;
            long t0 = System.nanoTime();
            while (System.nanoTime() - t0 < 4_000_000_000L && p.state() != MediaPlayer.State.ENDED) {
                assertTrue(p.state() != MediaPlayer.State.FAILED, () -> media + ": " + p.error());
                VideoFrame f = p.pollFrame(System.nanoTime());
                if (f != null) {
                    frames++;
                    p.releaseFrame(f);
                }
                Thread.sleep(16);
            }
            return Path.of(media).getFileName() + (hardware ? " (hardware on)" : "") + " | " + p.videoCodec()
                    + " | " + p.videoDecoder() + " | " + p.videoWidth() + "x" + p.videoHeight() + " | " + frames;
        } finally {
            p.close();
        }
    }

    /** Child entry: {@code <file>}; plays it with hardware decoding on and prints {@code RESULT <play line>}. */
    public static void main(String[] args) throws Exception {
        Ffmpeg f = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
        System.out.println("RESULT " + play(f, args[0], true));
        System.exit(0);
    }

    private static String child(String media) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElseThrow());
        cmd.add("--enable-native-access=ALL-UNNAMED");
        cmd.add("-Dminetv.test.natives=" + System.getProperty("minetv.test.natives"));
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), CodecSupportTest.class.getName(), media));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        String result = null;
        try (var r = proc.inputReader()) {
            String line;
            while ((line = r.readLine()) != null) {
                out.append(line).append('\n');
                if (line.startsWith("RESULT ")) {
                    result = line.substring(7);
                }
            }
        }
        assertTrue(proc.waitFor(2, TimeUnit.MINUTES), "child finished");
        assertEquals(0, proc.exitValue(), () -> "child exit 0x" + Integer.toHexString(proc.exitValue()) + "\n" + out);
        assertTrue(result != null, () -> "no RESULT line:\n" + out);
        return result;
    }
}
