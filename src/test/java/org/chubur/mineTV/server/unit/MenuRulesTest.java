package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.chubur.mineTV.config.PersonalSettings;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.protocol.Batching;
import org.chubur.mineTV.protocol.Bits;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.type.ClientSettingKey;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.QueueOp;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.ui.MenuRules;
import org.junit.jupiter.api.Test;

class MenuRulesTest {

    @Test
    void timelineControlsFollowModePermissionAndLive() {
        int none = 0;
        int control = Bits.CAN_CONTROL;
        assertNull(MenuRules.timelineBlock(control, PlaybackMode.SHARED, true, false, true));
        assertEquals(MenuRules.NO_PERMISSION, MenuRules.timelineBlock(none, PlaybackMode.SHARED, true, false, true));
        // BROADCAST: nobody, LOCAL: everybody (own position)
        assertEquals(MenuRules.BROADCAST, MenuRules.timelineBlock(Bits.ALL, PlaybackMode.BROADCAST, true, false, true));
        assertNull(MenuRules.timelineBlock(none, PlaybackMode.LOCAL, true, false, true));
        // live: no pause/seek/speed, but PLAY stays
        assertEquals(MenuRules.LIVE, MenuRules.timelineBlock(Bits.ALL, PlaybackMode.SHARED, true, true, true));
        assertNull(MenuRules.timelineBlock(Bits.ALL, PlaybackMode.SHARED, true, true, false));
        assertEquals(MenuRules.NOTHING_PLAYING, MenuRules.timelineBlock(Bits.ALL, PlaybackMode.SHARED, false, false, true));
        assertNull(MenuRules.queueBlock(Bits.CAN_EDIT_QUEUE));
        assertEquals(MenuRules.NO_PERMISSION, MenuRules.queueBlock(Bits.CAN_CONTROL));
        assertNull(MenuRules.settingsBlock(Bits.CAN_EDIT_SETTINGS));
        assertEquals(MenuRules.NO_PERMISSION, MenuRules.lockBlock(Bits.CAN_EDIT_SETTINGS));
        assertNull(MenuRules.deleteBlock(Bits.CAN_DELETE));
    }

    @Test
    void formatting() {
        assertEquals("0:00", MenuRules.time(0));
        assertEquals("1:05", MenuRules.time(65_400));
        assertEquals("1:01:01", MenuRules.time(3_661_000));
        assertEquals("--:--", MenuRules.time(-1));
        assertEquals("1×", MenuRules.speed(1f));
        assertEquals("1.25×", MenuRules.speed(1.25f));
        assertEquals("0.5×", MenuRules.speed(0.5f));
        assertEquals(1.25f, MenuRules.nextSpeed(1f));
        assertEquals(0.25f, MenuRules.nextSpeed(2f));
        assertEquals(0.5f, MenuRules.nextSpeed(0.3f));
        assertEquals(50_000, MenuRules.seekTarget(0.5, 100_000));
        assertEquals(100_000, MenuRules.seekTarget(1.2, 100_000));
        assertEquals(0, MenuRules.seekTarget(0.5, -1));
    }

    @Test
    void playlistImportFitsTheLimitAndThePacketSize() {
        List<ResolvedMedia.PlaylistEntry> entries = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            entries.add(new ResolvedMedia.PlaylistEntry("https://www.youtube.com/watch?v=vid" + String.format("%08d", i),
                    "Видео номер " + i + " — ".repeat(20), 60_000 + i));
        }
        List<QueueItem> items = MenuRules.playlistItems(entries, 200);
        assertEquals(200, items.size());
        assertEquals(SourceType.YOUTUBE, items.getFirst().sourceType());
        assertTrue(items.getFirst().title().length() <= 256);
        UUID screen = UUID.randomUUID();
        List<C2SPacket.QueueEdit> append = Batching.addBatches(screen, -1, items, false);
        List<C2SPacket.QueueEdit> replace = Batching.addBatches(screen, -1, items, true);
        assertTrue(append.size() > 1, "titles this long need several packets");
        int total = 0;
        for (C2SPacket.QueueEdit p : append) {
            assertTrue(Batching.encodedSize(p) <= Protocol.MAX_C2S_BYTES);
            assertEquals(QueueOp.ADD, p.op());
            total += p.items().size();
        }
        assertEquals(200, total);
        assertEquals(QueueOp.REPLACE_ALL, replace.getFirst().op());
        assertTrue(replace.stream().skip(1).allMatch(p -> p.op() == QueueOp.ADD));
    }

    @Test
    void clientSettingValuesFollowTheProtocolFormats() {
        PersonalSettings.Entry e = new PersonalSettings.Entry();
        assertTrue(PersonalSettings.apply(e, ClientSettingKey.VOLUME, "150"));
        assertEquals(150, e.volume);
        assertFalse(PersonalSettings.apply(e, ClientSettingKey.VOLUME, "201"));
        assertFalse(PersonalSettings.apply(e, ClientSettingKey.VOLUME, "loud"));
        assertEquals(150, e.volume);
        assertTrue(PersonalSettings.apply(e, ClientSettingKey.QUALITY, "720P60"));
        assertEquals("720p60", e.quality);
        assertFalse(PersonalSettings.apply(e, ClientSettingKey.QUALITY, "hd"));
        assertTrue(PersonalSettings.apply(e, ClientSettingKey.SUBTITLES, "pt-BR"));
        assertEquals("pt-br", e.subtitles);
        assertTrue(PersonalSettings.apply(e, ClientSettingKey.SUBTITLES, "off"));
        assertFalse(PersonalSettings.apply(e, ClientSettingKey.SUBTITLES, "default"));
        assertTrue(PersonalSettings.apply(e, ClientSettingKey.AUDIO_TRACK, "default"));
        assertFalse(PersonalSettings.apply(e, ClientSettingKey.AUDIO_TRACK, "русский"));
        assertFalse(PersonalSettings.apply(e, ClientSettingKey.LOCAL_PLAY, ""));
    }
}
