package org.chubur.mineTV.server.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.ControlAction;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.screen.Screen;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;

/** Behaviour fixed by PROTOCOL.md §10 (Clarifications), driven through the fake client. */
class ClarificationsTest {

    private static final UUID NIL = new UUID(0, 0);

    private static QueueItem item(String url, SourceType type, long duration) {
        return new QueueItem(NIL, url, type, "", duration, NIL);
    }

    private static List<QueueItem> items(long duration, String... urls) {
        List<QueueItem> list = new ArrayList<>();
        for (String u : urls) {
            list.add(item(u, SourceType.UNKNOWN, duration));
        }
        return list;
    }

    private static void mode(FakeClient c, Screen s, PlaybackMode mode) {
        c.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_MODE, mode));
    }

    private static PlaybackState lastPlayback(FakeClient c) {
        return c.last(S2CPacket.Playback.class).state();
    }

    // ---------------------------------------------------------------- §10.1 minetv.denied.live

    /** Live by duration (-2) and live by source type (TWITCH_LIVE with unknown duration). */
    private static List<QueueItem> liveItem(boolean bySource) {
        return List.of(bySource
                ? item("https://www.twitch.tv/somechannel", SourceType.TWITCH_LIVE, -1)
                : item("https://a.com/live.m3u8", SourceType.UNKNOWN, -2));
    }

    @ParameterizedTest
    @EnumSource(value = PlaybackMode.class, names = {"SHARED", "BROADCAST"})
    void liveRefusesPauseSeekSpeedFromPackets(PlaybackMode mode) {
        for (boolean bySource : new boolean[] {false, true}) {
            FakeServer server = new FakeServer();
            FakeClient owner = server.joinModded("Owner", 0, 64, 0);
            Screen s = server.createWall(owner);
            owner.send(C2SPacket.QueueEdit.add(s.id(), -1, liveItem(bySource)));
            mode(owner, s, mode);
            long rev = s.playback().revision();
            List<C2SPacket> refused = List.of(
                    C2SPacket.Control.simple(s.id(), ControlAction.PAUSE),
                    C2SPacket.Control.seek(s.id(), 5_000),
                    C2SPacket.Control.withFloat(s.id(), ControlAction.SET_SPEED, 1.5f));
            for (C2SPacket p : refused) {
                owner.clear();
                owner.send(p);
                // In BROADCAST the live reason wins over minetv.denied.broadcast ("in any mode").
                assertEquals(ReasonKeys.LIVE, owner.last(S2CPacket.Denied.class).reasonTranslationKey(),
                        mode + " bySource=" + bySource + " " + p);
            }
            assertEquals(rev, s.playback().revision(), "timeline untouched");
            assertEquals(PlayState.PLAYING, s.state());
        }
    }

    @Test
    void liveRefusalAppliesInLocalModeToo() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, liveItem(true)));
        mode(owner, s, PlaybackMode.LOCAL);
        // The command path (/mtv pause|seek|speed) asks the engine's live gate before LOCAL handling.
        assertEquals(ReasonKeys.LIVE, server.core().engine().liveGate(s).reason());
        assertEquals(ReasonKeys.LIVE, server.core().engine().pause(Actor.CONSOLE, s).reason());
        assertEquals(ReasonKeys.LIVE, server.core().engine().seek(Actor.CONSOLE, s, 1_000, false).reason());
        assertEquals(ReasonKeys.LIVE, server.core().engine().setSpeed(Actor.CONSOLE, s, 1.5f).reason());
    }

    @Test
    void nonLiveStillGetsModeReasonsAndPlayIsNotRefusedOnLive() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1")));
        mode(owner, s, PlaybackMode.BROADCAST);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PAUSE));
        assertEquals(ReasonKeys.BROADCAST, owner.last(S2CPacket.Denied.class).reasonTranslationKey());

        Screen live = server.createScreen(owner, org.chubur.mineTV.server.screen.Cuboid.of(10, 64, 10, 11, 65, 10),
                org.chubur.mineTV.protocol.type.Facing.NORTH);
        owner.send(C2SPacket.QueueEdit.add(live.id(), -1, liveItem(false)));
        owner.clear();
        owner.send(C2SPacket.Control.simple(live.id(), ControlAction.PLAY));
        assertTrue(owner.all(S2CPacket.Denied.class).isEmpty(), "PLAY is not refused on live");
    }

    // ---------------------------------------------------------------- §10.3 mode switching

    @ParameterizedTest
    @EnumSource(value = PlaybackMode.class, names = {"SHARED", "BROADCAST"})
    void leavingLocalRestartsCurrentItemAtZero(PlaybackMode target) {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        mode(owner, s, PlaybackMode.LOCAL);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(600_000, "https://a.com/1", "https://a.com/2")));
        owner.send(C2SPacket.Control.jumpTo(s.id(), 1));
        server.advance(40_000);
        PlaybackState before = s.playback();
        owner.clear();

        mode(owner, s, target);
        PlaybackState p = lastPlayback(owner);
        assertEquals(before.itemId(), p.itemId(), "same item");
        assertEquals(1, p.queueIndex());
        assertEquals(PlayState.PLAYING, p.state());
        assertEquals(0, p.anchorPositionMs());
        assertEquals(server.now(), p.anchorServerTimeMs());
        assertTrue(p.revision() > before.revision(), "new revision");
        assertEquals(0, owner.last(S2CPacket.ScreenFull.class).screen().playback().anchorPositionMs());
    }

    @Test
    void enteringLocalAnchorsAtCurrentPositionAndItemChangesInsideLocalStartAtZero() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(600_000, "https://a.com/1", "https://a.com/2", "https://a.com/3")));
        server.advance(25_000);
        owner.clear();

        mode(owner, s, PlaybackMode.LOCAL);
        PlaybackState p = lastPlayback(owner);
        assertEquals(25_000, p.anchorPositionMs(), "Playback carries the current timeline position");
        assertEquals(0, p.queueIndex());

        server.advance(10_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.NEXT));
        assertEquals(1, lastPlayback(owner).queueIndex());
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "NEXT inside LOCAL");

        server.advance(10_000);
        owner.send(C2SPacket.Control.jumpTo(s.id(), 2));
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "JUMP_TO inside LOCAL");

        server.advance(10_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(1, lastPlayback(owner).queueIndex());
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "PREV inside LOCAL");

        server.advance(10_000);
        owner.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
        assertEquals(2, lastPlayback(owner).queueIndex());
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "owner ENDED inside LOCAL");
    }

    // ---------------------------------------------------------------- §10.3 PREV

    @Test
    void prevInLocalAlwaysGoesToPreviousItem() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(600_000, "https://a.com/1", "https://a.com/2", "https://a.com/3")));
        owner.send(C2SPacket.Control.jumpTo(s.id(), 2));

        // Contrast: SHARED restarts the item after more than 3 s.
        server.advance(30_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(2, s.queueIndex(), "SHARED: restart");
        assertEquals(0, lastPlayback(owner).anchorPositionMs());

        mode(owner, s, PlaybackMode.LOCAL);
        server.advance(30_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(1, s.queueIndex(), "LOCAL: previous item even after 30 s");
        server.advance(1_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(0, s.queueIndex(), "LOCAL: previous item within 3 s");
    }

    // ---------------------------------------------------------------- §10.3 ERROR skip

    @Test
    void errorOnSingleLoopingItemStopsInErrorWithItemKept() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ALL);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/only")));
        UUID only = s.currentItem();
        owner.send(C2SPacket.Report.error(s.id(), only, "403"));
        assertEquals(PlayState.ERROR, lastPlayback(owner).state());
        long rev = s.playback().revision();

        for (int i = 0; i < 5; i++) {
            server.advance(3_000);
            server.tick();
        }
        assertEquals(PlayState.ERROR, s.state(), "no retry");
        assertEquals(only, s.currentItem(), "item kept");
        assertEquals(0, s.queueIndex());
        assertEquals(rev, s.playback().revision(), "nothing re-sent");

        // Further reports of the stopped item do not restart the cycle.
        owner.send(C2SPacket.Report.error(s.id(), only, "403"));
        server.advance(10_000);
        server.tick();
        assertEquals(rev, s.playback().revision());

        // A manual PLAY is an explicit retry.
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PLAY));
        assertEquals(PlayState.PLAYING, s.state());
        assertEquals(only, s.currentItem());
    }

    @Test
    void errorWithLoopOneStopsInErrorWithItemKept() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ONE);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        UUID first = s.currentItem();
        owner.send(C2SPacket.Report.error(s.id(), first, "403"));
        server.advance(10_000);
        server.tick();
        assertEquals(PlayState.ERROR, s.state());
        assertEquals(first, s.currentItem());
        assertEquals(0, s.queueIndex());
    }

    @Test
    void errorOnLastItemWithoutLoopEndsTheQueue() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/only")));
        owner.send(C2SPacket.Report.error(s.id(), s.currentItem(), "403"));
        server.advance(3_000);
        server.tick();
        PlaybackState p = lastPlayback(owner);
        assertEquals(PlayState.IDLE, p.state(), "end of queue with LoopMode.NONE");
        assertNull(p.itemId());
        assertEquals(-1, p.queueIndex());
    }

    @Test
    void errorOnMultiItemLoopingQueueStillSkips() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ALL);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        owner.send(C2SPacket.Control.jumpTo(s.id(), 1));
        UUID second = s.currentItem();
        owner.send(C2SPacket.Report.error(s.id(), second, "403"));
        server.advance(3_000);
        server.tick();
        assertEquals(PlayState.PLAYING, s.state());
        assertEquals(0, s.queueIndex(), "wraps to another item");
        assertNotEquals(second, s.currentItem());
    }
}
