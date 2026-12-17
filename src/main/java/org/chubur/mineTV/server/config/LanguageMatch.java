package org.chubur.mineTV.server.config;

import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Picks the language file for a player: the player's client locale, then the configured language, then
 * {@link #ENGLISH}. Pure logic, shared with the plugin (same class there).
 */
public final class LanguageMatch {

    /** The final fallback; always bundled. */
    public static final String ENGLISH = "en_US";

    /** Bundled language files, English first. */
    public static final List<String> BUNDLED = List.of("en_US", "ru_RU", "uk_UA", "de_DE", "fr_FR", "es_ES",
            "pt_BR", "pl_PL", "zh_CN", "ja_JP");

    private LanguageMatch() {
    }

    /**
     * Chooses a language.
     *
     * <ol>
     *   <li>the file named like the locale ({@code de_de}, {@code de-DE} and {@code de_DE} are equal);</li>
     *   <li>another country of the same language, a bundled file first ({@code de_at} → {@code de_DE},
     *       {@code pt_pt} → {@code pt_BR}, {@code es_mx} → {@code es_ES}, {@code zh_tw} → {@code zh_CN});</li>
     *   <li>the configured language, if such a file exists;</li>
     *   <li>{@link #ENGLISH}.</li>
     * </ol>
     *
     * @param locale     the player's locale, e.g. {@code de_de}; null or blank for the console
     * @param available  names of the loaded language files, e.g. {@code de_DE}
     * @param configured the configured language
     * @return one of {@code available}, or {@link #ENGLISH}
     */
    public static String resolve(String locale, Collection<String> available, String configured) {
        String wanted = normalize(locale);
        if (!wanted.isEmpty()) {
            for (String name : available) {
                if (normalize(name).equals(wanted)) {
                    return name;
                }
            }
            String language = language(wanted);
            String sameLanguage = null;
            for (String name : BUNDLED) {
                if (language(normalize(name)).equals(language) && available.contains(name)) {
                    return name;
                }
            }
            for (String name : available) {
                if (language(normalize(name)).equals(language)
                        && (sameLanguage == null || name.compareTo(sameLanguage) < 0)) {
                    sameLanguage = name;
                }
            }
            if (sameLanguage != null) {
                return sameLanguage;
            }
        }
        String conf = normalize(configured);
        for (String name : available) {
            if (normalize(name).equals(conf)) {
                return name;
            }
        }
        return ENGLISH;
    }

    /** @return lower case with {@code _} as separator, empty for null */
    public static String normalize(String locale) {
        return locale == null ? "" : locale.trim().replace('-', '_').toLowerCase(Locale.ROOT);
    }

    private static String language(String normalized) {
        int i = normalized.indexOf('_');
        return i < 0 ? normalized : normalized.substring(0, i);
    }
}
