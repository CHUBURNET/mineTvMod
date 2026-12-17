package org.chubur.mineTV.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Global client defaults (MOD_PROMPT §7), stored in {@code config/minetv/client.json}. Pure data + JSON: no
 * Minecraft classes, so it is unit-tested. Every value is clamped on load and on change; unknown or broken
 * entries fall back to the default without touching the others.
 */
public final class ClientConfig {

    public static final int MIN_RENDER_DISTANCE = 8;
    public static final int MAX_RENDER_DISTANCE = 256;
    public static final int MAX_ACTIVE_SCREENS = 16;
    public static final int MIN_LIVE_LATENCY_MS = 2_000;
    public static final int MAX_LIVE_LATENCY_MS = 60_000;
    /** Decode caps the options screen offers ({@code maxDecodeResolution}, short side of the picture). */
    public static final int[] DECODE_RESOLUTIONS = {360, 480, 720, 1080, 1440, 2160};
    public static final int MAX_VIDEO_RESUME_KEEP_MB = 256;
    public static final int MAX_VIDEO_RESUME_KEEP_SECONDS = 60;

    /** {@code "auto"} or a quality as in PROTOCOL.md §10.2 ({@code "720p"}, {@code "1080p60"}) */
    public String preferredQuality = "auto";
    /** {@code "default"} (original track) or a lowercase language code, e.g. {@code "ru"} */
    public String preferredAudioLanguage = "default";
    /** {@code "off"} or a lowercase language code */
    public String preferredSubtitleLanguage = "off";
    public boolean hardwareDecoding = false;
    /** short side of the decoded picture at most, in pixels */
    public int maxDecodeResolution = 1080;
    public int maxRenderDistance = 64;
    public int maxActiveScreens = 4;
    /** The minimum live latency of SHARED and BROADCAST screens, the same on every client. */
    public static final int DEFAULT_LIVE_LATENCY_MS = 8_000;
    /**
     * Minimum live latency in ms for LOCAL screens only: a live stream is shown at PDT {@code serverNow −
     * max(minimum, 3 × segment duration, publication delay rounded up)} (PLAN.md §7, M5, beta.3). SHARED and
     * BROADCAST screens ignore it and use {@link #DEFAULT_LIVE_LATENCY_MS}, so that every client shows the same
     * moment of the stream.
     */
    public int liveLatencyTarget = DEFAULT_LIVE_LATENCY_MS;
    /** global MineTV volume, percent 0..100 (on top of Minecraft's master volume) */
    public int volume = 100;
    /**
     * Audio-only screens (out of view) keep the video packets since the last keyframe, so the picture is back at
     * once when the screen is seen again; at most this many MB (0 = keep nothing: wait for the next keyframe).
     */
    public int videoResumeKeepMb = 32;
    /** ... and at most this many seconds of video; above either limit the next keyframe is waited for */
    public int videoResumeKeepSeconds = 10;
    /** FFmpeg library directory for systems without bundled natives; "" = system search path */
    public String ffmpegLibraryPath = "";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** Clamps every value into its valid range (also fixes values edited by hand). */
    public ClientConfig sanitize() {
        preferredQuality = validQuality(preferredQuality) ? preferredQuality.toLowerCase(Locale.ROOT) : "auto";
        preferredAudioLanguage = validLanguage(preferredAudioLanguage, "default")
                ? preferredAudioLanguage.toLowerCase(Locale.ROOT) : "default";
        preferredSubtitleLanguage = validLanguage(preferredSubtitleLanguage, "off")
                ? preferredSubtitleLanguage.toLowerCase(Locale.ROOT) : "off";
        maxDecodeResolution = nearestResolution(maxDecodeResolution);
        maxRenderDistance = Math.clamp(maxRenderDistance, MIN_RENDER_DISTANCE, MAX_RENDER_DISTANCE);
        maxActiveScreens = Math.clamp(maxActiveScreens, 1, MAX_ACTIVE_SCREENS);
        liveLatencyTarget = Math.clamp(liveLatencyTarget, MIN_LIVE_LATENCY_MS, MAX_LIVE_LATENCY_MS);
        volume = Math.clamp(volume, 0, 100);
        videoResumeKeepMb = Math.clamp(videoResumeKeepMb, 0, MAX_VIDEO_RESUME_KEEP_MB);
        videoResumeKeepSeconds = Math.clamp(videoResumeKeepSeconds, 0, MAX_VIDEO_RESUME_KEEP_SECONDS);
        if (ffmpegLibraryPath == null) {
            ffmpegLibraryPath = "";
        }
        ffmpegLibraryPath = ffmpegLibraryPath.strip();
        return this;
    }

