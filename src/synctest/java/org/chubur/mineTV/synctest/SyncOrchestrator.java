package org.chubur.mineTV.synctest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Two-client synchronisation test (PLAN.md §8 M4), run by {@code ./gradlew syncTest}.
 *
 * <p>Starts a local HTTP server for the media file (with Range support, like a CDN), a dedicated server
 * (Fabric from the {@code syncServer} Loom run, or Paper with the MineTV plugin) in offline mode on a flat
 * world, and two clients from the {@code syncClientA}/{@code syncClientB} Loom runs with different user names.
 * Client A ({@code -Dminetv.synctest=setup}) builds the screen and starts the media; client B joins later.
 * The scenario then drives the server console: seek forward and back, pause, play and speed changes. Both
 * clients log one {@code [SYNC]} line per server second ({@code -Dminetv.syncLog=true}); the orchestrator
 * collects them and reports, for every event, each client's drift to the server timeline and the
 * difference between the two clients 10 s after the event (target ±80 ms), the settle time and the worst
 * drift afterwards. Scenario {@code long} plays the media for {@code --minutes} with client A only and
 * reports A/V offset and timeline drift at the start, middle and end.
 *
 * <p>Arguments: {@code --launch <dir> --media <file> [--server fabric|paper] [--paper-jar <jar>]
 * [--plugin-jar <jar>] [--scenario default|long] [--minutes 30] [--port 25577] [--out <dir>]}.
 */
public final class SyncOrchestrator {

    private static final Pattern ANSI = Pattern.compile("\u001B\\[[;\\d]*m");
    private static final Pattern SYNC = Pattern.compile("\\[SYNC] screen=(\\S+) mode=(\\S+) state=(\\S+) rev=(\\d+) "
            + "serverNow=(\\d+) target=(\\S+) clock=(\\S+) drift=(\\S+) filt=(\\S+) comp=(\\S+) speed=(\\S+) "
            + "player=(\\S+) seeks=(\\d+) seekLat=(-?\\d+) followRes=(\\S+) lead=(\\S+) out=(\\S+) wallMs=(\\d+)");
    private static final Pattern AV = Pattern.compile("\\[A/V] '(\\S+)' t=\\S+ clock=\\S+ frames=(\\d+) drop=(\\d+) "
            + "offset mean=([+-]?[\\d.]+)ms p95\\|\\.\\|=([\\d.]+)ms max\\|\\.\\|=([\\d.]+)ms \\| fps=(\\d+)");
    private static final long TARGET_MS = 80;

    /** One {@code [SYNC]} line. */
    record Sample(String client, long serverNow, long wallMs, String state, long rev, Double drift, double comp,
                  double speed, String player, int seeks, int seekLat, Double followRes) {
    }

    /** One {@code [A/V]} window (one second). */
    record AvWindow(String client, long receivedMs, int frames, int drop, double mean, double p95, double max,
                    int fps) {
    }

    /** One scenario event. */
    record Event(String name, String command, long atMs, long untilMs) {
    }

    private final Map<String, String> opts;
    private final Path out;
    private final List<Sample> samples = new CopyOnWriteArrayList<>();
    private final List<AvWindow> avWindows = new CopyOnWriteArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private final List<Proc> procs = new CopyOnWriteArrayList<>();
    private final Map<String, Long> firstSampleMs = new ConcurrentHashMap<>();
    private Proc server;
    private HttpServer media;

    private SyncOrchestrator(Map<String, String> opts) {
        this.opts = opts;
        this.out = Path.of(opts.getOrDefault("out", "build/synctest"));
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            opts.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        SyncOrchestrator o = new SyncOrchestrator(opts);
        int code;
        try {
            code = o.run();
        } finally {
            o.shutdown();
        }
        System.exit(code);
    }

    // ================================================================== processes

    /** A launch description written by the {@code prepareSyncLaunch} Gradle task. */
    record Launch(String java, Path dir, List<String> jvm, String main, List<String> args) {
        static Launch read(Path file) throws IOException {
            String java = null;
            Path dir = null;
            String main = null;
            List<String> jvm = new ArrayList<>();
            List<String> args = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String k = line.substring(0, eq);
                String v = line.substring(eq + 1);
                switch (k) {
                    case "java" -> java = v;
                    case "dir" -> dir = Path.of(v);
                    case "main" -> main = v;
                    case "jvm" -> jvm.add(v);
                    case "arg" -> args.add(v);
                    default -> { }
                }
            }
            if (java == null || dir == null || main == null) {
                throw new IOException("incomplete launch file " + file);
            }
            return new Launch(java, dir, jvm, main, args);
        }

