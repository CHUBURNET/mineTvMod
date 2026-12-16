package org.chubur.mineTV.client.player;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.client.config.MineTvSettings;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.client.state.ClientScreen;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.render.ScreenGeometry;

/** Derives what each server screen should play from the session state. */
public final class ScreenTargets {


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
            if (item == null) {
                continue;
            }
            ScreenGeometry g = ScreenGeometry.of(d);
            // video range or audio range, whichever is larger; ScreenActivity decides what is decoded
            double max = Math.max(MineTvSettings.config().maxRenderDistance, d.radius());
            if (g.distanceSq(camera.x, camera.y, camera.z) > max * max) {
                continue;
            }
            out.add(new PlaybackTarget(d.screenId(), d.name(), g, d.fit(), d.mode(), pb.state(), item.itemId(),
                    item.url(), item.title(), item.durationMs(), item.sourceType(), pb.revision(),
                    pb.anchorPositionMs() * 1000, pb.positionUsAt(serverNowMs), pb.speed(), gamePaused, d.audioMode(),
                    d.radius(), false, PlaybackTarget.UNPLANNED));
        }
        return out;
    }
}
