package org.chubur.mineTV.server.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import java.io.Reader;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Reads {@code config/minetv-server.json} into an immutable {@link ServerConfig}, clamping invalid values
 * with warnings. Keys, defaults and ranges are the same as in the plugin's {@code ConfigLoader} /
 * {@code config.yml}; the file is lenient JSON, so {@code //} and {@code #} comments are allowed.
 *
 * <p>Block and item names are accepted as Minecraft ids ({@code minecraft:black_concrete},
 * {@code black_concrete}) and as the plugin's Bukkit names ({@code BLACK_CONCRETE}).
 */
public final class ServerConfigLoader {

    /** Name of the config file inside the {@code config} directory. */
    public static final String FILE_NAME = "minetv-server.json";

    private static final String FILE = FILE_NAME + ": ";

    private ServerConfigLoader() {
    }

    /**
     * Parses lenient JSON.
     *
     * @param reader source
     * @return root object
     * @throws JsonParseException if the text is not a JSON object
     */
    public static JsonObject parse(Reader reader) {
        JsonReader json = new JsonReader(reader);
        json.setStrictness(Strictness.LENIENT);
        JsonElement root = JsonParser.parseReader(json);
        if (!root.isJsonObject()) {
            throw new JsonParseException("root is not an object");
        }
        return root.getAsJsonObject();
    }

    /**
     * Converts a block/item name to a namespaced id.
     *
     * @param name {@code BLACK_CONCRETE}, {@code black_concrete} or {@code minecraft:black_concrete}
     * @return id such as {@code minecraft:black_concrete}
     */
    public static String toId(String name) {
        String id = name.trim().toLowerCase(Locale.ROOT);
        return id.contains(":") ? id : "minecraft:" + id;
    }

    /**
     * Builds the config.
     *
     * @param c       root object (missing keys use the defaults)
     * @param isBlock whether an id names a block
     * @param isItem  whether an id names a non-air item
     * @param warn    warning sink
     * @return config snapshot
     */
    public static ServerConfig load(JsonObject c, Predicate<String> isBlock, Predicate<String> isItem,
                                    Consumer<String> warn) {
        Set<String> materials = new LinkedHashSet<>();
        JsonElement list = path(c, "screen.materials");
        if (list != null && list.isJsonArray()) {
            for (JsonElement e : (JsonArray) list) {
                String name = e.isJsonPrimitive() ? e.getAsString() : e.toString();
                String id = toId(name);
                if (!isBlock.test(id)) {
                    warn.accept(FILE + "screen.materials: '" + name + "' is not a block, ignored");
                } else {
                    materials.add(id);
                }
            }
        }
        if (materials.isEmpty()) {
            warn.accept(FILE + "screen.materials is empty, using minecraft:black_concrete");
            materials.add("minecraft:black_concrete");
        }
        String wand = toId(string(c, "wand.material", "DIAMOND_AXE"));
        if (!isItem.test(wand)) {
            warn.accept(FILE + "wand.material is not an item, using minecraft:diamond_axe");
            wand = "minecraft:diamond_axe";
        }
        LocalAutoplayFallback fallback;
        try {
            fallback = LocalAutoplayFallback.valueOf(string(c, "network.localAutoplayFallback", "ALL_VIEWERS_ENDED")
                    .toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            warn.accept(FILE + "unknown network.localAutoplayFallback, using ALL_VIEWERS_ENDED");
            fallback = LocalAutoplayFallback.ALL_VIEWERS_ENDED;
        }
        float maxRadius = (float) clamp(number(c, "screen.maxRadius", 64), 1, 512, "screen.maxRadius", warn);
        float defaultRadius = (float) clamp(number(c, "screen.defaultRadius", 24), 1, maxRadius,
                "screen.defaultRadius", warn);

        ServerConfig.NonModded nonModded = new ServerConfig.NonModded(
                bool(c, "nonModded.joinMessage", true),
                bool(c, "nonModded.showDownloadLink", true),
                string(c, "nonModded.downloadUrl", ""),
                bool(c, "nonModded.particles", true),
                (int) clamp(integer(c, "nonModded.particleRange", 32), 1, 256, "nonModded.particleRange", warn),
                (int) clamp(integer(c, "nonModded.particleIntervalTicks", 20), 5, 1200,
                        "nonModded.particleIntervalTicks", warn),
                clamp(number(c, "nonModded.particleSpacing", 0.5), 0.1, 16, "nonModded.particleSpacing", warn),
                parseColor(string(c, "nonModded.particleColor", "#00E5FF"), warn),
                (float) clamp(number(c, "nonModded.particleSize", 1.0), 0.01, 4.0, "nonModded.particleSize", warn));

        return new ServerConfig(
                string(c, "language", LanguageMatch.ENGLISH),
                bool(c, "debug", false),
                Set.copyOf(materials),
                wand,
                bool(c, "wand.requireTag", false),
                (int) clamp(integer(c, "screen.maxWidth", 50), 1, 512, "screen.maxWidth", warn),
                (int) clamp(integer(c, "screen.maxHeight", 50), 1, 512, "screen.maxHeight", warn),
                (int) clamp(integer(c, "screen.defaultScreenLimit", 3), 0, 100_000, "screen.defaultScreenLimit",
                        warn),
                maxRadius,
                defaultRadius,
                (int) clamp(integer(c, "screen.playlistImportLimit", 200), 1, 10_000,
                        "screen.playlistImportLimit", warn),
                (int) clamp(integer(c, "network.trackingRange", 128), 8, 1024, "network.trackingRange", warn),
                (int) clamp(integer(c, "network.modDetectionTimeoutSeconds", 5), 1, 120,
                        "network.modDetectionTimeoutSeconds", warn),
                fallback,
                Math.max(0, integer(c, "network.rateLimits.control", 10)),
                Math.max(0, integer(c, "network.rateLimits.queueEdit", 10)),
                Math.max(0, integer(c, "network.rateLimits.other", 20)),
                nonModded);
    }

    private static JsonElement path(JsonObject root, String dotted) {
        JsonElement cur = root;
        for (String part : dotted.split("\\.")) {
            if (cur == null || !cur.isJsonObject()) {
                return null;
            }
            cur = cur.getAsJsonObject().get(part);
        }
        return cur == null || cur.isJsonNull() ? null : cur;
    }

    private static String string(JsonObject c, String key, String def) {
        JsonElement e = path(c, key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : def;
    }

    private static boolean bool(JsonObject c, String key, boolean def) {
        JsonElement e = path(c, key);
        if (e != null && e.isJsonPrimitive()) {
            if (e.getAsJsonPrimitive().isBoolean()) {
                return e.getAsBoolean();
            }
            String s = e.getAsString();
            if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false")) {
                return Boolean.parseBoolean(s);
            }
        }
        return def;
    }

    private static double number(JsonObject c, String key, double def) {
        JsonElement e = path(c, key);
        if (e != null && e.isJsonPrimitive()) {
            try {
                return Double.parseDouble(e.getAsString().trim());
            } catch (NumberFormatException ignored) {
                // falls through to the default, as Bukkit's getDouble does
            }
        }
        return def;
    }

    private static int integer(JsonObject c, String key, int def) {
        JsonElement e = path(c, key);
        if (e != null && e.isJsonPrimitive()) {
            try {
                // Bukkit's getInt truncates doubles
                return (int) Double.parseDouble(e.getAsString().trim());
            } catch (NumberFormatException ignored) {
                // default below
            }
        }
        return def;
    }

    private static double clamp(double value, double min, double max, String key, Consumer<String> warn) {
        if (value < min || value > max || Double.isNaN(value)) {
            double fixed = Double.isNaN(value) ? min : Math.max(min, Math.min(max, value));
            warn.accept(FILE + key + " = " + value + " is out of range [" + min + ", " + max + "], using " + fixed);
            return fixed;
        }
        return value;
    }

    private static int parseColor(String text, Consumer<String> warn) {
        String hex = text.startsWith("#") ? text.substring(1) : text;
        try {
            return Integer.parseInt(hex, 16) & 0xFFFFFF;
        } catch (NumberFormatException e) {
            warn.accept(FILE + "nonModded.particleColor '" + text + "' is not #RRGGBB, using #00E5FF");
            return 0x00E5FF;
        }
    }
}
