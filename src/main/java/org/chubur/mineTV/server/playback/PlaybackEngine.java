package org.chubur.mineTV.server.playback;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.chubur.mineTV.server.config.LocalAutoplayFallback;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.OpResult;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.server.core.ScreenPersistence;
import org.chubur.mineTV.server.net.Broadcaster;
import org.chubur.mineTV.server.permission.Nodes;
import org.chubur.mineTV.server.permission.PermissionService;
import org.chubur.mineTV.protocol.Bits;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.session.PlayerSession;
import org.chubur.mineTV.server.session.SessionManager;
import org.chubur.mineTV.server.source.SourceDetector;
import org.chubur.mineTV.server.source.UrlValidator;

/**
 * Server timeline and queue logic (PROTOCOL.md §4, §8, §9).
 *
 * <p>Every operation mutates a screen inside {@code synchronized (screen)}, then broadcasts and
 * marks the screen dirty after releasing the lock. Every timeline change re-anchors at the current
 * computed position and increments the revision.
 */
public final class PlaybackEngine {

    /** Delay between an accepted ERROR report and the skip. */
    public static final long ERROR_SKIP_DELAY_MS = 3000;
    /** Tolerance of the ENDED plausibility check. */
    public static final long ENDED_TOLERANCE_MS = 5000;

    /**
     * An item to add, as given by a client or a command.
     *
     * @param url        URL
     * @param sourceType client-reported type, {@code UNKNOWN} if none
     * @param title      title or {@code ""}
     * @param durationMs duration, -1 unknown, -2 live
     */
    public record NewItem(String url, SourceType sourceType, String title, long durationMs) {

        /** @return an item with only a URL (console / players without the mod) */
        public static NewItem url(String url) {
            return new NewItem(url, SourceType.UNKNOWN, "", Protocol.DURATION_UNKNOWN);
        }
    }

    /**
     * Told when an accepted ERROR report turns a screen to {@code ERROR}. Called without the screen lock.
     */
    @FunctionalInterface
    public interface ErrorListener {
        /**
         * @param screen   screen
         * @param item     the item that failed
         * @param message  the reported message ({@code "[minetv.error.*] detail"} from the mod)
         * @param viewers  players tracking the screen
         * @param skipping {@code true} when another item plays next, {@code false} when the screen stops (or the
         *                 skip only ends the queue)
         */
        void failed(Screen screen, QueueItem item, String message, List<UUID> viewers, boolean skipping);
    }

    private static final java.util.regex.Pattern REPORTED_KEY =
            java.util.regex.Pattern.compile("^\\[(minetv\\.error\\.[a-z0-9_]+)]");

    private final Supplier<ServerConfig> config;
    private volatile ErrorListener errorListener = (screen, item, message, viewers, skipping) -> { };
    private final PermissionService permissions;
    private final Broadcaster broadcaster;
    private final SessionManager sessions;
    private final ScreenPersistence persistence;
    private final LongSupplier clock;
    private final Logger logger;
    private final RandomSource random;

    /** Source of randomness for shuffle (replaceable in tests). */
    @FunctionalInterface
    public interface RandomSource {
        /** @return a value in {@code [0, bound)} */
        int nextInt(int bound);
    }

    /**
     * @param config      config supplier
     * @param permissions permission service
     * @param broadcaster broadcaster
     * @param sessions    sessions
     * @param persistence persistence hook
     * @param clock       server wall clock in ms
     * @param logger      logger
     * @param random      randomness for shuffle
     */
    public PlaybackEngine(Supplier<ServerConfig> config, PermissionService permissions, Broadcaster broadcaster,
                          SessionManager sessions, ScreenPersistence persistence, LongSupplier clock, Logger logger,
                          RandomSource random) {
        this.config = config;
        this.permissions = permissions;
        this.broadcaster = broadcaster;
        this.sessions = sessions;
        this.persistence = persistence;
        this.clock = clock;
        this.logger = logger;
        this.random = random;
    }

    /** @param listener receives accepted playback errors (replaces the previous one) */
    public void onError(ErrorListener listener) {
        this.errorListener = listener;
    }

    /**
     * @param message an ERROR report's message
     * @return the {@code minetv.error.*} key the mod put in front of it, or {@code null} when there is none
     */
    public static String reportedKey(String message) {
        java.util.regex.Matcher m = REPORTED_KEY.matcher(message == null ? "" : message);
        return m.find() ? m.group(1) : null;
    }

