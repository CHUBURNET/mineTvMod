package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.chubur.mineTV.server.permission.DefaultPermissions;
import org.chubur.mineTV.server.permission.Nodes;
import org.junit.jupiter.api.Test;

/** {@link DefaultPermissions}: plugin.yml defaults and the admin children. */
class PermissionDefaultsTest {

    private static boolean has(String node, Map<String, Boolean> explicit, boolean op) {
        return DefaultPermissions.has(node, explicit::get, op);
    }

    @Test
    void everyoneDefaults() {
        for (String n : new String[] {Nodes.USE, Nodes.CREATE, Nodes.MODE_BROADCAST, "minetv.source.youtube",
                "minetv.source.twitch", "minetv.source.hls", "minetv.source.direct"}) {
            assertTrue(has(n, Map.of(), false), n);
        }
        for (String n : new String[] {Nodes.ADMIN, Nodes.RELOAD, Nodes.BYPASS_LOCK, Nodes.LIMIT_UNLIMITED,
                "minetv.limit.5"}) {
            assertFalse(has(n, Map.of(), false), n);
        }
    }

    @Test
    void opsGetAdminAndItsChildren() {
        for (String n : new String[] {Nodes.ADMIN, Nodes.RELOAD, Nodes.BYPASS_LOCK, Nodes.LIMIT_UNLIMITED}) {
            assertTrue(has(n, Map.of(), true), n);
        }
        assertFalse(has("minetv.limit.5", Map.of(), true));
    }

    @Test
    void explicitValuesWin() {
        assertFalse(has(Nodes.USE, Map.of(Nodes.USE, false), true));
        assertTrue(has(Nodes.RELOAD, Map.of(Nodes.RELOAD, true), false));
        // explicit admin grants the children to a non-op
        assertTrue(has(Nodes.BYPASS_LOCK, Map.of(Nodes.ADMIN, true), false));
        // explicit admin=false removes the op grant of the children
        assertFalse(has(Nodes.LIMIT_UNLIMITED, Map.of(Nodes.ADMIN, false), true));
        // ... but not the plain default of everyone-nodes
        assertTrue(has(Nodes.USE, Map.of(Nodes.ADMIN, false), true));
    }

    @Test
    void metaLimitParsing() {
        assertNull(DefaultPermissions.metaLimit(null));
        assertNull(DefaultPermissions.metaLimit("abc"));
        assertEquals(Integer.MAX_VALUE, DefaultPermissions.metaLimit(" Unlimited "));
        assertEquals(Integer.MAX_VALUE, DefaultPermissions.metaLimit("-1"));
        assertEquals(0, DefaultPermissions.metaLimit("-7"));
        assertEquals(12, DefaultPermissions.metaLimit("12"));
    }

    @Test
    void highestLimitNode() {
        assertEquals(-1, DefaultPermissions.highestLimitNode(n -> false));
        assertEquals(10, DefaultPermissions.highestLimitNode(n -> n == 3 || n == 10));
        assertEquals(0, DefaultPermissions.highestLimitNode(n -> n == 0));
    }
}
