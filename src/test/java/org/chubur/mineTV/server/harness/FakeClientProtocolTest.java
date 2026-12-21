package org.chubur.mineTV.server.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.chubur.mineTV.server.config.LocalAutoplayFallback;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.server.permission.Nodes;
import org.chubur.mineTV.protocol.Bits;
import org.chubur.mineTV.protocol.PacketBuffer;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.PacketCodec;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.ControlAction;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.screen.Screen;
import org.junit.jupiter.api.Test;

/** Feeds raw protocol bytes into the packet handlers and asserts the packets that come out. */
class FakeClientProtocolTest {

    private static final UUID NIL = new UUID(0, 0);

    private static QueueItem item(String url, long duration) {
        return new QueueItem(NIL, url, SourceType.UNKNOWN, "", duration, NIL);
    }

    private static List<QueueItem> items(long duration, String... urls) {
        List<QueueItem> list = new ArrayList<>();
        for (String u : urls) {
            list.add(item(u, duration));
        }
        return list;
    }

    // ---------------------------------------------------------------- handshake

    @Test
    void helloGetsAckThenScreensInRange() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen near = server.createWall(owner);
        server.createScreen(owner, org.chubur.mineTV.server.screen.Cuboid.of(1000, 64, 1000, 1001, 65, 1000),
                org.chubur.mineTV.protocol.type.Facing.NORTH);

        FakeClient viewer = server.join("Viewer", 2, 64, 2, Nodes.USE, "minetv.source.youtube");
        viewer.hello();
        assertTrue(viewer.inbox().getFirst() instanceof S2CPacket.HelloAck);
        S2CPacket.HelloAck ack = viewer.last(S2CPacket.HelloAck.class);
        assertEquals(Protocol.VERSION, ack.protocolVersion());
        assertEquals(50, ack.maxWidth());
        assertEquals(50, ack.maxHeight());
        assertEquals(64f, ack.maxRadius());
        assertEquals(SourceType.YOUTUBE.bit(), ack.allowedSources());
        assertEquals(200, ack.playlistImportLimit());

