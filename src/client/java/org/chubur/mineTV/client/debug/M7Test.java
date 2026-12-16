package org.chubur.mineTV.client.debug;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import org.chubur.mineTV.client.config.MineTvSettings;
import org.chubur.mineTV.client.ffmpeg.NativeFfmpeg;
import org.chubur.mineTV.client.player.ScreenPlayers;
import org.chubur.mineTV.platform.fabric.server.ServerBootstrap;
import org.chubur.mineTV.platform.fabric.server.ServerRuntime;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * M7 measurements in a singleplayer world (development only, {@code -Dminetv.m7=<scenario>}; PLAN.md §8 M7).
 * Writes one CSV row per second to {@code <game dir>/minetv-m7/<scenario>.csv}: game FPS, process CPU, Java heap
 * (used, and after a full GC at the measured points), process private bytes, and the screens' activities.
 *
 * <ul>
 *   <li>{@code stress}: 10 s without screens, then six 5×3 server screens on two rows 10 blocks ahead, all
 *       decoding video ({@code maxActiveScreens = 6}) for 40 s; then the default limit of 4 (two screens drawn
 *       inactive), the player turned around (audio only), 200 blocks away (all released) and back again.</li>
 *   <li>{@code worlds}: 20 times: join the world (its screens play), leave it to the title screen, measure.</li>
 *   <li>{@code screens}: 50 times: create a screen, play until its first picture, delete it, measure.</li>
 * </ul>
 * Media: {@code -Dminetv.m7.urls=<url>,<url>,...} (cycled over the screens).
 */
public final class M7Test {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/m7");
    private static final String DEFAULT_URL = "https://www.youtube.com/watch?v=dQw4w9WgXcQ";