    /** @return {@code "auto"}, {@code "<h>p"} or {@code "<h>p<fps>"} (PROTOCOL.md §10.2) */
    public static boolean validQuality(String v) {
        return v != null && (v.equalsIgnoreCase("auto") || v.toLowerCase(Locale.ROOT).matches("\\d{2,4}p(\\d{2,3})?"));
    }

    /** @return {@code keyword} or a lowercase BCP-47-like language code */
    public static boolean validLanguage(String v, String keyword) {
        return v != null && (v.equalsIgnoreCase(keyword)
                || v.toLowerCase(Locale.ROOT).matches("[a-z]{2,3}(-[a-z0-9]{2,8})*"));
    }

    static int nearestResolution(int v) {
        int best = DECODE_RESOLUTIONS[0];
        for (int r : DECODE_RESOLUTIONS) {
            if (Math.abs(r - v) < Math.abs(best - v)) {
                best = r;
            }
        }
        return best;
    }

    /** Parses JSON; missing, mistyped or invalid entries keep their defaults. */
    public static ClientConfig parse(String json) {
        ClientConfig c = new ClientConfig();
        JsonObject o;
        try {
            JsonElement e = JsonParser.parseString(json);
            if (!e.isJsonObject()) {
                return c;
            }
            o = e.getAsJsonObject();
        } catch (RuntimeException e) {
            return c;
        }
        c.preferredQuality = str(o, "preferredQuality", c.preferredQuality);
        c.preferredAudioLanguage = str(o, "preferredAudioLanguage", c.preferredAudioLanguage);
        c.preferredSubtitleLanguage = str(o, "preferredSubtitleLanguage", c.preferredSubtitleLanguage);
        c.hardwareDecoding = bool(o, "hardwareDecoding", c.hardwareDecoding);
        c.maxDecodeResolution = integer(o, "maxDecodeResolution", c.maxDecodeResolution);
        c.maxRenderDistance = integer(o, "maxRenderDistance", c.maxRenderDistance);
        c.maxActiveScreens = integer(o, "maxActiveScreens", c.maxActiveScreens);
        c.liveLatencyTarget = integer(o, "liveLatencyTarget", c.liveLatencyTarget);
        c.volume = integer(o, "volume", c.volume);
        c.videoResumeKeepMb = integer(o, "videoResumeKeepMb", c.videoResumeKeepMb);
        c.videoResumeKeepSeconds = integer(o, "videoResumeKeepSeconds", c.videoResumeKeepSeconds);
        c.ffmpegLibraryPath = str(o, "ffmpegLibraryPath", c.ffmpegLibraryPath);
        return c.sanitize();
    }

    public String toJson() {
        return GSON.toJson(this);
    }

    public ClientConfig copy() {
        return parse(toJson());
    }

    /** Loads the file, or the defaults when it is missing or unreadable (the file is then rewritten). */
    public static ClientConfig load(Path file) {
        try {
            if (Files.isRegularFile(file)) {
                return parse(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // defaults below
        }
        return new ClientConfig();
    }

    /** Writes the file atomically (temporary file + move). */
    public void save(Path file) throws IOException {
        writeAtomically(file, toJson());
    }

    static void writeAtomically(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String str(JsonObject o, String k, String d) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : d;
    }

    private static int integer(JsonObject o, String k, int d) {
        JsonElement e = o.get(k);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            return d;
        }
        double v = e.getAsDouble();
        return Double.isFinite(v) ? (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, Math.round(v))) : d;
    }

    private static boolean bool(JsonObject o, String k, boolean d) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : d;
    }
}
