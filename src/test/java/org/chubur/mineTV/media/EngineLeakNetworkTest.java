package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolverService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * M7 leak check of the engine alone (MOD_PROMPT §10): opens, plays and closes a player many times and samples the
 * process private bytes and the direct buffer pool after a full GC. Software decoding (the hardware path runs in
 * the game). Needs {@code -Dminetv.test.network=true}.
 */
class EngineLeakNetworkTest {

    @BeforeAll
    static void load() throws Exception {
        NetworkMediaTest.load();
    }

    static double privateMb() {
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        return os.getCommittedVirtualMemorySize() / 1048576.0;
    }

    static double directMb() {
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if (pool.getName().equals("direct")) {
                return pool.getMemoryUsed() / 1048576.0;
            }
        }
        return -1;
    }

    /**
     * JVM Native Memory Tracking (test JVM started with {@code -Dminetv.test.nmt=true}, which adds
     * {@code -XX:NativeMemoryTracking=summary}): {@code baseline} or {@code summary.diff}; null when NMT is off.
     */
    static String nmt(String command) {
        try {
            Object r = ManagementFactory.getPlatformMBeanServer().invoke(
                    new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"), "vmNativeMemory",
                    new Object[] {new String[] {command}}, new String[] {String[].class.getName()});
            return String.valueOf(r);
        } catch (Exception e) {
            return null;
        }
    }

    /** Windows: handle and thread count of this process (a thread or handle that is never closed shows here). */
    static String osCounts() {
        try {
            Process p = new ProcessBuilder("powershell", "-NoProfile", "-Command",
                    "$p = Get-Process -Id " + ProcessHandle.current().pid()
                            + "; 'handles=' + $p.HandleCount + ' threads=' + $p.Threads.Count")
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes()).strip();
            p.waitFor();
            return out;
        } catch (Exception e) {
            return "?";
        }
    }

    static void gc() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(200);
        }
    }

    @Test
    void openPlayCloseDoesNotGrow() throws Exception {
        ResolvedMedia m = ResolverService.resolveNow(
                YoutubeNetworkTest.url("plain", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        PlaybackPlan plan = PlaybackPlan.choose(m, "1080p", "default", 1080);
        java.util.regex.Pattern total = java.util.regex.Pattern.compile("Total: reserved=\\d+KB, committed=(\\d+)KB");
        int cycles = Integer.getInteger("minetv.test.leakCycles", 30);
        List<double[]> samples = new ArrayList<>();
        gc();
        double directBefore = directMb();
        System.out.printf("[leak] before: private %.1f MB, direct buffers %.1f MB%n", privateMb(), directBefore);
        for (int c = 1; c <= cycles; c++) {
            if (Boolean.getBoolean("minetv.test.leakResolve")) { // resolve again every cycle, as a new screen does
                plan = PlaybackPlan.choose(ResolverService.resolveNow(
                        YoutubeNetworkTest.url("plain", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")),
                        "1080p", "default", 1080);
            }
            MediaPlayer p = HardwareDecodingNetworkTest.open(NetworkMediaTest.sourceOf(plan), (c % 10) * 10_000_000L,
                    false, false);
            int frames = HardwareDecodingNetworkTest.poll(p, 2500, null);
            p.close();
            p = null; // the slot would keep the last player (and its 8 frame buffers) reachable during the GC
            gc();
            double[] s = {c, privateMb(), directMb(), frames};
            samples.add(s);
            System.out.printf("[leak] cycle %2d: private %.1f MB, direct buffers %.1f MB, %d frames%n", c, s[1], s[2],
                    frames);
            if (c % 10 == 0 || c == 3) {
                System.out.println("[leak] cycle " + c + ": OS " + osCounts());
            }
            String sum = Boolean.getBoolean("minetv.test.nmt") ? nmt("summary") : null;
            java.util.regex.Matcher tm = sum == null ? null : total.matcher(sum);
            if (tm != null && tm.find()) {
                double jvm = Long.parseLong(tm.group(1)) / 1024.0;
                System.out.printf("[leak] cycle %2d: JVM committed %.1f MB, outside the JVM %.1f MB%n", c, jvm,
                        s[1] - jvm);
            }
            if (c == 3 && Boolean.getBoolean("minetv.test.nmt")) {
                System.out.println("[leak] NMT baseline: " + nmt("baseline"));
            }
        }
        if (Boolean.getBoolean("minetv.test.nmt")) {
            System.out.println("[leak] NMT diff since cycle 3:\n" + nmt("summary.diff scale=KB"));
        }
        // least-squares slope of private bytes after the warm-up (allocator pools, codec tables, HTTP client);
        // single samples scatter by ±20 MB
        int from = Math.min(3, cycles - 2);
        double n = 0, sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (double[] x : samples.subList(from, cycles)) {
            n++;
            sx += x[0];
            sy += x[1];
            sxx += x[0] * x[0];
            sxy += x[0] * x[1];
        }
        double perCycle = (n * sxy - sx * sy) / (n * sxx - sx * sx);
        System.out.printf("[leak] private bytes after cycle %d: slope %+.2f MB per open/close; direct %.1f MB%n",
                from, perCycle, samples.get(cycles - 1)[2]);
        double directMax = samples.stream().mapToDouble(x -> x[2]).max().orElse(0);
        assertTrue(samples.get(cycles - 1)[2] - directBefore < 1, "direct buffers are freed: "
                + directBefore + " → " + samples.get(cycles - 1)[2] + " MB (max " + directMax + ")");
        assertTrue(perCycle < 2, "private bytes grow by " + perCycle + " MB per open/close");
    }
}
