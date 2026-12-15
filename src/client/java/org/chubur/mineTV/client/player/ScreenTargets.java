package org.chubur.mineTV.client.player;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.client.state.ClientScreen;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.render.ScreenGeometry;

/** Derives what each server screen should play from the session state (M4: direct media only). */
public final class ScreenTargets {

    /** Screens farther than this from the camera do not play (M7 replaces this with the real limits). */
    private static final double MAX_DISTANCE = 96;

    private ScreenTargets() {
    }

    /**
     * @param session    current session
     * @param serverNowMs server time now (one value for the whole tick)
     * @param dimension  id of the dimension the player is in
     * @param camera     camera position
     * @param gamePaused singleplayer pause menu open
     * @return targets; empty until the clock is synchronised
     */
    public static List<PlaybackTarget> fromSession(ClientSession session, double serverNowMs, String dimension,
                                                   Vec3 camera, boolean gamePaused) {
        List<PlaybackTarget> out = new ArrayList<>();
        if (!session.isActive() || !session.clock().isSynced()) {
            return out;
        }
        for (ClientScreen screen : session.screens().all()) {
            ScreenData d = screen.data();
            PlaybackState pb = d.playback();
            if (!dimension.equals(d.dimension()) || pb.itemId() == null
                    || pb.state() != PlayState.PLAYING && pb.state() != PlayState.PAUSED
                    && pb.state() != PlayState.ERROR) {
                continue;
            }
            QueueItem item = null;
            for (QueueItem q : screen.queue()) {
                if (q.itemId().equals(pb.itemId())) {
                    item = q;
                    break;
                }
            }
            if (item == null || item.isLive()
                    || item.sourceType() != SourceType.DIRECT && item.sourceType() != SourceType.UNKNOWN) {
                continue; // HLS / YouTube / Twitch arrive with the resolvers (M5)
            }
            ScreenGeometry g = ScreenGeometry.of(d);
            if (g.distanceSq(camera.x, camera.y, camera.z) > MAX_DISTANCE * MAX_DISTANCE) {
                continue;
            }
            out.add(new PlaybackTarget(d.screenId(), d.name(), g, d.fit(), d.mode(), pb.state(), item.itemId(),
                    item.url(), item.title(), item.durationMs(), item.sourceType(), pb.revision(),
                    pb.anchorPositionMs() * 1000, pb.positionUsAt(serverNowMs), pb.speed(), gamePaused, d.audioMode(),
                    d.radius(), false));
        }
        return out;
    }
}
