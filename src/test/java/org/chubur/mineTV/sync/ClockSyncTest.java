package org.chubur.mineTV.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import org.junit.jupiter.api.Test;

class ClockSyncTest {
    /** Simulated network: true offset between client monotonic ms and server wall ms, asymmetric jitter. */
    static final class Sim {
        final Random rnd = new Random(1234);
        final double trueOffsetMs;
        double clientMs = 1_000_000;

        Sim(double trueOffsetMs) {
            this.trueOffsetMs = trueOffsetMs;
        }

        void exchange(ClockSync sync, double baseOneWayMs, double jitterMs) {
            double up = baseOneWayMs + rnd.nextDouble() * jitterMs;
            double down = baseOneWayMs + rnd.nextDouble() * jitterMs;
            long sendNanos = (long) (clientMs * 1e6);
            double serverAt = clientMs + up + trueOffsetMs;
            double recvMs = clientMs + up + down;
            sync.onPong(sendNanos, Math.round(serverAt), (long) (recvMs * 1e6));
            clientMs = recvMs + 2000;
        }
    }

    @Test
    void firstSampleSetsOffsetDirectly() {
        ClockSync s = new ClockSync();
        assertFalse(s.isSynced());
        new Sim(5_000_000).exchange(s, 20, 0);
        assertTrue(s.isSynced());
        assertEquals(5_000_000, s.offsetMs(), 1.0);
        assertEquals(40, s.bestRttMs(), 0.01);
    }

    @Test
    void convergesWithinFewMsUnderHeavyJitter() {
        ClockSync s = new ClockSync();
        Sim sim = new Sim(1_234_567);
        for (int i = 0; i < 40; i++) {
            sim.exchange(s, 30, 120); // up to 120 ms random queueing per direction
        }
        // min-RTT filter: residual error bounded by the asymmetry of the best sample
        assertEquals(sim.trueOffsetMs, s.offsetMs(), 25.0);
    }

    @Test
    void neverStepsMoreThan50msBelowJumpThreshold() {
        ClockSync s = new ClockSync();
        Sim sim = new Sim(10_000);
        sim.exchange(s, 10, 0);
        double prev = s.offsetMs();
        // The true offset moves by 600 ms (< 1 s): the estimate must slew in ≤ 50 ms steps.
        Sim moved = new Sim(10_600);
        moved.clientMs = sim.clientMs;
        for (int i = 0; i < 60; i++) {
            moved.exchange(s, 10, 0);
            double step = Math.abs(s.offsetMs() - prev);
            assertTrue(step <= ClockSync.MAX_STEP_MS + 1e-9, "step " + step);
            prev = s.offsetMs();
        }
        assertEquals(10_600, s.offsetMs(), 1.0);
    }

    @Test
    void jumpsWhenErrorExceedsOneSecond() {
        ClockSync s = new ClockSync();
        Sim a = new Sim(0);
        a.exchange(s, 10, 0);
        Sim b = new Sim(5_000);
        b.clientMs = a.clientMs;
        // Fill the window so the new offset owns the min-RTT sample.
        for (int i = 0; i < ClockSync.WINDOW; i++) {
            b.exchange(s, 5, 0);
        }
        assertEquals(5_000, s.offsetMs(), 1.0);
    }

    @Test
    void noOscillationOnceConverged() {
        ClockSync s = new ClockSync();
        Sim sim = new Sim(777);
        for (int i = 0; i < 20; i++) {
            sim.exchange(s, 25, 40);
        }
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (int i = 0; i < 200; i++) {
            sim.exchange(s, 25, 40);
            min = Math.min(min, s.offsetMs());
            max = Math.max(max, s.offsetMs());
        }
        System.out.printf("ClockSync wander over 200 pongs with 25 ms base + 0..40 ms jitter: %.2f ms%n", max - min);
        assertTrue(max - min <= 20.0, "offset wandered by " + (max - min) + " ms");
    }

    @Test
    void pingScheduleCadence() {
        ClockPingSchedule p = new ClockPingSchedule(0);
        int fast = 0;
        for (int t = 0; t < 10_000; t += 50) {
            if (p.poll(t)) {
                fast++;
            }
        }
        assertEquals(5, fast); // t = 0, 2, 4, 6, 8 s
        int slow = 0;
        for (int t = 10_000; t < 70_000; t += 50) {
            if (p.poll(t)) {
                slow++;
            }
        }
        assertEquals(4, slow); // t = 10, 25, 40, 55 s
    }
}
