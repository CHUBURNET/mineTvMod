package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.chubur.mineTV.media.resolve.AdaptiveQuality;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolvedMedia.VideoVariant;
import org.junit.jupiter.api.Test;

class AdaptiveQualityTest {

    private static final long S = 1_000_000_000L;
    private static final long TICK = 50_000_000L;
    private static final List<Integer> STEPS = List.of(360, 480, 720, 1080);

    /** Plays {@code seconds} at {@code height}; stalls (1 s each) start at the given second marks. */
    private static final class Sim {
        final AdaptiveQuality q = new AdaptiveQuality();
        long now = 1_000 * S;
        int height = 1080;
        int changes;
        AdaptiveQuality.Change last;

        AdaptiveQuality.Change run(double seconds, double... stallAt) {
            long end = now + (long) (seconds * S);
            long start = now;
            AdaptiveQuality.Change first = null;
            for (; now < end; now += TICK) {
                double t = (now - start) / (double) S;
                boolean stalled = false;
                for (double s : stallAt) {
                    stalled |= t >= s && t < s + 1.0;
                }
                AdaptiveQuality.Change c = q.update(stalled, height, STEPS, now);
                if (c != null) {
                    height = c.toHeight();
                    changes++;
                    last = c;
                    if (first == null) {
                        first = c;
                    }
                }
            }
            return first;
        }
    }

    @Test
    void twoStallsInAMinuteStepDownOneQuality() {
        Sim s = new Sim();
        assertNull(s.run(30, 5));                 // one stall: nothing
        AdaptiveQuality.Change c = s.run(30, 10); // the second within 60 s
        assertNotNull(c);
        assertTrue(c.down());
        assertEquals(720, c.toHeight());
        assertEquals(720, s.q.limit());
    }

    @Test
    void stallsFurtherApartThanAMinuteDoNothing() {
        Sim s = new Sim();
        assertNull(s.run(65, 1));
        assertNull(s.run(65, 1));
        assertEquals(AdaptiveQuality.NO_LIMIT, s.q.limit());
    }

    @Test
    void shortBufferingBlipsAreNotStalls() {
        Sim s = new Sim();
        AdaptiveQuality q = s.q;
        long now = s.now;
        for (int i = 0; i < 10; i++) { // ten 0.2 s blips in 20 s
            for (int k = 0; k < 4; k++) {
                assertNull(q.update(k < 4, 1080, STEPS, now));
                now += TICK;
            }
            assertNull(q.update(false, 1080, STEPS, now));
            now += 2 * S;
        }
        assertEquals(AdaptiveQuality.NO_LIMIT, q.limit());
    }

    @Test
    void keepsGoingDownWhileItStallsButNotBelowTheLowest() {
        Sim s = new Sim();
        double[] every5s = new double[60];
        for (int i = 0; i < every5s.length; i++) {
            every5s[i] = i * 5;
        }
        s.run(300, every5s);
        assertEquals(360, s.height);
        assertEquals(3, s.changes); // 1080 → 720 → 480 → 360, each after the 15 s settle time
    }

    @Test
    void stepsBackUpAfterNinetySteadySecondsAndBackOffWhenItFailsAgain() {
        Sim s = new Sim();
        s.run(20, 1, 5);                             // down to 720 at 5.3 s (the second stall counts after 0.3 s)
        assertEquals(720, s.height);
        assertNull(s.run(70));                       // steady since 5.3 s, but not yet 90 s
        AdaptiveQuality.Change up = s.run(10);
        assertNotNull(up);
        assertFalse(up.down());
        assertEquals(1080, s.height);
        assertEquals(AdaptiveQuality.NO_LIMIT, s.q.limit()); // the top step means no limit again
        s.run(30, 16, 20);                           // the probe stalls again: down, and wait longer
        assertEquals(720, s.height);
        assertEquals(180 * S, s.q.upWaitNanos());
        assertNull(s.run(165));                      // 90 s is no longer enough
        assertNotNull(s.run(30));
        assertEquals(1080, s.height);
    }

    @Test
    void aFailedSwitchUpRestoresTheLimit() {
        Sim s = new Sim();
        s.run(20, 1, 5);
        AdaptiveQuality.Change up = s.run(100);
        assertNotNull(up);
        s.q.switchFailed(up, s.now);
        assertEquals(720, s.q.limit());
        assertEquals(180 * S, s.q.upWaitNanos());
    }

    @Test
    void nothingToAdaptWithOneQuality() {
        AdaptiveQuality q = new AdaptiveQuality();
        long now = 0;
        for (int i = 0; i < 2000; i++) {
            assertNull(q.update(i % 40 < 20, 720, List.of(), now += TICK));
        }
    }

    @Test
    void qualityStepsAreTheDecodableHeightsUpToTheDecodeLimit() {
        List<VideoVariant> variants = List.of(
                variant(1080, "avc1.640028"), variant(1080, "avc1.64002a"), variant(720, "avc1.4d401f"),
                variant(480, "avc1.4d401e"), variant(1440, "avc1.640032"), variant(0, null));
        assertEquals(List.of(480, 720, 1080), PlaybackPlan.qualitySteps(variants, 1080));
        assertEquals(List.of(), PlaybackPlan.qualitySteps(List.of(variant(720, "avc1.4d401f")), 1080));
    }

    private static VideoVariant variant(int height, String codec) {
        return new VideoVariant(height * 16 / 9, height, 30, 1000L * height, codec, "https://example.com/" + height,
                false, null, true, null);
    }
}
