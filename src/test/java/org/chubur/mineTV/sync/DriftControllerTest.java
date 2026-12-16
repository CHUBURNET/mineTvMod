package org.chubur.mineTV.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.Random;
import org.chubur.mineTV.sync.DriftController.Action;
import org.chubur.mineTV.sync.DriftController.Decision;
import org.junit.jupiter.api.Test;

/** Drift-correction rules of MOD_PROMPT §4, checked in a closed loop against a simulated player. */
class DriftControllerTest {

    private static final long TICK_NANOS = 50_000_000L; // client tick

    /**
     * Simulated player: its drift changes by {@code (ratio − 1)} per second of play, where the ratio is the
     * one commanded {@code delayTicks} ticks earlier (audio already queued in OpenAL plays at the old rate).
     */
    private static final class Plant {
        double driftUs;
        final ArrayDeque<Double> pipeline = new ArrayDeque<>();
        final Random rnd = new Random(42);
        final int delayTicks;
        final int jitterUs;

        Plant(double driftUs, int delayTicks, int jitterUs) {
            this.driftUs = driftUs;
            this.delayTicks = delayTicks;
            this.jitterUs = jitterUs;
            for (int i = 0; i < delayTicks; i++) {
                pipeline.add(1.0);
            }
        }

        long measure() {
            return Math.round(driftUs + (jitterUs == 0 ? 0 : rnd.nextInt(2 * jitterUs + 1) - jitterUs));
        }

        void step(double commanded) {
            pipeline.add(commanded);
            double effective = pipeline.poll();
            driftUs += (effective - 1.0) * TICK_NANOS / 1000.0;
        }
    }

    private record Run(double finalDriftUs, double maxAbsAfterUs, int signChanges, double minRatio, double maxRatio,
                       boolean seeked) {
    }

    private static Run simulate(double initialDriftUs, double seconds, double settleAfterS) {
        DriftController c = new DriftController();
        Plant p = new Plant(initialDriftUs, 7, 3000); // 0.35 s actuation delay, ±3 ms measurement jitter
        int ticks = (int) (seconds * 20);
        double maxAfter = 0;
        int signChanges = 0;
        int lastSign = 0;
        double min = 1;
        double max = 1;
        boolean seeked = false;
        for (int i = 0; i < ticks; i++) {
            Decision d = c.update(p.measure(), true, i * TICK_NANOS);
            seeked |= d.action() == Action.SEEK;
            min = Math.min(min, d.ratio());
            max = Math.max(max, d.ratio());
            int sign = Math.abs(d.ratio() - 1) < 1e-4 ? 0 : d.ratio() > 1 ? 1 : -1;
            if (sign != 0 && lastSign != 0 && sign != lastSign) {
                signChanges++;
            }
            if (sign != 0) {
                lastSign = sign;
            }
            p.step(d.ratio());
            if (i / 20.0 >= settleAfterS) {
                maxAfter = Math.max(maxAfter, Math.abs(p.driftUs));
            }
        }
        return new Run(p.driftUs, maxAfter, signChanges, min, max, seeked);
    }

    @Test
    void largeDriftBelowOneSecondConvergesWithCompensationOnly() {
        Run r = simulate(500_000, 30, 16);
        assertFalse(r.seeked(), "under 1 s must not seek");
        assertTrue(r.maxAbsAfterUs() < 30_000, "settled: " + r.maxAbsAfterUs());
        assertTrue(r.minRatio() >= 0.96 - 1e-9 && r.maxRatio() <= 1.0 + 1e-9, "ahead → only slows down, ≤4 %");
        assertTrue(r.minRatio() < 0.961, "uses the full 4 % on a large drift");
        assertTrue(r.signChanges() <= 1, "no oscillation: " + r.signChanges());
    }

    @Test
    void typicalPostSeekResidualIsCorrectedWithinTenSeconds() {
        for (double d : new double[] {-150_000, -80_000, 80_000, 150_000}) {
            Run r = simulate(d, 25, 10);
            assertTrue(r.maxAbsAfterUs() < 30_000, d + " → " + r.maxAbsAfterUs());
            assertTrue(r.signChanges() <= 1, d + " oscillates: " + r.signChanges());
        }
    }

    @Test
    void behindSpeedsUp() {
        Run r = simulate(-300_000, 20, 15);
        assertTrue(r.maxRatio() > 1.03 && r.minRatio() >= 1.0 - 1e-9);
        assertTrue(Math.abs(r.finalDriftUs()) < 30_000);
    }

    @Test
    void smallDriftIsLeftAlone() {
        DriftController c = new DriftController();
        Random rnd = new Random(3);
        for (int i = 0; i < 400; i++) {
            Decision d = c.update(20_000 + rnd.nextInt(6001) - 3000, true, i * TICK_NANOS);
            assertEquals(Action.NONE, d.action());
            assertEquals(1.0, d.ratio(), 0.0, "below 30 ms nothing is corrected");
        }
    }

    @Test
    void hysteresisCorrectsDownToTenMilliseconds() {
        DriftController c = new DriftController();
        Plant p = new Plant(40_000, 7, 0);
        boolean started = false;
        for (int i = 0; i < 400; i++) {
            Decision d = c.update(p.measure(), true, i * TICK_NANOS);
            started |= d.correcting();
            if (started && Math.abs(p.driftUs) > 15_000) {
                assertTrue(d.correcting() || d.ratio() != 1.0, "keeps correcting between 30 and 10 ms");
            }
            p.step(d.ratio());
        }
        assertTrue(started);
        assertTrue(Math.abs(p.driftUs) < 12_000, "ends near 10 ms or below: " + p.driftUs);
    }

    @Test
    void oneSecondOrMoreSeeksWithCooldown() {
        DriftController c = new DriftController();
        assertEquals(Action.NONE, c.update(999_000, true, 0).action());
        Decision d = c.update(1_200_000, true, TICK_NANOS);
        assertEquals(Action.SEEK, d.action());
        assertEquals(1.0, d.ratio());
        // Still far off right after the seek (e.g. measuring stale data): no seek storm.
        assertEquals(Action.NONE, c.update(1_500_000, true, TICK_NANOS + 1_000_000_000L).action());
        assertEquals(Action.SEEK, c.update(1_500_000, true, TICK_NANOS + 2_000_000_000L).action());
        assertEquals(Action.SEEK, c.update(-3_000_000, true, TICK_NANOS + 4_100_000_000L).action(),
                "behind by more than 1 s seeks too");
    }

    @Test
    void pausedHoldsAndReseeksAboveThirtyMilliseconds() {
        DriftController c = new DriftController();
        Decision d = c.update(25_000, false, 0);
        assertEquals(Action.NONE, d.action());
        assertEquals(1.0, d.ratio());
        assertEquals(Action.SEEK, c.update(45_000, false, TICK_NANOS).action());
        assertEquals(Action.NONE, c.update(45_000, false, 2 * TICK_NANOS).action(), "cooldown");
    }

    @Test
    void missingMeasurementResetsToNeutral() {
        DriftController c = new DriftController();
        for (int i = 0; i < 40; i++) {
            c.update(400_000, true, i * TICK_NANOS);
        }
        assertTrue(c.ratio() < 0.97);
        Decision d = c.update(DriftController.NONE, true, 41 * TICK_NANOS);
        assertEquals(1.0, d.ratio());
        assertEquals(DriftController.NONE, d.filteredDriftUs());
        assertFalse(d.correcting());
    }
}
