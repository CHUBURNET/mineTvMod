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
import java.util.Map;
import java.util.logging.Logger;
import net.minecraft.network.chat.Component;
import org.chubur.mineTV.server.config.LanguageMatch;

/**
 * MiniMessage texts of one language from {@code config/minetv/lang/<language>.json} (the plugin's
 * {@code lang/*.yml} converted to JSON, same keys). Missing keys fall back to the bundled file of the same
 * language, then to the bundled {@code en_US}. Immutable after loading; a reload creates a new instance.
 * {@link Localization} picks the language per player.
 */
public final class Messages {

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
     * Reads one language file of the language directory over its bundled texts and the bundled English.
     *
     * @param file     {@code config/minetv/lang/<language>.json}
     * @param language its name, e.g. {@code de_DE}
     * @param logger   logger
     * @return messages
     */
    public static Messages read(Path file, String language, Logger logger) {
        Map<String, String> merged = new HashMap<>();
        merged.putAll(bundled(LanguageMatch.ENGLISH));
        merged.putAll(bundled(language));
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            merged.putAll(flatten(JsonParser.parseReader(reader)));
        } catch (IOException | RuntimeException e) {
            logger.warning("Could not read " + file + ": " + e + "; using the bundled texts");
        }
        return new Messages(merged);
    }

    /** Copies the bundled language files that are missing into {@code dir}. */
    static void copyBundled(Path dir, Logger logger) {
        try {
            Files.createDirectories(dir);
            for (String name : LanguageMatch.BUNDLED) {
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

    /**
     * @param group {@code values.<group>} section, e.g. {@code state} or {@code facing}
     * @param value the enum value
     * @return its translated name, or the lower-case name when the language has none
     */
    public String value(String group, Enum<?> value) {
        String key = "values." + group + "." + value.name().toLowerCase(java.util.Locale.ROOT);
        return has(key) ? raw(key) : value.name().toLowerCase(java.util.Locale.ROOT);
    }

    /** @return {@code values.enabled} or {@code values.disabled} */
    public String enabled(boolean on) {
        return raw(on ? "values.enabled" : "values.disabled");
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

    /**
     * @param errorKey a {@code minetv.error.*} key a mod reported, or {@code null}
     * @return its {@code playback.reasons} text, or {@code playback.reasons.unknown}
     */
    public Component playbackError(String errorKey) {
        String key = errorKey == null ? null : "playback.reasons." + errorKey.substring(errorKey.lastIndexOf('.') + 1);
        return get(key != null && has(key) ? key : "playback.reasons.unknown");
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