    private final String scenario;
    private final List<String> urls = new ArrayList<>();
    private final String world = System.getProperty("minetv.autotest.world", "mtvtest");
    private final ScreenPlayers players;
    private final OperatingSystemMXBean os =
            (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private @Nullable PrintWriter csv;
    private long startNanos;
    private long lastSampleNanos;
    private long lastUploads;
    private int worldTicks;
    private String phase = "load";
    private double phaseAt;
    private int step;
    private int cycle;
    private boolean leaving;
    private double cycleAt;
    /** player's feet and facing at setup; screens are built relative to them */
    private @Nullable BlockPos origin;
    private Direction facing = Direction.NORTH;

    private M7Test(String scenario, ScreenPlayers players) {
        this.scenario = scenario;
        this.players = players;
        for (String u : System.getProperty("minetv.m7.urls", DEFAULT_URL).split(",")) {
            if (!u.isBlank()) {
                urls.add(u.trim());
            }
        }
    }

    /** @return the scenario configured by {@code -Dminetv.m7}, or {@code null} */
    public static @Nullable M7Test fromSystemProperties(ScreenPlayers players) {
        String s = System.getProperty("minetv.m7");
        return s == null || s.isBlank() ? null : new M7Test(s, players);
    }

    private double now() {
        return (System.nanoTime() - startNanos) / 1e9;
    }

    /** Every client tick, in or out of a world. */
    public void tick(Minecraft mc) {
        if (startNanos == 0) {
            startNanos = System.nanoTime();
            openCsv(mc);
        }
        if (!configured && mc.level != null) {
            configured = true; // after the client config was loaded
            String hw = System.getProperty("minetv.m7.hw");
            if (hw != null) {
                MineTvSettings.config().hardwareDecoding = Boolean.parseBoolean(hw);
            }
            Integer maxFps = Integer.getInteger("minetv.m7.maxFps");
            if (maxFps != null) {
                mc.options.framerateLimit().set(maxFps);
                mc.options.enableVsync().set(false);
            }
            LOG.info("M7 {}: hardware decoding {}, frame limit {}", scenario, MineTvSettings.config().hardwareDecoding,
                    mc.options.framerateLimit().get());
        }
        if (System.nanoTime() - lastSampleNanos >= 1_000_000_000L) {
            lastSampleNanos = System.nanoTime();
            sample(mc, false);
        }
        switch (scenario) {
            case "stress" -> stress(mc);
            case "worlds" -> worlds(mc);
            case "screens" -> screens(mc);
            case "shots" -> shots(mc);
            case "parts" -> parts(mc);
            default -> {
                LOG.error("Unknown M7 scenario {}", scenario);
                quit(mc);
            }
        }
    }

    // ================================================================== scenarios

    private void stress(Minecraft mc) {
        if (!ready(mc)) {
            return;
        }
        double t = now();
        switch (step) {
            case 0 -> {
                setup(mc);
                deleteScreens(mc, 6);
                deleteScreen(mc, "autotest"); // left in the save by the auto-test runs
                deleteScreen(mc, "m7-cycle");
                MineTvSettings.config().maxActiveScreens = 6;
                phase("no-screens", t);
            }
            case 1 -> {
                if (t - phaseAt >= 10) {
                    buildScreens(mc, screenCount);
                    phase("six-warmup", t);
                }
            }
            case 2 -> {
                if (t - phaseAt >= 20) {
                    phase("six-video", t);
                }
            }
            case 3 -> {
                if (t - phaseAt >= 10 && !shotTaken) {
                    shot(mc, "m7-six");
                }
                if (t - phaseAt >= 40) {
                    MineTvSettings.config().maxActiveScreens = 4;
                    phase("limit-4", t);
                }
            }
            case 4 -> {
                if (t - phaseAt >= 8 && !shotTaken) {
                    shot(mc, "m7-limit4");
                }
                if (t - phaseAt >= 20) {
                    look(mc, facing.getOpposite(), 0);
                    phase("turned-away", t);
                }
            }
            case 5 -> {
                if (t - phaseAt >= 20) {
                    BlockPos o = origin;
                    teleport(mc, o.getX() + 0.5 + facing.getOpposite().getStepX() * 200, o.getY(),
                            o.getZ() + 0.5 + facing.getOpposite().getStepZ() * 200, facing.getOpposite().toYRot());
                    phase("far-away", t);
                }
            }
            case 6 -> {
                if (t - phaseAt >= 20) {
                    BlockPos o = origin;
                    teleport(mc, o.getX() + 0.5, o.getY(), o.getZ() + 0.5, facing.toYRot());
                    phase("back", t);
                }
            }
            case 7 -> {
                if (t - phaseAt >= 10 && !shotTaken) {
                    shot(mc, "m7-back");
                }
                if (t - phaseAt >= 20) {
                    MineTvSettings.config().maxActiveScreens = 4;
                    quit(mc);
                }
            }
            default -> {
            }
        }
    }

    private boolean shotTaken;
    private boolean configured;
    private final int screenCount = Integer.getInteger("minetv.m7.screens", 6);
    /** column / row of the i-th screen: the middle first */
    private static final int[][] LAYOUT = {{1, 0}, {0, 0}, {2, 0}, {1, 1}, {0, 1}, {2, 1}};

    private void phase(String name, double t) {
        phase = name;
        phaseAt = t;
        step++;
        shotTaken = false;
        LOG.info("M7 phase {} at {} s", name, String.format(Locale.ROOT, "%.1f", t));
    }

    /** Join → play → leave, 20 times; the row after each leave has the heap after a full GC. */
    private void worlds(Minecraft mc) {
        double t = now();
        if (mc.level == null) {
            if (leaving && t - cycleAt >= 4) {
                gcSample(mc, "left-" + cycle);
                leaving = false;
                if (cycle >= Integer.getInteger("minetv.m7.cycles", 20)) {
                    quit(mc);
                    return;
                }
                phase = "joining-" + (cycle + 1);
                mc.createWorldOpenFlows().openWorld(world, () -> LOG.error("M7: world {} could not be opened", world));
            }
            return;
        }
        if (leaving || !ready(mc)) {
            return;
        }
        if (!joined) {
            joined = true;
            cycle++;
            phase = "in-world-" + cycle;
            cycleAt = t;
            setup(mc);
            if (cycle == 1) {
                // the same screens in every run: none (vanilla baseline) or minetv.m7.screens fresh ones
                deleteScreens(mc, 6);
                deleteScreen(mc, "autotest");
                deleteScreen(mc, "m7-cycle");
                if (screenCount > 0) {
                    buildScreens(mc, screenCount);
                }
            }
        }
        if (t - cycleAt >= 12) {
            leaving = true;
            joined = false;
            worldTicks = 0;
            cycleAt = t;
            phase = "title-" + cycle;
            if ("kick".equals(System.getProperty("minetv.m7.leave"))) {
                // The server ends the connection: the client handles a Disconnect packet inside a task, the path
                // of a kick or a remote server closing (Minecraft.disconnect() drops queued tasks there).
                UUID player = mc.player.getUUID();
                var server = mc.getSingleplayerServer();
                server.execute(() -> {
                    ServerPlayer sp = server.getPlayerList().getPlayer(player);
                    if (sp != null) {
                        sp.connection.disconnect(net.minecraft.network.chat.Component.literal("M7 kick"));
                    }
                });
            } else if ("race".equals(System.getProperty("minetv.m7.leave"))) {
                // The connection closes first and Netty reports it (DISCONNECT on its own thread) before the client
                // thread gets to Minecraft.disconnect(), whose dropAllTasks() then discards anything queued meanwhile:
                // the order a remote server or a slow local channel can produce.
                mc.getConnection().getConnection().disconnect(ClientLevel.DEFAULT_QUIT_MESSAGE);
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
            } else {
                mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
            }
        }
    }

    private boolean joined;

    /** Compatibility screenshots (Sodium, Iris shader packs): three playing screens, two screenshots, quit. */
    private void shots(Minecraft mc) {
        if (!ready(mc)) {
            return;
        }
        double t = now();
        switch (step) {
            case 0 -> {
                setup(mc);
                deleteScreens(mc, 6);
                deleteScreen(mc, "autotest");
                deleteScreen(mc, "m7-cycle");
                buildScreens(mc, Math.min(screenCount, 3));
                phase("playing", t);
            }
            case 1 -> {
                if (t - phaseAt >= 20 && !shotTaken) {
                    shot(mc, "m7-compat-1");
                }
                if (t - phaseAt >= 26) {
                    shotTaken = false;
                    shot(mc, "m7-compat-2");
                    phase("done", t);
                }
            }
            case 2 -> {
                if (t - phaseAt >= 2) {
                    quit(mc);
                }
            }
            default -> {
            }
        }
    }

    /** Create → first picture → delete, 50 times, with the other screens removed first. */
    private void screens(Minecraft mc) {
        if (!ready(mc)) {
            return;
        }
        double t = now();
        int total = Integer.getInteger("minetv.m7.cycles", 50);
        switch (step) {
            case 0 -> {
                setup(mc);
                deleteScreens(mc, 6);
                deleteScreen(mc, "autotest");
                deleteScreen(mc, "m7-cycle");
                phase("baseline", t);
                cycleAt = t;
            }
            case 1 -> {
                if (t - cycleAt >= 10) {
                    gcSample(mc, "baseline");
                    step = 2;
                }
            }
            case 2 -> {
                cycle++;
                phase = "cycle-" + cycle;
                lastUploads = players.summary()[3];
                // -Dminetv.m7.noMedia=true: the screen lifecycle alone (server, sync, client target), no playback
                createScreen(mc, "m7-cycle", wall(1, 0),
                        Boolean.getBoolean("minetv.m7.noMedia") ? null : urls.get(cycle % urls.size()));
                cycleAt = t;
                step = 3;
            }
            case 3 -> {
                long[] s = players.summary();
                boolean noMedia = Boolean.getBoolean("minetv.m7.noMedia");
                if (s[2] > 0 && s[3] > 30 || t - cycleAt >= 20 || noMedia && t - cycleAt >= 2) {
                    if (s[3] <= 30 && !noMedia) {
                        LOG.warn("M7 cycle {}: no picture after 20 s", cycle);
                    }
                    deleteScreen(mc, "m7-cycle");
                    cycleAt = t;
                    step = 4;
                }
            }
            case 4 -> {
                if (t - cycleAt >= 2) {
                    if (cycle % 5 == 0) {
                        gcSample(mc, "deleted-" + cycle);
                    }
                    step = cycle >= total ? 5 : 2;
                }
            }
            case 5 -> quit(mc);
            default -> {
            }
        }
    }

    // ================================================================== world setup

    // ---- parts: which per-screen native resource keeps memory (M8 leak search)

    private int partCycle;
    private long partNextNanos;
    private java.nio.ByteBuffer partFrame;
    private java.nio.ByteBuffer partPcm;

    /**
     * {@code -Dminetv.m7.part=texture|audio}: creates and frees only one kind of per-screen resource,
     * {@code minetv.m7.cycles} times, two per second: a {@link org.chubur.mineTV.client.render.VideoTexture} with its
     * three 1920×1088 slots and three uploads, or an OpenAL output with its source, 16 buffers and 0.4 s queued.
     * GC/NMT samples every 10 cycles, as in the screens scenario.
     */
    private void parts(Minecraft mc) {
        if (mc.level == null || System.nanoTime() < partNextNanos) {
            return;
        }
        partNextNanos = System.nanoTime() + 500_000_000L;
        int total = Integer.getInteger("minetv.m7.cycles", 200);
        String part = System.getProperty("minetv.m7.part", "texture");
        if (partCycle == 0) {
            gcSample(mc, "baseline");
            partFrame = java.nio.ByteBuffer.allocateDirect(1920 * 1088 * 4);
            partPcm = java.nio.ByteBuffer.allocateDirect(4800 * 2 * 2);
        }
        partCycle++;
        if (part.equals("texture")) {
            org.chubur.mineTV.client.render.VideoTexture t = new org.chubur.mineTV.client.render.VideoTexture("m7");
            int uploads = Integer.getInteger("minetv.m7.uploads", 3); // 60 ≈ two seconds of 30 fps video
            for (int i = 0; i < uploads; i++) {
                t.upload(partFrame, 1920, 1088, 1920);
            }
            t.close();
        } else {
            org.chubur.mineTV.media.player.AudioOutput out =
                    org.chubur.mineTV.client.audio.OpenAlAudioOutput.open(48_000, 2, 0);
            try {
                for (int i = 0; i < 4; i++) {
                    out.write(partPcm, 4800, i * 100_000L, i * 100_000L, 0);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                out.close();
            }
        }
        phase = "cycle-" + partCycle;
        if (partCycle % 10 == 0) {
            gcSample(mc, "deleted-" + partCycle);
        }
        if (partCycle >= total) {
            quit(mc);
        }
    }

    private boolean ready(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            return false;
        }
        return ++worldTicks >= 60 && NativeFfmpeg.done() && mc.getSingleplayerServer() != null;
    }

    private void setup(Minecraft mc) {
        if (origin == null) {
            facing = mc.player.getDirection();
            origin = mc.player.blockPosition();
        }
        look(mc, facing, 0);
    }

    /** Teleports on the server (a client-side move this far is pulled back by the movement check). */
    private void teleport(Minecraft mc, double x, double y, double z, float yaw) {
        UUID player = mc.player.getUUID();
        var server = mc.getSingleplayerServer();
        server.execute(() -> {
            ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp != null) {
                sp.teleportTo(sp.level(), x, y, z, java.util.Set.of(), yaw, 0, true);
            }
        });
    }

