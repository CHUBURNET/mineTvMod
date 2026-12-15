package org.chubur.mineTV.media.subtitle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class SubtitleTest {

    @Test
    void webVttCuesAndStyling() {
        String vtt = """
                WEBVTT
                Kind: captions
                Language: en

                STYLE
                ::cue { color: yellow }

                1
                00:00:01.000 --> 00:00:03.500 align:start position:0%
                <c.colorE5E5E5>Hello</c><00:00:01.500><c> world</c>

                00:01:02,250 --> 00:01:04.000
                Line one
                &lt;two&gt; &amp; more

                NOTE a comment
                00:00:05.000 --> 00:00:04.000
                backwards cue is dropped
                """;
        WebVtt.Parsed p = WebVtt.parse(vtt);
        assertFalse(p.hasMap());
        assertEquals(2, p.cues().size());
        assertEquals(new SubtitleCue(1_000_000, 3_500_000, "Hello world"), p.cues().get(0));
        assertEquals(62_250_000, p.cues().get(1).startUs());
        assertEquals("Line one\n<two> & more", p.cues().get(1).text());
        assertEquals(3_723_400_000L, WebVtt.time("01:02:03.4"));
        assertEquals(-1, WebVtt.time("garbage"));
    }

    @Test
    void hlsTimestampMapMovesCuesOntoTheMediaTimeline() {
        // segment cue at local 0:10 with the TS clock at 900000 ticks (10 s) for local 0, stream starting at 10 s
        String vtt = "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\n\n00:00:10.000 --> 00:00:12.000\nHi\n";
        WebVtt.Parsed p = WebVtt.parse(vtt);
        assertTrue(p.hasMap());
        assertEquals(10_000_000, p.mpegtsUs());
        List<SubtitleCue> onMedia = p.onMediaTimeline(10_000_000);
        assertEquals(10_000_000, onMedia.getFirst().startUs()); // 10 s local + 10 s TS − 10 s start
        // the common 1.4 s TS offset: the stream starts at 1.4 s and the map says so too
        WebVtt.Parsed q = WebVtt.parse("WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:126000\n\n"
                + "00:00:05.000 --> 00:00:06.000\nx\n");
        assertEquals(5_000_000, q.onMediaTimeline(1_400_000).getFirst().startUs());
    }

    @Test
    void packetTextOfContainerCodecs() {
        assertEquals("Bold line\nsecond", SubtitleText.fromPacket("subrip",
                "<b>Bold</b> line\r\nsecond".getBytes(StandardCharsets.UTF_8)));
        byte[] body = "Привет".getBytes(StandardCharsets.UTF_8);
        byte[] movText = new byte[body.length + 2 + 4];
        movText[1] = (byte) body.length;
        System.arraycopy(body, 0, movText, 2, body.length);
        assertEquals("Привет", SubtitleText.fromPacket("mov_text", movText));
        assertEquals("Top\nbottom", SubtitleText.fromPacket("ass",
                "3,0,Default,,0,0,0,,{\\an8}Top\\Nbottom".getBytes(StandardCharsets.UTF_8)));
        assertNull(SubtitleText.fromPacket("hdmv_pgs_subtitle", new byte[]{1, 2}));
        // bidi marks, zero-width space and BOM would show as hex boxes in the Minecraft font
        assertEquals("Ого, они падают", SubtitleText.clean("\u202B\u200EОго,\u200B они падают\u202C\uFEFF"));
        assertEquals("", SubtitleText.fromPacket("mov_text", new byte[]{0}));
    }

    @Test
    void timelineShowsActiveCuesDedupedAndLimited() {
        SubtitleTimeline t = new SubtitleTimeline();
        t.add(new SubtitleCue(5_000_000, 6_000_000, "later"));
        t.add(new SubtitleCue(1_000_000, 3_000_000, "first"));
        t.add(new SubtitleCue(1_000_000, 3_000_000, "first")); // repeated by an overlapping segment
        t.add(new SubtitleCue(2_000_000, 4_000_000, "a\nb\nc"));
        t.add(new SubtitleCue(7_000_000, 7_000_000, "empty duration"));
        assertEquals(3, t.size());
        assertEquals(List.of("first"), t.linesAt(1_500_000));
        assertEquals(List.of("a", "b", "c"), t.linesAt(2_500_000)); // 4 lines → the newest 3
        assertEquals(List.of(), t.linesAt(4_500_000));
        assertEquals(List.of("later"), t.linesAt(5_000_000));
        t.clear();
        assertEquals(List.of(), t.linesAt(5_500_000));
    }

    record Track(String lang, boolean auto) {
    }

    @Test
    void pickPrefersExactManualTracks() {
        List<Track> tracks = List.of(new Track("en", true), new Track("en", false), new Track("pt-br", false),
                new Track("ru", true));
        assertNull(SubtitlePick.choose(tracks, "off", Track::lang, Track::auto));
        assertEquals(new Track("en", false), SubtitlePick.choose(tracks, "en", Track::lang, Track::auto));
        assertEquals(new Track("en", false), SubtitlePick.choose(tracks, "en-us", Track::lang, Track::auto));
        assertEquals(new Track("pt-br", false), SubtitlePick.choose(tracks, "pt", Track::lang, Track::auto));
        assertEquals(new Track("ru", true), SubtitlePick.choose(tracks, "ru", Track::lang, Track::auto));
        assertNull(SubtitlePick.choose(tracks, "de", Track::lang, Track::auto));
    }

    @Test
    void hlsSegmentsLoadAroundThePositionNearestFirst() {
        long[] starts = {0, 6_000_000, 12_000_000, 18_000_000, 24_000_000};
        boolean[] loaded = new boolean[5];
        long end = 30_000_000;
        assertEquals(2, SubtitleLoader.nextSegment(starts, loaded, end, 13_000_000));
        loaded[2] = true;
        int n = SubtitleLoader.nextSegment(starts, loaded, end, 13_000_000);
        assertTrue(n == 1 || n == 3);
        java.util.Arrays.fill(loaded, true);
        assertEquals(-1, SubtitleLoader.nextSegment(starts, loaded, end, 13_000_000));
        // far window: only segments within 10 s behind / 60 s ahead
        long[] many = new long[100];
        for (int i = 0; i < many.length; i++) {
            many[i] = i * 6_000_000L;
        }
        boolean[] none = new boolean[100];
        int count = 0;
        while (SubtitleLoader.nextSegment(many, none, 600_000_000, 300_000_000) >= 0) {
            none[SubtitleLoader.nextSegment(many, none, 600_000_000, 300_000_000)] = true;
            count++;
        }
        assertTrue(count >= 11 && count <= 13, "window size " + count);
    }
}
