package org.chubur.mineTV.platform.fabric.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import net.minecraft.network.chat.Component;

/**
 * MiniMessage texts from {@code config/minetv/lang/<language>.json} (the plugin's {@code lang/*.yml}
 * converted to JSON, same keys). Missing keys fall back to the bundled file of the same language, then to
 * the bundled {@code en_US}. Immutable after loading; a reload creates a new instance.
 */
public final class Messages {

    /** Bundled language files. */
    public static final List<String> BUNDLED = List.of("ru_RU", "en_US");

    private static final String RESOURCE = "/minetv-server/lang/";

    private final Map<String, String> lang;
    private final Component prefix;

    /**
     * @param lang flattened key → MiniMessage text, already merged with fallbacks
     */
    public Messages(Map<String, String> lang) {
        this.lang = Map.copyOf(lang);
        this.prefix = MiniText.render(raw("prefix"), Map.of());
    }

    /**
     * Loads the language files, copying the bundled ones into {@code dir} on first start.
     *
     * @param dir      language directory ({@code config/minetv/lang})
     * @param language language name, e.g. {@code ru_RU}
     * @param logger   logger
     * @return messages
     */
    public static Messages load(Path dir, String language, Logger logger) {
        try {
            Files.createDirectories(dir);
            for (String name : BUNDLED) {
                Path file = dir.resolve(name + ".json");
                if (!Files.exists(file)) {
                    try (InputStream in = Messages.class.getResourceAsStream(RESOURCE + name + ".json")) {
                        if (in != null) {
                            Files.copy(in, file);
                        }
                    }
                }
            }
        } catch (IOException e) {
            logger.warning("Could not write the bundled language files to " + dir + ": " + e);
        }
        Path file = dir.resolve(language + ".json");
        if (!Files.exists(file)) {
            logger.warning("Language file lang/" + language + ".json not found, using ru_RU");
            file = dir.resolve("ru_RU.json");
            language = "ru_RU";
        }
        Map<String, String> merged = new HashMap<>();
        merged.putAll(bundled("en_US"));
        merged.putAll(bundled(BUNDLED.contains(language) ? language : "en_US"));
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            merged.putAll(flatten(JsonParser.parseReader(reader)));
        } catch (IOException | RuntimeException e) {
            logger.warning("Could not read " + file + ": " + e + "; using the bundled texts");
        }
        return new Messages(merged);
    }

    /**
     * Reads a bundled language file.
     *
     * @param name language name
     * @return flattened keys, empty if missing
     */
    public static Map<String, String> bundled(String name) {
        try (InputStream in = Messages.class.getResourceAsStream(RESOURCE + name + ".json")) {
            if (in == null) {
                return Map.of();
            }
            return flatten(JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    /**
     * Flattens nested objects to dotted keys ({@code {"a":{"b":"x"}}} → {@code a.b = x}).
     *
     * @param root parsed JSON
     * @return flattened map
     */
    public static Map<String, String> flatten(JsonElement root) {
        Map<String, String> out = new LinkedHashMap<>();
        if (root != null && root.isJsonObject()) {
            flatten("", root.getAsJsonObject(), out);
        }
        return out;
    }

    private static void flatten(String prefix, JsonObject obj, Map<String, String> out) {
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
            String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            JsonElement v = e.getValue();
            if (v.isJsonObject()) {
                flatten(key, v.getAsJsonObject(), out);
            } else if (v.isJsonPrimitive()) {
                out.put(key, v.getAsString());
            }
        }
    }

    /** @return the raw MiniMessage string of a key, or the key itself if missing */
    public String raw(String key) {
        String value = lang.get(key);
        return value == null ? key : value;
    }

    /** @return whether the key exists */
    public boolean has(String key) {
        return lang.containsKey(key);
    }

    /**
     * Renders a message.
     *
     * @param key          lang key
     * @param placeholders placeholders
     * @return component
     */
    public Component get(String key, MiniText.Placeholder... placeholders) {
        Map<String, MiniText.Placeholder> map = new HashMap<>();
        map.put("prefix", new MiniText.Comp("prefix", prefix));
        for (MiniText.Placeholder p : placeholders) {
            map.put(p.name(), p);
        }
        return MiniText.render(raw(key), map);
    }

    /**
     * Renders a protocol translation key ({@code minetv.denied.*}, {@code minetv.selection.*}) using the
     * {@code reasons} section.
     *
     * @param reasonKey    translation key
     * @param placeholders placeholders
     * @return component
     */
    public Component reason(String reasonKey, MiniText.Placeholder... placeholders) {
        String key = "reasons." + (reasonKey.startsWith("minetv.") ? reasonKey.substring(7) : reasonKey);
        return get(has(key) ? key : "reasons.unknown", placeholders);
    }

    /** @return a text placeholder (inserted unparsed) */
    public static MiniText.Placeholder text(String name, Object value) {
        return new MiniText.Text(name, String.valueOf(value));
    }

    /** @return a component placeholder */
    public static MiniText.Placeholder component(String name, Component value) {
        return new MiniText.Comp(name, value);
    }
}
