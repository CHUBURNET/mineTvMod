package org.chubur.mineTV.platform.fabric.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ProtectionHooksTest {

    @AfterEach
    void clear() {
        ProtectionHooks.reset();
    }

    @Test
    void mergedHandlerNamesAreRecognised() {
        Set<String> handlers = Set.of("minetv$enter", "minetv$exit", "minetv$skipScreens");
        Set<String> called = Set.of("handler$zza000$minetv$enter", "modify$zzb000$minetv$skipScreens",
                "getBlockState", "minetv$unrelatedButNotAHandler");
        assertEquals(Set.of("minetv$exit"), ProtectionHooks.missingHandlers(handlers, called));
        assertEquals(Set.of(), ProtectionHooks.missingHandlers(Set.of("minetv$x"),
                Set.of("wrapOperation$zzc000$minetv$x")));
    }

    @Test
    void missingTargetsSkippedInjectionsAndUnappliedMixinsAreReported() {
        for (ProtectionHooks.Feature f : ProtectionHooks.FEATURES) {
            ProtectionHooks.applied(f.mixin(), Set.of("minetv$a"), Set.of("handler$zza000$minetv$a"));
        }
        assertEquals(List.of(), ProtectionHooks.unavailable(name -> true));

        // the enderman class is gone (renamed or moved in a newer version)
        List<ProtectionHooks.Feature> gone = ProtectionHooks.unavailable(
                name -> !name.endsWith(".EnderMan"));
        assertEquals(List.of("EnderManMixin"), gone.stream().map(ProtectionHooks.Feature::mixin).toList());
        assertEquals("protection against endermen", gone.get(0).warning());

        // applied, but the injection point of one handler was not found
        ProtectionHooks.applied("ServerExplosionMixin", Set.of("minetv$a"), Set.of("calculateExplodedPositions"));
        assertEquals(List.of("ServerExplosionMixin"), ProtectionHooks.unavailable(name -> true).stream()
                .map(ProtectionHooks.Feature::mixin).toList());

        // never applied at all (Mixin rejected it)
        ProtectionHooks.reset();
        assertEquals(ProtectionHooks.FEATURES.size(), ProtectionHooks.unavailable(name -> true).size());
    }

    @Test
    void mixinConfigIsOptionalAndListsEveryFeature() throws Exception {
        JsonObject config;
        try (var in = new InputStreamReader(getClass().getResourceAsStream("/minetv.mixins.json"),
                StandardCharsets.UTF_8)) {
            config = JsonParser.parseReader(in).getAsJsonObject();
        }
        assertEquals(false, config.get("required").getAsBoolean());
        assertEquals(0, config.getAsJsonObject("injectors").get("defaultRequire").getAsInt());
        assertEquals(MineTvMixinPlugin.class.getName(), config.get("plugin").getAsString());

        Set<String> listed = new TreeSet<>();
        config.getAsJsonArray("mixins").forEach(e -> listed.add(e.getAsString()));
        Set<String> features = new TreeSet<>();
        ProtectionHooks.FEATURES.forEach(f -> features.add(f.mixin()));
        assertEquals(features, listed);

        // every handler is named minetv$..., which is how the plugin finds it in the target
        String pkg = config.get("package").getAsString();
        for (String mixin : listed) {
            Class<?> c = Class.forName(pkg + "." + mixin, false, getClass().getClassLoader());
            List<String> handlers = new ArrayList<>();
            for (Method m : c.getDeclaredMethods()) {
                if (!m.isSynthetic()) {
                    assertTrue(m.getName().startsWith(ProtectionHooks.HANDLER_PREFIX), mixin + "." + m.getName());
                    handlers.add(m.getName());
                }
            }
            assertTrue(!handlers.isEmpty(), mixin);
        }
    }
}
