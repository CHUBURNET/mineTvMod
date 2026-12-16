package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.render.ActivityPlanner;
import org.chubur.mineTV.render.ActivityPlanner.Activity;
import org.chubur.mineTV.render.ActivityPlanner.Candidate;
import org.chubur.mineTV.render.ActivityPlanner.Decision;
import org.chubur.mineTV.render.ActivityPlanner.Reason;
import org.chubur.mineTV.render.ScreenGeometry;
import org.chubur.mineTV.render.ViewCone;
import org.junit.jupiter.api.Test;

/** Frustum test and the per-screen decode decisions (MOD_PROMPT §6, M7). */
class ActivityTest {

    // Wall x 0..7, y 64..68, picture on the north face at z = 10; it is seen from z < 10 looking south (+z).
    static final ScreenGeometry WALL = ScreenGeometry.of(0, 64, 10, 7, 68, 10, Facing.NORTH);
    static final double[] SOUTH = {0, 0, 1};

    static ViewCone look(double[] eye, double[] dir) {
        return ViewCone.of(eye, dir, 70, 16.0 / 9, 5);
    }

    @Test
    void seesTheWallWhenLookingAtIt() {
        assertTrue(look(new double[] {4, 66, 0}, SOUTH).sees(WALL));
    }

    @Test
    void notSeenWhenLookingAway() {
        assertFalse(look(new double[] {4, 66, 0}, new double[] {0, 0, -1}).sees(WALL), "looking north");
        assertFalse(look(new double[] {4, 66, 0}, new double[] {1, 0, 0}).sees(WALL), "looking east, 90° off");
    }

    @Test
    void notSeenFromBehind() {
        assertFalse(look(new double[] {4, 66, 20}, new double[] {0, 0, -1}).sees(WALL), "back side of the wall");
    }

    @Test
    void edgeOfTheViewCountsWithTheMargin() {
        // 70° vertical at 16:9 → 51.2° half horizontal, plus the 5° margin = 56.2°; screens 10 blocks ahead
        double[] eye = {0.5, 64.5, 0};
        ScreenGeometry inMargin = ScreenGeometry.of(13, 64, 10, 13, 64, 10, Facing.NORTH);  // 51.8°…54.5°
        ScreenGeometry outside = ScreenGeometry.of(18, 64, 10, 18, 64, 10, Facing.NORTH);   // 60.3°…61.9°
        assertTrue(look(eye, SOUTH).sees(inMargin));
        assertFalse(look(eye, SOUTH).sees(outside));
    }

    @Test
    void bigWallSeenFromCloseByIsVisible() {
        ScreenGeometry big = ScreenGeometry.of(-30, 40, 10, 30, 90, 10, Facing.NORTH);
        // 0.5 blocks in front of a 61×51 wall: every sample point is far outside the view, the centre ray hits it
        assertTrue(look(new double[] {0, 66, 9.5}, SOUTH).sees(big));
    }

    static Candidate c(UUID id, double dist, boolean inView, double radius) {
        return new Candidate(id, dist, inView, radius);
    }

    @Test
    void onlyTheNearestVisibleScreensDecodeVideo() {
        ActivityPlanner planner = new ActivityPlanner();
        List<Candidate> list = new ArrayList<>();
        UUID[] ids = new UUID[6];
        for (int i = 0; i < 6; i++) {
            ids[i] = new UUID(0, i);
            list.add(c(ids[i], 10 + i * 5, true, 24)); // 10, 15, 20, 25, 30, 35 blocks
        }
        Map<UUID, Decision> d = planner.plan(list, 4, 64, 0);
        for (int i = 0; i < 4; i++) {
            assertEquals(Activity.VIDEO, d.get(ids[i]).activity(), "screen " + i);
        }
        // over the limit: kept (black, "inactive"), audio within the radius, silent clock beyond it
        assertEquals(new Decision(Activity.AUDIO_ONLY, Reason.OVER_LIMIT), d.get(ids[4]));
        assertEquals(new Decision(Activity.AUDIO_ONLY, Reason.OVER_LIMIT), d.get(ids[5]));
    }

    @Test
    void outOfViewInsideTheRadiusIsAudioOnlyAndOutsideBothIsOff() {
        ActivityPlanner planner = new ActivityPlanner();
        UUID behind = new UUID(1, 1);
        UUID far = new UUID(1, 2);
        UUID tooFar = new UUID(1, 3);
        Map<UUID, Decision> d = planner.plan(List.of(c(behind, 10, false, 24), c(far, 40, false, 24),
                c(tooFar, 70, true, 80)), 4, 64, 0);
        assertEquals(new Decision(Activity.AUDIO_ONLY, Reason.OUT_OF_VIEW), d.get(behind));
        assertEquals(new Decision(Activity.OFF, Reason.OUT_OF_VIEW), d.get(far));
        assertEquals(new Decision(Activity.AUDIO_ONLY, Reason.TOO_FAR), d.get(tooFar), "beyond 64 blocks, hearable");
    }

    @Test
    void videoSurvivesAShortLookAwayButNotALongOne() {
        ActivityPlanner planner = new ActivityPlanner();
        UUID id = new UUID(2, 1);
        long s = 1_000_000_000L;
        assertEquals(Activity.VIDEO, planner.plan(List.of(c(id, 10, true, 24)), 4, 64, 0).get(id).activity());
        assertEquals(Activity.VIDEO, planner.plan(List.of(c(id, 10, false, 24)), 4, 64, s).get(id).activity(),
                "1 s after looking away");
        assertEquals(Activity.VIDEO, planner.plan(List.of(c(id, 10, false, 24)), 4, 64, 3 * s / 2).get(id)
                .activity(), "the grace is not renewed while out of view");
        assertEquals(Activity.AUDIO_ONLY, planner.plan(List.of(c(id, 10, false, 24)), 4, 64, 2 * s + 1).get(id)
                .activity(), "2 s after looking away");
        assertEquals(Activity.VIDEO, planner.plan(List.of(c(id, 10, true, 24)), 4, 64, 3 * s).get(id).activity());
    }

    @Test
    void visibleScreensWinOverOnesInTheirGracePeriod() {
        ActivityPlanner planner = new ActivityPlanner();
        UUID old = new UUID(3, 1);
        UUID fresh = new UUID(3, 2);
        planner.plan(List.of(c(old, 5, true, 24)), 1, 64, 0);
        Map<UUID, Decision> d = planner.plan(List.of(c(old, 5, false, 24), c(fresh, 30, true, 24)), 1, 64,
                500_000_000L);
        assertEquals(Activity.VIDEO, d.get(fresh).activity());
        assertEquals(Activity.AUDIO_ONLY, d.get(old).activity());
    }
}
