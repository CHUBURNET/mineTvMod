package org.chubur.mineTV.platform.fabric.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.stream.Stream;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import org.chubur.mineTV.server.config.LanguageMatch;

/**
 * Every language of {@code config/minetv/lang/}: server messages are rendered in the receiving player's
 * client language ({@link LanguageMatch}), falling back to the configured language and then to English.
 * Immutable; a reload creates a new instance.
 */
public final class Localization {

    private final Map<String, Messages> languages;
    private final String configured;
    private final Messages fallback;

    Localization(Map<String, Messages> languages, String configured) {
        this.languages = Map.copyOf(languages);
        this.configured = configured;
        this.fallback = languages.getOrDefault(LanguageMatch.resolve(null, languages.keySet(), configured),
                new Messages(Messages.bundled(LanguageMatch.ENGLISH)));
    }

    /**
     * Loads every {@code *.json} of the language directory, copying the bundled files that are missing.
     *
     * @param dir        {@code config/minetv/lang}
     * @param configured the configured language ({@code language} in the config)
     * @param logger     logger
     * @return the languages
     */
    public static Localization load(Path dir, String configured, Logger logger) {
        Messages.copyBundled(dir, logger);
        LanguageFiles.sync(dir, logger);
        Map<String, Messages> languages = new TreeMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith(".json")).toList()) {
                String name = file.getFileName().toString();
                name = name.substring(0, name.length() - ".json".length());
                languages.put(name, Messages.read(file, name, logger));
            }
        } catch (IOException e) {
            logger.warning("Could not list " + dir + ": " + e);
        }
        if (!languages.containsKey(LanguageMatch.ENGLISH)) {
            languages.put(LanguageMatch.ENGLISH, new Messages(Messages.bundled(LanguageMatch.ENGLISH)));
        }
        if (languages.keySet().stream().noneMatch(n -> LanguageMatch.normalize(n)
                .equals(LanguageMatch.normalize(configured)))) {
            logger.warning("Language file lang/" + configured + ".json not found; players whose own language "
                    + "is missing get " + LanguageMatch.ENGLISH);
        }
        return new Localization(languages, configured);
    }

    /**
     * @param locale a client locale such as {@code de_de}; null or blank for the configured language
     * @return the messages of that language
     */
    public Messages forLocale(String locale) {
        if (locale == null || locale.isBlank()) {
            return fallback;
        }
        Messages m = languages.get(LanguageMatch.resolve(locale, languages.keySet(), configured));
        return m == null ? fallback : m;
    }

    /** @return the messages in the player's client language */
    public Messages of(ServerPlayer player) {
        return player == null ? fallback : forLocale(player.clientInformation().language());
    }

    /** @return the messages for a command source: its player's language, the configured one for the console */
    public Messages of(CommandSourceStack source) {
        return of(source.getPlayer());
    }

    /** @return the configured language's messages (console, logs) */
    public Messages defaults() {
        return fallback;
    }
}
