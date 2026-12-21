package org.chubur.mineTV.platform.fabric.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import org.chubur.mineTV.server.config.LangSync;
import org.chubur.mineTV.server.config.LanguageMatch;

/**
 * Keeps the copies of the bundled language files in {@code config/minetv/lang/} current ({@link LangSync}):
 * missing keys are added and lines the administrator never changed follow the mod's new texts, while edited lines
 * stay. The bundled text each copy was last synced from is kept in {@code lang/.bundled/<language>.json}.
 */
final class LanguageFiles {

    /** Directory of the snapshots, inside the language directory. */
    static final String SNAPSHOTS = ".bundled";

    private static final String RESOURCE = "/minetv-server/lang/";
    private static final String HISTORY = "/minetv-server/lang-history/";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private LanguageFiles() {
    }

    /**
     * Syncs every bundled language that has a copy in {@code dir} and logs one line when anything changed.
     *
     * @return the summed result
     */
    static LangSync.Result sync(Path dir, Logger logger) {
        LangSync.Result total = new LangSync.Result(0, 0, 0);
        List<String> touched = new ArrayList<>();
        for (String name : LanguageMatch.BUNDLED) {
            Path file = dir.resolve(name + ".json");
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                LangSync.Result r = syncOne(dir, file, name);
                if (r.changed()) {
                    touched.add(name);
                }
                total = total.plus(r);
            } catch (IOException | RuntimeException e) {
                logger.warning("Could not update " + file + " to the mod's texts: " + e);
            }
        }
        if (total.changed()) {
            logger.info("Language files in " + dir + ": " + total.added() + " keys added, " + total.updated()
                    + " updated to the mod's new texts (" + String.join(", ", touched) + ")"
                    + (total.kept() > 0 ? "; " + total.kept() + " lines changed by the administrator kept" : ""));
        }
        return total;
    }

    private static LangSync.Result syncOne(Path dir, Path file, String name) throws IOException {
        byte[] bundledBytes = resource(RESOURCE + name + ".json");
        if (bundledBytes == null) {
            return new LangSync.Result(0, 0, 0);
        }
        Map<String, String> bundled = LangSync.flatten(parse(bundledBytes));
        Path snapshotFile = dir.resolve(SNAPSHOTS).resolve(name + ".json");
        Map<String, String> snapshot = null;
        if (Files.isRegularFile(snapshotFile)) {
            try {
                snapshot = LangSync.flatten(parse(Files.readAllBytes(snapshotFile)));
            } catch (RuntimeException e) {
                snapshot = null; // a broken snapshot: fall back to the released texts
            }
        }
        JsonObject copy;
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonElement root = JsonParser.parseReader(reader);
            if (!root.isJsonObject()) {
                return new LangSync.Result(0, 0, 0);
            }
            copy = root.getAsJsonObject();
        } catch (RuntimeException e) {
            return new LangSync.Result(0, 0, 0); // unreadable: Messages.read warns and uses the bundled texts
        }
        LangSync.Result r = LangSync.sync(copy, bundled, snapshot, snapshot == null ? history(name) : Map.of());
        if (r.changed()) {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(copy) + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectories(snapshotFile.getParent());
        if (!Files.isRegularFile(snapshotFile) || !java.util.Arrays.equals(Files.readAllBytes(snapshotFile), bundledBytes)) {
            Files.write(snapshotFile, bundledBytes);
        }
        return r;
    }

    /** @return every text released versions up to 1.0.0-beta.7 bundled per key (copies older than snapshots) */
    static Map<String, List<String>> history(String name) throws IOException {
        byte[] bytes = resource(HISTORY + name + ".json");
        Map<String, List<String>> out = new HashMap<>();
        if (bytes == null) {
            return out;
        }
        for (Map.Entry<String, JsonElement> e : parse(bytes).entrySet()) {
            List<String> values = new ArrayList<>();
            e.getValue().getAsJsonArray().forEach(v -> values.add(v.getAsString()));
            out.put(e.getKey(), values);
        }
        return out;
    }

    private static JsonObject parse(byte[] bytes) {
        return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static byte[] resource(String path) throws IOException {
        try (InputStream in = LanguageFiles.class.getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        }
    }
}
