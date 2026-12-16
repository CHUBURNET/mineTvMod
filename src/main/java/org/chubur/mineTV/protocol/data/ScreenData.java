package org.chubur.mineTV.protocol.data;

import java.util.UUID;
import org.chubur.mineTV.protocol.PacketBuffer;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlaybackMode;

/**
 * Full description of a screen for one receiving player (PROTOCOL.md §4).
 *
 * @param screenId    screen id
 * @param name        display name
 * @param owner       owner UUID
 * @param ownerName   last known owner name
 * @param dimension   dimension key, e.g. {@code minecraft:overworld}
 * @param minX        inclusive min x
 * @param minY        inclusive min y
 * @param minZ        inclusive min z
 * @param maxX        inclusive max x
 * @param maxY        inclusive max y
 * @param maxZ        inclusive max z
 * @param facing      side the picture is shown on
 * @param locked      lock flag
 * @param mode        playback mode
 * @param loop        loop mode
 * @param shuffle     shuffle flag
 * @param autoplay    autoplay flag
 * @param audioMode   audio mode
 * @param radius      audio radius in blocks
 * @param fit         fit mode
 * @param rotation    v2: quarter turns clockwise seen from the facing side, 0..3 (§11.1)
 * @param permissions permission bitmask of the receiving player
 * @param playback    timeline anchor
 */
public record ScreenData(UUID screenId, String name, UUID owner, String ownerName, String dimension,
                         int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                         Facing facing, boolean locked, PlaybackMode mode, LoopMode loop,
                         boolean shuffle, boolean autoplay, AudioMode audioMode, float radius,
                         FitMode fit, int rotation, int permissions, PlaybackState playback) {

    /** Encodes this screen. */
    public void write(PacketBuffer buf) {
        buf.writeUuid(screenId)
                .writeString(name, Protocol.MAX_NAME)
                .writeUuid(owner)
                .writeString(ownerName, Protocol.MAX_PLAYER_NAME)
                .writeString(dimension, Protocol.MAX_DIMENSION)
                .writeInt(minX).writeInt(minY).writeInt(minZ)
                .writeInt(maxX).writeInt(maxY).writeInt(maxZ)
                .writeEnum(facing)
                .writeBool(locked)
                .writeEnum(mode)
                .writeEnum(loop)
                .writeBool(shuffle)
                .writeBool(autoplay)
                .writeEnum(audioMode)
                .writeFloat(radius)
                .writeEnum(fit)
                .writeByte(rotation)
                .writeInt(permissions);
        playback.write(buf);
    }

    /** Decodes a screen. */
    public static ScreenData read(PacketBuffer buf) {
        return new ScreenData(buf.readUuid(), buf.readString(Protocol.MAX_NAME), buf.readUuid(),
                buf.readString(Protocol.MAX_PLAYER_NAME), buf.readString(Protocol.MAX_DIMENSION),
                buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(),
                buf.readEnum(Facing.class), buf.readBool(), buf.readEnum(PlaybackMode.class),
                buf.readEnum(LoopMode.class), buf.readBool(), buf.readBool(), buf.readEnum(AudioMode.class),
                buf.readFloat(), buf.readEnum(FitMode.class), buf.readByte(), buf.readInt(), PlaybackState.read(buf));
    }
}
