package org.chubur.mineTV.client.config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.storage.LevelResource;
import org.chubur.mineTV.config.ClientConfig;
import org.chubur.mineTV.config.PersonalSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The client's settings: global defaults ({@code config/minetv/client.json}) and personal per-screen settings
 * ({@code config/minetv/screens.json}, keyed by server address + screen id). Client thread only.
 */
public final class MineTvSettings {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/config");
    private static Path dir;
    private static ClientConfig config = new ClientConfig();
    private static PersonalSettings personal = new PersonalSettings();

    private MineTvSettings() {
    }

    /** Loads both files from {@code <configDir>/minetv/}. */
    public static void load(Path configDir) {
        dir = configDir.resolve("minetv");
        config = ClientConfig.load(dir.resolve("client.json"));
        personal = PersonalSettings.load(dir.resolve("screens.json"));
        saveConfig(); // writes the defaults / fixed values back
        LOG.info("Client settings loaded ({} personal screen entries)", personal.size());
    }

    /** @return the global settings (do not keep a reference across {@link #setConfig}) */
    public static ClientConfig config() {
        return config;
    }

    /** Replaces and saves the global settings (options screen). */
    public static void setConfig(ClientConfig c) {
        config = c.sanitize();
        saveConfig();
    }

    private static void saveConfig() {
        if (dir == null) {
            return;
        }
        try {
            config.save(dir.resolve("client.json"));
        } catch (IOException e) {
            LOG.warn("Cannot write {}", dir.resolve("client.json"), e);
        }
    }

    /** @return the personal settings of a screen on the current server */
    public static PersonalSettings.Entry personal(UUID screenId) {
        return personal.get(PersonalSettings.key(serverKey(), screenId));
    }

    /** Stores and saves the personal settings of a screen on the current server. */
    public static void setPersonal(UUID screenId, PersonalSettings.Entry e) {
        setPersonal(screenId, e, true);
    }

    /**
     * Stores the personal settings of a screen on the current server.
     *
     * @param save whether to write the file now (a slider being dragged saves on release)
     */
    public static void setPersonal(UUID screenId, PersonalSettings.Entry e, boolean save) {
        personal.put(PersonalSettings.key(serverKey(), screenId), e);
        if (!save || dir == null) {
            return;
        }
        try {
            personal.save(dir.resolve("screens.json"));
        } catch (IOException ex) {
            LOG.warn("Cannot write {}", dir.resolve("screens.json"), ex);
        }
    }

    private static Object keyOwner;
    private static String cachedKey = "unknown";

    /**
     * @return {@code host:port} of the server, or {@code local:<world folder>} in singleplayer; cached per
     *         server object (it is read every tick for the gain)
     */
    public static String serverKey() {
        Minecraft mc = Minecraft.getInstance();
        Object owner = mc.getSingleplayerServer() != null ? mc.getSingleplayerServer() : mc.getCurrentServer();
        if (owner != keyOwner || owner == null) {
            cachedKey = computeServerKey(mc);
            keyOwner = owner;
        }
        return cachedKey;
    }

    private static String computeServerKey(Minecraft mc) {
        IntegratedServer local = mc.getSingleplayerServer();
        if (local != null) {
            Path root = local.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path name = root.getFileName();
            if (name != null && name.toString().equals(".")) {
                name = root.getParent() == null ? null : root.getParent().getFileName();
            }
            return "local:" + (name == null ? "world" : name);
        }
        ServerData server = mc.getCurrentServer();
        return server != null ? server.ip : "unknown";
    }

    /** @return the effective quality of a screen: personal, else the global default */
    public static String quality(UUID screenId) {
        String q = personal(screenId).quality;
        return q != null ? q : config.preferredQuality;
    }

    /** @return the effective audio track of a screen ({@code default} or a language) */
    public static String audioTrack(UUID screenId) {
        String a = personal(screenId).audioTrack;
        return a != null ? a : config.preferredAudioLanguage;
    }

    /** @return the effective subtitles of a screen ({@code off} or a language) */
    public static String subtitles(UUID screenId) {
        String s = personal(screenId).subtitles;
        return s != null ? s : config.preferredSubtitleLanguage;
    }
}
