package org.chubur.mineTV.media.ffmpeg;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Loads FFmpeg 8.1 through the Foreign Function &amp; Memory API (PLAN.md §2).
 *
 * <ul>
 *   <li>windows-x86_64: the DLLs bundled under {@code /natives/windows-x86_64/} are extracted to
 *   {@code <extractRoot>/<sha prefix>/} and loaded by absolute path, dependencies first, so every later
 *   import resolves to the already-loaded module.</li>
 *   <li>any other OS/arch: system libraries are looked up by their versioned sonames
 *   ({@code libavutil.so.60}, {@code libavutil.60.dylib}, ...), then in the usual Homebrew/MacPorts prefixes.</li>
 * </ul>
 *
 * After loading, the major versions must equal {@link FfmpegLayouts}' and the struct offsets are checked
 * against the defaults of freshly allocated structs; any mismatch makes FFmpeg unavailable instead of
 * risking memory corruption.
 */
public final class FfmpegLibrary {

    /** DLL load order: each one only imports DLLs earlier in the list (or Windows system DLLs). */
    static final String[] WINDOWS_DLLS = {
            "libwinpthread-1.dll", "avutil-60.dll", "swresample-6.dll", "swscale-9.dll", "avcodec-62.dll",
            "avformat-62.dll", "avfilter-11.dll"};

    /** Library base names in load order, with the majors {@link FfmpegLayouts} needs. */
    static final String[] NAMES = {"avutil", "swresample", "swscale", "avcodec", "avformat", "avfilter"};
    static final int[] MAJORS = {FfmpegLayouts.AVUTIL_MAJOR, FfmpegLayouts.SWRESAMPLE_MAJOR,
            FfmpegLayouts.SWSCALE_MAJOR, FfmpegLayouts.AVCODEC_MAJOR, FfmpegLayouts.AVFORMAT_MAJOR,
            FfmpegLayouts.AVFILTER_MAJOR};
    /** Order of {@link Ffmpeg#versions()}. */
    static final String[] VERSION_NAMES = {"avutil", "avcodec", "avformat", "swscale", "swresample", "avfilter"};

    private static final String RESOURCE_DIR = "/natives/windows-x86_64/";

    private FfmpegLibrary() {
    }

