package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.chubur.mineTV.server.config.LanguageMatch;
import org.junit.jupiter.api.Test;

/** The client language files ({@code assets/minetv/lang}) and the server's choice of language per player. */
class LanguageFilesTest {

    private static final Pattern FORMAT = Pattern.compile("%(?:(\\d+)\\$)?([sd%])");

    private static Map<String, String> client(String language) throws Exception {
        String file = "/assets/minetv/lang/" + language.toLowerCase(Locale.ROOT) + ".json";
        try (var in = LanguageFilesTest.class.getResourceAsStream(file)) {
            assertNotNull(in, file);
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> e : JsonParser.parseReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject().entrySet()) {
                out.put(e.getKey(), e.getValue().getAsString());
            }
            return out;
        }
    }

    /** @return the argument indices a Java format string uses ({@code %s}, {@code %2$s}) and its {@code %%} */
    private static List<String> arguments(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = FORMAT.matcher(text);
        int next = 0;
        while (m.find()) {
            if (m.group(2).equals("%")) {
                out.add("%%");
            } else {
                out.add(String.valueOf(m.group(1) != null ? Integer.parseInt(m.group(1)) : ++next));
            }
        }
        out.sort(null);
        return out;
    }

    @Test
    void everyClientLanguageHasTheEnglishKeysAndArguments() throws Exception {
        Map<String, String> en = client("en_us");
        assertTrue(en.size() > 150, "en keys: " + en.size());
        for (String language : LanguageMatch.BUNDLED) {
            Map<String, String> tr = client(language);
            assertEquals(en.keySet(), tr.keySet(), language);
            for (Map.Entry<String, String> e : en.entrySet()) {
                String text = tr.get(e.getKey());
                assertTrue(!text.isBlank(), language + ": " + e.getKey());
                assertEquals(arguments(e.getValue()), arguments(text), language + ": " + e.getKey());
            }
        }
    }

    @Test
    void playerLocaleThenConfigThenEnglish() {
        Set<String> all = Set.copyOf(LanguageMatch.BUNDLED);
        assertEquals("de_DE", LanguageMatch.resolve("de_de", all, "ru_RU"));
        assertEquals("de_DE", LanguageMatch.resolve("de-DE", all, "ru_RU"));
        assertEquals("ja_JP", LanguageMatch.resolve("ja_jp", all, "en_US"));
        // another country of the same language
        assertEquals("de_DE", LanguageMatch.resolve("de_at", all, "en_US"));
        assertEquals("pt_BR", LanguageMatch.resolve("pt_pt", all, "en_US"));
        assertEquals("es_ES", LanguageMatch.resolve("es_mx", all, "en_US"));
        assertEquals("zh_CN", LanguageMatch.resolve("zh_tw", all, "en_US"));
        assertEquals("en_US", LanguageMatch.resolve("en_gb", all, "ru_RU"));
        // no file of the player's language: the configured one
        assertEquals("ru_RU", LanguageMatch.resolve("it_it", all, "ru_RU"));
        assertEquals("ru_RU", LanguageMatch.resolve("it_it", all, "ru_ru"));
        // console
        assertEquals("ru_RU", LanguageMatch.resolve(null, all, "ru_RU"));
        assertEquals("ru_RU", LanguageMatch.resolve("  ", all, "ru_RU"));
        // the configured file is missing too: English
        assertEquals("en_US", LanguageMatch.resolve("it_it", all, "xx_XX"));
        assertEquals("en_US", LanguageMatch.resolve(null, Set.of("en_US", "ru_RU"), "de_DE"));
        // a server's own extra file wins for its locale
        assertEquals("it_IT", LanguageMatch.resolve("it_it", Set.of("en_US", "it_IT"), "en_US"));
        // a bundled file of the language is preferred to the server's extra country
        assertEquals("de_DE", LanguageMatch.resolve("de_ch", Set.of("en_US", "de_AT", "de_DE"), "en_US"));
    }
}