        List<String> command(List<String> extraJvm, List<String> extraArgs) {
            List<String> cmd = new ArrayList<>();
            cmd.add(java);
            cmd.addAll(jvm);
            cmd.addAll(extraJvm);
            cmd.add(main);
            cmd.addAll(args);
            cmd.addAll(extraArgs);
            return cmd;
        }
    }

    /** A child process whose output is logged to a file and scanned line by line. */
    final class Proc {
        final String name;
        final Process process;
        final BufferedWriter stdin;
        final List<String> recent = new CopyOnWriteArrayList<>();

        Proc(String name, List<String> command, Path dir, Path log) throws IOException {
            this.name = name;
            Files.createDirectories(dir);
            ProcessBuilder pb = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
            this.process = pb.start();
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            Thread.ofPlatform().daemon().name("out-" + name).start(() -> pump(log));
            procs.add(this);
            say("started %s (pid %d)", name, process.pid());
        }

        private void pump(Path log) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream(),
                    StandardCharsets.UTF_8));
                 BufferedWriter w = Files.newBufferedWriter(log, StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null) {
                    String clean = ANSI.matcher(line).replaceAll("");
                    w.write(clean);
                    w.newLine();
                    w.flush();
                    recent.add(clean);
                    if (recent.size() > 4000) {
                        recent.subList(0, 2000).clear();
                    }
                    onLine(name, clean);
                }
            } catch (IOException e) {
                // process ended
            }
        }

        void command(String c) {
            try {
                stdin.write(c);
                stdin.newLine();
                stdin.flush();
                say("console> %s", c);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        boolean await(Predicate<String> match, long timeoutMs) throws InterruptedException {
            long end = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < end) {
                for (String line : List.copyOf(recent)) {
                    if (match.test(line)) {
                        return true;
                    }
                }
                if (!process.isAlive()) {
                    return false;
                }
                Thread.sleep(200);
            }
            return false;
        }

        void stop(boolean graceful) {
            if (graceful && process.isAlive()) {
                try {
                    command("stop");
                    if (process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                        return;
                    }
                } catch (Exception e) {
                    // fall through to destroy
                }
            }
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();
            try {
                if (!process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void onLine(String proc, String line) {
        Matcher m = SYNC.matcher(line);
        if (m.find() && m.group(1).equals("sync")) {
            Sample s = new Sample(proc, Long.parseLong(m.group(5)), Long.parseLong(m.group(18)), m.group(3),
                    Long.parseLong(m.group(4)), num(m.group(8)), Double.parseDouble(m.group(10)),
                    Double.parseDouble(m.group(11)), m.group(12), Integer.parseInt(m.group(13)),
                    Integer.parseInt(m.group(14)), num(m.group(15)));
            samples.add(s);
            firstSampleMs.putIfAbsent(proc, s.serverNow());
            return;
        }
        Matcher a = AV.matcher(line);
        if (a.find() && a.group(1).equals("sync")) {
            avWindows.add(new AvWindow(proc, System.currentTimeMillis(), Integer.parseInt(a.group(2)),
                    Integer.parseInt(a.group(3)), Double.parseDouble(a.group(4)), Double.parseDouble(a.group(5)),
                    Double.parseDouble(a.group(6)), Integer.parseInt(a.group(7))));
        }
    }

    private static Double num(String s) {
        return "NONE".equals(s) ? null : Double.parseDouble(s);
    }

    private static void say(String fmt, Object... args) {
        System.out.println("[synctest " + java.time.LocalTime.now().withNano(0) + "] " + String.format(Locale.ROOT, fmt, args));
    }

    // ================================================================== media server

    /** Serves one file with Range support on 127.0.0.1. @return its URL */
    private String startMediaServer(Path file) throws IOException {
        media = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        media.setExecutor(Executors.newCachedThreadPool());
        String name = file.getFileName().toString();
        media.createContext("/", ex -> serve(ex, file));
        media.start();
        return "http://127.0.0.1:" + media.getAddress().getPort() + "/" + name.replace(" ", "%20");
    }

    private static void serve(HttpExchange ex, Path file) throws IOException {
        long size = Files.size(file);
        long start = 0;
        long end = size - 1;
        String range = ex.getRequestHeaders().getFirst("Range");
        int status = 200;
        if (range != null && range.startsWith("bytes=")) {
            String[] p = range.substring(6).split("-", 2);
            if (!p[0].isEmpty()) {
                start = Long.parseLong(p[0].trim());
                if (p.length > 1 && !p[1].isBlank()) {
                    end = Math.min(end, Long.parseLong(p[1].trim()));
                }
            } else if (p.length > 1) {
                start = Math.max(0, size - Long.parseLong(p[1].trim()));
            }
            status = 206;
            ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + size);
        }
        ex.getResponseHeaders().set("Accept-Ranges", "bytes");
        ex.getResponseHeaders().set("Content-Type", "video/mp4");
        long len = end - start + 1;
        if ("HEAD".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(status, -1);
            ex.close();
            return;
        }
        ex.sendResponseHeaders(status, len);
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r"); OutputStream os = ex.getResponseBody()) {
            raf.seek(start);
            byte[] buf = new byte[256 * 1024];
            long left = len;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) {
                    break;
                }
                os.write(buf, 0, n);
                left -= n;
            }
        } catch (IOException e) {
            // client closed the connection (seek): normal
        }
    }

    // ================================================================== setup

    private static void writeProperties(Path file, Map<String, String> values) throws IOException {
        Map<String, String> merged = new LinkedHashMap<>();
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (!line.startsWith("#") && eq > 0) {
                    merged.put(line.substring(0, eq), line.substring(eq + 1));
                }
            }
        }
        merged.putAll(values);
        StringBuilder sb = new StringBuilder();
        merged.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        Files.createDirectories(file.getParent());
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void writeOptions(Path file, Path template, Map<String, String> values) throws IOException {
        Map<String, String> merged = new LinkedHashMap<>();
        Path src = Files.exists(file) ? file : template;
        if (src != null && Files.exists(src)) {
            for (String line : Files.readAllLines(src, StandardCharsets.UTF_8)) {
                int c = line.indexOf(':');
                if (c > 0) {
                    merged.put(line.substring(0, c), line.substring(c + 1));
                }
            }
        }
        merged.putAll(values);
        StringBuilder sb = new StringBuilder();
        merged.forEach((k, v) -> sb.append(k).append(':').append(v).append('\n'));
        Files.createDirectories(file.getParent());
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) {
            return;
        }
        try (var walk = Files.walk(p)) {
            for (Path x : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(x);
            }
        }
    }

    private void prepareServerDir(Path dir, int port) throws IOException {
        Files.createDirectories(dir);
        deleteTree(dir.resolve("world"));
        deleteTree(dir.resolve("world_nether"));
        deleteTree(dir.resolve("world_the_end"));
        deleteTree(dir.resolve("minetv"));          // Fabric: screens.json
        deleteTree(dir.resolve("plugins/MineTV"));  // Paper plugin: data and default config
        Files.writeString(dir.resolve("ops.json"), "[]");
        Files.writeString(dir.resolve("eula.txt"), "eula=true\n");
        writeProperties(dir.resolve("server.properties"), Map.ofEntries(
                Map.entry("online-mode", "false"),
                Map.entry("server-port", Integer.toString(port)),
                Map.entry("level-type", "minecraft\\:flat"),
                Map.entry("level-seed", "minetv"),
                Map.entry("generate-structures", "false"),
                Map.entry("spawn-protection", "0"),
                Map.entry("difficulty", "peaceful"),
                Map.entry("gamemode", "survival"),
                Map.entry("view-distance", "6"),
                Map.entry("simulation-distance", "4"),
                Map.entry("enforce-secure-profile", "false"),
                Map.entry("motd", "MineTV sync test")));
    }

    private Proc startClient(Launch l, String name, String role, String url, Path template) throws IOException {
        writeOptions(l.dir().resolve("options.txt"), template, Map.ofEntries(
                Map.entry("pauseOnLostFocus", "false"),
                Map.entry("renderDistance", "6"),
                Map.entry("simulationDistance", "5"),
                Map.entry("maxFps", "60"),
                // vanilla drops to 30 fps after a minute without input ("afk"); only a minimized window may
                Map.entry("inactivityFpsLimit", "\"minimized\""),
                Map.entry("enableVsync", "false"),
                Map.entry("soundCategory_master", "0.0"),
                Map.entry("onboardAccessibility", "false"),
                Map.entry("joinedFirstServer", "true"),
                Map.entry("skipMultiplayerWarning", "true"),
                Map.entry("tutorialStep", "none")));
        List<String> jvm = List.of("-Dminetv.synctest=" + role, "-Dminetv.synctest.url=" + url,
                "-Dminetv.syncLog=true", "-Dminetv.autotest.gain=0");
        return new Proc(name, l.command(jvm, List.of("--width", "854", "--height", "480")), l.dir(),
                out.resolve(name + ".log"));
    }

    // ================================================================== scenario

    private int run() throws Exception {
        Files.createDirectories(out);
        Path launchDir = Path.of(opts.getOrDefault("launch", "build/synctest/launch"));
        Path mediaFile = Path.of(opts.getOrDefault("media", ""));
        if (!Files.isRegularFile(mediaFile)) {
            say("media file not found: %s (pass -Dminetv.synctest.media=<file>)", mediaFile);
            return 2;
        }
        int port = Integer.parseInt(opts.getOrDefault("port", "25577"));
        String kind = opts.getOrDefault("server", "fabric");
        String scenario = opts.getOrDefault("scenario", "default");
        String url = startMediaServer(mediaFile);
        say("media %s served as %s", mediaFile, url);

        Launch clientA = Launch.read(launchDir.resolve("syncClientA.launch"));
        Launch clientB = Launch.read(launchDir.resolve("syncClientB.launch"));
        Path template = Path.of("run/options.txt");
        if ("paper".equals(kind)) {
            Path dir = Path.of(opts.getOrDefault("paper-dir", "run/syncpaper")).toAbsolutePath();
            prepareServerDir(dir, port);
            Path plugins = dir.resolve("plugins");
            Files.createDirectories(plugins);
            Path plugin = Path.of(opts.get("plugin-jar"));
            Files.copy(plugin, plugins.resolve("MineTV.jar"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String java = clientA.java();
            server = new Proc("server", List.of(java, "-Xmx2G", "-jar", Path.of(opts.get("paper-jar")).toAbsolutePath()
                    .toString(), "--nogui"), dir, out.resolve("server.log"));
        } else {
            Launch s = Launch.read(launchDir.resolve("syncServer.launch"));
            prepareServerDir(s.dir(), port);
            List<String> args = s.args().contains("nogui") ? List.of() : List.of("nogui");
            server = new Proc("server", s.command(List.of(), args), s.dir(), out.resolve("server.log"));
        }
        if (!server.await(l -> l.contains("Done (") && l.contains("help"), 300_000)) {
            say("server did not start, see %s", out.resolve("server.log"));
            return 3;
        }
        Proc a = startClient(clientA, "clientA", "setup", url, template);
        if (!server.await(l -> l.contains("SyncA joined the game"), 300_000)) {
            say("client A did not join, see %s", out.resolve("clientA.log"));
            return 4;
        }
        server.command("op SyncA");
        if (!waitFor(() -> samples.stream().anyMatch(s -> s.client().equals("clientA") && "PLAYING".equals(s.player())),
                240_000)) {
            say("client A did not start playing, see %s", out.resolve("clientA.log"));
            return 5;
        }
        say("client A plays the screen");
        if ("long".equals(scenario)) {
            return longRun(a);
        }
        return defaultScenario(clientB, url, template);
    }

    private interface Check {
        boolean ok();
    }

    private static boolean waitFor(Check c, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (c.ok()) {
                return true;
            }
            Thread.sleep(250);
        }
        return false;
    }

    private void step(String name, String command, long holdMs) throws InterruptedException {
        long at = System.currentTimeMillis();
        if (command != null) {
            server.command(command);
        }
        Thread.sleep(holdMs);
        events.add(new Event(name, command == null ? "" : command, at, System.currentTimeMillis()));
    }

    private int defaultScenario(Launch clientB, String url, Path template) throws Exception {
        Thread.sleep(20_000); // A alone for a while, so B joins a running timeline
        long bStart = System.currentTimeMillis();
        startClient(clientB, "clientB", "watch", url, template);
        if (!waitFor(() -> firstSampleMs.containsKey("clientB"), 300_000)) {
            say("client B did not open the screen, see %s", out.resolve("clientB.log"));
            return 6;
        }
        long joined = firstSampleMs.get("clientB");
        say("client B opened the screen %.1f s after launch", (joined - bStart) / 1000.0);
        Thread.sleep(Math.max(0, joined + 25_000 - System.currentTimeMillis()));
        events.add(new Event("join (B late)", "-", joined, System.currentTimeMillis()));
        String s = " --screen sync";
        step("seek +4 min (to 5:00)", "mtv seek 5:00" + s, 25_000);
        step("seek back (to 1:00)", "mtv seek 1:00" + s, 25_000);
        step("seek +5 s (small)", "mtv seek +5" + s, 20_000);
        step("pause", "mtv pause" + s, 15_000);
        step("play", "mtv play" + s, 25_000);
        step("speed 1.5", "mtv speed 1.5" + s, 25_000);
        step("speed 0.5", "mtv speed 0.5" + s, 25_000);
        step("speed 1.0", "mtv speed 1" + s, 25_000);
        return report();
    }

    // ================================================================== evaluation

    /** Drift values of one client inside an event window, by server time. */
    private List<Sample> window(String client, Event e) {
        return samples.stream().filter(x -> x.client().equals(client) && x.serverNow() >= e.atMs()
                && x.serverNow() < e.untilMs()).sorted(Comparator.comparingLong(Sample::serverNow)).toList();
    }

    private static Optional<Sample> at(List<Sample> w, long t) {
        return w.stream().filter(x -> x.serverNow() >= t && x.drift() != null).findFirst();
    }

    private static String ms(Double v) {
        return v == null ? "—" : String.format(Locale.ROOT, "%+.1f", v);
    }

    /** @return seconds after the event from which |drift| stays ≤ 80 ms, or null */
    private static Double settle(List<Sample> w, long t0) {
        Double from = null;
        for (Sample x : w) {
            if (x.drift() == null) {
                continue;
            }
            if (Math.abs(x.drift()) <= TARGET_MS) {
                if (from == null) {
                    from = (x.serverNow() - t0) / 1000.0;
                }
            } else {
                from = null;
            }
        }
        return from;
    }

    private static double maxAbsAfter(List<Sample> w, long t) {
        return w.stream().filter(x -> x.serverNow() >= t && x.drift() != null)
                .mapToDouble(x -> Math.abs(x.drift())).max().orElse(Double.NaN);
    }

    private int report() throws IOException {
        StringBuilder sb = new StringBuilder();
        String kind = opts.getOrDefault("server", "fabric");
        sb.append("# MineTV two-client sync test (").append(kind).append(" server)\n\n");
        sb.append("Drift = client player position − server timeline (ms, + = ahead), sampled once per server second. ")
                .append("“@10 s” = first sample ≥ 10 s after the event. Target |drift| and |A−B| ≤ 80 ms.\n\n");
        sb.append("| event | A @10 s | B @10 s | A−B @10 s | settle A / B (s) | max |drift| A / B after 10 s | max |A−B| after 10 s | result |\n");
        sb.append("|---|---|---|---|---|---|---|---|\n");
        boolean allOk = true;
        for (Event e : events) {
            List<Sample> wa = window("clientA", e);
            List<Sample> wb = window("clientB", e);
            long t10 = e.atMs() + 10_000;
            Optional<Sample> a10 = at(wa, t10);
            Optional<Sample> b10 = at(wb, t10);
            Double diff10 = null;
            double maxDiff = 0;
            boolean first = true;
            for (Sample x : wa) {
                if (x.drift() == null || x.serverNow() < t10) {
                    continue;
                }
                long sec = x.serverNow() / 1000;
                Optional<Sample> y = wb.stream().filter(z -> z.serverNow() / 1000 == sec && z.drift() != null).findFirst();
                if (y.isPresent()) {
                    double d = x.drift() - y.get().drift();
                    if (first) {
                        diff10 = d;
                        first = false;
                    }
                    maxDiff = Math.max(maxDiff, Math.abs(d));
                }
            }
            double ma = maxAbsAfter(wa, t10);
            double mb = maxAbsAfter(wb, t10);
            boolean ok = a10.isPresent() && b10.isPresent() && diff10 != null
                    && Math.abs(a10.get().drift()) <= TARGET_MS && Math.abs(b10.get().drift()) <= TARGET_MS
                    && Math.abs(diff10) <= TARGET_MS && ma <= TARGET_MS && mb <= TARGET_MS && maxDiff <= TARGET_MS;
            allOk &= ok;
            Double sa = settle(wa, e.atMs());
            Double sbb = settle(wb, e.atMs());
            sb.append(String.format(Locale.ROOT, "| %s | %s | %s | %s | %s / %s | %.1f / %.1f | %.1f | %s |%n", e.name(),
                    ms(a10.map(Sample::drift).orElse(null)), ms(b10.map(Sample::drift).orElse(null)), ms(diff10),
                    sa == null ? "—" : String.format(Locale.ROOT, "%.0f", sa),
                    sbb == null ? "—" : String.format(Locale.ROOT, "%.0f", sbb), ma, mb, maxDiff, ok ? "OK" : "FAIL"));
        }
        sb.append('\n');
        sb.append("| client | samples | clock-sync error mean / max (ms) | seeks | seek latency median (ms) | follow residual median (ms) |\n");
        sb.append("|---|---|---|---|---|---|\n");
        for (String c : List.of("clientA", "clientB")) {
            List<Sample> all = samples.stream().filter(x -> x.client().equals(c)).toList();
            if (all.isEmpty()) {
                continue;
            }
            double meanErr = all.stream().mapToDouble(x -> x.serverNow() - x.wallMs()).average().orElse(0);
            double maxErr = all.stream().mapToDouble(x -> Math.abs(x.serverNow() - x.wallMs())).max().orElse(0);
            int seeks = all.get(all.size() - 1).seeks();
            List<Integer> lat = all.stream().map(Sample::seekLat).distinct().sorted().toList();
            List<Double> res = all.stream().map(Sample::followRes).filter(java.util.Objects::nonNull)
                    .filter(v -> v != 0).distinct().sorted().toList();
            sb.append(String.format(Locale.ROOT, "| %s | %d | %+.1f / %.1f | %d | %s | %s |%n", c, all.size(), meanErr,
                    maxErr, seeks, lat.isEmpty() ? "—" : lat.get(lat.size() / 2).toString(),
                    res.isEmpty() ? "—" : String.format(Locale.ROOT, "%+.1f", res.get(res.size() / 2))));
        }
        sb.append("\nResult: ").append(allOk ? "**all events within ±80 ms**" : "**some events outside ±80 ms**").append('\n');
        Path file = out.resolve("report-" + kind + ".md");
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
        writeSamples();
        System.out.println(sb);
        say("report written to %s", file.toAbsolutePath());
        return allOk ? 0 : 1;
    }

    private void writeSamples() throws IOException {
        StringBuilder csv = new StringBuilder("client,serverNow,wallMs,state,rev,drift,comp,speed,player,seeks,seekLat\n");
        for (Sample s : samples) {
            csv.append(String.format(Locale.ROOT, "%s,%d,%d,%s,%d,%s,%.4f,%.2f,%s,%d,%d%n", s.client(), s.serverNow(),
                    s.wallMs(), s.state(), s.rev(), s.drift() == null ? "" : s.drift().toString(), s.comp(), s.speed(),
                    s.player(), s.seeks(), s.seekLat()));
        }
        StringBuilder ev = new StringBuilder("name,command,atMs,untilMs\n");
        for (Event e : events) {
            ev.append(e.name()).append(',').append(e.command()).append(',').append(e.atMs()).append(',')
                    .append(e.untilMs()).append('\n');
        }
        Files.writeString(out.resolve("samples.csv"), csv, StandardCharsets.UTF_8);
        Files.writeString(out.resolve("events.csv"), ev, StandardCharsets.UTF_8);
    }

    // ================================================================== long run

    private int longRun(Proc a) throws Exception {
        long minutes = Long.parseLong(opts.getOrDefault("minutes", "30"));
        long start = firstSampleMs.get("clientA");
        long end = start + minutes * 60_000;
        say("long run: %d min", minutes);
        while (System.currentTimeMillis() < end) {
            if (!a.process.isAlive()) {
                say("client A exited early");
                break;
            }
            Thread.sleep(10_000);
            long done = (System.currentTimeMillis() - start) / 60_000;
            if (done > 0 && (System.currentTimeMillis() - start) % 60_000 < 10_000) {
                Sample last = samples.stream().filter(x -> x.client().equals("clientA")).reduce((x, y) -> y).orElse(null);
                say("minute %d: drift %s ms, comp %.4f", done, last == null ? "?" : ms(last.drift()),
                        last == null ? 1.0 : last.comp());
            }
        }
        long actualEnd = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "# MineTV long run (%s server, %d min, SHARED, client A)%n%n",
                opts.getOrDefault("server", "fabric"), minutes));
        sb.append("| window | A/V frames | dropped | A/V offset mean (ms) | A/V p95 |off| (ms, worst second) | A/V max |off| (ms) | render fps (min) | drift mean (ms) | max |drift| (ms) | compensation range |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|---|\n");
        long total = actualEnd - start;
        long[][] windows = {{0, 60_000}, {total / 2 - 30_000, total / 2 + 30_000}, {total - 60_000, total}};
        String[] names = {"start (0–1 min)", "middle", "end (last min)"};
        for (int i = 0; i < 3; i++) {
            long w0 = start + windows[i][0];
            long w1 = start + windows[i][1];
            List<AvWindow> av = avWindows.stream().filter(x -> x.client().equals("clientA") && x.receivedMs() >= w0
                    && x.receivedMs() < w1).toList();
            List<Sample> ss = samples.stream().filter(x -> x.client().equals("clientA") && x.serverNow() >= w0
                    && x.serverNow() < w1 && x.drift() != null).toList();
            int frames = av.stream().mapToInt(AvWindow::frames).sum();
            int drops = av.stream().mapToInt(AvWindow::drop).sum();
            double mean = frames == 0 ? 0 : av.stream().mapToDouble(x -> x.mean() * x.frames()).sum() / frames;
            double p95 = av.stream().mapToDouble(AvWindow::p95).max().orElse(Double.NaN);
            double max = av.stream().mapToDouble(AvWindow::max).max().orElse(Double.NaN);
            int fpsMin = av.stream().mapToInt(AvWindow::fps).min().orElse(0);
            double dm = ss.stream().mapToDouble(Sample::drift).average().orElse(Double.NaN);
            double dmax = ss.stream().mapToDouble(x -> Math.abs(x.drift())).max().orElse(Double.NaN);
            double cmin = ss.stream().mapToDouble(Sample::comp).min().orElse(1);
            double cmax = ss.stream().mapToDouble(Sample::comp).max().orElse(1);
            sb.append(String.format(Locale.ROOT,
                    "| %s | %d | %d | %+.1f | %.1f | %.1f | %d | %+.1f | %.1f | %.4f–%.4f |%n", names[i], frames, drops,
                    mean, p95, max, fpsMin, dm, dmax, cmin, cmax));
        }
        List<Sample> all = samples.stream().filter(x -> x.client().equals("clientA")).toList();
        int seeks = all.isEmpty() ? 0 : all.get(all.size() - 1).seeks();
        long corrected = all.stream().filter(x -> Math.abs(x.comp() - 1) > 1e-6).count();
        int framesAll = avWindows.stream().filter(x -> x.client().equals("clientA")).mapToInt(AvWindow::frames).sum();
        int dropsAll = avWindows.stream().filter(x -> x.client().equals("clientA")).mapToInt(AvWindow::drop).sum();
        double maxDriftAll = all.stream().filter(x -> x.drift() != null && x.serverNow() >= start + 10_000)
                .mapToDouble(x -> Math.abs(x.drift())).max().orElse(Double.NaN);
        sb.append(String.format(Locale.ROOT, "%nWhole run: %d frames, %d dropped, max |drift| after the first 10 s "
                        + "%.1f ms, seeks %d, seconds with compensation active %d of %d.%n", framesAll, dropsAll,
                maxDriftAll, seeks, corrected, all.size()));
        Path file = out.resolve("report-long-" + opts.getOrDefault("server", "fabric") + ".md");
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
        writeSamples();
        System.out.println(sb);
        say("report written to %s", file.toAbsolutePath());
        return 0;
    }

    private void shutdown() {
        for (Proc p : procs) {
            if (p != server) {
                p.stop(false);
            }
        }
        if (server != null) {
            server.stop(true);
        }
        if (media != null) {
            media.stop(0);
        }
    }
}
