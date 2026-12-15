package org.chubur.mineTV.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Personal per-screen settings (MOD_PROMPT §7: volume, quality, subtitles, audio track), stored in
 * {@code config/minetv/screens.json} keyed by server address + screen id. A screen without an entry uses the
 * global defaults of {@link ClientConfig}. Pure data + JSON, unit-tested.
 */
public final class PersonalSettings {

    /** Settings of one screen; {@code null} = use the global default. */
    public static final class Entry {
        /** personal volume, percent 0..200 */
        public int volume = 100;
        public String quality;
        public String subtitles;
        public String audioTrack;

        boolean isDefault() {
            return volume == 100 && quality == null && subtitles == null && audioTrack == null;
        }
    }

    /**
     * Writes a {@code ClientSetting} value into an entry (PROTOCOL.md §10.2 formats: VOLUME 0..200, QUALITY
     * auto / &lt;h&gt;p / &lt;h&gt;p&lt;fps&gt;, SUBTITLES off / language, AUDIO_TRACK default / language).
     *
     * @return false for an invalid value or a key that is not a personal setting (the entry is unchanged)
     */
    public static boolean apply(Entry e, org.chubur.mineTV.protocol.type.ClientSettingKey key, String raw) {
        String v = raw == null ? "" : raw.strip().toLowerCase(java.util.Locale.ROOT);
        switch (key) {
            case VOLUME -> {
                try {
                    int vol = Integer.parseInt(v);
                    if (vol < 0 || vol > 200) {
                        return false;
                    }
                    e.volume = vol;
                } catch (NumberFormatException ex) {
                    return false;
                }
            }
            case QUALITY -> {
                if (!ClientConfig.validQuality(v)) {
                    return false;
                }
                e.quality = v;
            }
            case AUDIO_TRACK -> {
                if (!ClientConfig.validLanguage(v, "default")) {
                    return false;
                }
                e.audioTrack = v;
            }
            case SUBTITLES -> {
                if (!ClientConfig.validLanguage(v, "off")) {
                    return false;
                }
                e.subtitles = v;
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    /** @return the key of a screen on a server ({@code "host:port"}, or {@code "local:<world folder>"}) */
    public static String key(String server, UUID screenId) {
        return server.toLowerCase(Locale.ROOT) + "|" + screenId;
    }

    /** @return the stored entry (never null; a fresh default entry when none is stored) */
    public Entry get(String key) {
        Entry e = entries.get(key);
        return e != null ? e : new Entry();
    }

    /** Stores {@code e} (removes the key when everything is default, keeping the file small). */
    public void put(String key, Entry e) {
        sanitize(e);
        if (e.isDefault()) {
            entries.remove(key);
        } else {
            entries.put(key, e);
        }
    }

    public int size() {
        return entries.size();
    }

    static void sanitize(Entry e) {
        e.volume = Math.clamp(e.volume, 0, 200);
        if (e.quality != null && !ClientConfig.validQuality(e.quality)) {
            e.quality = null;
        }
        if (e.subtitles != null && !ClientConfig.validLanguage(e.subtitles, "off")) {
            e.subtitles = null;
        }
        if (e.audioTrack != null && !ClientConfig.validLanguage(e.audioTrack, "default")) {
            e.audioTrack = null;
        }
        e.quality = lower(e.quality);
        e.subtitles = lower(e.subtitles);
        e.audioTrack = lower(e.audioTrack);
    }

    private static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    public static PersonalSettings parse(String json) {
        PersonalSettings s = new PersonalSettings();
        try {
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonObject()) {
                return s;
            }
            for (Map.Entry<String, JsonElement> kv : root.getAsJsonObject().entrySet()) {
                if (!kv.getValue().isJsonObject()) {
                    continue;
                }
                JsonObject o = kv.getValue().getAsJsonObject();
                Entry e = new Entry();
                if (o.get("volume") instanceof JsonElement v && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
                    e.volume = (int) Math.round(v.getAsDouble());
                }
                e.quality = str(o, "quality");
                e.subtitles = str(o, "subtitles");
                e.audioTrack = str(o, "audioTrack");
                s.put(kv.getKey(), e);
            }
        } catch (RuntimeException e) {
            return new PersonalSettings();
        }
        return s;
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    public String toJson() {
        return GSON.toJson(entries);
    }

    public static PersonalSettings load(Path file) {
        try {
            if (Files.isRegularFile(file)) {
                return parse(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // empty below
        }
        return new PersonalSettings();
    }

    public void save(Path file) throws IOException {
        ClientConfig.writeAtomically(file, toJson());
    }
}
