package org.chubur.mineTV.client.state;

import java.util.List;
import org.chubur.mineTV.protocol.QueueAssembler;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.data.ScreenData;

/** Client view of one server screen. Mutated on the client thread only. */
public final class ClientScreen {
    private ScreenData data;
    private final QueueAssembler queue = new QueueAssembler();

    ClientScreen(ScreenData data) {
        this.data = data;
    }

    public ScreenData data() {
        return data;
    }

    public PlaybackState playback() {
        return data.playback();
    }

    public List<QueueItem> queue() {
        return queue.queue();
    }

    QueueAssembler queueAssembler() {
        return queue;
    }

    void setData(ScreenData newData) {
        // Never go back in playback revision, even if a full update carries an older state.
        if (newData.playback().revision() < data.playback().revision()) {
            newData = withPlayback(newData, data.playback());
        }
        this.data = newData;
    }

    /** Applies a playback update unless it is older than what we have (§4). */
    boolean applyPlayback(PlaybackState state) {
        if (state.revision() < data.playback().revision()) {
            return false;
        }
        data = withPlayback(data, state);
        return true;
    }

    private static ScreenData withPlayback(ScreenData d, PlaybackState p) {
        return new ScreenData(d.screenId(), d.name(), d.owner(), d.ownerName(), d.dimension(), d.minX(), d.minY(),
                d.minZ(), d.maxX(), d.maxY(), d.maxZ(), d.facing(), d.locked(), d.mode(), d.loop(), d.shuffle(),
                d.autoplay(), d.audioMode(), d.radius(), d.fit(), d.rotation(), d.permissions(), p);
    }

    void setPermissions(int permissions) {
        ScreenData d = data;
        data = new ScreenData(d.screenId(), d.name(), d.owner(), d.ownerName(), d.dimension(), d.minX(), d.minY(),
                d.minZ(), d.maxX(), d.maxY(), d.maxZ(), d.facing(), d.locked(), d.mode(), d.loop(), d.shuffle(),
                d.autoplay(), d.audioMode(), d.radius(), d.fit(), d.rotation(), permissions, d.playback());
    }
}