    // ================================================================== helpers

    private OpResult require(Screen s, Actor a, int bit) {
        if (Bits.has(permissions.mask(s, a), bit)) {
            return null;
        }
        return OpResult.fail(permissions.denialReason(s, a, bit));
    }

    private void playbackChanged(Screen s) {
        persistence.changed(s, ScreenPersistence.PLAYBACK);
        broadcaster.playback(s);
    }

    private void queueChanged(Screen s, boolean playbackToo) {
        persistence.changed(s, ScreenPersistence.QUEUE | (playbackToo ? ScreenPersistence.PLAYBACK : 0));
        broadcaster.queue(s);
        if (playbackToo) {
            broadcaster.playback(s);
        }
    }

    /**
     * PAUSE, SEEK and SET_SPEED are refused while the current item is live, in every mode
     * (PROTOCOL.md §10.1). Checked before the mode and permission gates.
     *
     * @param s screen
     * @return a {@code minetv.denied.live} failure, or {@code null} when the action may proceed
     */
    public OpResult liveGate(Screen s) {
        synchronized (s) {
            QueueItem item = s.currentQueueItem();
            return item != null && item.isLive() ? OpResult.fail(ReasonKeys.LIVE) : null;
        }
    }

    /** Timeline control is not available in LOCAL (client-side) or BROADCAST (rejected). */
    private OpResult controlGate(Screen s, Actor a) {
        if (s.mode() == PlaybackMode.LOCAL) {
            return OpResult.fail(ReasonKeys.LOCAL_MODE);
        }
        return require(s, a, Bits.CAN_CONTROL);
    }

    /**
     * Takes the current item out of the way before the screen moves forward from it (PROTOCOL.md
     * §11.3): moved to the end with {@code LoopMode.ALL}, otherwise removed. {@code ONE} counts as
     * {@code NONE} here: it only restarts an item at its natural end, which never comes this way
     * ({@link #onItemEndedLocked}; an ERROR skip under {@code ONE} stops in ERROR instead). Caller holds
     * the lock.
     *
     * @return the index of the item after the current one in the changed queue, wrapping to 0; -1
     *         when the queue became empty. Without a current item this is 0 (or -1 if empty).
     */
    private int retireCurrentLocked(Screen s) {
        List<QueueItem> q = s.queueUnsafe();
        int cur = s.queueIndex();
        if (cur < 0 || cur >= q.size()) {
            return q.isEmpty() ? -1 : 0;
        }
        int next;
        if (s.loop() == LoopMode.ALL) {
            q.add(q.remove(cur));
            next = cur == q.size() - 1 ? 0 : cur;
        } else {
            q.remove(cur);
            next = cur;
        }
        s.bumpQueueRevision();
        if (q.isEmpty()) {
            return -1;
        }
        return next >= q.size() ? 0 : next;
    }

    /**
     * Moves forward from the current item (autoplay at the end, NEXT, ERROR skip; PROTOCOL.md §11.3).
     * Caller holds the lock; the queue changes, so callers broadcast the queue too.
     *
     * @param respectLoopOne restart the current item when {@code LoopMode.ONE}
     */
    private void advanceLocked(Screen s, long now, boolean respectLoopOne) {
        List<QueueItem> q = s.queueUnsafe();
        if (q.isEmpty()) {
            s.setItem(now, -1, PlayState.IDLE);
            return;
        }
        if (respectLoopOne && s.loop() == LoopMode.ONE && s.queueIndex() >= 0) {
            s.setItem(now, s.queueIndex(), PlayState.PLAYING);
            return;
        }
        boolean hadItem = s.currentQueueItem() != null;
        int next = retireCurrentLocked(s);
        if (next >= 0 && s.shuffle()) {
            next = pickShuffleLocked(s, hadItem);
        }
        s.setItem(now, next, next < 0 ? PlayState.IDLE : PlayState.PLAYING);
    }

