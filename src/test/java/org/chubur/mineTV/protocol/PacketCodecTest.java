package org.chubur.mineTV.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.chubur.mineTV.protocol.data.BlockPos;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.ClientSettingKey;
import org.chubur.mineTV.protocol.type.ControlAction;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class PacketCodecTest {

    private static final UUID A = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
    private static final UUID B = UUID.fromString("fedcba98-7654-3210-fedc-ba9876543210");
    private static final HexFormat HEX = HexFormat.of();

    // ------------------------------------------------------------ PROTOCOL.md §2 examples

    @Test
    void varInt300IsAC02() {
        assertArrayEquals(HEX.parseHex("ac02"), new PacketBuffer().writeVarInt(300).toByteArray());
        assertEquals(300, PacketBuffer.wrap(HEX.parseHex("ac02")).readVarInt());
    }

    @Test
    void stringHiIs026869() {
        assertArrayEquals(HEX.parseHex("026869"), new PacketBuffer().writeString("hi", 10).toByteArray());
        assertEquals("hi", PacketBuffer.wrap(HEX.parseHex("026869")).readString(10));
    }

    // ------------------------------------------------------------ primitives

    @Test
    void varIntEdgeCases() {
        assertArrayEquals(HEX.parseHex("00"), new PacketBuffer().writeVarInt(0).toByteArray());
        assertArrayEquals(HEX.parseHex("7f"), new PacketBuffer().writeVarInt(127).toByteArray());
        assertArrayEquals(HEX.parseHex("8001"), new PacketBuffer().writeVarInt(128).toByteArray());
        assertArrayEquals(HEX.parseHex("ffffffff0f"), new PacketBuffer().writeVarInt(-1).toByteArray());
        for (int v : new int[] {0, 1, 127, 128, 255, 25565, 2097151, Integer.MAX_VALUE, Integer.MIN_VALUE, -1}) {
            assertEquals(v, PacketBuffer.wrap(new PacketBuffer().writeVarInt(v).toByteArray()).readVarInt());
        }
        assertThrows(ProtocolException.class, () -> PacketBuffer.wrap(HEX.parseHex("ffffffffff01")).readVarInt());
    }

    @Test
    void varLongRoundTrip() {
        for (long v : new long[] {0, 1, 300, Long.MAX_VALUE, Long.MIN_VALUE, -1, 1L << 40}) {
            assertEquals(v, PacketBuffer.wrap(new PacketBuffer().writeVarLong(v).toByteArray()).readVarLong());
        }
        assertArrayEquals(HEX.parseHex("ac02"), new PacketBuffer().writeVarLong(300).toByteArray());
    }

    @Test
    void bigEndianFixedWidth() {
        assertArrayEquals(HEX.parseHex("01020304"), new PacketBuffer().writeInt(0x01020304).toByteArray());
        assertArrayEquals(HEX.parseHex("0102030405060708"),
                new PacketBuffer().writeLong(0x0102030405060708L).toByteArray());
        assertArrayEquals(HEX.parseHex("3f800000"), new PacketBuffer().writeFloat(1.0f).toByteArray());
        assertArrayEquals(HEX.parseHex("0123456789abcdef0123456789abcdef"),
                new PacketBuffer().writeUuid(A).toByteArray());
    }

    @Test
    void optionalAndList() {
        assertArrayEquals(HEX.parseHex("00"),
                new PacketBuffer().writeOptional(null, PacketBuffer::writeUuid).toByteArray());
        assertArrayEquals(HEX.parseHex("020102"),
                new PacketBuffer().writeList(List.of(1, 2), PacketBuffer::writeByte).toByteArray());
    }

    @Test
    void stringLimitsAreEnforced() {
        assertThrows(ProtocolException.class, () -> new PacketBuffer().writeString("abc", 2));
        // 3 chars but byte length 9 > max*4 when max = 2 -> rejected by the byte check on read
        byte[] tooManyBytes = new PacketBuffer().writeVarInt(9).writeBytes(new byte[9]).toByteArray();
        assertThrows(ProtocolException.class, () -> PacketBuffer.wrap(tooManyBytes).readString(2));
        // 3 one-byte chars with max 2: byte length passes (3 <= 8) but char length fails
        byte[] tooManyChars = new PacketBuffer().writeString("abc", 3).toByteArray();
        assertThrows(ProtocolException.class, () -> PacketBuffer.wrap(tooManyChars).readString(2));
        // multi-byte UTF-8 within limits
        assertEquals("привет", PacketBuffer.wrap(new PacketBuffer().writeString("привет", 6).toByteArray())
                .readString(6));
    }

    @Test
    void malformedInputIsRejected() {
        assertThrows(ProtocolException.class, () -> PacketBuffer.wrap(HEX.parseHex("02")).readBool());
        assertThrows(ProtocolException.class, () -> PacketBuffer.wrap(HEX.parseHex("0001")).readInt());
        assertThrows(ProtocolException.class,
                () -> PacketBuffer.wrap(HEX.parseHex("07")).readEnum(PlaybackMode.class));
        assertThrows(ProtocolException.class, () -> PacketBuffer.wrap(HEX.parseHex("05")).readList(PacketBuffer::readByte));
    }

    // ------------------------------------------------------------ enum ordinals (PROTOCOL.md §3)

    @Test
    void enumOrdersMatchProtocol() {
        assertEquals(List.of("LOCAL", "SHARED", "BROADCAST"), names(PlaybackMode.values()));
        assertEquals(List.of("IDLE", "PLAYING", "PAUSED", "WAITING_NEXT", "ERROR"), names(PlayState.values()));
        assertEquals(List.of("NONE", "ONE", "ALL"), names(LoopMode.values()));
        assertEquals(List.of("NORMAL", "SPATIAL"), names(AudioMode.values()));
        assertEquals(List.of("LETTERBOX", "STRETCH", "CROP"), names(FitMode.values()));
        assertEquals(List.of("UNKNOWN", "YOUTUBE", "TWITCH_LIVE", "TWITCH_VOD", "TWITCH_CLIP", "HLS", "DIRECT"),
                names(SourceType.values()));
        assertEquals(List.of("DOWN", "UP", "NORTH", "SOUTH", "WEST", "EAST"), names(Facing.values()));
        assertEquals(List.of("PLAY", "PAUSE", "SEEK", "NEXT", "PREV", "JUMP_TO", "SET_SPEED", "SET_MODE", "SET_LOOP",
                "SET_SHUFFLE", "SET_AUDIO_MODE", "SET_RADIUS", "SET_LOCKED", "FLIP", "SET_NAME", "SET_FIT",
                "SET_AUTOPLAY", "SET_ROTATION"), names(ControlAction.values()));
        assertEquals(List.of("ADD", "REMOVE", "MOVE", "CLEAR", "REPLACE_ALL"),
                names(org.chubur.mineTV.protocol.type.QueueOp.values()));
        assertEquals(List.of("ENDED", "ERROR", "METADATA"),
                names(org.chubur.mineTV.protocol.type.ReportEvent.values()));
        assertEquals(List.of("VOLUME", "QUALITY", "SUBTITLES", "AUDIO_TRACK", "LOCAL_PLAY", "LOCAL_PAUSE",
                "LOCAL_SEEK", "LOCAL_SPEED"), names(ClientSettingKey.values()));
        assertEquals(2, SourceType.YOUTUBE.bit());
        assertEquals(64, SourceType.DIRECT.bit());
    }

    private static List<String> names(Enum<?>[] values) {
        return Stream.of(values).map(Enum::name).toList();
    }

    // ------------------------------------------------------------ exact packet bytes

    @Test
    void helloExactBytes() {
        byte[] bytes = PacketCodec.encode(new C2SPacket.Hello(1, "hi", 7));
        assertArrayEquals(HEX.parseHex("00" + "01" + "026869" + "00000007"), bytes);
    }

    @Test
    void clockPongExactBytes() {
        byte[] bytes = PacketCodec.encode(new S2CPacket.ClockPong(0x10, 0x20));
        assertArrayEquals(HEX.parseHex("01" + "0000000000000010" + "0000000000000020"), bytes);
    }

    @Test
    void protocolVersionIsTwo() {
        assertEquals(2, Protocol.VERSION);
    }

    @Test
    void controlSetModeCarriesThePosition() {
        // v2 (PROTOCOL.md §11.2): SET_MODE = Enum PlaybackMode, then Long positionMs
        byte[] bytes = PacketCodec.encode(C2SPacket.Control.setMode(A, PlaybackMode.SHARED, 90_000));
        assertArrayEquals(HEX.parseHex("03" + "0123456789abcdef0123456789abcdef" + "07" + "01"
                + "0000000000015f90"), bytes);
        byte[] none = PacketCodec.encode(C2SPacket.Control.withEnum(A, ControlAction.SET_MODE, PlaybackMode.LOCAL));
        assertArrayEquals(HEX.parseHex("03" + "0123456789abcdef0123456789abcdef" + "07" + "00"
                + "ffffffffffffffff"), none);
    }

    @Test
    void controlSetRotationIsOneByte() {
        byte[] bytes = PacketCodec.encode(C2SPacket.Control.rotation(A, 3));
        assertArrayEquals(HEX.parseHex("03" + "0123456789abcdef0123456789abcdef" + "11" + "03"), bytes);
        assertEquals(3, ((C2SPacket.Control) PacketCodec.decodeC2S(bytes)).rotation());
    }

    @Test
    void controlSeekExactBytes() {
        byte[] bytes = PacketCodec.encode(C2SPacket.Control.seek(A, 90_000));
        assertArrayEquals(HEX.parseHex("03" + "0123456789abcdef0123456789abcdef" + "02" + "0000000000015f90"), bytes);
    }

    @Test
    void playbackExactBytes() {
        PlaybackState state = new PlaybackState(300, null, -1, PlayState.IDLE, 1, 2, 1.0f);
        byte[] bytes = PacketCodec.encode(new S2CPacket.Playback(B, state));
        assertArrayEquals(HEX.parseHex("04" + "fedcba9876543210fedcba9876543210" + "ac02" + "00" + "ffffffff0f" + "00"
                + "0000000000000001" + "0000000000000002" + "3f800000"), bytes);
    }

    // ------------------------------------------------------------ round trips

    static Stream<C2SPacket> c2sPackets() {
        QueueItem item = new QueueItem(A, "https://youtu.be/x", SourceType.YOUTUBE, "Title", 1234, B);
        return Stream.of(
                new C2SPacket.Hello(1, "1.0.0", Protocol.CAP_DECODE_VIDEO | Protocol.CAP_YOUTUBE),
                new C2SPacket.ClockPing(123456789L),
                new C2SPacket.OpenMenuRequest(A),
                C2SPacket.Control.simple(A, ControlAction.PLAY),
                C2SPacket.Control.simple(A, ControlAction.PAUSE),
                C2SPacket.Control.seek(A, 5000),
                C2SPacket.Control.simple(A, ControlAction.NEXT),
                C2SPacket.Control.simple(A, ControlAction.PREV),
                C2SPacket.Control.jumpTo(A, 3),
                C2SPacket.Control.withFloat(A, ControlAction.SET_SPEED, 1.5f),
                C2SPacket.Control.withEnum(A, ControlAction.SET_MODE, PlaybackMode.BROADCAST),
                C2SPacket.Control.setMode(A, PlaybackMode.SHARED, 123_456L),
                C2SPacket.Control.rotation(A, 3),
                C2SPacket.Control.withEnum(A, ControlAction.SET_LOOP, LoopMode.ALL),
                C2SPacket.Control.withBool(A, ControlAction.SET_SHUFFLE, true),
                C2SPacket.Control.withEnum(A, ControlAction.SET_AUDIO_MODE, AudioMode.SPATIAL),
                C2SPacket.Control.withFloat(A, ControlAction.SET_RADIUS, 32f),
                C2SPacket.Control.withBool(A, ControlAction.SET_LOCKED, true),
                C2SPacket.Control.simple(A, ControlAction.FLIP),
                C2SPacket.Control.setName(A, "Кинотеатр"),
                C2SPacket.Control.withEnum(A, ControlAction.SET_FIT, FitMode.CROP),
                C2SPacket.Control.withBool(A, ControlAction.SET_AUTOPLAY, false),
                C2SPacket.QueueEdit.add(A, -1, List.of(item, item)),
                C2SPacket.QueueEdit.remove(A, B),
                C2SPacket.QueueEdit.move(A, B, 2),
                C2SPacket.QueueEdit.clear(A),
                C2SPacket.QueueEdit.replaceAll(A, 0, List.of(item)),
                C2SPacket.Report.ended(A, B),
                C2SPacket.Report.error(A, B, "decoder failed"),
                C2SPacket.Report.metadata(A, B, "Song", -2, SourceType.TWITCH_LIVE));
    }

    @ParameterizedTest
    @MethodSource("c2sPackets")
    void c2sRoundTrip(C2SPacket packet) {
        assertEquals(packet, PacketCodec.decodeC2S(PacketCodec.encode(packet)));
    }

    static Stream<S2CPacket> s2cPackets() {
        PlaybackState playing = new PlaybackState(42, B, 0, PlayState.PLAYING, 1_700_000_000_000L, 12_345, 1.25f);
        ScreenData screen = new ScreenData(A, "Main", B, "Steve", "minecraft:overworld", -5, 60, 10, 4, 69, 10,
                Facing.SOUTH, true, PlaybackMode.SHARED, LoopMode.ONE, true, false, AudioMode.SPATIAL, 24f,
                FitMode.STRETCH, 3, Bits.CAN_EDIT_QUEUE | Bits.CAN_LOCK, playing);
        QueueItem item = new QueueItem(A, "https://example.com/a.m3u8", SourceType.HLS, "", -1, B);
        return Stream.of(
                new S2CPacket.HelloAck(1, 50, 50, 64f, 0b1111110, 200),
                new S2CPacket.ClockPong(1, 2),
                new S2CPacket.ScreenFull(screen),
                new S2CPacket.ScreenRemove(A),
                new S2CPacket.Playback(A, playing),
                new S2CPacket.Playback(A, new PlaybackState(1, null, -1, PlayState.IDLE, 0, 0, 1f)),
                new S2CPacket.QueueState(A, 7, 3, 1, List.of(item, item)),
                new S2CPacket.OpenMenu(A, Bits.ALL),
                new S2CPacket.Selection("minecraft:the_nether", new BlockPos(1, -2, 3), null, false,
                        "minetv.selection.not_flat"),
                new S2CPacket.Selection("minecraft:overworld", null, null, false, ""),
                new S2CPacket.ClientSetting(null, ClientSettingKey.VOLUME, "80"),
                new S2CPacket.ClientSetting(A, ClientSettingKey.LOCAL_SEEK, "+10000"),
                new S2CPacket.Denied(A, "minetv.denied.locked"),
                new S2CPacket.PermissionsUpdate(A, Bits.CAN_CONTROL));
    }

    @ParameterizedTest
    @MethodSource("s2cPackets")
    void s2cRoundTrip(S2CPacket packet) {
        assertEquals(packet, PacketCodec.decodeS2C(PacketCodec.encode(packet)));
    }

    @Test
    void unknownIdAndTrailingBytes() {
        assertThrows(PacketCodec.UnknownPacketException.class, () -> PacketCodec.decodeC2S(HEX.parseHex("7f")));
        byte[] ping = PacketCodec.encode(new C2SPacket.ClockPing(1));
        byte[] withTrailing = new PacketBuffer().writeBytes(ping).writeByte(0).toByteArray();
        assertThrows(ProtocolException.class, () -> PacketCodec.decodeC2S(withTrailing));
        assertThrows(ProtocolException.class, () -> PacketCodec.decodeC2S(new byte[Protocol.MAX_C2S_BYTES + 1]));
    }

    @Test
    void positionFormula() {
        PlaybackState playing = new PlaybackState(1, A, 0, PlayState.PLAYING, 1000, 5000, 2.0f);
        assertEquals(5000, playing.positionAt(1000));
        assertEquals(7000, playing.positionAt(2000));
        PlaybackState paused = new PlaybackState(1, A, 0, PlayState.PAUSED, 1000, 5000, 2.0f);
        assertEquals(5000, paused.positionAt(99_000));
    }
}
