package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.junit.jupiter.api.Test;

/**
 * PROTOCOL.md §10.1 (v2): the mod draws an invalid selection as a red outline without text, so the server must
 * have its own detailed message for every {@code minetv.selection.*} key, in both languages.
 */
class SelectionMessagesTest {

    private static final Map<String, List<String>> PLACEHOLDERS = Map.of(
            "too_large", List.of("<max_width>", "<max_height>"),
            "wrong_block", List.of("<x>", "<y>", "<z>", "<block>"),
            "limit_reached", List.of("<limit>"));

    private static List<String> selectionKeys() throws IllegalAccessException {
        List<String> keys = new ArrayList<>();
        for (Field f : ReasonKeys.class.getFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
                String v = (String) f.get(null);
                if (v.startsWith("minetv.selection.")) {
                    keys.add(v.substring("minetv.selection.".length()));
                }
            }
        }
        return keys;
    }

    private static JsonObject lang(String file) throws Exception {
        try (var in = SelectionMessagesTest.class.getResourceAsStream("/minetv-server/lang/" + file)) {
            assertNotNull(in, file);
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    @Test
    void everySelectionProblemHasADetailedServerMessage() throws Exception {
        List<String> keys = selectionKeys();
        assertTrue(keys.size() >= 8, "all §10.1 selection keys: " + keys);
        for (String file : org.chubur.mineTV.server.config.LanguageMatch.BUNDLED.stream().map(l -> l + ".json").toList()) {
            JsonObject selection = lang(file).getAsJsonObject("reasons").getAsJsonObject("selection");
            for (String key : keys) {
                JsonElement text = selection.get(key);
                assertNotNull(text, file + ": reasons.selection." + key);
                String s = text.getAsString();
                assertFalse(s.isBlank(), file + ": " + key);
                for (String p : PLACEHOLDERS.getOrDefault(key, List.of())) {
                    assertTrue(s.contains(p), file + ": " + key + " shows " + p);
                }
            }
        }
    }
}
