package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.ffmpeg.HardwareDecoder;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.VideoFrame;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolverService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Investigation of the d3d11va memory jumps (M7/M8): several 1080p players decode on the GPU while the process
 * memory (private bytes) and the per-adapter GPU memory counters of the process are sampled; then they are closed
 * and the memory is sampled again, a few cycles. Each configuration runs in its own child JVM (see
 * {@link HardwareDecodingNetworkTest} for why). Runs only with {@code -Dminetv.test.hwmem=true} on Windows.
 */
class HwMemoryProbeTest {

    @BeforeAll
    static void load() throws Exception {
        assumeTrue(Boolean.getBoolean("minetv.test.hwmem"), "pass -Dminetv.test.hwmem=true");
        assumeTrue(HardwareDecoder.api() != null, "hardware decoding is Windows-only");
        NetworkMediaTest.load();
    }

    private static long privateMb() {
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        return os.getCommittedVirtualMemorySize() >> 20;
    }

    /** GPU memory of this process per adapter (LUID): "luid dedicated/shared MB; ..." from the perf counters. */
    private static String gpuMemory() throws Exception {
        long pid = ProcessHandle.current().pid();
        String ps = "$s = (Get-Counter -ErrorAction SilentlyContinue '\\GPU Process Memory(pid_" + pid
                + "_*)\\Dedicated Usage','\\GPU Process Memory(pid_" + pid + "_*)\\Shared Usage').CounterSamples;"
                + " $s | ForEach-Object { $_.InstanceName + '|' + ($_.Path -replace '.*\\\\','') + '|' + $_.CookedValue }";
        Process p = new ProcessBuilder("powershell", "-NoProfile", "-Command", ps).redirectErrorStream(true).start();
        StringBuilder b = new StringBuilder();
        java.util.Map<String, long[]> byLuid = new java.util.TreeMap<>();
        try (var r = p.inputReader()) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\\|");
                if (f.length != 3) {
                    continue;
                }
                String luid = f[0].replaceAll(".*luid_(0x[0-9a-f]+_0x[0-9a-f]+).*", "$1");
                long mb = (long) Double.parseDouble(f[2].replace(',', '.')) >> 20;
                long[] v = byLuid.computeIfAbsent(luid, k -> new long[2]);
                v[f[1].startsWith("dedicated") ? 0 : 1] += mb;
            }
        }
        p.waitFor(30, TimeUnit.SECONDS);
        byLuid.forEach((k, v) -> {
            if (v[0] + v[1] > 0) {
                b.append(b.isEmpty() ? "" : ",").append(k.substring(k.length() - 4)).append(':').append(v[0])
                        .append('/').append(v[1]);
            }
        });
        return b.isEmpty() ? "-" : b.toString();
    }

    private static void sample(String phase) throws Exception {
        System.out.printf(Locale.ROOT, "SAMPLE phase=%s private=%d gpu=%s%n", phase, privateMb(), gpuMemory());
    }

    /** Child: {@code <url> <players> <seconds> <cycles> <hardware>}. */
    public static void main(String[] args) throws Exception {
        NetworkMediaTest.ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
        String url = args[0];
        int players = Integer.parseInt(args[1]);
        int seconds = Integer.parseInt(args[2]);
        int cycles = Integer.parseInt(args[3]);
        boolean hardware = Boolean.parseBoolean(args[4]);
        ResolvedMedia m = ResolverService.resolveNow(url);
        PlaybackPlan plan = PlaybackPlan.choose(m, "1080p", "default", 1080);
        System.gc();
        sample("start");
        for (int c = 1; c <= cycles; c++) {
            List<MediaPlayer> ps = new ArrayList<>();
            for (int i = 0; i < players; i++) {
                ps.add(new MediaPlayer(NetworkMediaTest.ff, NetworkMediaTest.sourceOf(plan),
                        MediaPlayer.Options.defaults(30_000_000L + i * 7_000_000L, false, 1.0)
                                .withHardwareDecoding(hardware), new AvProbe().factory()));
            }
            long peak = 0;
            long end = System.nanoTime() + seconds * 1_000_000_000L;
            long shown = 0;
            while (System.nanoTime() < end) {
                for (MediaPlayer p : ps) {
                    VideoFrame f = p.pollFrame(System.nanoTime());
                    if (f != null) {
                        shown++;
                        p.releaseFrame(f);
                    }
                }
                peak = Math.max(peak, privateMb());
                Thread.sleep(16);
            }
            int[] pool = ps.getFirst().hardwarePool();
            System.out.printf(Locale.ROOT, "POOL cycle=%d decoder=%s codec=%s size=%dx%d pool=%s shown=%d peak=%d%n", c,
                    ps.getFirst().videoDecoder().replace(' ', '_'), ps.getFirst().videoCodec(),
                    ps.getFirst().videoWidth(), ps.getFirst().videoHeight(),
                    pool == null ? "-" : Arrays.toString(pool).replace(" ", ""), shown, peak);
            sample("playing" + c);
            for (MediaPlayer p : ps) {
                p.close();
            }
            ps.clear();
            System.gc();
            Thread.sleep(3000);
            sample("closed" + c);
        }
        System.exit(0);
    }

    private static List<String> child(String name, boolean hardware, String... props) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElseThrow());
        cmd.add("--enable-native-access=ALL-UNNAMED");
        System.getProperties().forEach((k, v) -> {
            String key = k.toString();
            if (key.startsWith("minetv.") && !key.startsWith("minetv.hw.")) {
                cmd.add("-D" + key + "=" + v);
            }
        });
        cmd.addAll(Arrays.asList(props));
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), HwMemoryProbeTest.class.getName(),
                YoutubeNetworkTest.url("plain", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                String.valueOf(Integer.getInteger("minetv.hwmem.players", 6)),
                String.valueOf(Integer.getInteger("minetv.hwmem.seconds", 15)),
                String.valueOf(Integer.getInteger("minetv.hwmem.cycles", 3)), String.valueOf(hardware)));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        StringBuilder all = new StringBuilder();
        try (var r = proc.inputReader()) {
            String line;
            while ((line = r.readLine()) != null) {
                all.append(line).append('\n');
                if (line.startsWith("SAMPLE ") || line.startsWith("POOL ") || line.contains("Video decoder of")) {
                    lines.add(line);
                    System.out.println("[hwmem " + name + "] " + line);
                }
            }
        }
        assertTrue(proc.waitFor(10, TimeUnit.MINUTES), "child finished");
        assertEquals(0, proc.exitValue(), () -> "child exit 0x" + Integer.toHexString(proc.exitValue()) + "\n" + all);
        return lines;
    }

    @Test
    void poolSizeAndAdapters() throws Exception {
        String only = System.getProperty("minetv.hwmem.only", "");
        String[][] configs = {
                {"software", "false"},
                {"hw-default", "true"},
                {"hw-threads0", "true", "-Dminetv.hw.threads=0"},
                {"hw-adapter0", "true", "-Dminetv.hw.adapter=0"},
                {"hw-adapter1", "true", "-Dminetv.hw.adapter=1"},
        };
        for (String[] c : configs) {
            if (!only.isEmpty() && !Arrays.asList(only.split(",")).contains(c[0])) {
                continue;
            }
            child(c[0], Boolean.parseBoolean(c[1]), Arrays.copyOfRange(c, 2, c.length));
        }
    }
}