    /** Thrown when FFmpeg cannot be used on this machine; the message is meant for the log. */
    public static final class UnavailableException extends Exception {
        public UnavailableException(String message) {
            super(message);
        }

        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** @return true when the running platform uses the bundled windows-x86_64 DLLs */
    public static boolean usesBundled() {
        return isBundledPlatform(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    private static volatile boolean configuredUsed;
    private static volatile String configuredFailure;

    /** @return whether the libraries came from the configured {@code ffmpegLibraryPath} */
    public static boolean usedConfiguredPath() {
        return configuredUsed;
    }

    /** @return why the configured {@code ffmpegLibraryPath} could not be used, or null */
    public static String configuredFailure() {
        return configuredFailure;
    }

    static boolean isBundledPlatform(String osName, String arch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String a = arch.toLowerCase(Locale.ROOT);
        return os.startsWith("windows") && (a.equals("amd64") || a.equals("x86_64"));
    }

    /**
     * Loads FFmpeg for this platform.
     *
     * @param extractRoot directory under which bundled DLLs are extracted (ignored on non-bundled platforms)
     * @return bound functions
     * @throws UnavailableException when FFmpeg is missing, of the wrong version or fails the layout check
     */
    public static Ffmpeg load(Path extractRoot) throws UnavailableException {
        return load(extractRoot, "");
    }

    /**
     * Loads FFmpeg, trying {@code configuredDir} (client option {@code ffmpegLibraryPath}) first when it is set,
     * then the bundled DLLs (windows-x86_64) or the system search path.
     *
     * @param extractRoot   directory under which bundled DLLs are extracted
     * @param configuredDir directory with the FFmpeg 8 libraries, or "" for none
     * @return bound functions
     * @throws UnavailableException when no source works
     */
    public static Ffmpeg load(Path extractRoot, String configuredDir) throws UnavailableException {
        if (configuredDir != null && !configuredDir.isBlank()) {
            try {
                Ffmpeg ff = bind(loadCandidates(System.getProperty("os.name", ""), configuredDir.strip()));
                configuredUsed = true;
                return ff;
            } catch (UnavailableException e) {
                configuredFailure = e.getMessage();
            }
        }
        SymbolLookup lookup;
        if (usesBundled()) {
            lookup = loadDirectory(extract(extractRoot));
        } else {
            lookup = loadSystem(System.getProperty("os.name", ""));
        }
        return bind(lookup);
    }

    /**
     * Loads the windows DLLs from a directory that already contains them (tests, development).
     *
     * @param dllDir directory with {@link #WINDOWS_DLLS}
     * @return bound functions
     * @throws UnavailableException on any failure
     */
    public static Ffmpeg loadFromDirectory(Path dllDir) throws UnavailableException {
        return bind(loadDirectory(dllDir));
    }

    private static Ffmpeg bind(SymbolLookup lookup) throws UnavailableException {
        Ffmpeg ff;
        try {
            ff = new Ffmpeg(lookup);
        } catch (RuntimeException e) {
            throw new UnavailableException("FFmpeg symbols missing: " + e.getMessage(), e);
        }
        checkVersions(ff.versions());
        selfCheck(ff);
        ff.logLevel(-8); // AV_LOG_QUIET: decoder warnings would flood the game log
        ff.networkInit();
        return ff;
    }

    /** @throws UnavailableException when a major differs from what the layouts were computed for */
    static void checkVersions(int[] packed) throws UnavailableException {
        String[] names = VERSION_NAMES;
        int[] want = {FfmpegLayouts.AVUTIL_MAJOR, FfmpegLayouts.AVCODEC_MAJOR, FfmpegLayouts.AVFORMAT_MAJOR,
                FfmpegLayouts.SWSCALE_MAJOR, FfmpegLayouts.SWRESAMPLE_MAJOR, FfmpegLayouts.AVFILTER_MAJOR};
        for (int i = 0; i < names.length; i++) {
            int major = packed[i] >>> 16;
            if (major != want[i]) {
                throw new UnavailableException("lib" + names[i] + " major " + major + " found, " + want[i]
                        + " required (FFmpeg 8.x)");
            }
        }
    }

    /** @return "60.x.y avcodec 62.x.y ..." for the log */
    public static String describe(Ffmpeg ff) {
        int[] v = ff.versions();
        String[] names = VERSION_NAMES;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(names[i]).append(' ').append(v[i] >>> 16).append('.').append((v[i] >>> 8) & 0xFF)
                    .append('.').append(v[i] & 0xFF);
        }
        return sb.toString();
    }

    /**
     * Verifies a sample of the hard-coded offsets against documented defaults of freshly allocated structs.
     */
    static void selfCheck(Ffmpeg ff) throws UnavailableException {
        MemorySegment fmt = ff.formatAllocContext();
        try {
            long probesize = fmt.get(JAVA_LONG, FfmpegLayouts.FMT_PROBESIZE);
            int fpsProbe = fmt.get(JAVA_INT, FfmpegLayouts.FMT_FPS_PROBE_SIZE);
            int nbStreams = fmt.get(JAVA_INT, FfmpegLayouts.FMT_NB_STREAMS);
            long pb = fmt.get(JAVA_LONG, FfmpegLayouts.FMT_PB);
            if (probesize != 5_000_000L || fpsProbe != -1 || nbStreams != 0 || pb != 0) {
                throw new UnavailableException("AVFormatContext layout mismatch (probesize=" + probesize
                        + ", fps_probe_size=" + fpsProbe + ")");
            }
            // the I/O callbacks replaced by FfmpegHttpIo: defaults set, after the ", " dump separator
            MemorySegment sep = fmt.get(java.lang.foreign.ValueLayout.ADDRESS, FfmpegLayouts.FMT_DUMP_SEPARATOR);
            long ioOpen = fmt.get(JAVA_LONG, FfmpegLayouts.FMT_IO_OPEN);
            long ioClose2 = fmt.get(JAVA_LONG, FfmpegLayouts.FMT_IO_CLOSE2);
            if (sep.equals(MemorySegment.NULL) || !", ".equals(sep.reinterpret(8).getString(0)) || ioOpen == 0
                    || ioClose2 == 0 || ioOpen == ioClose2) {
                throw new UnavailableException("AVFormatContext I/O callback layout mismatch");
            }
        } finally {
            ff.formatFreeContext(fmt);
        }
        MemorySegment frame = ff.frameAlloc();
        try {
            long pts = frame.get(JAVA_LONG, FfmpegLayouts.FRAME_PTS);
            long best = frame.get(JAVA_LONG, FfmpegLayouts.FRAME_BEST_EFFORT_TIMESTAMP);
            int format = frame.get(JAVA_INT, FfmpegLayouts.FRAME_FORMAT);
            if (pts != FfmpegLayouts.NOPTS || best != FfmpegLayouts.NOPTS || format != -1) {
                throw new UnavailableException("AVFrame layout mismatch");
            }
        } finally {
            ff.frameFree(frame);
        }
        MemorySegment pkt = ff.packetAlloc();
        try {
            long pts = pkt.get(JAVA_LONG, FfmpegLayouts.PKT_PTS);
            long dts = pkt.get(JAVA_LONG, FfmpegLayouts.PKT_DTS);
            int size = pkt.get(JAVA_INT, FfmpegLayouts.PKT_SIZE);
            long pos = pkt.get(JAVA_LONG, FfmpegLayouts.PKT_POS);
            if (pts != FfmpegLayouts.NOPTS || dts != FfmpegLayouts.NOPTS || size != 0 || pos != -1) {
                throw new UnavailableException("AVPacket layout mismatch");
            }
        } finally {
            ff.packetFree(pkt);
        }
    }

    // ================================================================== windows bundled

    private static Path extract(Path extractRoot) throws UnavailableException {
        List<byte[]> contents = new ArrayList<>();
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new UnavailableException("SHA-256 unavailable", e);
        }
        for (String dll : WINDOWS_DLLS) {
            try (InputStream in = FfmpegLibrary.class.getResourceAsStream(RESOURCE_DIR + dll)) {
                if (in == null) {
                    throw new UnavailableException("bundled " + dll + " missing from the mod jar");
                }
                byte[] bytes = in.readAllBytes();
                sha.update(dll.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                sha.update(bytes);
                contents.add(bytes);
            } catch (IOException e) {
                throw new UnavailableException("cannot read bundled " + dll, e);
            }
        }
        Path dir = extractRoot.resolve(HexFormat.of().formatHex(sha.digest()).substring(0, 12));
        try {
            Files.createDirectories(dir);
            for (int i = 0; i < WINDOWS_DLLS.length; i++) {
                Path target = dir.resolve(WINDOWS_DLLS[i]);
                byte[] bytes = contents.get(i);
                if (Files.isRegularFile(target) && Files.size(target) == bytes.length) {
                    continue; // same content hash directory; may be locked by another running game
                }
                Path tmp = Files.createTempFile(dir, WINDOWS_DLLS[i], ".part");
                Files.write(tmp, bytes);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (IOException e) {
            throw new UnavailableException("cannot extract FFmpeg to " + dir, e);
        }
        return dir;
    }

    private static SymbolLookup loadDirectory(Path dir) throws UnavailableException {
        SymbolLookup combined = null;
        for (String dll : WINDOWS_DLLS) {
            Path file = dir.resolve(dll);
            if (!Files.isRegularFile(file)) {
                throw new UnavailableException(file + " not found");
            }
            SymbolLookup one;
            try {
                one = SymbolLookup.libraryLookup(file.toAbsolutePath(), Arena.global());
            } catch (RuntimeException e) {
                throw new UnavailableException("cannot load " + file + ": " + e.getMessage(), e);
            }
            combined = combined == null ? one : combined.or(one);
        }
        return combined;
    }

    // ================================================================== system libraries

    /** @return candidate file names for one library on an OS, most specific first */
    /** @return the file names of one library in {@code dir} for this OS (configured directory) */
    static List<String> directoryCandidates(String osName, String dir, String base, int major) {
        String os = osName.toLowerCase(Locale.ROOT);
        String d = dir.replace('\\', '/');
        d = d.endsWith("/") ? d : d + "/";
        if (os.contains("mac") || os.contains("darwin")) {
            return List.of(d + "lib" + base + "." + major + ".dylib", d + "lib" + base + ".dylib");
        } else if (os.startsWith("windows")) {
            return List.of(d + base + "-" + major + ".dll");
        }
        return List.of(d + "lib" + base + ".so." + major, d + "lib" + base + ".so");
    }

    static List<String> systemCandidates(String osName, String base, int major) {
        String os = osName.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        if (os.contains("mac") || os.contains("darwin")) {
            String file = "lib" + base + "." + major + ".dylib";
            out.add(file);
            for (String prefix : new String[] {"/opt/homebrew/lib/", "/usr/local/lib/", "/opt/local/lib/",
                    "/opt/homebrew/opt/ffmpeg/lib/", "/usr/local/opt/ffmpeg/lib/"}) {
                out.add(prefix + file);
            }
        } else if (os.startsWith("windows")) {
            out.add(base + "-" + major + ".dll");
        } else {
            String file = "lib" + base + ".so." + major;
            out.add(file);
            for (String prefix : new String[] {"/usr/lib/x86_64-linux-gnu/", "/usr/lib/aarch64-linux-gnu/",
                    "/usr/lib64/", "/usr/lib/", "/usr/local/lib/"}) {
                out.add(prefix + file);
            }
        }
        return out;
    }

    private static SymbolLookup loadSystem(String osName) throws UnavailableException {
        return loadCandidates(osName, null);
    }

    /** Loads every library from {@code dir} ({@link #directoryCandidates}) or, when null, the system paths. */
    private static SymbolLookup loadCandidates(String osName, String dir) throws UnavailableException {
        SymbolLookup combined = null;
        for (int i = 0; i < NAMES.length; i++) {
            SymbolLookup one = null;
            StringBuilder tried = new StringBuilder();
            List<String> candidates = dir == null ? systemCandidates(osName, NAMES[i], MAJORS[i])
                    : directoryCandidates(osName, dir, NAMES[i], MAJORS[i]);
            for (String candidate : candidates) {
                try {
                    one = candidate.indexOf('/') >= 0
                            ? SymbolLookup.libraryLookup(Path.of(candidate), Arena.global())
                            : SymbolLookup.libraryLookup(candidate, Arena.global());
                    break;
                } catch (IllegalArgumentException e) {
                    tried.append(tried.isEmpty() ? "" : ", ").append(candidate);
                }
            }
            if (one == null) {
                throw new UnavailableException((dir == null ? "system" : "configured") + " FFmpeg 8 library lib" + NAMES[i] + " (major " + MAJORS[i]
                        + ") not found; tried " + tried);
            }
            combined = combined == null ? one : combined.or(one);
        }
        return combined;
    }
}