    private void look(Minecraft mc, Direction dir, float pitch) {
        mc.player.setYRot(dir.toYRot());
        mc.player.setXRot(pitch);
    }

    /** Screen box {minX, minY, minZ, maxX, maxY, maxZ} of column {@code col} (0..2) and row (0..1). */
    private int[] wall(int col, int row) {
        BlockPos o = origin;
        Direction right = facing.getClockWise();
        BlockPos c = o.relative(facing, 10).relative(right, (col - 1) * 6).above(row * 4);
        BlockPos a = c.relative(right, -2);
        BlockPos b = c.relative(right, 2).above(2);
        return new int[] {Math.min(a.getX(), b.getX()), a.getY(), Math.min(a.getZ(), b.getZ()),
                Math.max(a.getX(), b.getX()), b.getY(), Math.max(a.getZ(), b.getZ())};
    }

    private void buildScreens(Minecraft mc, int n) {
        for (int i = 0; i < n; i++) {
            createScreen(mc, "m7-" + i, wall(LAYOUT[i][0], LAYOUT[i][1]), urls.get(i % urls.size()));
        }
    }

    private void deleteScreens(Minecraft mc, int n) {
        for (int i = 0; i < n; i++) {
            deleteScreen(mc, "m7-" + i);
        }
    }

