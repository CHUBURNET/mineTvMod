package org.chubur.mineTV.server.config;

import java.util.Set;

/**
 * Immutable snapshot of {@code config/minetv-server.json}; the mod's counterpart of the plugin's
 * {@code PluginConfig} with the same keys and defaults. A new instance replaces the old one on
 * {@code /mtv reload}; readers always go through {@code MineTVCore#config()}.
 *
 * <p>Differences to the plugin: block and item types are Minecraft ids ({@code minecraft:black_concrete});
 * the plugin's Bukkit names ({@code BLACK_CONCRETE}) are accepted in the file and converted by
 * {@link ServerConfigLoader}. There is no {@code database} or {@code metrics} section: screens are stored
 * in the world folder.
 *
 * @param language                   language file name without extension, e.g. {@code en_US}
 * @param debug                      verbose logging
 * @param screenMaterials            block ids a screen may consist of
 * @param wandMaterial               wand item id
 * @param wandRequireTag             only the tagged wand from {@code /mtv wand} works
 * @param maxWidth                   max screen width in blocks
 * @param maxHeight                  max screen height in blocks
 * @param defaultScreenLimit         fallback screen limit per player
 * @param maxRadius                  max audio radius
 * @param defaultRadius              audio radius of new screens
 * @param playlistImportLimit        max queue size per screen
 * @param trackingRange              tracking range in blocks
 * @param modDetectionTimeoutSeconds seconds to wait for {@code Hello}
 * @param localAutoplayFallback      LOCAL autoplay fallback
 * @param controlPerSecond           rate limit of {@code Control} packets per player
 * @param queueEditPerSecond         rate limit of {@code QueueEdit} packets per player
 * @param otherPerSecond             rate limit of {@code OpenMenuRequest} / {@code Report} packets per player
 * @param nonModded                  settings for players without the mod
 */
public record ServerConfig(
        String language,
        boolean debug,
        Set<String> screenMaterials,
        String wandMaterial,
        boolean wandRequireTag,
        int maxWidth,
        int maxHeight,
        int defaultScreenLimit,
        float maxRadius,
        float defaultRadius,
        int playlistImportLimit,
        int trackingRange,
        int modDetectionTimeoutSeconds,
        LocalAutoplayFallback localAutoplayFallback,
        int controlPerSecond,
        int queueEditPerSecond,
        int otherPerSecond,
        NonModded nonModded) {

    /**
     * Settings for players without the mod.
     *
     * @param joinMessageEnabled    send the join message
     * @param showDownloadLink      include the download link
     * @param downloadUrl           mod download URL
     * @param particlesEnabled      draw particle outlines
     * @param particleRange         max distance to a screen in blocks
     * @param particleIntervalTicks ticks between outlines
     * @param particleSpacing       distance between particles in blocks
     * @param particleColor         RGB colour
     * @param particleSize          dust size
     */
    public record NonModded(boolean joinMessageEnabled, boolean showDownloadLink, String downloadUrl,
                            boolean particlesEnabled, int particleRange, int particleIntervalTicks,
                            double particleSpacing, int particleColor, float particleSize) {
    }

    /** @return the documented defaults (same values as the plugin's {@code config.yml}) */
    public static ServerConfig defaults() {
        return new ServerConfig(LanguageMatch.ENGLISH, false, Set.of("minecraft:black_concrete"), "minecraft:diamond_axe", false,
                50, 50, 3, 64f, 24f, 200, 128, 5, LocalAutoplayFallback.ALL_VIEWERS_ENDED, 10, 10, 20,
                new NonModded(true, true, "", true, 32, 20, 0.5, 0x00E5FF, 1f));
    }

    /**
     * Defaults used by the protocol tests ported from the plugin (same values as its {@code testDefaults()}).
     *
     * @return a config with the documented default values and no materials
     */
    public static ServerConfig testDefaults() {
        return new ServerConfig("en_US", false, Set.of(), null, false, 50, 50, 3, 64f, 24f, 200, 128, 5,
                LocalAutoplayFallback.ALL_VIEWERS_ENDED, 10, 10, 20,
                new NonModded(true, true, "", true, 32, 20, 0.5, 0x00FFFF, 1f));
    }

    /** @return a copy with another LOCAL autoplay fallback */
    public ServerConfig withLocalAutoplayFallback(LocalAutoplayFallback fallback) {
        return new ServerConfig(language, debug, screenMaterials, wandMaterial, wandRequireTag, maxWidth, maxHeight,
                defaultScreenLimit, maxRadius, defaultRadius, playlistImportLimit, trackingRange,
                modDetectionTimeoutSeconds, fallback, controlPerSecond, queueEditPerSecond, otherPerSecond, nonModded);
    }

    /** @return a copy with another queue limit */
    public ServerConfig withPlaylistImportLimit(int limit) {
        return new ServerConfig(language, debug, screenMaterials, wandMaterial, wandRequireTag, maxWidth, maxHeight,
                defaultScreenLimit, maxRadius, defaultRadius, limit, trackingRange, modDetectionTimeoutSeconds,
                localAutoplayFallback, controlPerSecond, queueEditPerSecond, otherPerSecond, nonModded);
    }

    /** @return a copy with other rate limits (0 disables limiting) */
    public ServerConfig withRateLimits(int control, int queueEdit, int other) {
        return new ServerConfig(language, debug, screenMaterials, wandMaterial, wandRequireTag, maxWidth, maxHeight,
                defaultScreenLimit, maxRadius, defaultRadius, playlistImportLimit, trackingRange,
                modDetectionTimeoutSeconds, localAutoplayFallback, control, queueEdit, other, nonModded);
    }
}
