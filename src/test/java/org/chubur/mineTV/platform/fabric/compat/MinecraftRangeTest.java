package org.chubur.mineTV.platform.fabric.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import org.junit.jupiter.api.Test;

/**
 * The mod declares only the Minecraft versions it was checked on, so Fabric refuses an untested version with
 * its "incompatible mods" message instead of letting a changed class crash the game.
 */
class MinecraftRangeTest {

    @Test
    void onlyTheTestedMinecraftLineIsAccepted() throws Exception {
        JsonObject mod;
        try (var in = new InputStreamReader(getClass().getResourceAsStream("/fabric.mod.json"),
                StandardCharsets.UTF_8)) {
            mod = JsonParser.parseReader(in).getAsJsonObject();
        }
        String range = mod.getAsJsonObject("depends").get("minecraft").getAsString();
        assertEquals("~26.2", range);
        VersionPredicate p = VersionPredicate.parse(range);
        assertTrue(p.test(Version.parse("26.2")));
        assertTrue(p.test(Version.parse("26.2.1")));
        assertFalse(p.test(Version.parse("26.3")));
        assertFalse(p.test(Version.parse("26.4")));
        assertFalse(p.test(Version.parse("26.1")));
    }
}
