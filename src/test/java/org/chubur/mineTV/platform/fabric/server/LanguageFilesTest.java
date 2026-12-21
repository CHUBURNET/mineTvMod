package org.chubur.mineTV.platform.fabric.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.chubur.mineTV.server.config.LangSync;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Copies of the bundled language files in {@code config/minetv/lang/} follow the mod's texts, keeping edits. */
class LanguageFilesTest {

    private static final String EN = "en_US";

    private static JsonObject bundled(String name) throws Exception {
        try (InputStream in = LanguageFilesTest.class.getResourceAsStream("/minetv-server/lang/" + name + ".json")) {
            assertNotNull(in);
            return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static Map<String, String> read(Path file) throws Exception {
        return LangSync.flatten(JsonParser.parseString(Files.readString(file)).getAsJsonObject());
    }

    private static void write(Path file, Map<String, String> flat) throws Exception {
        JsonObject root = new JsonObject();
        LangSync.sync(root, flat, null, Map.of()); // builds the nested file
        Files.writeString(file, root.toString());
    }

    /** Captures the log lines of one sync. */
    private static final class Lines extends Handler {
        final List<String> info = new ArrayList<>();

        @Override
        public void publish(LogRecord r) {
            if (r.getLevel() == Level.INFO) {
                info.add(r.getMessage());
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    private static Logger logger(Lines lines) {
        Logger l = Logger.getAnonymousLogger();
        l.setUseParentHandlers(false);
        l.addHandler(lines);
        return l;
    }

    /** A key whose text in an earlier release differs from the current one. */
    private static Map.Entry<String, String> releasedOldText(Map<String, String> now) throws Exception {
        List<String> used = List.of("cmd.reloaded", "cmd.paused", "cmd.played");
        for (Map.Entry<String, List<String>> e : LanguageFiles.history(EN).entrySet()) {
            if (used.contains(e.getKey())) {
                continue;
            }
            for (String old : e.getValue()) {
                if (now.containsKey(e.getKey()) && !old.equals(now.get(e.getKey()))) {
                    return Map.entry(e.getKey(), old);
                }
            }
        }
        throw new AssertionError("no text changed between releases");
    }

    @Test
    void copyFromAnOlderReleaseGetsNewKeysAndNewTextsButKeepsEdits(@TempDir Path dir) throws Exception {
        Map<String, String> now = LangSync.flatten(bundled(EN));
        Map.Entry<String, String> old = releasedOldText(now);
        Map<String, String> copy = new LinkedHashMap<>(now);
        copy.remove("cmd.multiple-videos"); // new in this version
        copy.remove("playback.skipped");
        copy.put(old.getKey(), old.getValue()); // never edited: still the old release's text
        copy.put("cmd.reloaded", "<green>Reloaded, boss.");  // edited by the administrator
        write(dir.resolve(EN + ".json"), copy);

        Lines lines = new Lines();
        LangSync.Result r = LanguageFiles.sync(dir, logger(lines));

        assertEquals(2, r.added());
        assertEquals(1, r.updated());
        assertEquals(1, r.kept());
        Map<String, String> after = read(dir.resolve(EN + ".json"));
        assertEquals(now.get("cmd.multiple-videos"), after.get("cmd.multiple-videos"));
        assertEquals(now.get("playback.skipped"), after.get("playback.skipped"));
        assertEquals(now.get(old.getKey()), after.get(old.getKey()));
        assertEquals("<green>Reloaded, boss.", after.get("cmd.reloaded"), "the administrator's line stays");
        assertEquals(1, lines.info.size(), "one log line: " + lines.info);
        assertTrue(lines.info.get(0).contains("2 keys added, 1 updated"), lines.info.get(0));
        assertTrue(Files.isRegularFile(dir.resolve(LanguageFiles.SNAPSHOTS).resolve(EN + ".json")), "snapshot");

        // Nothing new the next time: no change, no log line, the edit still there.
        Lines again = new Lines();
        LangSync.Result second = LanguageFiles.sync(dir, logger(again));
        assertFalse(second.changed());
        assertTrue(again.info.isEmpty(), again.info.toString());
        assertEquals("<green>Reloaded, boss.", read(dir.resolve(EN + ".json")).get("cmd.reloaded"));
    }

    @Test
    void withASnapshotOnlyLinesEqualToItAreUpdated(@TempDir Path dir) throws Exception {
        Map<String, String> now = LangSync.flatten(bundled(EN));
        // The mod version the copy was last synced with had other texts for two keys.
        Map<String, String> previous = new LinkedHashMap<>(now);
        previous.put("cmd.paused", "<prefix> previous paused text");
        previous.put("cmd.played", "<prefix> previous played text");
        Path snapshots = Files.createDirectories(dir.resolve(LanguageFiles.SNAPSHOTS));
        write(snapshots.resolve(EN + ".json"), previous);
        Map<String, String> copy = new LinkedHashMap<>(previous);
        copy.put("cmd.played", "<prefix> my own played text");
        // A text some old release had, but not the one this copy was synced from: the administrator's choice.
        Map.Entry<String, String> old = releasedOldText(now);
        copy.put(old.getKey(), old.getValue());
        write(dir.resolve(EN + ".json"), copy);

        LangSync.Result r = LanguageFiles.sync(dir, logger(new Lines()));

        Map<String, String> after = read(dir.resolve(EN + ".json"));
        assertEquals(now.get("cmd.paused"), after.get("cmd.paused"), "unchanged since the last sync: updated");
        assertEquals("<prefix> my own played text", after.get("cmd.played"), "edited: kept");
        assertEquals(old.getValue(), after.get(old.getKey()), "edited (to an old text): kept");
        assertEquals(new LangSync.Result(0, 1, 2), r);
        assertEquals(now, read(snapshots.resolve(EN + ".json")), "the snapshot follows the bundled file");
    }

    @Test
    void freshCopyIsLeftAsItIsAndUnknownLanguagesAreIgnored(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(EN + ".json"), bundled(EN).toString());
        Files.writeString(dir.resolve("it_IT.json"), "{\"cmd\":{\"reloaded\":\"Ricaricato\"}}");
        Files.writeString(dir.resolve("ru_RU.json"), "{ not json");
        Lines lines = new Lines();
        assertFalse(LanguageFiles.sync(dir, logger(lines)).changed());
        assertTrue(lines.info.isEmpty());
        assertEquals("{\"cmd\":{\"reloaded\":\"Ricaricato\"}}", Files.readString(dir.resolve("it_IT.json")));
        assertEquals("{ not json", Files.readString(dir.resolve("ru_RU.json")), "unreadable copy untouched");
    }

    @Test
    void syncKeepsUnknownKeysAndSkipsATextWhereASectionIsExpected() {
        JsonObject copy = JsonParser.parseString("{\"cmd\":\"oops\",\"extra\":{\"mine\":\"x\"}}").getAsJsonObject();
        Map<String, String> bundled = new LinkedHashMap<>();
        bundled.put("cmd.help", "help");
        bundled.put("values.live", "LIVE");
        LangSync.Result r = LangSync.sync(copy, bundled, null, Map.of());
        assertEquals(new LangSync.Result(1, 0, 0), r);
        assertEquals("oops", copy.get("cmd").getAsString());
        assertEquals("x", copy.getAsJsonObject("extra").get("mine").getAsString());
        assertEquals("LIVE", copy.getAsJsonObject("values").get("live").getAsString());
        assertNull(copy.getAsJsonObject("values").get("help"));
    }

    @Test
    void historyCoversEveryBundledLanguage() throws Exception {
        for (String name : org.chubur.mineTV.server.config.LanguageMatch.BUNDLED) {
            assertFalse(LanguageFiles.history(name).isEmpty(), name);
        }
    }
}
