package org.chubur.mineTV.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.protocol.Bits;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.source.SourceDetector;

/**
 * Rules of the screen menu (MOD_PROMPT §7) that do not need Minecraft: which control is available, and why
 * not (a translation key for the tooltip), plus formatting and the playlist import.
 */
public final class MenuRules {

    /** The menu's speed steps (PROTOCOL.md: 0.25..2.0). */
    public static final float[] SPEEDS = {0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f};

    /** Tooltip key of a control blocked by a missing permission. */
    public static final String NO_PERMISSION = "minetv.denied.no_permission";
    public static final String BROADCAST = "minetv.denied.broadcast";
    public static final String LIVE = "minetv.denied.live";
    public static final String NOTHING_PLAYING = "minetv.denied.nothing_playing";
    public static final String QUEUE_EMPTY = "minetv.denied.queue_empty";
    /** "From start" on a live stream: it has no beginning to go back to. */
    public static final String RESTART_LIVE = "minetv.menu.restart.live";
    /** "Next" on the only item left with the loop off: the screen would just stop. */
    public static final String NEXT_LAST = "minetv.menu.next.last";

    private MenuRules() {
    }

    /**
     * Pause, play, seek and speed. In LOCAL mode they act on the player's own position and need no
     * permission; in BROADCAST nobody may use them; in SHARED they need {@code CAN_CONTROL}. Live items have no
     * pause, seek or speed (play stays possible: it resumes a paused SHARED screen at the live edge).
     *
     * @param pauseSeekSpeed false for PLAY
     * @return null when allowed, else the reason key
     */
    public static String timelineBlock(int permissions, PlaybackMode mode, boolean hasItem, boolean live,
                                       boolean pauseSeekSpeed) {
        if (!hasItem) {
            return NOTHING_PLAYING;
        }
        if (live && pauseSeekSpeed) {
            return LIVE;
        }
        if (mode == PlaybackMode.LOCAL) {
            return null;
        }
        if (mode == PlaybackMode.BROADCAST) {
            return BROADCAST;
        }
        return (permissions & Bits.CAN_CONTROL) != 0 ? null : NO_PERMISSION;
    }

    /** @return null when the queue may be edited (add, remove, move, clear, jump, next, prev), else the reason */
    public static String queueBlock(int permissions) {
        return (permissions & Bits.CAN_EDIT_QUEUE) != 0 ? null : NO_PERMISSION;
    }

    /**
     * "From start" (PREV, PROTOCOL.md §11.3: there is no history, it always restarts the current item).
     *
     * @param hasItem whether an item is current
     * @param live    whether the current item is live
     * @return null when allowed, else the reason key
     */
    public static String restartBlock(int permissions, PlaybackMode mode, boolean hasItem, boolean live) {
        if (!hasItem) {
            return NOTHING_PLAYING;
        }
        if (live) {
            return RESTART_LIVE;
        }
        return mode == PlaybackMode.LOCAL ? null : queueBlock(permissions);
    }

    /**
     * "Next" (NEXT, PROTOCOL.md §11.3): the current item leaves the queue (or goes to its end with
     * {@code ALL}) and the item after it plays, wrapping to the first. With the loop off and nothing else in
     * the queue it would only stop the screen, so it is disabled.
     *
     * @param queueSize    queue length
     * @param currentIndex index of the current item, -1 when none
     * @return null when allowed, else the reason key
     */
    public static String nextBlock(int permissions, int queueSize, int currentIndex, LoopMode loop) {
        if (queueSize == 0) {
            return QUEUE_EMPTY;
        }
        String denied = queueBlock(permissions);
        if (denied != null) {
            return denied;
        }
        return currentIndex >= 0 && queueSize == 1 && loop != LoopMode.ALL ? NEXT_LAST : null;
    }

