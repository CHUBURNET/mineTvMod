package org.chubur.mineTV.media.subtitle;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Chooses a subtitle track for a preference (PROTOCOL.md §10.2 {@code SUBTITLES}): {@code "off"} → none; a
 * language → exact tag first, then the same primary language ({@code pt} for {@code pt-br} and back),
 * manual tracks before auto-generated ones of the same language.
 */
public final class SubtitlePick {

    private SubtitlePick() {
    }

    /**
     * @param tracks    candidates
     * @param pref      {@code "off"} or a language code
     * @param language  language of a track (lowercase)
     * @param automatic whether a track is auto-generated
     * @return the chosen track, or null
     */
    public static <T> T choose(List<T> tracks, String pref, Function<T, String> language, Predicate<T> automatic) {
        if (pref == null || pref.equalsIgnoreCase("off") || tracks.isEmpty()) {
            return null;
        }
        String want = pref.toLowerCase(Locale.ROOT);
        String primary = want.split("-")[0];
        T best = null;
        int bestScore = 0;
        for (T t : tracks) {
            String lang = language.apply(t) == null ? "" : language.apply(t).toLowerCase(Locale.ROOT);
            int score = lang.equals(want) ? 4 : !lang.isEmpty() && lang.split("-")[0].equals(primary) ? 2 : 0;
            if (score == 0) {
                continue;
            }
            if (!automatic.test(t)) {
                score++;
            }
            if (score > bestScore) {
                best = t;
                bestScore = score;
            }
        }
        return best;
    }
}
