package org.chubur.mineTV.server.screen;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlaybackMode;

/**
 * Immutable copy of every persisted field of a {@link Screen}.
 *
 * @param id            id
 * @param name          name
 * @param owner         owner
 * @param ownerName     owner name
 * @param world         dimension key
 * @param bounds        box
 * @param facing        facing
 * @param locked        locked
 * @param trusted       trusted players
 * @param mode          mode
 * @param loop          loop
 * @param shuffle       shuffle
 * @param autoplay      autoplay
 * @param audioMode     audio mode
 * @param radius        radius
 * @param fit           fit
 * @param rotation      picture rotation, clockwise quarter turns 0..3
 * @param queue         queue
 * @param queueRevision queue revision
 * @param playback      timeline anchor
 */
public record ScreenSnapshot(UUID id, String name, UUID owner, String ownerName, String world, Cuboid bounds,
                             Facing facing, boolean locked, Set<UUID> trusted, PlaybackMode mode, LoopMode loop,
                             boolean shuffle, boolean autoplay, AudioMode audioMode, float radius, FitMode fit,
                             int rotation,
                             List<QueueItem> queue, long queueRevision, PlaybackState playback) {
}