    /** Server thread: wall of black concrete, wand selection, {@code /mtv create}, {@code /mtv url}. */
    private void createScreen(Minecraft mc, String name, int[] b, String url) {
        UUID player = mc.player.getUUID();
        var server = mc.getSingleplayerServer();
        BlockPos o = origin;
        List<int[]> walls = new ArrayList<>();
        for (int[] l : LAYOUT) {
            walls.add(wall(l[0], l[1]));
        }
        walls.add(b);
        server.execute(() -> {
            ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp == null) {
                return;
            }
            var level = sp.level();
            server.setDifficulty(net.minecraft.world.Difficulty.PEACEFUL, true);
            // clear the line of sight between the player and the walls (walls of earlier runs, terrain)
            for (int x = Math.min(o.getX(), b[0]) - 1; x <= Math.max(o.getX(), b[3]) + 1; x++) {
                for (int z = Math.min(o.getZ(), b[2]) - 1; z <= Math.max(o.getZ(), b[5]) + 1; z++) {
                    for (int y = o.getY(); y <= o.getY() + 8; y++) {
                        BlockPos p = new BlockPos(x, y, z);
                        boolean keep = false;
                        for (int[] w : walls) {
                            keep |= x >= w[0] && x <= w[3] && y >= w[1] && y <= w[4] && z >= w[2] && z <= w[5];
                        }
                        if (!keep && !level.getBlockState(p).isAir()) {
                            level.setBlockAndUpdate(p, Blocks.AIR.defaultBlockState());
                        }
                    }
                }
            }
            for (int x = b[0]; x <= b[3]; x++) {
                for (int y = b[1]; y <= b[4]; y++) {
                    for (int z = b[2]; z <= b[5]; z++) {
                        level.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.CONCRETE.black().defaultBlockState());
                    }
                }
            }
            String w = ServerRuntime.worldKey(level);
            ServerBootstrap.runtime().selections().update(player,
                    s -> s.withPos1(w, new org.chubur.mineTV.protocol.data.BlockPos(b[0], b[1], b[2]))
                            .withPos2(w, new org.chubur.mineTV.protocol.data.BlockPos(b[3], b[4], b[5])));
            var src = sp.createCommandSourceStack();
            server.getCommands().performPrefixedCommand(src, "mtv create " + name);
            if (url != null) {
                server.getCommands().performPrefixedCommand(src, "mtv url " + url + " --screen " + name);
            }
        });
    }

    private void deleteScreen(Minecraft mc, String name) {
        UUID player = mc.player.getUUID();
        var server = mc.getSingleplayerServer();
        server.execute(() -> {
            ServerPlayer sp = server.getPlayerList().getPlayer(player);
            if (sp == null || ServerBootstrap.runtime().core().registry().byName(name) == null) {
                return;
            }
            var src = sp.createCommandSourceStack();
            server.getCommands().performPrefixedCommand(src, "mtv delete --screen " + name);
            server.getCommands().performPrefixedCommand(src, "mtv confirm");
        });
    }

    // ================================================================== measurements

    private void openCsv(Minecraft mc) {
        try {
            Path dir = mc.gameDirectory.toPath().resolve("minetv-m7");
            Files.createDirectories(dir);
            csv = new PrintWriter(Files.newBufferedWriter(dir.resolve(scenario + ".csv"), StandardCharsets.UTF_8));
            csv.println("t_s,phase,fps,cpu_pct_one_core,cores,heap_used_mb,heap_committed_mb,heap_after_gc_mb,"
                    + "private_mb,screens_video,screens_audio,players,gpu_players,uploads_per_s,decoded_per_s,dropped_per_s,hw_decoding,player_from_origin,direct_buffers_mb,minetv_threads,gpu_textures,al_sources");
            csv.flush();
        } catch (IOException e) {
            LOG.error("M7: cannot write the CSV", e);
        }
    }

    private void gcSample(Minecraft mc, String label) {
        String p = phase;
        phase = label;
        System.gc();
        System.gc();
        sample(mc, true);
        phase = p;
        nmtSample(mc, label);
    }

    /**
     * With {@code -Dminetv.m7.nmt=true} (the run adds {@code -XX:NativeMemoryTracking=summary}): one row per GC
     * sample in {@code nmt.csv} — private bytes, memory the JVM itself committed (NMT total) and their difference,
     * which is the memory of native libraries (FFmpeg, OpenAL, the graphics driver); plus NMT's per-category diff
     * between cycle 20 and the end in {@code nmt-diff.txt}.
     */
    private void nmtSample(Minecraft mc, String label) {
        if (!Boolean.getBoolean("minetv.m7.nmt")) {
            return;
        }
        try {
            Path dir = mc.gameDirectory.toPath().resolve("minetv-m7");
            String summary = nmt("summary");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("Total: reserved=\\d+KB, committed=(\\d+)KB")
                    .matcher(summary);
            if (!m.find()) {
                return;
            }
            double jvm = Long.parseLong(m.group(1)) / 1024.0;
            var os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory
                    .getOperatingSystemMXBean();
            double priv = os.getCommittedVirtualMemorySize() / 1048576.0;
            java.util.regex.Matcher mm = java.util.regex.Pattern.compile("\\nmalloc=(\\d+)KB").matcher(summary);
            double jvmMalloc = mm.find() ? Long.parseLong(mm.group(1)) / 1024.0 : Double.NaN;
            double[] heaps = windowsHeaps();
            Path file = dir.resolve("nmt.csv");
            if (!Files.exists(file)) {
                Files.writeString(file, "phase,private_mb,jvm_committed_mb,outside_jvm_mb,heaps_allocated_mb,"
                        + "heaps_committed_mb,jvm_malloc_mb\n", StandardCharsets.UTF_8);
            }
            Files.writeString(file, String.format(Locale.ROOT, "%s,%.1f,%.1f,%.1f,%.1f,%.1f,%.1f%n", label, priv, jvm,
                    priv - jvm, heaps[0], heaps[1], jvmMalloc),
                    StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            if (label.equals("deleted-20")) {
                nmt("baseline");
            } else if (label.equals("deleted-" + Integer.getInteger("minetv.m7.cycles", 50))) {
                Files.writeString(dir.resolve("nmt-diff.txt"), nmt("summary.diff scale=KB"), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            LOG.warn("M7 NMT sample failed", e);
        }
    }

    /**
     * Windows: bytes in use ({@code cbAllocated}) and committed ({@code cbCommitted}) summed over all process heaps
     * ({@code GetProcessHeaps} + {@code HeapSummary}), in MB; NaN elsewhere. Growth of "in use" is a leak, growth of
     * "committed" alone is fragmentation.
     */
    private static double[] windowsHeaps() {
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            return new double[] {Double.NaN, Double.NaN};
        }
        try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
            var linker = java.lang.foreign.Linker.nativeLinker();
            var k32 = java.lang.foreign.SymbolLookup.libraryLookup("kernel32", arena);
            var getHeaps = linker.downcallHandle(k32.find("GetProcessHeaps").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT,
                            java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.ADDRESS));
            var summary = linker.downcallHandle(k32.find("HeapSummary").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT,
                            java.lang.foreign.ValueLayout.ADDRESS, java.lang.foreign.ValueLayout.JAVA_INT,
                            java.lang.foreign.ValueLayout.ADDRESS));
            var handles = arena.allocate(java.lang.foreign.ValueLayout.ADDRESS, 256);
            int n = Math.min(256, (int) getHeaps.invokeExact(256, handles));
            // HEAP_SUMMARY: DWORD cb; SIZE_T cbAllocated, cbCommitted, cbReserved, cbMaxReserve
            var hs = arena.allocate(40, 8);
            double allocated = 0;
            double committed = 0;
            for (int i = 0; i < n; i++) {
                hs.fill((byte) 0);
                hs.set(java.lang.foreign.ValueLayout.JAVA_INT, 0, 40);
                int ok = (int) summary.invokeExact(handles.getAtIndex(java.lang.foreign.ValueLayout.ADDRESS, i), 0,
                        hs);
                if (ok != 0) {
                    allocated += hs.get(java.lang.foreign.ValueLayout.JAVA_LONG, 8);
                    committed += hs.get(java.lang.foreign.ValueLayout.JAVA_LONG, 16);
                }
            }
            return new double[] {allocated / 1048576.0, committed / 1048576.0};
        } catch (Throwable t) {
            return new double[] {Double.NaN, Double.NaN};
        }
    }

    private static String nmt(String command) throws Exception {
        return String.valueOf(java.lang.management.ManagementFactory.getPlatformMBeanServer().invoke(
                new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"), "vmNativeMemory",
                new Object[] {new String[] {command}}, new String[] {String[].class.getName()}));
    }

    private void sample(Minecraft mc, boolean afterGc) {
        PrintWriter out = csv;
        if (out == null) {
            return;
        }
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long[] s = players.summary();
        long uploads = s[3] - lastUploads;
        lastUploads = s[3];
        int cores = Runtime.getRuntime().availableProcessors();
        double cpu = os.getProcessCpuLoad();
        String row = String.format(Locale.ROOT, "%.1f,%s,%d,%.1f,%d,%.1f,%.1f,%s,%.1f,%d,%d,%d,%d,%d,%d,%d,%s,%.0f,%.1f,%d,%d,%d",
                now(), phase, mc.level == null ? 0 : mc.getFps(), cpu < 0 ? -1 : cpu * 100 * cores, cores,
                heap.getUsed() / 1048576.0, heap.getCommitted() / 1048576.0,
                afterGc ? String.format(Locale.ROOT, "%.1f", heap.getUsed() / 1048576.0) : "",
                os.getCommittedVirtualMemorySize() / 1048576.0, s[0], s[1], s[2], s[4], Math.max(0, uploads), s[5], s[6],
                MineTvSettings.config().hardwareDecoding,
                mc.player == null || origin == null ? -1.0 : Math.sqrt(mc.player.blockPosition().distSqr(origin)),
                directBufferMb(), Thread.getAllStackTraces().keySet().stream()
                        .filter(th -> th.getName().startsWith("MineTV")).count(),
                org.chubur.mineTV.client.render.VideoTexture.liveTextures(),
                org.chubur.mineTV.client.audio.OpenAlAudioOutput.liveSources());
        out.println(row);
        out.flush();
        if (afterGc) {
            LOG.info("M7 {}: {}", phase, row);
        }
    }

    private static double directBufferMb() {
        for (var pool : ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class)) {
            if (pool.getName().equals("direct")) {
                return pool.getMemoryUsed() / 1048576.0;
            }
        }
        return -1;
    }

    private void shot(Minecraft mc, String name) {
        shotTaken = true;
        Screenshot.grab(mc.gameDirectory, name + ".png", mc.gameRenderer.mainRenderTarget(), 1,
                msg -> LOG.info("M7 screenshot: {}", msg.getString()));
    }

    private boolean quitting;

    private void quit(Minecraft mc) {
        if (quitting) {
            return;
        }
        quitting = true;
        LOG.info("M7 scenario {} finished after {} s", scenario, String.format(Locale.ROOT, "%.0f", now()));
        if (csv != null) {
            csv.close();
            csv = null;
        }
        mc.stop();
    }
}
