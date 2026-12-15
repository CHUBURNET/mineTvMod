package org.chubur.mineTV.server.permission;

import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntPredicate;

/**
 * Resolves MineTV nodes the way the plugin's {@code plugin.yml} declares them, on top of an optional
 * permissions provider (LuckPerms through fabric-permissions-api):
 * <ol>
 *   <li>a value explicitly set for the node in the provider wins;</li>
 *   <li>otherwise, when the player is an admin, the children of {@code minetv.admin} are granted;</li>
 *   <li>otherwise the {@code plugin.yml} default applies: {@code true} for everyone, {@code op} (op level 2
 *       or the singleplayer host) or {@code false}.</li>
 * </ol>
 */
public final class DefaultPermissions {

    /** Nodes granted to everyone by default. */
    public static final Set<String> DEFAULT_TRUE = Set.of(Nodes.USE, Nodes.CREATE, "minetv.source.youtube",
            "minetv.source.twitch", "minetv.source.hls", "minetv.source.direct", Nodes.MODE_BROADCAST);

    /** Nodes granted to operators by default. */
    public static final Set<String> DEFAULT_OP = Set.of(Nodes.ADMIN, Nodes.RELOAD);

    /** Children of {@code minetv.admin} (plugin.yml). */
    public static final Set<String> ADMIN_CHILDREN = Set.of(Nodes.USE, Nodes.CREATE, Nodes.LIMIT_UNLIMITED,
            Nodes.BYPASS_LOCK, Nodes.MODE_BROADCAST, Nodes.RELOAD);

    /** Op level the {@code op} default needs (MOD_PROMPT §9: admin = op level 2). */
    public static final int OP_LEVEL = 2;

    private DefaultPermissions() {
    }

    /**
     * @param node     node
     * @param explicit explicit provider value: {@code TRUE}, {@code FALSE} or {@code null} (unset)
     * @param isOp     whether the player counts as an operator
     * @return effective value
     */
    public static boolean has(String node, Function<String, Boolean> explicit, boolean isOp) {
        Boolean value = explicit.apply(node);
        if (value != null) {
            return value;
        }
        if (ADMIN_CHILDREN.contains(node) && !node.equals(Nodes.ADMIN)) {
            Boolean admin = explicit.apply(Nodes.ADMIN);
            if (admin != null ? admin : isOp) {
                return true;
            }
        }
        if (DEFAULT_TRUE.contains(node)) {
            return true;
        }
        return DEFAULT_OP.contains(node) && isOp;
    }

    /**
     * Parses the {@code minetv-limit} meta value as the plugin's LuckPerms hook does.
     *
     * @param value meta value or {@code null}
     * @return the limit ({@link Integer#MAX_VALUE} for {@code unlimited} / {@code -1}), or {@code null} if
     *         unset or invalid
     */
    public static Integer metaLimit(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.equals("unlimited") || v.equals("-1")) {
            return Integer.MAX_VALUE;
        }
        try {
            return Math.max(0, Integer.parseInt(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Largest {@code minetv.limit.<n>} node that is probed (fabric-permissions-api cannot list nodes). */
    public static final int MAX_PROBED_LIMIT = 1000;

    /**
     * Finds the highest numeric limit node the player has.
     *
     * @param hasLimit whether {@code minetv.limit.<n>} is explicitly granted
     * @return the highest {@code n}, or {@code -1} if none
     */
    public static int highestLimitNode(IntPredicate hasLimit) {
        for (int n = MAX_PROBED_LIMIT; n >= 0; n--) {
            if (hasLimit.test(n)) {
                return n;
            }
        }
        return -1;
    }
}
