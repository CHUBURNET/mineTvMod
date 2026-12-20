package org.chubur.mineTV.media.resolve;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Adaptive "auto" quality for one screen: on a slow connection the picture moves one quality step down, and when
 * playback has been steady for a while it tries one step up again. It only decides; the switch itself is the
 * usual seamless one, so synchronisation is the same as for a quality the player picks in the menu.
 *
 * <ul>
 *   <li>A <em>stall</em> is a buffering episode of at least {@link #MIN_STALL_NANOS} while playing (not while
 *       opening or seeking): the network did not deliver in time.</li>
 *   <li>{@link #STALLS_DOWN} stalls within {@link #WINDOW_NANOS}: one step down.</li>
 *   <li>No stall for {@link #upWaitNanos} (first {@link #UP_AFTER_NANOS}): one step up, back to no limit at the
 *       top. A step up that has to come down again within {@link #PROBE_NANOS} doubles that wait, up to
 *       {@link #MAX_UP_AFTER_NANOS}; {@link #CALM_NANOS} without a stall resets it.</li>
 *   <li>For {@link #SETTLE_NANOS} after a change nothing is decided, and stalls before the change are forgotten.</li>
 * </ul>
 */
public final class AdaptiveQuality {

    /** No limit: "auto" picks the best quality the client decodes. */
    public static final int NO_LIMIT = Integer.MAX_VALUE;
    static final long MIN_STALL_NANOS = 300_000_000L;
    static final long WINDOW_NANOS = 60_000_000_000L;
    static final int STALLS_DOWN = 2;
    static final long SETTLE_NANOS = 15_000_000_000L;
    static final long UP_AFTER_NANOS = 90_000_000_000L;
    static final long MAX_UP_AFTER_NANOS = 480_000_000_000L;
    static final long PROBE_NANOS = 120_000_000_000L;
    static final long CALM_NANOS = 600_000_000_000L;

    /** A change of the limit, with what made it. */
    public record Change(int limit, int fromHeight, int toHeight, boolean down, String reason) {
    }

    private int limit = NO_LIMIT;
    private final ArrayDeque<Long> stalls = new ArrayDeque<>();
    private long stallStart;
    private boolean stallCounted;
    private long lastChange = Long.MIN_VALUE;
    private long lastStall = Long.MIN_VALUE;
    private long lastUp = Long.MIN_VALUE;
    private int limitBeforeUp = NO_LIMIT;
    private long upWaitNanos = UP_AFTER_NANOS;
    private long since = Long.MIN_VALUE;

    /** @return the height limit for "auto" ({@link #NO_LIMIT} when none) */
    public int limit() {
        return limit;
    }

    /** @return how long playback must be steady before the next step up */
    public long upWaitNanos() {
        return upWaitNanos;
    }

    /**
     * One tick of a playing screen.
     *
     * @param stalled whether the player is buffering although it should play (not opening, not seeking)
     * @param current height of the variant on screen
     * @param steps   {@link PlaybackPlan#qualitySteps}, lowest first
     * @param now     {@link System#nanoTime()}
     * @return a new limit to switch to, or null
     */
    public Change update(boolean stalled, int current, List<Integer> steps, long now) {
        if (since == Long.MIN_VALUE) {
            since = now;
        }
        if (stalled) {
            if (stallStart == 0) {
                stallStart = now;
                stallCounted = false;
            } else if (!stallCounted && now - stallStart >= MIN_STALL_NANOS) {
                stallCounted = true;
                stalls.addLast(now);
                lastStall = now;
            }
        } else {
            stallStart = 0;
        }
        while (!stalls.isEmpty() && now - stalls.peekFirst() > WINDOW_NANOS) {
            stalls.pollFirst();
        }
        if (lastStall != Long.MIN_VALUE && now - lastStall >= CALM_NANOS
                || lastStall == Long.MIN_VALUE && now - since >= CALM_NANOS) {
            upWaitNanos = UP_AFTER_NANOS;
        }
        if (steps.isEmpty() || lastChange != Long.MIN_VALUE && now - lastChange < SETTLE_NANOS) {
            return null;
        }
        if (stalls.size() >= STALLS_DOWN) {
            int lower = steps.stream().filter(h -> h < current).mapToInt(Integer::intValue).max().orElse(-1);
            if (lower < 0) {
                stalls.clear(); // already at the lowest step: nothing to do
                return null;
            }
            int n = stalls.size();
            if (lastUp != Long.MIN_VALUE && now - lastUp <= PROBE_NANOS) {
                upWaitNanos = Math.min(MAX_UP_AFTER_NANOS, upWaitNanos * 2); // the step up did not hold
            }
            return change(lower, current, lower, true, n + " stalls in " + WINDOW_NANOS / 1_000_000_000L + " s", now);
        }
        if (limit != NO_LIMIT) {
            long steadySince = Math.max(lastChange, lastStall == Long.MIN_VALUE ? since : lastStall);
            if (now - steadySince >= upWaitNanos) {
                int higher = steps.stream().filter(h -> h > current).mapToInt(Integer::intValue).min().orElse(-1);
                int top = steps.get(steps.size() - 1);
                int next = higher < 0 || higher >= top ? NO_LIMIT : higher;
                limitBeforeUp = limit;
                lastUp = now;
                return change(next, current, higher < 0 ? top : higher, false,
                        "steady for " + (now - steadySince) / 1_000_000_000L + " s", now);
            }
        }
        return null;
    }

    /** The switch to the last change could not be made (the new stream did not get in sync): undo a step up. */
    public void switchFailed(Change c, long now) {
        if (!c.down()) {
            limit = limitBeforeUp;
            upWaitNanos = Math.min(MAX_UP_AFTER_NANOS, upWaitNanos * 2);
            lastChange = now;
        }
    }

    private Change change(int newLimit, int from, int to, boolean down, String reason, long now) {
        limit = newLimit;
        lastChange = now;
        stalls.clear();
        stallStart = 0;
        return new Change(newLimit, from, to, down, reason);
    }
}