    /**
     * Which item should play after moving a queue item when the move puts another item above the current one.
     * The rule is the same in both directions: an item that was below the current one and ends up above it
     * would only play after the rest of the queue, so the menu offers to switch to it right away.
     * <ul>
     *   <li>an item below the current one moved to or above it: that item, at {@code to};</li>
     *   <li>the current item moved down: the item that took its place, at {@code from}.</li>
     * </ul>
     *
     * @param from         the moved item's index before the move
     * @param to           its index after the move
     * @param currentIndex index of the current item before the move, -1 when none
     * @return the index (in the queue after the move) to jump to, or -1 when the current item stays where it
     *         is in the play order and no confirmation is needed
     */
    public static int playNowAfterMove(int from, int to, int currentIndex) {
        if (currentIndex < 0 || from == to) {
            return -1;
        }
        if (from > currentIndex && to <= currentIndex) {
            return to;
        }
        if (from == currentIndex && to > currentIndex) {
            return from;
        }
        return -1;
    }

    /** @return null when the screen settings may be changed, else the reason */
    public static String settingsBlock(int permissions) {
        return (permissions & Bits.CAN_EDIT_SETTINGS) != 0 ? null : NO_PERMISSION;
    }

    public static String lockBlock(int permissions) {
        return (permissions & Bits.CAN_LOCK) != 0 ? null : NO_PERMISSION;
    }

    public static String deleteBlock(int permissions) {
        return (permissions & Bits.CAN_DELETE) != 0 ? null : NO_PERMISSION;
    }

    /** @return {@code m:ss} or {@code h:mm:ss}; "--:--" for a negative (unknown) time */
    public static String time(long ms) {
        if (ms < 0) {
            return "--:--";
        }
        long s = ms / 1000;
        long h = s / 3600;
        long m = s / 60 % 60;
        long sec = s % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec)
                : String.format(Locale.ROOT, "%d:%02d", m, sec);
    }

    /** @return "1×", "1.25×", "0.5×" */
    public static String speed(float speed) {
        String s = String.format(Locale.ROOT, "%.2f", speed);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s + "×";
    }

    /** @return the next speed step after {@code current} (wrapping) */
    public static float nextSpeed(float current) {
        for (float s : SPEEDS) {
            if (s > current + 1e-3) {
                return s;
            }
        }
        return SPEEDS[0];
    }

    /**
     * Seek-bar position for a drag value.
     *
     * @param fraction   0..1
     * @param durationMs item duration
     * @return the position in ms, clamped to the item
     */
    public static long seekTarget(double fraction, long durationMs) {
        if (durationMs <= 0) {
            return 0;
        }
        return Math.clamp(Math.round(fraction * durationMs), 0, durationMs);
    }

    /**
     * Queue items of a resolved playlist (PROTOCOL.md §5 {@code ADD}: the client fills in what it resolved;
     * {@code itemId} and {@code addedBy} are assigned by the server).
     *
     * @param limit at most this many entries ({@code playlistImportLimit})
     */
    public static List<QueueItem> playlistItems(List<ResolvedMedia.PlaylistEntry> entries, int limit) {
        List<QueueItem> out = new ArrayList<>();
        for (ResolvedMedia.PlaylistEntry e : entries) {
            if (out.size() >= limit) {
                break;
            }
            String title = e.title() == null ? "" : e.title();
            out.add(new QueueItem(new UUID(0, 0), e.url(), SourceDetector.detect(e.url()),
                    title.length() > 256 ? title.substring(0, 256) : title, e.durationMs() >= 0 ? e.durationMs() : -1,
                    new UUID(0, 0)));
        }
        return out;
    }

    /** @return the queue item of a single resolved URL */
    public static QueueItem singleItem(String url, ResolvedMedia m) {
        String title = m.title() == null ? "" : m.title();
        SourceType type = m.sourceType() == null ? SourceDetector.detect(url) : m.sourceType();
        return new QueueItem(new UUID(0, 0), url, type, title.length() > 256 ? title.substring(0, 256) : title,
                m.durationMs(), new UUID(0, 0));
    }
}
