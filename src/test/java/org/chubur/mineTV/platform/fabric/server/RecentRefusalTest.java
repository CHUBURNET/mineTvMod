package org.chubur.mineTV.platform.fabric.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RecentRefusalTest {

    private final Object level = new Object();
    private final Object otherLevel = new Object();
    private final Object glass = new Object();
    private final Object dirt = new Object();

    @Test
    void pickupRightAfterARefusedRemovalIsRefusedOnce() {
        RecentRefusal r = new RecentRefusal();
        assertFalse(r.consume(level, 10, glass, 0, 64, 0), "nothing refused yet");
        r.refused(level, 10, glass, 2, 66, -2); // goal reach: ±2, 0..3, ±2 from the enderman
        assertTrue(r.consume(level, 10, glass, 0, 63, 0));
        assertFalse(r.consume(level, 10, glass, 0, 63, 0), "consumed");
    }

    @Test
    void otherTicksBlocksLevelsAndFarEntitiesAreNotRefused() {
        RecentRefusal r = new RecentRefusal();
        r.refused(level, 10, glass, 0, 64, 0);
        assertFalse(r.consume(level, 11, glass, 0, 64, 0), "next tick");
        assertFalse(r.consume(level, 10, dirt, 0, 64, 0), "other block");
        assertFalse(r.consume(otherLevel, 10, glass, 0, 64, 0), "other level");
        assertFalse(r.consume(level, 10, glass, 6, 64, 0), "too far");
        assertTrue(r.consume(level, 10, glass, 3, 60, 0));
    }
}
