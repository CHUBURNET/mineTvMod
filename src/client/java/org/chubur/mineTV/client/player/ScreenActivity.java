package org.chubur.mineTV.client.player;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.render.ActivityPlanner;
import org.chubur.mineTV.render.ViewCone;

/**
 * Applies {@link ActivityPlanner} to the targets of one client tick (MOD_PROMPT §6): marks each target VIDEO or
 * AUDIO_ONLY and drops the OFF ones, whose players are then released.
 */
public final class ScreenActivity {

    /** Degrees added to each half-opening of the view so screens at the edge do not flicker in and out. */
    public static final double VIEW_MARGIN_DEG = 10;

    private final ActivityPlanner planner = new ActivityPlanner();

    /**
     * @param targets           this tick's targets (within the video or audio range)
     * @param cone              the camera's view
     * @param eye               camera position {x, y, z}
     * @param maxActiveScreens  video decoding limit
     * @param maxRenderDistance video distance limit
     * @param nowNanos          monotonic time
     * @return the targets to play, each with its decision
     */
    public List<PlaybackTarget> apply(List<PlaybackTarget> targets, ViewCone cone, double[] eye, int maxActiveScreens,
                                      double maxRenderDistance, long nowNanos) {
        List<ActivityPlanner.Candidate> candidates = new ArrayList<>();
        for (PlaybackTarget t : targets) {
            if (t.state() == PlayState.ERROR) {
                continue; // nothing is decoded; the error overlay is shown within the video range
            }
            double distance = Math.sqrt(t.geometry().distanceSq(eye[0], eye[1], eye[2]));
            candidates.add(new ActivityPlanner.Candidate(t.screenId(), distance, cone.sees(t.geometry()), t.radius()));
        }
        Map<java.util.UUID, ActivityPlanner.Decision> plan = planner.plan(candidates, maxActiveScreens,
                maxRenderDistance, nowNanos);
        List<PlaybackTarget> out = new ArrayList<>(targets.size());
        for (PlaybackTarget t : targets) {
            if (t.state() == PlayState.ERROR) {
                if (t.geometry().distanceSq(eye[0], eye[1], eye[2]) <= maxRenderDistance * maxRenderDistance) {
                    out.add(t);
                }
                continue;
            }
            ActivityPlanner.Decision d = plan.get(t.screenId());
            if (d != null && d.activity() != ActivityPlanner.Activity.OFF) {
                out.add(t.withActivity(d));
            }
        }
        return out;
    }

    /** Forgets the grace periods (disconnect, world change). */
    public void reset() {
        planner.reset();
    }
}
