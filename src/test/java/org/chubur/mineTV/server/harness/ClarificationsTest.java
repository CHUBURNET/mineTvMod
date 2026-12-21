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

/** Behaviour fixed by PROTOCOL.md §10 (Clarifications) and §11 (v2), driven through the fake client. */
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

    // ---------------------------------------------------------------- §11.2 mode switching

    private static List<String> urls(Screen s) {
        return s.queue().stream().map(QueueItem::url).toList();
    }

    @ParameterizedTest
    @EnumSource(value = PlaybackMode.class, names = {"SHARED", "BROADCAST"})
    void leavingLocalWithoutPositionStartsAtZero(PlaybackMode target) {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        mode(owner, s, PlaybackMode.LOCAL);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(600_000, "https://a.com/1", "https://a.com/2")));
        server.advance(40_000);
        PlaybackState before = s.playback();
        owner.clear();

        mode(owner, s, target); // -1: console, command or a player without the mod
        PlaybackState p = lastPlayback(owner);
        assertEquals(before.itemId(), p.itemId(), "same item");
        assertEquals(0, p.queueIndex());
        assertEquals(PlayState.PLAYING, p.state());
        assertEquals(0, p.anchorPositionMs());
        assertEquals(server.now(), p.anchorServerTimeMs());
        assertTrue(p.revision() > before.revision(), "new revision");
        assertEquals(0, owner.last(S2CPacket.ScreenFull.class).screen().playback().anchorPositionMs());
    }

    @ParameterizedTest
    @EnumSource(value = PlaybackMode.class, names = {"SHARED", "BROADCAST"})
    void leavingLocalContinuesAtTheSendersPosition(PlaybackMode target) {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        mode(owner, s, PlaybackMode.LOCAL);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(600_000, "https://a.com/1")));
        long rev = s.playback().revision();
        owner.clear();

        owner.send(C2SPacket.Control.setMode(s.id(), target, 123_456));
        PlaybackState p = lastPlayback(owner);
        assertEquals(PlayState.PLAYING, p.state());
        assertEquals(123_456, p.anchorPositionMs());
        assertEquals(server.now(), p.anchorServerTimeMs());
        assertTrue(p.revision() > rev);

        // clamped to the known duration
        mode(owner, s, PlaybackMode.LOCAL);
        owner.send(C2SPacket.Control.setMode(s.id(), target, 900_000));
        assertEquals(600_000, lastPlayback(owner).anchorPositionMs());
    }

    @Test
    void leavingLocalIgnoresThePositionOfALiveItemAndOtherSwitchesIgnoreIt() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        mode(owner, s, PlaybackMode.LOCAL);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, liveItem(false)));
        owner.send(C2SPacket.Control.setMode(s.id(), PlaybackMode.SHARED, 50_000));
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "live has no position");

        Screen other = server.createScreen(owner, org.chubur.mineTV.server.screen.Cuboid.of(10, 64, 10, 11, 65, 10),
                org.chubur.mineTV.protocol.type.Facing.NORTH);
        owner.send(C2SPacket.QueueEdit.add(other.id(), -1, items(600_000, "https://a.com/1")));
        server.advance(5_000);
        owner.send(C2SPacket.Control.setMode(other.id(), PlaybackMode.BROADCAST, 77_000));
        assertEquals(5_000, other.positionAt(server.now()), "SHARED -> BROADCAST keeps the timeline");
    }

    @Test
    void enteringLocalAnchorsAtCurrentPositionAndItemChangesInsideLocalStartAtZero() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(600_000, "https://a.com/1", "https://a.com/2", "https://a.com/3", "https://a.com/4")));
        server.advance(25_000);
        owner.clear();

        mode(owner, s, PlaybackMode.LOCAL);
        PlaybackState p = lastPlayback(owner);
        assertEquals(25_000, p.anchorPositionMs(), "Playback carries the current timeline position");
        assertEquals(0, p.queueIndex());

        server.advance(10_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.NEXT));
        assertEquals(List.of("https://a.com/2", "https://a.com/3", "https://a.com/4"), urls(s), "NEXT removes");
        assertEquals(0, lastPlayback(owner).queueIndex());
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "NEXT inside LOCAL");

        server.advance(10_000);
        owner.send(C2SPacket.Control.jumpTo(s.id(), 1));
        assertEquals(List.of("https://a.com/3", "https://a.com/4"), urls(s), "JUMP_TO removes the playing item");
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "JUMP_TO inside LOCAL");

        server.advance(10_000);
        long rev = s.playback().revision();
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(rev, s.playback().revision(), "PREV in LOCAL is the client's own restart");

        server.advance(10_000);
        owner.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
        assertEquals(List.of("https://a.com/4"), urls(s));
        assertEquals(0, lastPlayback(owner).queueIndex());
        assertEquals(0, lastPlayback(owner).anchorPositionMs(), "owner ENDED inside LOCAL");
    }

    // ---------------------------------------------------------------- §11.3 PREV and the queue

    @Test
    void prevRestartsTheCurrentItem() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(600_000, "https://a.com/1", "https://a.com/2", "https://a.com/3")));
        owner.send(C2SPacket.Control.jumpTo(s.id(), 2));
        UUID third = s.currentItem();

        server.advance(30_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(third, s.currentItem(), "restart, not the previous item");
        assertEquals(0, lastPlayback(owner).anchorPositionMs());
        assertEquals(PlayState.PLAYING, lastPlayback(owner).state());

        server.advance(1_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PAUSE));
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(third, s.currentItem(), "also within 3 s");
        assertEquals(0, lastPlayback(owner).anchorPositionMs());
        assertEquals(PlayState.PAUSED, lastPlayback(owner).state(), "a paused item stays paused");
        assertEquals(List.of("https://a.com/2", "https://a.com/3"), urls(s), "PREV keeps the queue");
    }

    @Test
    void autoplayRemovesTheWatchedItemAndTheEndLeavesAnEmptyIdleScreen() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(10_000, "https://a.com/1", "https://a.com/2")));
        owner.clear();
        server.advance(10_000);
        server.tick();
        assertEquals(List.of("https://a.com/2"), urls(s));
        assertEquals(1, owner.last(S2CPacket.QueueState.class).items().size(), "QueueState re-sent");
        assertEquals(0, lastPlayback(owner).queueIndex());

        server.advance(10_000);
        server.tick();
        PlaybackState p = lastPlayback(owner);
        assertEquals(PlayState.IDLE, p.state());
        assertNull(p.itemId());
        assertEquals(-1, p.queueIndex());
        assertTrue(s.queue().isEmpty(), "the last item is removed too");
    }

    @Test
    void loopAllMovesTheItemToTheEndAndLoopOneKeepsIt() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ALL);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(10_000, "https://a.com/1", "https://a.com/2", "https://a.com/3")));
        server.advance(10_000);
        server.tick();
        assertEquals(List.of("https://a.com/2", "https://a.com/3", "https://a.com/1"), urls(s));
        assertEquals("https://a.com/2", s.currentQueueItem().url());
        owner.send(C2SPacket.Control.jumpTo(s.id(), 2));
        assertEquals(List.of("https://a.com/3", "https://a.com/1", "https://a.com/2"), urls(s));
        assertEquals("https://a.com/1", s.currentQueueItem().url());
        assertEquals(1, s.queueIndex());

        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ONE);
        UUID current = s.currentItem();
        server.advance(10_000);
        server.tick();
        assertEquals(current, s.currentItem(), "ONE restarts");
        assertEquals(3, s.queue().size(), "and keeps the item");
    }

    @Test
    void loopOneRestartsOnlyAtTheNaturalEndManualMovesRemove() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ONE);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(10_000, "https://a.com/1", "https://a.com/2", "https://a.com/3", "https://a.com/4")));

        // natural end: the item restarts and stays
        UUID first = s.currentItem();
        server.advance(10_000);
        server.tick();
        assertEquals(first, s.currentItem());
        assertEquals(4, s.queue().size());

        // manual NEXT under ONE: removed as with NONE
        assertTrue(server.core().engine().next(Actor.CONSOLE, s).success());
        assertEquals(List.of("https://a.com/2", "https://a.com/3", "https://a.com/4"), urls(s));
        assertEquals("https://a.com/2", s.currentQueueItem().url());

        // manual JUMP_TO under ONE: only the playing item is removed
        assertTrue(server.core().engine().jump(Actor.CONSOLE, s, 2).success());
        assertEquals(List.of("https://a.com/3", "https://a.com/4"), urls(s));
        assertEquals("https://a.com/4", s.currentQueueItem().url());
        assertEquals(LoopMode.ONE, s.loop());
    }

    @Test
    void prevWhileNothingPlaysIsDenied() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setAutoplay(Actor.CONSOLE, s, false);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(10_000, "https://a.com/1")));
        assertNull(s.currentItem());
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PREV));
        assertEquals(ReasonKeys.NOTHING_PLAYING, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
    }

    @Test
    void endWithoutLoopContinuesWithItemsLeftBeforeTheLastOne() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(10_000, "https://a.com/1", "https://a.com/2", "https://a.com/3")));
        owner.send(C2SPacket.Control.jumpTo(s.id(), 2)); // 1 leaves, 2 stays before 3
        assertEquals(List.of("https://a.com/2", "https://a.com/3"), urls(s));
        server.advance(10_000);
        server.tick();
        assertEquals(List.of("https://a.com/2"), urls(s));
        assertEquals("https://a.com/2", s.currentQueueItem().url(), "continues with index 0");
        assertEquals(0, s.queueIndex());
        server.advance(10_000);
        server.tick();
        assertEquals(PlayState.IDLE, s.state(), "IDLE only when the queue is empty");
        assertTrue(s.queue().isEmpty());
    }

    @Test
    void shufflePicksAmongTheOthers() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ALL);
        server.core().screens().setShuffle(Actor.CONSOLE, s, true);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1,
                items(10_000, "https://a.com/1", "https://a.com/2", "https://a.com/3")));
        for (int i = 0; i < 12; i++) {
            UUID before = s.currentItem();
            // the engine directly: the per-player Control rate limit runs on real time
            assertTrue(server.core().engine().next(Actor.CONSOLE, s).success());
            assertNotEquals(before, s.currentItem(), "never the same item again");
            assertEquals(3, s.queue().size(), "ALL keeps every item");
        }
    }

    // ---------------------------------------------------------------- §11.4 restart

    @Test
    void afterRestartSharedIsPausedAtTheSavedPosition() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        server.limit(owner.uuid(), 10);
        Screen shared = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(shared.id(), -1, items(600_000, "https://a.com/1")));
        Screen broadcast = server.createScreen(owner,
                org.chubur.mineTV.server.screen.Cuboid.of(10, 64, 10, 11, 65, 10),
                org.chubur.mineTV.protocol.type.Facing.NORTH);
        owner.send(C2SPacket.QueueEdit.add(broadcast.id(), -1, items(600_000, "https://a.com/1")));
        mode(owner, broadcast, PlaybackMode.BROADCAST);
        Screen local = server.createScreen(owner, org.chubur.mineTV.server.screen.Cuboid.of(20, 64, 10, 21, 65, 10),
                org.chubur.mineTV.protocol.type.Facing.NORTH);
        owner.send(C2SPacket.QueueEdit.add(local.id(), -1, items(600_000, "https://a.com/1")));
        mode(owner, local, PlaybackMode.LOCAL);
        Screen live = server.createScreen(owner, org.chubur.mineTV.server.screen.Cuboid.of(30, 64, 10, 31, 65, 10),
                org.chubur.mineTV.protocol.type.Facing.NORTH);
        owner.send(C2SPacket.QueueEdit.add(live.id(), -1, liveItem(false)));

        server.advance(40_000);
        long savedAt = server.now();
        server.advance(120_000); // downtime
        for (Screen sc : List.of(shared, broadcast, local, live)) {
            server.core().engine().resumeAfterRestart(sc, savedAt);
        }
        assertEquals(PlayState.PAUSED, shared.state());
        assertEquals(40_000, shared.positionAt(server.now()));
        assertEquals(PlayState.PLAYING, broadcast.state());
        assertEquals(40_000, broadcast.positionAt(server.now()));
        assertEquals(PlayState.PLAYING, local.state());
        assertEquals(0, local.positionAt(server.now()));
        assertEquals("https://a.com/1", local.currentQueueItem().url(), "LOCAL keeps its item");
        assertEquals(PlayState.PLAYING, live.state());
    }

    // ---------------------------------------------------------------- §11.1 rotation

    @Test
    void rotationNeedsEditSettingsIsCheckedAndSurvivesFlip() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        FakeClient guest = server.joinModded("Guest", 0, 64, 0);
        Screen s = server.createWall(owner);
        assertEquals(0, s.rotation());
        owner.clear();
        owner.send(C2SPacket.Control.rotation(s.id(), 3));
        assertEquals(3, s.rotation());
        assertEquals(3, owner.last(S2CPacket.ScreenFull.class).screen().rotation(), "a change sends ScreenFull");

        owner.send(C2SPacket.Control.rotation(s.id(), 4));
        assertEquals(ReasonKeys.INVALID_VALUE, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        owner.send(C2SPacket.Control.rotation(s.id(), -1));
        assertEquals(ReasonKeys.INVALID_VALUE, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        assertEquals(3, s.rotation());

        owner.send(C2SPacket.Control.withBool(s.id(), ControlAction.SET_LOCKED, true));
        guest.send(C2SPacket.Control.rotation(s.id(), 1));
        assertEquals(3, s.rotation(), "guests cannot rotate a locked screen");
        assertTrue(!guest.all(S2CPacket.Denied.class).isEmpty());

        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.FLIP));
        assertEquals(3, s.rotation(), "FLIP keeps the rotation");
        assertTrue(server.core().screens().rotateClockwise(Actor.CONSOLE, s).success());
        assertEquals(0, s.rotation(), "/mtv rotate without an argument: 270 + 90 wraps to 0");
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
        assertTrue(s.queue().isEmpty(), "the failed item leaves the queue (§11.3)");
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

    // ---------------------------------------------------------------- skip notice (beta.7)

    private record Failure(UUID item, String message, List<UUID> viewers, boolean skipping) {
    }

    @Test
    void acceptedErrorTellsTheViewersOnceWithTheReportedReason() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        FakeClient viewer = server.joinModded("Viewer", 2, 64, 0);
        Screen s = server.createWall(owner);
        List<Failure> told = new ArrayList<>();
        server.core().engine().onError((screen, item, message, viewers, skipping) ->
                told.add(new Failure(item.itemId(), message, viewers, skipping)));
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        UUID first = s.currentItem();

        // A viewer that is neither the owner nor the majority is not enough.
        server.core().engine().reportError(UUID.randomUUID(), "Stranger", s, first, "[minetv.error.private] x");
        assertTrue(told.isEmpty());

        owner.send(C2SPacket.Report.error(s.id(), first, "[minetv.error.not_live] channel offline"));
        assertEquals(1, told.size());
        Failure f = told.get(0);
        assertEquals(first, f.item());
        assertTrue(f.skipping(), "another item follows");
        assertTrue(f.viewers().contains(owner.uuid()) && f.viewers().contains(viewer.uuid()), "both are near");
        assertEquals("minetv.error.not_live", org.chubur.mineTV.server.playback.PlaybackEngine.reportedKey(f.message()));

        // The same failure reported again while the skip is pending says nothing new.
        viewer.send(C2SPacket.Report.error(s.id(), first, "[minetv.error.not_live] channel offline"));
        assertEquals(1, told.size());
    }

    @Test
    void errorThatStopsTheScreenIsToldAsStopped() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ONE);
        List<Failure> told = new ArrayList<>();
        server.core().engine().onError((screen, item, message, viewers, skipping) ->
                told.add(new Failure(item.itemId(), message, viewers, skipping)));
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1")));
        owner.send(C2SPacket.Report.error(s.id(), s.currentItem(), "ffmpeg: 403"));
        assertEquals(1, told.size());
        assertTrue(!told.get(0).skipping());
        assertNull(org.chubur.mineTV.server.playback.PlaybackEngine.reportedKey(told.get(0).message()),
                "a plain player error has no resolver key");
    }

    @Test
    void failedLastItemWithoutLoopIsToldAsStopped() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        List<Failure> told = new ArrayList<>();
        server.core().engine().onError((screen, item, message, viewers, skipping) ->
                told.add(new Failure(item.itemId(), message, viewers, skipping)));
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/only")));
        owner.send(C2SPacket.Report.error(s.id(), s.currentItem(), "[minetv.error.not_live] x"));
        assertEquals(1, told.size());
        assertTrue(!told.get(0).skipping(), "the skip only ends the queue: nothing else plays");
        server.advance(3_000);
        server.tick();
        assertEquals(PlayState.IDLE, s.state(), "the skip itself still happens (§10.3)");
    }

    @Test
    void failedSingleItemWithLoopAllIsToldAsStopped() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setLoop(Actor.CONSOLE, s, LoopMode.ALL);
        List<Failure> told = new ArrayList<>();
        server.core().engine().onError((screen, item, message, viewers, skipping) ->
                told.add(new Failure(item.itemId(), message, viewers, skipping)));
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/only")));
        owner.send(C2SPacket.Report.error(s.id(), s.currentItem(), "x"));
        assertEquals(1, told.size());
        assertTrue(!told.get(0).skipping());
    }
}
