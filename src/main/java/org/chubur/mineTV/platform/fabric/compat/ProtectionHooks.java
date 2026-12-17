package org.chubur.mineTV.platform.fabric.compat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Which screen protection mixins actually took effect. Every mixin of MineTV is optional: on a Minecraft
 * version where a target class or method is gone, Mixin skips it instead of crashing the game, and
 * {@link #unavailable} turns that into one warning per lost feature.
 *
 * <p>A mixin counts as working only when it was applied to its target <em>and</em> every one of its
 * handlers is called from the target (an injector whose injection point was not found is silently skipped,
 * because injectors do not require a match).
 */
public final class ProtectionHooks {

    /** A feature backed by one mixin. */
    public record Feature(String mixin, String target, String warning) {
    }

    /** All mixins of {@code minetv.mixins.json}, with the warning logged when one does not work. */
    public static final List<Feature> FEATURES = List.of(
            new Feature("LevelMixin", "net.minecraft.world.level.Level",
                    "protection of screen blocks against world mechanics (fire, mobs, block updates)"),
            new Feature("EnderManMixin", "net.minecraft.world.entity.monster.EnderMan",
                    "protection against endermen"),
            new Feature("ServerExplosionMixin", "net.minecraft.world.level.ServerExplosion",
                    "protection against explosions"),
            new Feature("PistonBaseBlockMixin", "net.minecraft.world.level.block.piston.PistonBaseBlock",
                    "protection against pistons"),
            new Feature("FallingBlockMixin", "net.minecraft.world.level.block.FallingBlock",
                    "protection against falling (sand, gravel, concrete powder)"),
            new Feature("CommandsMixin", "net.minecraft.commands.Commands",
                    "the command bypass of screen protection (/setblock and /fill)"));

    /** Prefix of every handler method name in MineTV's mixins. */
    public static final String HANDLER_PREFIX = "minetv$";

    /** Mixin simple name -> handler names that are not called from the target after applying. */
    private static final Map<String, Set<String>> APPLIED = new ConcurrentHashMap<>();

    private ProtectionHooks() {
    }

    /**
     * Records that a mixin was applied.
     *
     * @param mixin    simple name of the mixin class
     * @param handlers names of the mixin's handler methods
     * @param called   names of methods the target class calls after applying
     */
    public static void applied(String mixin, Set<String> handlers, Set<String> called) {
        APPLIED.put(mixin, missingHandlers(handlers, called));
    }

    /**
     * @param handlers names of the mixin's handler methods ({@code minetv$...})
     * @param called   method names called inside the target; merged handlers carry a prefix
     *                 ({@code handler$zza000$minetv$x}, {@code wrapOperation$...$minetv$x})
     * @return handlers that no instruction of the target calls
     */
    public static Set<String> missingHandlers(Set<String> handlers, Set<String> called) {
        Set<String> found = new HashSet<>();
        for (String name : called) {
            int at = name.indexOf(HANDLER_PREFIX);
            if (at >= 0) {
                found.add(name.substring(at));
            }
        }
        Set<String> missing = new TreeSet<>();
        for (String h : handlers) {
            if (!found.contains(h)) {
                missing.add(h);
            }
        }
        return Set.copyOf(missing);
    }

    /**
     * @param loaded tries to load a target class (which applies its mixins); false if the class is missing
     * @return the features that do not work, in {@link #FEATURES} order
     */
    public static List<Feature> unavailable(Predicate<String> loaded) {
        List<Feature> out = new ArrayList<>();
        for (Feature f : FEATURES) {
            boolean present = loaded.test(f.target());
            Set<String> missing = APPLIED.get(f.mixin());
            if (!present || missing == null || !missing.isEmpty()) {
                out.add(f);
            }
        }
        return out;
    }

    /** For tests. */
    static void reset() {
        APPLIED.clear();
    }
}
