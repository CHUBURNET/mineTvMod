package org.chubur.mineTV.server.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Brings an administrator's copy of a bundled server language file up to date without losing their edits.
 *
 * <p>For every key of the new bundled file: a key missing from the copy is added; a line the administrator never
 * changed (it equals the bundled text the copy was last synced from) is replaced by the new text; a changed
 * line is kept. "Last synced from" is the snapshot written next to the copy after each sync; a copy made before
 * snapshots existed (1.0.0-beta.7 and older) is compared with every text a released version ever bundled.
 * Keys the bundled file no longer has stay in the copy.
 */
public final class LangSync {

    /**
     * Counts of one sync.
     *
     * @param added   keys that were missing and were added
     * @param updated unchanged lines replaced by the new bundled text
     * @param kept    lines the administrator changed, left as they are
     */
    public record Result(int added, int updated, int kept) {

        /** @return whether the copy changed */
        public boolean changed() {
            return added + updated > 0;
        }

        /** @return the sum of two results */
        public Result plus(Result o) {
            return new Result(added + o.added, updated + o.updated, kept + o.kept);
        }
    }

    private LangSync() {
    }

    /**
     * Updates {@code copy} in place.
     *
     * @param copy     the administrator's file (nested objects, as written)
     * @param bundled  the new bundled texts, flattened ({@code a.b → text})
     * @param snapshot the bundled texts the copy was last synced from, flattened; {@code null} when there is none
     * @param history  every text released versions bundled per key, used only without a snapshot
     * @return what changed
     */
    public static Result sync(JsonObject copy, Map<String, String> bundled, Map<String, String> snapshot,
                              Map<String, List<String>> history) {
        int added = 0;
        int updated = 0;
        int kept = 0;
        for (Map.Entry<String, String> e : bundled.entrySet()) {
            String key = e.getKey();
            String text = e.getValue();
            String[] path = key.split("\\.");
            JsonObject parent = parent(copy, path);
            if (parent == null) {
                continue; // the copy has a text where the bundled file has a section: leave it
            }
            String leaf = path[path.length - 1];
            JsonElement current = parent.get(leaf);
            if (current == null) {
                parent.addProperty(leaf, text);
                added++;
            } else if (!current.isJsonPrimitive() || !current.getAsJsonPrimitive().isString()) {
                continue;
            } else if (current.getAsString().equals(text)) {
                continue;
            } else if (wasBundled(key, current.getAsString(), snapshot, history)) {
                parent.add(leaf, new JsonPrimitive(text));
                updated++;
            } else {
                kept++;
            }
        }
        return new Result(added, updated, kept);
    }

    private static boolean wasBundled(String key, String value, Map<String, String> snapshot,
                                      Map<String, List<String>> history) {
        if (snapshot != null) {
            return Objects.equals(snapshot.get(key), value);
        }
        List<String> past = history.get(key);
        return past != null && past.contains(value);
    }

    /** @return the object that holds the last segment, created where missing; null when a text is in the way */
    private static JsonObject parent(JsonObject root, String[] path) {
        JsonObject o = root;
        for (int i = 0; i < path.length - 1; i++) {
            JsonElement child = o.get(path[i]);
            if (child == null) {
                JsonObject created = new JsonObject();
                o.add(path[i], created);
                o = created;
            } else if (child.isJsonObject()) {
                o = child.getAsJsonObject();
            } else {
                return null;
            }
        }
        return o;
    }

    /** @return the string leaves of a parsed language file as dotted keys, in file order */
    public static Map<String, String> flatten(JsonObject root) {
        Map<String, String> out = new LinkedHashMap<>();
        flatten("", root, out);
        return out;
    }

    private static void flatten(String prefix, JsonObject o, Map<String, String> out) {
        for (Map.Entry<String, JsonElement> e : o.entrySet()) {
            String key = prefix + e.getKey();
            JsonElement v = e.getValue();
            if (v.isJsonObject()) {
                flatten(key + ".", v.getAsJsonObject(), out);
            } else if (v.isJsonPrimitive()) {
                out.put(key, v.getAsString());
            }
        }
    }
}