    /**
     * Random item for shuffle among the others (PROTOCOL.md §11.3). After {@link #retireCurrentLocked}
     * the retired item is either gone or, with {@code ALL} / {@code ONE}, still in the queue; it is
     * only picked when nothing else is left.
     *
     * @param hadItem whether an item was playing before the move
     */
    private int pickShuffleLocked(Screen s, boolean hadItem) {
        List<QueueItem> q = s.queueUnsafe();
        UUID previous = hadItem ? s.currentItem() : null;
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < q.size(); i++) {
            if (!q.get(i).itemId().equals(previous)) {
                candidates.add(i);
            }
        }
        if (candidates.isEmpty()) {
            return 0;
        }
        return candidates.get(random.nextInt(candidates.size()));
    }

    private int firstIndexLocked(Screen s) {
        return s.shuffle() ? pickShuffleLocked(s, false) : 0;
    }

    /**
     * Whether skipping a failed item would play the same item again: {@code LoopMode.ONE}, or a
     * single-item queue that loops (PROTOCOL.md §10.3). The screen then stays in ERROR with the item
     * kept instead of retrying (caller holds the lock).
     */
    private boolean skipLandsOnSameItemLocked(Screen s) {
        return s.loop() == LoopMode.ONE || (s.loop() != LoopMode.NONE && s.queueUnsafe().size() == 1);
    }

    /** Handles the end of the current item in SHARED/BROADCAST and LOCAL (caller holds the lock). */
    private void onItemEndedLocked(Screen s, long now) {
        if (s.loop() == LoopMode.ONE) {
            s.setItem(now, s.queueIndex(), PlayState.PLAYING);
        } else if (s.autoplay()) {
            advanceLocked(s, now, false);
        } else if (s.mode() != PlaybackMode.LOCAL) {
            QueueItem item = s.currentQueueItem();
            long end = item != null && item.durationMs() > 0 ? item.durationMs() : s.positionAt(now);
            s.reanchor(now, PlayState.PAUSED, end, s.speed());
        }
    }

    // ================================================================== timeline control

    /** PLAY: resume, or start the queue when nothing is selected. */
    public OpResult play(Actor a, Screen s) {
        OpResult gate = controlGate(s, a);
        if (gate != null) {
            return gate;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            if (s.currentItem() == null) {
                if (s.queueUnsafe().isEmpty()) {
                    return OpResult.fail(ReasonKeys.QUEUE_EMPTY);
                }
                s.setItem(now, firstIndexLocked(s), PlayState.PLAYING);
            } else if (s.state() == PlayState.PLAYING) {
                return OpResult.OK;
            } else {
                if (s.state() == PlayState.ERROR) {
                    s.errorViewersUnsafe().clear();
                }
                s.reanchor(now, PlayState.PLAYING, s.positionAt(now), s.speed());
                s.pendingSkip(0, null);
            }
        }
        playbackChanged(s);
        return OpResult.OK;
    }

    /** PAUSE. */
    public OpResult pause(Actor a, Screen s) {
        OpResult live = liveGate(s);
        if (live != null) {
            return live;
        }
        OpResult gate = controlGate(s, a);
        if (gate != null) {
            return gate;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            if (s.currentItem() == null) {
                return OpResult.fail(ReasonKeys.NOTHING_PLAYING);
            }
            if (s.currentQueueItem() != null && s.currentQueueItem().isLive()) {
                return OpResult.fail(ReasonKeys.LIVE);
            }
            if (s.state() != PlayState.PLAYING) {
                return OpResult.OK;
            }
            s.reanchor(now, PlayState.PAUSED, s.positionAt(now), s.speed());
        }
        playbackChanged(s);
        return OpResult.OK;
    }

    /**
     * SEEK.
     *
     * @param positionMs absolute target, or a delta when {@code relative}
     * @param relative   whether {@code positionMs} is relative to the current position
     */
    public OpResult seek(Actor a, Screen s, long positionMs, boolean relative) {
        OpResult live = liveGate(s);
        if (live != null) {
            return live;
        }
        OpResult gate = controlGate(s, a);
        if (gate != null) {
            return gate;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            QueueItem item = s.currentQueueItem();
            if (item == null) {
                return OpResult.fail(ReasonKeys.NOTHING_PLAYING);
            }
            if (item.isLive()) {
                // The item became live after the gate above (metadata report): still refuse.
                return OpResult.fail(ReasonKeys.LIVE);
            }
            long target = relative ? s.positionAt(now) + positionMs : positionMs;
            target = Math.max(0, target);
            if (item.durationMs() > 0) {
                target = Math.min(target, item.durationMs());
            }
            PlayState state = s.state() == PlayState.PAUSED ? PlayState.PAUSED : PlayState.PLAYING;
            s.reanchor(now, state, target, s.speed());
        }
        playbackChanged(s);
        return OpResult.OK;
    }

    /** SET_SPEED (0.25..2.0). */
    public OpResult setSpeed(Actor a, Screen s, float speed) {
        OpResult live = liveGate(s);
        if (live != null) {
            return live;
        }
        OpResult gate = controlGate(s, a);
        if (gate != null) {
            return gate;
        }
        if (!(speed >= Protocol.MIN_SPEED && speed <= Protocol.MAX_SPEED)) {
            return OpResult.fail(ReasonKeys.INVALID_VALUE);
        }
        long now = clock.getAsLong();
        synchronized (s) {
            QueueItem item = s.currentQueueItem();
            if (item != null && item.isLive()) {
                return OpResult.fail(ReasonKeys.LIVE);
            }
            s.reanchor(now, s.state(), s.positionAt(now), speed);
        }
        playbackChanged(s);
        return OpResult.OK;
    }

    /** NEXT (manual; ignores {@code LoopMode.ONE}). */
    public OpResult next(Actor a, Screen s) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_QUEUE);
        if (denied != null) {
            return denied;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            if (s.queueUnsafe().isEmpty()) {
                return OpResult.fail(ReasonKeys.QUEUE_EMPTY);
            }
            advanceLocked(s, now, false);
        }
        queueChanged(s, true);
        return OpResult.OK;
    }

    /**
     * PREV (PROTOCOL.md §11.3): there is no history, so it restarts the current item at 0 in
     * SHARED/BROADCAST. In LOCAL the mod client restarts locally and the server has nothing to change;
     * a live item has no position to restart.
     */
    public OpResult prev(Actor a, Screen s) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_QUEUE);
        if (denied != null) {
            return denied;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            if (s.queueUnsafe().isEmpty()) {
                return OpResult.fail(ReasonKeys.QUEUE_EMPTY);
            }
            QueueItem item = s.currentQueueItem();
            if (item == null) {
                return OpResult.fail(ReasonKeys.NOTHING_PLAYING);
            }
            if (s.mode() == PlaybackMode.LOCAL || item.isLive()) {
                return OpResult.OK;
            }
            PlayState state = s.state() == PlayState.PAUSED ? PlayState.PAUSED : PlayState.PLAYING;
            s.reanchor(now, state, 0, s.speed());
            s.markItemStarted(now);
        }
        playbackChanged(s);
        return OpResult.OK;
    }

    /** JUMP_TO an index; the item that was playing leaves the queue (PROTOCOL.md §11.3). */
    public OpResult jump(Actor a, Screen s, int index) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_QUEUE);
        if (denied != null) {
            return denied;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            List<QueueItem> q = s.queueUnsafe();
            if (index < 0 || index >= q.size()) {
                return OpResult.fail(ReasonKeys.INVALID_INDEX);
            }
            // PROTOCOL.md §11.3: only the item that was playing leaves (or goes to the end with ALL).
            UUID target = q.get(index).itemId();
            if (s.currentQueueItem() != null && !target.equals(s.currentItem())) {
                retireCurrentLocked(s);
            }
            s.setItem(now, s.indexOf(target), PlayState.PLAYING);
        }
        queueChanged(s, true);
        return OpResult.OK;
    }

    /**
     * SET_MODE (PROTOCOL.md §10.3, §11.2). Switching to BROADCAST needs {@code minetv.mode.broadcast};
     * since nobody can control a BROADCAST timeline, a paused timeline resumes and the speed is reset to
     * 1.0. Leaving LOCAL continues the current item in PLAYING at the switching client's local
     * position, or at 0 when none was sent; entering LOCAL anchors at the current timeline position.
     *
     * @param positionMs local position of the sender when leaving LOCAL, {@code -1} = none
     */
    public OpResult setMode(Actor a, Screen s, PlaybackMode mode, long positionMs) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        if (mode == PlaybackMode.BROADCAST && !permissions.has(a, Nodes.MODE_BROADCAST)
                && !permissions.isAdmin(a)) {
            return OpResult.fail(ReasonKeys.NO_PERMISSION);
        }
        long now = clock.getAsLong();
        synchronized (s) {
            if (s.mode() == mode) {
                return OpResult.OK;
            }
            boolean leavingLocal = s.mode() == PlaybackMode.LOCAL;
            float speed = mode == PlaybackMode.BROADCAST ? 1f : s.speed();
            s.mode(mode);
            s.endedViewersUnsafe().clear();
            if (leavingLocal && s.currentItem() != null) {
                QueueItem item = s.currentQueueItem();
                long start = 0;
                if (positionMs >= 0 && item != null && !item.isLive()) {
                    start = item.durationMs() > 0 ? Math.min(positionMs, item.durationMs()) : positionMs;
                }
                s.reanchor(now, PlayState.PLAYING, start, speed);
                s.markItemStarted(now);
            } else {
                long pos = s.positionAt(now);
                PlayState state = s.state();
                if (mode == PlaybackMode.BROADCAST && state == PlayState.PAUSED) {
                    state = PlayState.PLAYING;
                }
                s.reanchor(now, state, pos, speed);
            }
        }
        persistence.changed(s, ScreenPersistence.META | ScreenPersistence.PLAYBACK);
        broadcaster.full(s);
        // PROTOCOL.md §10.3 names a Playback packet for mode switches; it carries the same revision.
        broadcaster.playback(s);
        broadcaster.permissions(s);
        return OpResult.OK;
    }

    // ================================================================== queue

    /**
     * ADD (or REPLACE_ALL). Invalid or forbidden items are skipped; items beyond
     * {@code playlistImportLimit} are rejected.
     *
     * @param a           actor
     * @param s           screen
     * @param insertIndex index, {@code -1} = end
     * @param items       items
     * @param replaceAll  clear first and start index 0
     * @return success if at least one item was added (or nothing was requested); the reason holds
     *         the first rejection, if any
     */
    public OpResult add(Actor a, Screen s, int insertIndex, List<NewItem> items, boolean replaceAll) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_QUEUE);
        if (denied != null) {
            return denied;
        }
        if (insertIndex < -1) {
            return OpResult.fail(ReasonKeys.INVALID_INDEX);
        }
        String firstReason = "";
        List<QueueItem> accepted = new ArrayList<>();
        for (NewItem in : items) {
            String url = in.url().trim();
            if (!UrlValidator.isValid(url)) {
                firstReason = firstReason.isEmpty() ? ReasonKeys.INVALID_URL : firstReason;
                continue;
            }
            SourceType detected = SourceDetector.detect(url);
            SourceType claimed = in.sourceType();
            if (!permissions.canUseSource(a, detected)
                    || (claimed != SourceType.UNKNOWN && !permissions.canUseSource(a, claimed))) {
                firstReason = firstReason.isEmpty() ? ReasonKeys.SOURCE_NOT_ALLOWED : firstReason;
                continue;
            }
            SourceType type = claimed != SourceType.UNKNOWN ? claimed : detected;
            long duration = in.durationMs() >= Protocol.DURATION_LIVE ? in.durationMs() : Protocol.DURATION_UNKNOWN;
            String title = in.title().length() > Protocol.MAX_TITLE ? in.title().substring(0, Protocol.MAX_TITLE)
                    : in.title();
            accepted.add(new QueueItem(UUID.randomUUID(), url, type, title, duration, a.uuid()));
        }
        int limit = config.get().playlistImportLimit();
        long now = clock.getAsLong();
        boolean playbackTouched;
        synchronized (s) {
            List<QueueItem> q = s.queueUnsafe();
            if (accepted.isEmpty() && !items.isEmpty()) {
                return OpResult.fail(firstReason);
            }
            if (replaceAll) {
                q.clear();
            }
            int room = Math.max(0, limit - q.size());
            if (accepted.size() > room) {
                accepted = accepted.subList(0, room);
                firstReason = ReasonKeys.QUEUE_FULL;
            }
            if (accepted.isEmpty() && !items.isEmpty()) {
                return OpResult.fail(firstReason);
            }
            int at = insertIndex < 0 || insertIndex > q.size() ? q.size() : insertIndex;
            q.addAll(at, accepted);
            s.bumpQueueRevision();
            if (replaceAll) {
                // PROTOCOL.md §5: REPLACE_ALL always starts index 0, even with shuffle on.
                s.setItem(now, q.isEmpty() ? -1 : 0, q.isEmpty() ? PlayState.IDLE : PlayState.PLAYING);
                playbackTouched = true;
            } else if (s.currentItem() == null && s.autoplay() && !accepted.isEmpty()) {
                s.setItem(now, at, PlayState.PLAYING);
                playbackTouched = true;
            } else if (s.queueIndex() >= at && s.currentItem() != null) {
                s.queueIndex(s.queueIndex() + accepted.size());
                s.bumpRevision();
                playbackTouched = true;
            } else {
                playbackTouched = false;
            }
        }
        queueChanged(s, playbackTouched);
        return new OpResult(true, firstReason);
    }

    /** REMOVE an item; removing the current item moves on to the item that takes its place. */
    public OpResult remove(Actor a, Screen s, UUID itemId) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_QUEUE);
        if (denied != null) {
            return denied;
        }
        long now = clock.getAsLong();
        boolean playbackTouched = false;
        synchronized (s) {
            int idx = s.indexOf(itemId);
            if (idx < 0) {
                return OpResult.fail(ReasonKeys.UNKNOWN_ITEM);
            }
            List<QueueItem> q = s.queueUnsafe();
            q.remove(idx);
            s.bumpQueueRevision();
            int cur = s.queueIndex();
            if (idx < cur) {
                s.queueIndex(cur - 1);
                s.bumpRevision();
                playbackTouched = true;
            } else if (idx == cur) {
                playbackTouched = true;
                if (q.isEmpty()) {
                    s.setItem(now, -1, PlayState.IDLE);
                } else if (idx < q.size()) {
                    s.setItem(now, idx, PlayState.PLAYING);
                } else if (s.loop() != LoopMode.NONE) {
                    s.setItem(now, 0, PlayState.PLAYING);
                } else {
                    s.setItem(now, -1, PlayState.IDLE);
                }
            }
        }
        queueChanged(s, playbackTouched);
        return OpResult.OK;
    }

    /**
     * PROTOCOL.md §11.5: whether a MOVE switches the playing item, and which index (in the queue after the
     * move) then plays. Only two moves do: an item from after the playing one moved to or above its position
     * (the moved item plays, at {@code to}), and the playing item moved down (the item that now occupies its
     * previous index plays, at {@code from}). Moving an item from before the playing one, in either direction
     * and even past it, or moving the playing item up switches nothing.
     *
     * @param from         the moved item's index before the move
     * @param to           its index after the move
     * @param currentIndex the playing item's index before the move, -1 when nothing is current
     * @return the index to switch to, or -1
     */
    public static int switchIndexAfterMove(int from, int to, int currentIndex) {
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

    /** MOVE an item to a new index; an index outside the queue is rejected as invalid. */
    public OpResult move(Actor a, Screen s, UUID itemId, int newIndex) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_QUEUE);
        if (denied != null) {
            return denied;
        }
        boolean playbackTouched;
        synchronized (s) {
            int idx = s.indexOf(itemId);
            if (idx < 0) {
                return OpResult.fail(ReasonKeys.UNKNOWN_ITEM);
            }
            List<QueueItem> q = s.queueUnsafe();
            if (newIndex < 0 || newIndex >= q.size()) {
                return OpResult.fail(ReasonKeys.INVALID_INDEX);
            }
            if (idx == newIndex) {
                return OpResult.OK;
            }
            UUID current = s.currentItem();
            int switchTo = switchIndexAfterMove(idx, newIndex, current == null ? -1 : s.indexOf(current));
            q.add(newIndex, q.remove(idx));
            s.bumpQueueRevision();
            if (switchTo >= 0) {
                // PROTOCOL.md §11.5: the item now in the playing item's place starts from 0; the item that was
                // playing stays in the queue (the one exception to §11.3).
                s.setItem(clock.getAsLong(), switchTo, PlayState.PLAYING);
                s.bumpRevision();
                playbackTouched = true;
            } else {
                int newCur = current == null ? -1 : s.indexOf(current);
                playbackTouched = newCur != s.queueIndex();
                if (playbackTouched) {
                    s.queueIndex(newCur);
                    s.bumpRevision();
                }
            }
        }
        queueChanged(s, playbackTouched);
        return OpResult.OK;
    }

    /** CLEAR the queue and stop. */
    public OpResult clear(Actor a, Screen s) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_QUEUE);
        if (denied != null) {
            return denied;
        }
        long now = clock.getAsLong();
        synchronized (s) {
            s.queueUnsafe().clear();
            s.bumpQueueRevision();
            s.setItem(now, -1, PlayState.IDLE);
        }
        queueChanged(s, true);
        return OpResult.OK;
    }

    // ================================================================== reports

    private boolean ownerWatching(Screen s) {
        PlayerSession owner = sessions.get(s.owner());
        return owner != null && owner.isModded() && owner.tracked().contains(s.id());
    }

    private List<UUID> viewers(Screen s) {
        return sessions.trackers(s.id()).stream().map(PlayerSession::uuid).toList();
    }

    /** Evaluates LOCAL-mode autoplay (caller holds the lock). @return whether the item switched */
    private boolean evaluateLocalEndLocked(Screen s, long now, UUID reporter) {
        if (s.endedViewersUnsafe().isEmpty() || s.currentItem() == null) {
            return false;
        }
        boolean trigger;
        if (reporter != null && reporter.equals(s.owner())) {
            trigger = true;
        } else if (s.endedViewersUnsafe().contains(s.owner())) {
            trigger = true;
        } else if (ownerWatching(s)) {
            trigger = false;
        } else {
            LocalAutoplayFallback fallback = config.get().localAutoplayFallback();
            trigger = switch (fallback) {
                case NEVER -> false;
                case FIRST_VIEWER_ENDED -> true;
                case ALL_VIEWERS_ENDED -> {
                    List<UUID> viewers = viewers(s);
                    yield !viewers.isEmpty() && s.endedViewersUnsafe().containsAll(viewers);
                }
            };
        }
        if (!trigger) {
            return false;
        }
        if (!s.autoplay() && s.loop() != LoopMode.ONE) {
            return false;
        }
        onItemEndedLocked(s, now);
        return true;
    }

    /**
     * Handles {@code Report ENDED}.
     *
     * @param viewer reporting player (must track the screen)
     * @param s      screen
     * @param itemId item the client finished
     */
    public void reportEnded(UUID viewer, Screen s, UUID itemId) {
        long now = clock.getAsLong();
        boolean changed = false;
        boolean queueToo;
        synchronized (s) {
            long rev = s.queueRevision();
            if (!itemId.equals(s.currentItem())) {
                return;
            }
            if (s.mode() == PlaybackMode.LOCAL) {
                s.endedViewersUnsafe().add(viewer);
                changed = evaluateLocalEndLocked(s, now, viewer);
            } else {
                if (s.state() != PlayState.PLAYING) {
                    return;
                }
                QueueItem item = s.currentQueueItem();
                if (item == null) {
                    return;
                }
                boolean plausible;
                if (item.durationMs() > 0 && !item.isLive()) {
                    plausible = s.positionAt(now) >= item.durationMs() - ENDED_TOLERANCE_MS;
                } else {
                    plausible = now - s.itemStartedAt() >= 1000;
                }
                if (plausible) {
                    onItemEndedLocked(s, now);
                    changed = true;
                }
            }
            queueToo = rev != s.queueRevision();
        }
        if (queueToo) {
            queueChanged(s, true);
        } else if (changed) {
            playbackChanged(s);
        }
    }

    /**
     * Handles {@code Report ERROR}: if the owner (or the majority of viewers) reports it, the screen
     * enters {@code ERROR} and skips to the next item after 3 s.
     */
    public void reportError(UUID viewer, String viewerName, Screen s, UUID itemId, String message) {
        long now = clock.getAsLong();
        boolean changed = false;
        QueueItem failed = null;
        boolean skipping = false;
        boolean announceSkip = false;
        List<UUID> notify = List.of();
        synchronized (s) {
            if (!itemId.equals(s.currentItem()) || s.pendingSkipAt() != 0 || s.state() == PlayState.ERROR) {
                return;
            }
            s.errorViewersUnsafe().put(viewer, message);
            List<UUID> viewers = viewers(s);
            boolean owner = viewer.equals(s.owner());
            boolean majority = s.errorViewersUnsafe().size() * 2 > Math.max(1, viewers.size());
            if (owner || majority) {
                QueueItem item = s.currentQueueItem();
                logger.warning("Screen " + s.name() + " (" + s.id() + "): playback error on "
                        + (item == null ? itemId : item.url()) + " reported by " + viewerName + ": " + message
                        + (skipLandsOnSameItemLocked(s) ? " - stopping (nothing else to play)" : " - skipping in 3 s"));
                s.reanchor(now, PlayState.ERROR, s.positionAt(now), s.speed());
                skipping = !skipLandsOnSameItemLocked(s);
                if (skipping) {
                    s.pendingSkip(now + ERROR_SKIP_DELAY_MS, itemId);
                }
                failed = item;
                notify = viewers;
                // Skipping the only item just ends the queue: for the viewers the screen stopped.
                announceSkip = skipping && s.queueUnsafe().size() > 1;
                changed = true;
            }
        }
        if (changed) {
            playbackChanged(s);
        }
        if (failed != null) {
            errorListener.failed(s, failed, message, notify, announceSkip);
        }
    }

    /**
     * Handles {@code Report METADATA}: fills unknown title / duration / type of an item and
     * rebroadcasts the queue.
     */
    public void reportMetadata(Screen s, UUID itemId, String title, long durationMs, SourceType type) {
        if (durationMs < Protocol.DURATION_LIVE) {
            return;
        }
        synchronized (s) {
            int idx = s.indexOf(itemId);
            if (idx < 0) {
                return;
            }
            QueueItem item = s.queueUnsafe().get(idx);
            String newTitle = item.title().isEmpty() ? title : item.title();
            long newDuration = item.durationMs() == Protocol.DURATION_UNKNOWN ? durationMs : item.durationMs();
            SourceType newType = item.sourceType() == SourceType.UNKNOWN ? type : item.sourceType();
            QueueItem updated = item.withMetadata(newTitle, newDuration, newType);
            if (updated.equals(item)) {
                return;
            }
            s.queueUnsafe().set(idx, updated);
            s.bumpQueueRevision();
        }
        queueChanged(s, false);
    }

    // ================================================================== ticking

    /**
     * Advances every screen whose item ended on the server timeline, performs scheduled error skips
     * and re-evaluates LOCAL fallbacks. Called every 250 ms by {@link AutoplayService}.
     *
     * @param screens all screens
     */
    public void tick(Iterable<Screen> screens) {
        long now = clock.getAsLong();
        for (Screen s : screens) {
            boolean changed = false;
            boolean queueToo = false;
            synchronized (s) {
                long skipAt = s.pendingSkipAt();
                if (skipAt != 0) {
                    if (now >= skipAt) {
                        UUID failed = s.pendingSkipItem();
                        s.pendingSkip(0, null);
                        // The settings may have changed during the delay: re-check before skipping.
                        if (failed.equals(s.currentItem()) && !skipLandsOnSameItemLocked(s)) {
                            advanceLocked(s, now, false);
                            changed = true;
                            queueToo = true;
                        }
                    }
                } else if (s.mode() == PlaybackMode.LOCAL) {
                    long rev = s.queueRevision();
                    changed = evaluateLocalEndLocked(s, now, null);
                    queueToo = rev != s.queueRevision();
                } else if (s.state() == PlayState.PLAYING) {
                    QueueItem item = s.currentQueueItem();
                    if (item != null && item.durationMs() > 0 && s.positionAt(now) >= item.durationMs()) {
                        long rev = s.queueRevision();
                        onItemEndedLocked(s, now);
                        changed = true;
                        queueToo = rev != s.queueRevision();
                    }
                }
            }
            if (queueToo) {
                queueChanged(s, true);
            } else if (changed) {
                playbackChanged(s);
            }
        }
    }

    /**
     * Restores the timeline after a restart (PROTOCOL.md §11.4): SHARED screens with a non-live item
     * come back PAUSED at the saved position, BROADCAST screens and live items come back PLAYING
     * (live at the edge), LOCAL screens keep their item and clients start it at 0.
     *
     * @param s       restored screen
     * @param savedAt server time the anchor was last written
     */
    public void resumeAfterRestart(Screen s, long savedAt) {
        long now = clock.getAsLong();
        synchronized (s) {
            QueueItem item = s.currentQueueItem();
            if (item == null || !item.itemId().equals(s.currentItem())) {
                s.setItem(now, -1, PlayState.IDLE);
                return;
            }
            if (s.mode() == PlaybackMode.LOCAL || item.isLive()) {
                s.reanchor(now, PlayState.PLAYING, 0, s.speed());
                return;
            }
            // positionAt(savedAt) is the position at the last save; PAUSED / ERROR anchors are frozen.
            long base = s.positionAt(savedAt);
            long pos = item.durationMs() > 0 ? Math.min(base, item.durationMs()) : base;
            PlayState state = s.mode() == PlaybackMode.BROADCAST ? PlayState.PLAYING : PlayState.PAUSED;
            s.reanchor(now, state, pos, s.speed());
        }
    }
}
