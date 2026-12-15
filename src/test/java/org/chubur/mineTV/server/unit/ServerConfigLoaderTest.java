package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.chubur.mineTV.server.config.LocalAutoplayFallback;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.config.ServerConfigLoader;
import org.junit.jupiter.api.Test;

/** {@link ServerConfigLoader}: same defaults, keys and clamps as the plugin's {@code ConfigLoader}. */
class ServerConfigLoaderTest {

    private final List<String> warnings = new ArrayList<>();

    private ServerConfig load(String json) {
        JsonObject root = ServerConfigLoader.parse(new StringReader(json));
        return ServerConfigLoader.load(root, id -> !id.equals("minecraft:diamond_axe") && !id.contains("nope"),
                id -> !id.equals("minecraft:air") && !id.contains("nope"), warnings::add);
    }

    @Test
    void bundledFileEqualsDocumentedDefaults() throws Exception {
        try (var in = ServerConfigLoader.class.getResourceAsStream("/minetv-server/minetv-server.json")) {
            JsonObject root = ServerConfigLoader.parse(new InputStreamReader(in, StandardCharsets.UTF_8));
            ServerConfig c = ServerConfigLoader.load(root, id -> true, id -> true, warnings::add);
            assertEquals(ServerConfig.defaults(), c);
        }
        assertEquals(List.of(), warnings);
    }

    @Test
    void emptyObjectGivesDefaults() {
        ServerConfig c = load("{}");
        assertEquals(ServerConfig.defaults(), c);
        // plugin: an empty material list warns and falls back to BLACK_CONCRETE
        assertEquals(1, warnings.size());
    }

    @Test
    void bukkitNamesAreConverted() {
        ServerConfig c = load("{screen:{materials:['WHITE_CONCRETE','minecraft:stone','nope_block']},"
                + "wand:{material:'STICK'}}");
        assertEquals(Set.of("minecraft:white_concrete", "minecraft:stone"), c.screenMaterials());
        assertEquals("minecraft:stick", c.wandMaterial());
        assertTrue(warnings.get(0).contains("nope_block"));
    }

    @Test
    void invalidWandFallsBack() {
        assertEquals("minecraft:diamond_axe", load("{wand:{material:'AIR'}}").wandMaterial());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("wand.material")));
    }

    @Test
    void valuesAreClampedLikeThePlugin() {
        ServerConfig c = load("""
                // comments are allowed
                {
                  "screen": {"maxWidth": 0, "maxHeight": 9999, "defaultScreenLimit": -5, "maxRadius": 1000,
                             "defaultRadius": 900, "playlistImportLimit": 0},
                  "network": {"trackingRange": 2, "modDetectionTimeoutSeconds": 500,
                              "localAutoplayFallback": "first_viewer_ended",
                              "rateLimits": {"control": -1, "queueEdit": 0, "other": 7}},
                  "nonModded": {"particleRange": 0, "particleIntervalTicks": 1, "particleSpacing": 0.01,
                                "particleColor": "zz", "particleSize": 9}
                }
                """);
        assertEquals(1, c.maxWidth());
        assertEquals(512, c.maxHeight());
        assertEquals(0, c.defaultScreenLimit());
        assertEquals(512f, c.maxRadius());
        assertEquals(512f, c.defaultRadius());
        assertEquals(1, c.playlistImportLimit());
        assertEquals(8, c.trackingRange());
        assertEquals(120, c.modDetectionTimeoutSeconds());
        assertEquals(LocalAutoplayFallback.FIRST_VIEWER_ENDED, c.localAutoplayFallback());
        assertEquals(0, c.controlPerSecond());
        assertEquals(0, c.queueEditPerSecond());
        assertEquals(7, c.otherPerSecond());
        assertEquals(1, c.nonModded().particleRange());
        assertEquals(5, c.nonModded().particleIntervalTicks());
        assertEquals(0.1, c.nonModded().particleSpacing());
        assertEquals(0x00E5FF, c.nonModded().particleColor());
        assertEquals(4f, c.nonModded().particleSize());
    }

    @Test
    void defaultRadiusIsClampedToMaxRadius() {
        ServerConfig c = load("{screen:{maxRadius:10, defaultRadius:24}}");
        assertEquals(10f, c.defaultRadius());
    }

    @Test
    void unknownFallbackAndColorWithoutHash() {
        ServerConfig c = load("{network:{localAutoplayFallback:'sometimes'}, nonModded:{particleColor:'ff0000'}}");
        assertEquals(LocalAutoplayFallback.ALL_VIEWERS_ENDED, c.localAutoplayFallback());
        assertEquals(0xFF0000, c.nonModded().particleColor());
    }
}
