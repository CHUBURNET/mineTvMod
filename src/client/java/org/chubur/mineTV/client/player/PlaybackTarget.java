package org.chubur.mineTV.client.player;

import java.util.UUID;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.render.ActivityPlanner;
import org.chubur.mineTV.render.ScreenGeometry;

/**
 * What one screen should be doing right now, derived from the session each client tick.
 *
 * @param screenId    screen id (or a fixed id for the auto-test screen)
 * @param name        screen name, for logs and the debug overlay
 * @param geometry    picture rectangle
 * @param fit         fit mode
 * @param mode        playback mode
 * @param state       server play state ({@code ERROR} targets only show an overlay)
 * @param itemId      queue item id; a change reopens the player
 * @param url         media URL
 * @param title       item title from the queue ("" if unknown)
 * @param durationMs  item duration from the queue, {@code -1} unknown, {@code -2} live
 * @param sourceType  item source type
 * @param revision    playback revision
 * @param anchorUs    {@code anchorPositionMs} in µs (LOCAL start position, PAUSED hold position)
 * @param timelineUs  server timeline position at the moment the target was built, in µs
 * @param speed       timeline speed
 * @param gamePaused  singleplayer pause menu open
 * @param audioMode   audio mode
 * @param radius      audio radius
 * @param clientOnly  not a server screen (auto-test): nothing is reported to the server
 * @param activity    what the screen decodes this tick (MOD_PROMPT §6), set by {@link ScreenActivity}
 */
public record PlaybackTarget(UUID screenId, String name, ScreenGeometry geometry, FitMode fit, PlaybackMode mode,
                             PlayState state, UUID itemId, String url, String title, long durationMs,
                             SourceType sourceType, long revision, long anchorUs, long timelineUs, float speed,
                             boolean gamePaused, AudioMode audioMode, float radius, boolean clientOnly,
                             ActivityPlanner.Decision activity) {

    /** Before {@link ScreenActivity} ran: decode everything. */
    public static final ActivityPlanner.Decision UNPLANNED =
            new ActivityPlanner.Decision(ActivityPlanner.Activity.VIDEO, ActivityPlanner.Reason.NONE);

    /** @return this target with {@code decision} */
    public PlaybackTarget withActivity(ActivityPlanner.Decision decision) {
        return new PlaybackTarget(screenId, name, geometry, fit, mode, state, itemId, url, title, durationMs, sourceType,
                revision, anchorUs, timelineUs, speed, gamePaused, audioMode, radius, clientOnly, decision);
    }

    /** @return whether video is decoded and drawn */
    public boolean videoActive() {
        return activity.activity() == ActivityPlanner.Activity.VIDEO;
    }

    /** @return whether the timeline is paused (server PAUSED) */
    public boolean timelinePaused() {
        return state == PlayState.PAUSED;
    }

    /** @return whether the item is a live stream (no seek, pause or speed) */
    public boolean live() {
        return durationMs == -2 || sourceType == SourceType.TWITCH_LIVE;
    }
}
