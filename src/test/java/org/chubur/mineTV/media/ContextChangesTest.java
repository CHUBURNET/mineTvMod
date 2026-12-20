package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.chubur.mineTV.media.player.ContextChanges;
import org.junit.jupiter.api.Test;

class ContextChangesTest {

    @Test
    void oneReportPerChangeForAnyNumberOfSources() {
        ContextChanges c = new ContextChanges();
        c.firstToSee(100); // the context the sources opened on
        int reports = 0;
        // 22 sources look at the device switch, each several times: 100 → none → 200
        for (long ctx : new long[] {0, 0, 0, 200, 200}) {
            for (int source = 0; source < 22; source++) {
                reports += c.firstToSee(ctx) ? 1 : 0;
            }
        }
        assertEquals(2, reports); // "gone" and "changed"
        assertEquals(false, c.firstToSee(200));
        assertEquals(true, c.firstToSee(300));
    }
}
