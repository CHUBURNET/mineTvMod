package org.chubur.mineTV.render;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Decides what each screen decodes (MOD_PROMPT §6): only the nearest {@code maxActiveScreens} screens that are
 * in view and within {@code maxRenderDistance} decode video; a screen that is not one of them but is within
 * its audio radius decodes audio only, as does a screen in view that is over the limit (it is drawn black
 * with an "inactive" note); any other screen is not played at all (its decoders stop and its native resources
 * are freed). A screen that decoded video keeps it for {@link #VIDEO_GRACE_NANOS} after
 * leaving view, so a quick look away does not cost a wait for the next keyframe.
 */
public final class ActivityPlanner {

    /** How long a screen keeps decoding video after it left the view. */
    public static final long VIDEO_GRACE_NANOS = 2_000_000_000L;

    /** What a screen decodes. */
    public enum Activity {
        /** video and audio */
        VIDEO,
        /** audio only: video packets are discarded until it becomes {@link #VIDEO} again */
        AUDIO_ONLY,
        /** nothing: the player is released */
        OFF
    }

    /** Why a screen is not {@link Activity#VIDEO} (for the overlay and the debug output). */
    public enum Reason {
        NONE, OUT_OF_VIEW, TOO_FAR, OVER_LIMIT
    }

    /**
     * One screen this tick.
     *
     * @param id          screen id
     * @param distance    distance from the camera to the nearest point of the picture, in blocks
     * @param inView      whether the picture is in the camera's view
     * @param audioRadius audio radius of the screen, in blocks
     */
    public record Candidate(UUID id, double distance, boolean inView, double audioRadius) {
    }

    /**
     * @param activity what to decode
     * @param reason   why it is not VIDEO ({@link Reason#NONE} when it is)
     */
    public record Decision(Activity activity, Reason reason) {
    }

    private final Map<UUID, Long> lastVideoNanos = new HashMap<>();

    /**
     * @param candidates        screens this tick
     * @param maxActiveScreens  how many screens may decode video
     * @param maxRenderDistance video distance limit in blocks
     * @param nowNanos          monotonic time
     * @return a decision per candidate id
     */
    public Map<UUID, Decision> plan(List<Candidate> candidates, int maxActiveScreens, double maxRenderDistance,
                                    long nowNanos) {
        Map<UUID, Decision> out = new HashMap<>();
        List<Candidate> eligible = new ArrayList<>();
        for (Candidate c : candidates) {
            if (c.distance() <= maxRenderDistance && (c.inView() || recentlyVideo(c.id(), nowNanos))) {
                eligible.add(c);
            }
        }
        // in-view screens first, then the ones still in their grace period; nearest first within each group
        eligible.sort(Comparator.comparing((Candidate c) -> !c.inView()).thenComparingDouble(Candidate::distance));
        int active = 0;
        for (Candidate c : eligible) {
            if (active < Math.max(0, maxActiveScreens)) {
                out.put(c.id(), new Decision(Activity.VIDEO, Reason.NONE));
                if (c.inView()) {
                    lastVideoNanos.put(c.id(), nowNanos); // the grace counts from the last moment in view
                }
                active++;
            }
        }
        for (Candidate c : candidates) {
            if (out.containsKey(c.id())) {
                continue;
            }
            Reason reason = c.distance() > maxRenderDistance ? Reason.TOO_FAR
                    : !c.inView() ? Reason.OUT_OF_VIEW : Reason.OVER_LIMIT;
            // a visible screen over the limit stays (black, "inactive" overlay) with a running clock
            boolean seen = reason == Reason.OVER_LIMIT;
            Activity a = seen || c.distance() <= c.audioRadius() ? Activity.AUDIO_ONLY : Activity.OFF;
            out.put(c.id(), new Decision(a, reason));
        }
        lastVideoNanos.keySet().retainAll(out.keySet());
        return out;
    }

    private boolean recentlyVideo(UUID id, long nowNanos) {
        Long t = lastVideoNanos.get(id);
        return t != null && nowNanos - t < VIDEO_GRACE_NANOS;
    }

    /** Forgets the grace periods (new session or world). */
    public void reset() {
        lastVideoNanos.clear();
    }
}