        List<S2CPacket.ScreenFull> full = viewer.all(S2CPacket.ScreenFull.class);
        assertEquals(1, full.size(), "only the screen in tracking range");
        assertEquals(near.id(), full.getFirst().screen().screenId());
        assertEquals(Bits.CAN_CONTROL | Bits.CAN_EDIT_QUEUE | Bits.CAN_EDIT_SETTINGS,
                full.getFirst().screen().permissions());
        S2CPacket.QueueState queue = viewer.last(S2CPacket.QueueState.class);
        assertEquals(0, queue.totalCount());
        assertTrue(viewer.inbox().indexOf(full.getFirst()) < viewer.inbox().indexOf(queue));
    }

    @Test
    void outdatedProtocolGetsNothing() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        server.createWall(owner);
        FakeClient old = server.join("Old", 0, 64, 0, Nodes.USE);
        old.send(new C2SPacket.Hello(99, "0.0.1", 0));
        assertTrue(old.inbox().isEmpty());
        old.send(new C2SPacket.OpenMenuRequest(server.core().registry().all().iterator().next().id()));
        assertTrue(old.inbox().isEmpty(), "packets before a valid Hello are ignored");
    }

    @Test
    void clockPingIsEchoedWithServerTime() {
        FakeServer server = new FakeServer();
        FakeClient c = server.joinModded("A", 0, 64, 0);
        c.clear();
        c.send(new C2SPacket.ClockPing(987654321L));
        S2CPacket.ClockPong pong = c.last(S2CPacket.ClockPong.class);
        assertEquals(987654321L, pong.clientMonotonicNanos());
        assertEquals(server.now(), pong.serverTimeMs());
    }

    @Test
    void unknownAndMalformedPacketsAreIgnored() {
        FakeServer server = new FakeServer();
        FakeClient c = server.joinModded("A", 0, 64, 0);
        c.clear();
        c.sendRaw(new byte[] {0x55, 1, 2, 3});
        c.sendRaw(new byte[] {0x03, 1});
        c.sendRaw(new byte[0]);
        assertTrue(c.inbox().isEmpty());
        c.send(new C2SPacket.ClockPing(1));
        assertEquals(1, c.inbox().size(), "session still works");
    }

    // ---------------------------------------------------------------- menu & permissions

    @Test
    void openMenuPermissions() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        FakeClient user = server.joinModded("User", 0, 64, 0);
        FakeClient noUse = server.join("NoUse", 0, 64, 0);
        noUse.hello();

        owner.send(new C2SPacket.OpenMenuRequest(s.id()));
        assertEquals(Bits.ALL, owner.last(S2CPacket.OpenMenu.class).permissions());

        user.send(new C2SPacket.OpenMenuRequest(s.id()));
        assertEquals(Bits.CAN_CONTROL | Bits.CAN_EDIT_QUEUE | Bits.CAN_EDIT_SETTINGS,
                user.last(S2CPacket.OpenMenu.class).permissions());

        noUse.send(new C2SPacket.OpenMenuRequest(s.id()));
        assertEquals(ReasonKeys.NO_PERMISSION, noUse.last(S2CPacket.Denied.class).reasonTranslationKey());

        user.send(new C2SPacket.OpenMenuRequest(UUID.randomUUID()));
        assertEquals(ReasonKeys.UNKNOWN_SCREEN, user.last(S2CPacket.Denied.class).reasonTranslationKey());
    }

    @Test
    void lockAndTrustPushPermissionUpdates() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        FakeClient user = server.joinModded("User", 0, 64, 0);
        FakeClient admin = server.joinModded("Admin", 0, 64, 0);
        server.grant(admin, Nodes.ADMIN);
        user.clear();

        // Non-owner cannot lock.
        user.send(C2SPacket.Control.withBool(s.id(), ControlAction.SET_LOCKED, true));
        assertEquals(ReasonKeys.NO_PERMISSION, user.last(S2CPacket.Denied.class).reasonTranslationKey());

        owner.send(C2SPacket.Control.withBool(s.id(), ControlAction.SET_LOCKED, true));
        assertEquals(0, user.last(S2CPacket.PermissionsUpdate.class).permissions());
        assertTrue(user.last(S2CPacket.ScreenFull.class).screen().locked());

        user.send(C2SPacket.Control.simple(s.id(), ControlAction.PLAY));
        assertEquals(ReasonKeys.LOCKED, user.last(S2CPacket.Denied.class).reasonTranslationKey());

        // Admins keep full rights on a locked screen.
        admin.send(new C2SPacket.OpenMenuRequest(s.id()));
        assertEquals(Bits.ALL, admin.last(S2CPacket.OpenMenu.class).permissions());

        server.core().screens().trust(org.chubur.mineTV.server.core.Actor.player(owner.uuid(), "Owner"), s, user.uuid());
        assertEquals(Bits.CAN_CONTROL | Bits.CAN_EDIT_QUEUE | Bits.CAN_EDIT_SETTINGS,
                user.last(S2CPacket.PermissionsUpdate.class).permissions());

        // bypass.lock
        FakeClient bypass = server.joinModded("Bypass", 0, 64, 0);
        server.grant(bypass, Nodes.BYPASS_LOCK);
        bypass.send(new C2SPacket.OpenMenuRequest(s.id()));
        assertEquals(Bits.CAN_CONTROL | Bits.CAN_EDIT_QUEUE | Bits.CAN_EDIT_SETTINGS,
                bypass.last(S2CPacket.OpenMenu.class).permissions());
    }

    @Test
    void broadcastModeHasNoControlForAnyone() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://example.com/a.mp4")));
        owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_MODE, PlaybackMode.BROADCAST));
        assertEquals(PlaybackMode.BROADCAST, owner.last(S2CPacket.ScreenFull.class).screen().mode());
        assertEquals(Bits.ALL & ~Bits.CAN_CONTROL, owner.last(S2CPacket.PermissionsUpdate.class).permissions());

        owner.clear();
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PAUSE));
        assertEquals(ReasonKeys.BROADCAST, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        owner.send(C2SPacket.Control.seek(s.id(), 1000));
        owner.send(C2SPacket.Control.withFloat(s.id(), ControlAction.SET_SPEED, 2f));
        assertEquals(3, owner.all(S2CPacket.Denied.class).size());
        assertTrue(owner.all(S2CPacket.Playback.class).isEmpty());

        // Queue editing still works.
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.NEXT));
        assertNotNull(owner.last(S2CPacket.Playback.class));
    }

    @Test
    void broadcastNeedsPermission() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.revoke(owner, Nodes.MODE_BROADCAST);
        owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_MODE, PlaybackMode.BROADCAST));
        assertEquals(ReasonKeys.NO_PERMISSION, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        assertEquals(PlaybackMode.SHARED, s.mode());
    }

    // ---------------------------------------------------------------- queue

    @Test
    void addStartsAutoplayAndBroadcastsQueue() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        FakeClient viewer = server.joinModded("Viewer", 0, 64, 0);
        viewer.clear();

        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, List.of(
                new QueueItem(UUID.randomUUID(), "https://youtu.be/abc", SourceType.YOUTUBE, "Song", 200_000,
                        UUID.randomUUID()),
                item("https://example.com/b.m3u8", -1))));
        S2CPacket.QueueState q = viewer.last(S2CPacket.QueueState.class);
        assertEquals(2, q.totalCount());
        assertEquals(SourceType.YOUTUBE, q.items().get(0).sourceType());
        assertEquals("Song", q.items().get(0).title());
        assertEquals(owner.uuid(), q.items().get(0).addedBy(), "addedBy is assigned by the server");
        assertEquals(SourceType.HLS, q.items().get(1).sourceType(), "detected from the URL");

        PlaybackState p = viewer.last(S2CPacket.Playback.class).state();
        assertEquals(PlayState.PLAYING, p.state());
        assertEquals(0, p.queueIndex());
        assertEquals(q.items().get(0).itemId(), p.itemId());
        assertEquals(server.now(), p.anchorServerTimeMs());
        assertEquals(0, p.anchorPositionMs());
    }

    @Test
    void addValidation() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.revoke(owner, "minetv.source.twitch");
        owner.clear();
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(-1, "ftp://example.com/a")));
        assertEquals(ReasonKeys.INVALID_URL, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(-1, "https://twitch.tv/somechannel")));
        assertEquals(ReasonKeys.SOURCE_NOT_ALLOWED, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        // claiming another type does not bypass the check
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, List.of(new QueueItem(NIL, "https://twitch.tv/somechannel",
                SourceType.DIRECT, "", -1, NIL))));
        assertEquals(ReasonKeys.SOURCE_NOT_ALLOWED, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        assertTrue(s.queue().isEmpty());
    }

    @Test
    void queueLimitIsEnforced() {
        FakeServer server = new FakeServer(ServerConfig.testDefaults().withPlaylistImportLimit(3));
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.clear();
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(-1, "https://a.com/1", "https://a.com/2",
                "https://a.com/3", "https://a.com/4")));
        assertEquals(3, s.queue().size());
        assertEquals(ReasonKeys.QUEUE_FULL, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
    }

    @Test
    void removeMoveClear() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2",
                "https://a.com/3")));
        List<QueueItem> q = s.queue();
        // jump to item 2: item 0 leaves, [1, 2*]
        owner.send(C2SPacket.Control.jumpTo(s.id(), 2));
        // item 1 from above the current one to below it: nothing switches, queueIndex follows the current item
        owner.send(C2SPacket.QueueEdit.move(s.id(), q.get(1).itemId(), 1));
        assertEquals(0, owner.last(S2CPacket.Playback.class).state().queueIndex());
        assertEquals(q.get(2).itemId(), owner.last(S2CPacket.Playback.class).state().itemId());
        // remove the current item -> the next one takes its place
        owner.send(C2SPacket.QueueEdit.remove(s.id(), q.get(2).itemId()));
        assertEquals(q.get(1).itemId(), owner.last(S2CPacket.Playback.class).state().itemId());
        assertEquals(PlayState.PLAYING, owner.last(S2CPacket.Playback.class).state().state());
        assertEquals(1, owner.last(S2CPacket.QueueState.class).totalCount());
        owner.send(C2SPacket.QueueEdit.remove(s.id(), UUID.randomUUID()));
        assertEquals(ReasonKeys.UNKNOWN_ITEM, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
        owner.send(C2SPacket.QueueEdit.clear(s.id()));
        assertEquals(0, owner.last(S2CPacket.QueueState.class).totalCount());
        assertNull(owner.last(S2CPacket.Playback.class).state().itemId());
    }

    @Test
    void replaceAllStartsIndexZero() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setAutoplay(org.chubur.mineTV.server.core.Actor.CONSOLE, s, false);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        assertEquals(PlayState.IDLE, s.state(), "autoplay off: adding does not start");
        owner.send(C2SPacket.QueueEdit.replaceAll(s.id(), -1, items(60_000, "https://b.com/x")));
        PlaybackState p = owner.last(S2CPacket.Playback.class).state();
        assertEquals(PlayState.PLAYING, p.state());
        assertEquals(0, p.queueIndex());
        assertEquals(1, s.queue().size());
        assertEquals("https://b.com/x", s.queue().getFirst().url());
    }

    @Test
    void replaceAllStartsIndexZeroEvenWithShuffle() {
        FakeServer server = new FakeServer(ServerConfig.testDefaults().withRateLimits(0, 0, 0));
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().screens().setShuffle(org.chubur.mineTV.server.core.Actor.CONSOLE, s, true);
        String[] urls = new String[20];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = "https://c.com/" + i;
        }
        for (int round = 0; round < 10; round++) {
            owner.send(C2SPacket.QueueEdit.replaceAll(s.id(), -1, items(60_000, urls)));
            PlaybackState p = owner.last(S2CPacket.Playback.class).state();
            assertEquals(PlayState.PLAYING, p.state());
            assertEquals(0, p.queueIndex());
            assertEquals(s.queue().getFirst().itemId(), p.itemId());
        }
    }

    @Test
    void largeQueueIsSplitIntoBatches() {
        FakeServer server = new FakeServer(ServerConfig.testDefaults().withPlaylistImportLimit(1000).withRateLimits(0, 0, 0));
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        String longPath = "x".repeat(2000);
        List<QueueItem> batch = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            batch.add(item("https://a.com/" + i + longPath.substring(String.valueOf(i).length()), -1));
        }
        // C2S limit is 32 000 bytes: send in chunks of 10
        for (int i = 0; i < batch.size(); i += 10) {
            owner.send(C2SPacket.QueueEdit.add(s.id(), -1, batch.subList(i, i + 10)));
        }
        assertEquals(500, s.queue().size());
        FakeClient late = server.joinModded("Late", 0, 64, 0);
        List<S2CPacket.QueueState> states = late.all(S2CPacket.QueueState.class);
        assertTrue(states.size() >= 2, "1 MB limit forces batching");
        int expectedOffset = 0;
        for (S2CPacket.QueueState st : states) {
            assertEquals(500, st.totalCount());
            assertEquals(expectedOffset, st.offset());
            assertEquals(states.getFirst().revision(), st.revision());
            assertTrue(PacketCodec.encode(st).length <= Protocol.MAX_S2C_BYTES);
            expectedOffset += st.items().size();
        }
        assertEquals(500, expectedOffset);
    }

    // ---------------------------------------------------------------- timeline

    @Test
    void timelineReanchorsWithIncreasingRevision() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(600_000, "https://a.com/1")));
        long rev0 = owner.last(S2CPacket.Playback.class).state().revision();

        server.advance(10_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PAUSE));
        PlaybackState paused = owner.last(S2CPacket.Playback.class).state();
        assertEquals(PlayState.PAUSED, paused.state());
        assertEquals(10_000, paused.anchorPositionMs());
        assertTrue(paused.revision() > rev0);

        server.advance(5_000);
        owner.send(C2SPacket.Control.simple(s.id(), ControlAction.PLAY));
        PlaybackState playing = owner.last(S2CPacket.Playback.class).state();
        assertEquals(PlayState.PLAYING, playing.state());
        assertEquals(10_000, playing.anchorPositionMs());
        assertEquals(server.now(), playing.anchorServerTimeMs());
        assertTrue(playing.revision() > paused.revision());

        owner.send(C2SPacket.Control.withFloat(s.id(), ControlAction.SET_SPEED, 2f));
        server.advance(1_000);
        assertEquals(12_000, s.positionAt(server.now()));

        owner.send(C2SPacket.Control.seek(s.id(), 90_000));
        PlaybackState sought = owner.last(S2CPacket.Playback.class).state();
        assertEquals(90_000, sought.anchorPositionMs());
        assertEquals(2f, sought.speed());

        owner.send(C2SPacket.Control.withFloat(s.id(), ControlAction.SET_SPEED, 3f));
        assertEquals(ReasonKeys.INVALID_VALUE, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
    }

    @Test
    void seekIsRejectedOnLiveStreams() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(Protocol.DURATION_LIVE, "https://twitch.tv/chan")));
        owner.send(C2SPacket.Control.seek(s.id(), 1000));
        assertEquals(ReasonKeys.LIVE, owner.last(S2CPacket.Denied.class).reasonTranslationKey());
    }

    private static String currentUrl(Screen s) {
        QueueItem item = s.currentQueueItem();
        return item == null ? null : item.url();
    }

    @Test
    void autoplayAdvancesAtKnownDuration() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(10_000, "https://a.com/1", "https://a.com/2")));
        server.advance(9_000);
        server.tick();
        assertEquals(0, s.queueIndex());
        server.advance(1_000);
        server.tick();
        assertEquals("https://a.com/2", currentUrl(s), "the watched item left the queue (§11.3)");
        assertEquals(1, s.queue().size());
        assertEquals(0, owner.last(S2CPacket.Playback.class).state().queueIndex());
        // loop NONE: after the last item -> IDLE
        server.advance(10_000);
        server.tick();
        assertEquals(PlayState.IDLE, s.state());
        assertNull(s.currentItem());
    }

    @Test
    void loopModes() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(10_000, "https://a.com/1", "https://a.com/2")));
        owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_LOOP, LoopMode.ONE));
        server.advance(10_000);
        server.tick();
        assertEquals(0, s.queueIndex(), "ONE restarts the item");
        assertEquals(0, s.positionAt(server.now()));

        owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_LOOP, LoopMode.ALL));
        owner.send(C2SPacket.Control.jumpTo(s.id(), 1));
        server.advance(10_000);
        server.tick();
        assertEquals(0, s.queueIndex(), "ALL wraps to the start");
        assertEquals(PlayState.PLAYING, s.state());
    }

    @Test
    void shuffleNeverRepeatsTheItemThatJustEnded() {
        // PROTOCOL.md §11.3: with shuffle the next item is picked at random among the others
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.Control.withBool(s.id(), ControlAction.SET_SHUFFLE, true));
        owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_LOOP, LoopMode.ALL));
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(1_000, "https://a.com/1", "https://a.com/2",
                "https://a.com/3", "https://a.com/4")));
        Set<UUID> seen = new HashSet<>();
        seen.add(s.currentItem());
        for (int i = 0; i < 8; i++) {
            UUID before = s.currentItem();
            server.advance(1_000);
            server.tick();
            assertNotEquals(before, s.currentItem(), "another item");
            assertEquals(4, s.queue().size(), "ALL keeps every item");
            seen.add(s.currentItem());
        }
        assertEquals(PlayState.PLAYING, s.state());
        assertTrue(seen.size() > 1);
    }

    @Test
    void endedReportInSharedModeNeedsPlausiblePosition() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        UUID first = s.currentItem();
        server.advance(10_000);
        owner.send(C2SPacket.Report.ended(s.id(), first));
        assertEquals(first, s.currentItem(), "50 s before the end is implausible");
        server.advance(46_000);
        owner.send(C2SPacket.Report.ended(s.id(), first));
        assertEquals("https://a.com/2", currentUrl(s), "within 5 s of the end");
        // A stale report about the previous item is ignored.
        server.advance(2_000);
        owner.send(C2SPacket.Report.ended(s.id(), first));
        assertEquals("https://a.com/2", currentUrl(s));
    }

    @Test
    void endedReportForUnknownDurationAdvances() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(-1, "https://a.com/1", "https://a.com/2")));
        server.advance(30_000);
        owner.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
        assertEquals("https://a.com/2", currentUrl(s));
    }

    @Test
    void errorFromOwnerSkipsAfterThreeSeconds() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        owner.send(C2SPacket.Report.error(s.id(), s.currentItem(), "403"));
        assertEquals(PlayState.ERROR, owner.last(S2CPacket.Playback.class).state().state());
        server.advance(2_000);
        server.tick();
        assertEquals(0, s.queueIndex());
        server.advance(1_000);
        server.tick();
        assertEquals("https://a.com/2", currentUrl(s));
        assertEquals(List.of("https://a.com/2"), s.queue().stream().map(QueueItem::url).toList(),
                "the failed item left the queue");
        assertEquals(PlayState.PLAYING, s.state());
    }

    @Test
    void errorNeedsMajorityOfViewers() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        FakeClient v1 = server.joinModded("V1", 0, 64, 0);
        FakeClient v2 = server.joinModded("V2", 0, 64, 0);
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        v1.send(C2SPacket.Report.error(s.id(), s.currentItem(), "x"));
        assertEquals(PlayState.PLAYING, s.state(), "1 of 3 viewers is not a majority");
        v2.send(C2SPacket.Report.error(s.id(), s.currentItem(), "x"));
        assertEquals(PlayState.ERROR, s.state(), "2 of 3 viewers");
    }

    @Test
    void metadataFillsUnknownFields() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        server.core().engine().add(org.chubur.mineTV.server.core.Actor.CONSOLE, s, -1,
                List.of(org.chubur.mineTV.server.playback.PlaybackEngine.NewItem.url("https://youtu.be/xyz")), false);
        QueueItem stored = s.queue().getFirst();
        assertEquals("", stored.title());
        assertEquals(-1, stored.durationMs());
        assertEquals(SourceType.YOUTUBE, stored.sourceType());
        owner.clear();
        owner.send(C2SPacket.Report.metadata(s.id(), stored.itemId(), "Video", 120_000, SourceType.YOUTUBE));
        QueueItem updated = owner.last(S2CPacket.QueueState.class).items().getFirst();
        assertEquals("Video", updated.title());
        assertEquals(120_000, updated.durationMs());
        // A second report does not overwrite known metadata.
        owner.clear();
        owner.send(C2SPacket.Report.metadata(s.id(), stored.itemId(), "Other", 5, SourceType.DIRECT));
        assertTrue(owner.all(S2CPacket.QueueState.class).isEmpty());
    }

    // ---------------------------------------------------------------- LOCAL mode

    @Test
    void localModeIgnoresTimelineControlAndAdvancesOnOwnerEnded() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        FakeClient viewer = server.joinModded("Viewer", 0, 64, 0);
        owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_MODE, PlaybackMode.LOCAL));
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        long rev = s.playback().revision();
        viewer.clear();
        viewer.send(C2SPacket.Control.simple(s.id(), ControlAction.PAUSE));
        viewer.send(C2SPacket.Control.seek(s.id(), 5));
        assertTrue(viewer.inbox().isEmpty(), "ignored, no Denied");
        assertEquals(rev, s.playback().revision());

        // no server-side advance at the known duration in LOCAL
        server.advance(120_000);
        server.tick();
        assertEquals(0, s.queueIndex());

        viewer.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
        assertEquals(0, s.queueIndex(), "owner is watching: wait for the owner");
        owner.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
        assertEquals("https://a.com/2", currentUrl(s));
        assertEquals(s.currentItem(), viewer.last(S2CPacket.Playback.class).state().itemId(), "everyone switches");
    }

    @Test
    void localFallbackAllViewersEnded() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_MODE, PlaybackMode.LOCAL));
        owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
        server.move(owner, 5000, 64, 5000); // owner leaves the range
        FakeClient v1 = server.joinModded("V1", 0, 64, 0);
        FakeClient v2 = server.joinModded("V2", 0, 64, 0);
        v1.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
        assertEquals(0, s.queueIndex());
        v2.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
        assertEquals("https://a.com/2", currentUrl(s));
    }

    @Test
    void localFallbackFirstViewerAndNever() {
        for (LocalAutoplayFallback fallback : LocalAutoplayFallback.values()) {
            FakeServer server = new FakeServer(ServerConfig.testDefaults().withLocalAutoplayFallback(fallback));
            FakeClient owner = server.joinModded("Owner", 0, 64, 0);
            Screen s = server.createWall(owner);
            owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_MODE, PlaybackMode.LOCAL));
            owner.send(C2SPacket.QueueEdit.add(s.id(), -1, items(60_000, "https://a.com/1", "https://a.com/2")));
            server.core().sessions().close(owner.uuid()); // owner offline
            FakeClient v1 = server.joinModded("V1", 0, 64, 0);
            server.joinModded("V2", 0, 64, 0);
            v1.send(C2SPacket.Report.ended(s.id(), s.currentItem()));
            String expected = fallback == LocalAutoplayFallback.FIRST_VIEWER_ENDED ? "https://a.com/2"
                    : "https://a.com/1";
            assertEquals(expected, currentUrl(s), fallback.name());
        }
    }

    // ---------------------------------------------------------------- tracking & limits

    @Test
    void trackingRangeAddsAndRemoves() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        FakeClient v = server.joinModded("V", 0, 64, 0);
        v.clear();
        server.move(v, 0, 64, 10 + 128 + 2);
        assertEquals(s.id(), v.last(S2CPacket.ScreenRemove.class).screenId());
        v.clear();
        server.move(v, 0, 64, 10 + 128);
        assertEquals(s.id(), v.last(S2CPacket.ScreenFull.class).screen().screenId());
        assertNotNull(v.last(S2CPacket.QueueState.class));
        v.clear();
        server.core().screens().delete(org.chubur.mineTV.server.core.Actor.CONSOLE, s);
        assertEquals(s.id(), v.last(S2CPacket.ScreenRemove.class).screenId());
    }

    @Test
    void controlIsRateLimited() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        Screen s = server.createWall(owner);
        owner.clear();
        for (int i = 0; i < 30; i++) {
            owner.send(C2SPacket.Control.withEnum(s.id(), ControlAction.SET_LOOP, LoopMode.ALL));
        }
        long limited = owner.all(S2CPacket.Denied.class).stream()
                .filter(d -> d.reasonTranslationKey().equals(ReasonKeys.RATE_LIMITED)).count();
        assertTrue(limited >= 15, "most of 30 instant packets exceed 10/s, got " + limited);
    }

    @Test
    void screenLimitAndOverlap() {
        FakeServer server = new FakeServer();
        FakeClient owner = server.joinModded("Owner", 0, 64, 0);
        server.limit(owner.uuid(), 1);
        server.createWall(owner);
        var actor = org.chubur.mineTV.server.core.Actor.player(owner.uuid(), owner.name());
        var res = server.core().screens().create(actor, null, FakeServer.WORLD,
                org.chubur.mineTV.server.screen.Cuboid.of(100, 64, 0, 101, 64, 0), org.chubur.mineTV.protocol.type.Facing.UP, 0);
        assertEquals(ReasonKeys.SEL_LIMIT, res.result().reason());
        server.limit(owner.uuid(), 5);
        res = server.core().screens().create(actor, null, FakeServer.WORLD,
                org.chubur.mineTV.server.screen.Cuboid.of(2, 65, 10, 2, 70, 10), org.chubur.mineTV.protocol.type.Facing.UP, 0);
        assertEquals(ReasonKeys.SEL_OVERLAP, res.result().reason());
    }

    @Test
    void clientSettingIsNotAcceptedFromClients() {
        // S2C-only ids sent by a client (e.g. 0x08) are unknown in the C2S direction and ignored.
        FakeServer server = new FakeServer();
        FakeClient c = server.joinModded("A", 0, 64, 0);
        c.clear();
        byte[] raw = new PacketBuffer().writeVarInt(0x08).writeBool(false).writeVarInt(0).writeString("80", 64)
                .toByteArray();
        c.sendRaw(raw);
        assertTrue(c.inbox().isEmpty());
    }
}
