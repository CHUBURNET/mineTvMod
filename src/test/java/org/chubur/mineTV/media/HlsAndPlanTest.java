package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.chubur.mineTV.media.hls.HlsPlaylist;
import org.chubur.mineTV.media.resolve.HlsResolver;
import org.chubur.mineTV.media.resolve.LiveLatency;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioKind;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioTrack;
import org.chubur.mineTV.media.resolve.ResolvedMedia.VideoVariant;
import org.chubur.mineTV.media.resolve.VideoCodecs;
import org.chubur.mineTV.protocol.type.SourceType;
import org.junit.jupiter.api.Test;

/** M5: HLS playlist parsing (fragments of real public playlists) and variant/audio choice (PROTOCOL §10.2). */
class HlsAndPlanTest {

    private static final URI APPLE = URI.create(
            "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8");

    private static final String APPLE_MASTER = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-INDEPENDENT-SEGMENTS

            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=2168183,BANDWIDTH=2177116,CODECS="avc1.640020,mp4a.40.2",RESOLUTION=960x540,FRAME-RATE=60.000,CLOSED-CAPTIONS="cc1",AUDIO="aud1",SUBTITLES="sub1"
            v5/prog_index.m3u8
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=7968416,BANDWIDTH=8001098,CODECS="avc1.64002a,mp4a.40.2",RESOLUTION=1920x1080,FRAME-RATE=60.000,CLOSED-CAPTIONS="cc1",AUDIO="aud1",SUBTITLES="sub1"
            v9/prog_index.m3u8
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=3168702,BANDWIDTH=3216424,CODECS="avc1.640020,mp4a.40.2",RESOLUTION=1280x720,FRAME-RATE=60.000,CLOSED-CAPTIONS="cc1",AUDIO="aud1",SUBTITLES="sub1"
            v6/prog_index.m3u8
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=895755,BANDWIDTH=902298,CODECS="avc1.64001e,mp4a.40.2",RESOLUTION=640x360,FRAME-RATE=30.000,CLOSED-CAPTIONS="cc1",AUDIO="aud1",SUBTITLES="sub1"
            v3/prog_index.m3u8
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=2390686,BANDWIDTH=2399619,CODECS="avc1.640020,ac-3",RESOLUTION=960x540,FRAME-RATE=60.000,CLOSED-CAPTIONS="cc1",AUDIO="aud2",SUBTITLES="sub1"
            v5/prog_index.m3u8
            #EXT-X-I-FRAME-STREAM-INF:AVERAGE-BANDWIDTH=183689,BANDWIDTH=187492,CODECS="avc1.64002a",RESOLUTION=1920x1080,URI="v7/iframe_index.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud1",LANGUAGE="en",NAME="English",AUTOSELECT=YES,DEFAULT=YES,CHANNELS="2",URI="a1/prog_index.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud2",LANGUAGE="en",NAME="English",AUTOSELECT=YES,DEFAULT=YES,CHANNELS="6",URI="a2/prog_index.m3u8"
            #EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID="cc1",LANGUAGE="en",NAME="English",AUTOSELECT=YES,DEFAULT=YES,INSTREAM-ID="CC1"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="sub1",LANGUAGE="en",NAME="English",AUTOSELECT=YES,DEFAULT=YES,FORCED=NO,URI="s1/en/prog_index.m3u8"
            """;

    private static final String ELEPHANTS_MASTER = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="French",FORCED=NO,AUTOSELECT=YES,URI="french/ed.m3u8",LANGUAGE="fr"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="media/b160000-english.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",LANGUAGE="sp",NAME="Spanish",DEFAULT=NO,AUTOSELECT=YES,URI="media/b160000-spanish.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",LANGUAGE="en",NAME="Commentary (eng)",DEFAULT=NO,AUTOSELECT=NO,URI="media/b160000-commentary.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2962000,NAME="Main",CODECS="avc1.66.30",RESOLUTION=1280x720,AUDIO="aac",SUBTITLES="subs"
            media/b2962000.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=688000,NAME="Main",CODECS="avc1.66.30",RESOLUTION=448x252,AUDIO="aac",SUBTITLES="subs"
            media/b688000.m3u8
            """;

    /** Twitch-style master: variant names through EXT-X-MEDIA TYPE=VIDEO, audio-only variant, muxed audio. */
    private static final String TWITCH_MASTER = """
            #EXTM3U
            #EXT-X-TWITCH-INFO:NODE="video-edge",MANIFEST-NODE-TYPE="weaver_cluster"
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="chunked",NAME="1080p60 (source)",AUTOSELECT=YES,DEFAULT=YES
            #EXT-X-STREAM-INF:BANDWIDTH=8534030,RESOLUTION=1920x1080,CODECS="avc1.4D402A,mp4a.40.2",VIDEO="chunked",FRAME-RATE=60.000
            https://video-weaver.example/v1/playlist/chunked.m3u8
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="720p60",NAME="720p60",AUTOSELECT=YES,DEFAULT=YES
            #EXT-X-STREAM-INF:BANDWIDTH=3422999,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="720p60",FRAME-RATE=60.000
            https://video-weaver.example/v1/playlist/720p60.m3u8
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="audio_only",NAME="audio_only",AUTOSELECT=NO,DEFAULT=NO
            #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2",VIDEO="audio_only"
            https://video-weaver.example/v1/playlist/audio_only.m3u8
            """;

    /** Live media playlist (Unified Streaming style) with one PDT tag, an ad break and a second PDT. */
    private static final String LIVE_MEDIA = """
            #EXTM3U
            #EXT-X-VERSION:4
            #EXT-X-MEDIA-SEQUENCE:936103612
            #EXT-X-TARGETDURATION:2
            #EXT-X-PROGRAM-DATE-TIME:2026-12-15T07:15:33.120000Z
            #EXTINF:1.92, no desc
            live-936103612.ts
            #EXTINF:1.92, no desc
            live-936103613.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-PROGRAM-DATE-TIME:2026-12-15T07:15:36.960Z
            #EXTINF:2.000,Amazon|ad
            ad-1.ts
            #EXTINF:2.000,
            ad-2.ts
            """;

    @Test
    void appleMasterVariantsRenditionsAndSeparateAudio() throws Exception {
        HlsPlaylist.Master m = HlsPlaylist.parseMaster(APPLE_MASTER, APPLE);
        assertEquals(5, m.variants().size(), "I-frame playlists are not variants");
        HlsPlaylist.Variant v1080 = m.variants().get(1);
        assertEquals(1920, v1080.width());
        assertEquals(1080, v1080.height());
        assertEquals(60.0, v1080.frameRate());
        assertEquals(8001098, v1080.bandwidth());
        assertEquals("aud1", v1080.audioGroup());
        assertEquals(APPLE.resolve("v9/prog_index.m3u8"), v1080.uri());
        assertEquals(2, m.group("AUDIO", null).size());
        assertEquals(APPLE.resolve("a1/prog_index.m3u8"), m.group("AUDIO", "aud1").getFirst().uri());

        ResolvedMedia r = HlsResolver.fromMaster(m, "bipbop", SourceType.HLS, Map.of(), 0, 600_000);
        assertEquals(5, r.variants().size());
        assertTrue(r.variants().stream().allMatch(VideoVariant::videoOnly), "every group has URI renditions");
        assertEquals(1, r.subtitles().size());
        assertEquals("en", r.subtitles().getFirst().language());

        PlaybackPlan p = PlaybackPlan.choose(r, "auto", "default", 1080);
        assertNotNull(p);
        assertEquals(1080, p.variant().height());
        assertEquals(APPLE.resolve("v9/prog_index.m3u8").toString(), p.videoUrl());
        assertEquals(APPLE.resolve("a1/prog_index.m3u8").toString(), p.audioUrl(), "AAC group of the variant");
        assertFalse(p.live());

        PlaybackPlan p720 = PlaybackPlan.choose(r, "720p", "default", 1080);
        assertEquals(720, p720.variant().height());
        PlaybackPlan cap = PlaybackPlan.choose(r, "auto", "default", 540);
        assertEquals(540, cap.variant().height(), "decode cap");
        assertEquals("avc1.640020", cap.variant().codec(), "first variant of the height: AAC group (aud1)");
    }

    @Test
    void elephantsDreamAudioLanguages() {
        URI base = URI.create("https://playertest.longtailvideo.com/adaptive/elephants_dream_v4/index.m3u8");
        ResolvedMedia r = HlsResolver.fromMaster(HlsPlaylist.parseMaster(ELEPHANTS_MASTER, base), "ed",
                SourceType.HLS, Map.of(), 0, 653_000);
        assertEquals(3, r.audioTracks().size());
        PlaybackPlan def = PlaybackPlan.choose(r, "auto", "default", 1080);
        assertEquals("English", def.audio().name(), "DEFAULT=YES track");
        PlaybackPlan sp = PlaybackPlan.choose(r, "auto", "sp", 1080);
        assertEquals("Spanish", sp.audio().name());
        assertEquals(base.resolve("media/b160000-spanish.m3u8").toString(), sp.audioUrl());
        PlaybackPlan unknown = PlaybackPlan.choose(r, "auto", "ru", 1080);
        assertEquals("English", unknown.audio().name(), "missing language falls back to the default track");
        assertEquals(720, def.variant().height());
        assertEquals("Main", def.variant().name());
    }

    @Test
    void twitchMasterNamesAndAudioOnlyVariant() {
        URI base = URI.create("https://usher.ttvnw.net/api/channel/hls/somechannel.m3u8");
        HlsPlaylist.Master m = HlsPlaylist.parseMaster(TWITCH_MASTER, base);
        assertEquals(3, m.variants().size());
        assertEquals("1080p60 (source)", m.variants().getFirst().name(), "name from EXT-X-MEDIA TYPE=VIDEO");
        ResolvedMedia r = HlsResolver.fromMaster(m, "live", SourceType.TWITCH_LIVE, Map.of(), 0, ResolvedMedia.LIVE);
        assertEquals(2, r.variants().size(), "audio_only is not a video variant");
        assertTrue(r.live());
        PlaybackPlan p = PlaybackPlan.choose(r, "auto", "default", 1080);
        assertEquals(1080, p.variant().height());
        assertNull(p.audioUrl(), "muxed audio");
        assertTrue(p.live());
        assertEquals(720, PlaybackPlan.choose(r, "720p60", "default", 1080).variant().height());
        assertEquals(720, PlaybackPlan.choose(r, "900p", "default", 1080).variant().height(), "nearest lower");
        assertEquals(720, PlaybackPlan.choose(r, "144p", "default", 1080).variant().height(),
                "no lower height: the lowest available");
    }

    @Test
    void liveMediaPlaylistProgramDateTimeAndDiscontinuity() {
        URI base = URI.create("https://demo.example/live.isml/live.m3u8");
        HlsPlaylist.Media m = HlsPlaylist.parseMedia(LIVE_MEDIA, base);
        assertTrue(m.live());
        assertEquals(2_000_000, m.targetDurationUs());
        assertEquals(4, m.segments().size());
        HlsPlaylist.Segment s0 = m.segments().get(0);
        HlsPlaylist.Segment s1 = m.segments().get(1);
        HlsPlaylist.Segment ad = m.segments().get(2);
        HlsPlaylist.Segment ad2 = m.segments().get(3);
        assertEquals(936103612L, s0.sequence());
        assertEquals(936103613L, s1.sequence());
        long t0 = HlsPlaylistTestHelper.epoch("2026-12-15T07:15:33.120Z");
        assertEquals(t0, s0.pdtMs());
        assertTrue(s0.pdtTagged());
        assertEquals(t0 + 1920, s1.pdtMs(), "derived: previous PDT + EXTINF");
        assertFalse(s1.pdtTagged());
        assertTrue(ad.discontinuity());
        assertEquals(1, ad.discontinuitySequence());
        assertEquals(HlsPlaylistTestHelper.epoch("2026-12-15T07:15:36.960Z"), ad.pdtMs());
        assertEquals(ad.pdtMs() + 2000, ad2.pdtMs());
        assertEquals(base.resolve("ad-1.ts"), ad.uri());
        assertEquals(1_920_000, s0.durationUs());
        assertTrue(m.hasProgramDateTime());
    }

    @Test
    void vodMediaPlaylistWithInitSectionAndByteRanges() {
        String text = """
                #EXTM3U
                #EXT-X-TARGETDURATION:6
                #EXT-X-MEDIA-SEQUENCE:1
                #EXT-X-PLAYLIST-TYPE:VOD
                #EXT-X-MAP:URI="main.mp4",BYTERANGE="719@0"
                #EXTINF:6.00000,\t
                #EXT-X-BYTERANGE:1508000@719
                main.mp4
                #EXTINF:6.00000,\t
                #EXT-X-BYTERANGE:1510244
                main.mp4
                #EXT-X-ENDLIST
                """;
        HlsPlaylist.Media m = HlsPlaylist.parseMedia(text, APPLE.resolve("v9/prog_index.m3u8"));
        assertFalse(m.live());
        assertEquals("VOD", m.playlistType());
        assertEquals(2, m.segments().size());
        assertEquals(APPLE.resolve("v9/main.mp4"), m.segments().get(0).map());
        assertEquals(1508000, m.segments().get(0).byteRange()[0]);
        assertEquals(719, m.segments().get(0).byteRange()[1]);
        assertEquals(1508719, m.segments().get(1).byteRange()[1], "offset continues after the previous range");
        assertEquals(12_000_000, m.totalDurationUs());
        assertFalse(m.hasProgramDateTime());
        assertEquals(Long.MIN_VALUE, m.segments().get(0).pdtMs());
    }

    @Test
    void attributeListsWithQuotedCommas() {
        HlsPlaylist.Master m = HlsPlaylist.parseMaster("""
                #EXTM3U
                #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="en",CHARACTERISTICS="public.accessibility.transcribes-spoken-dialog, public.accessibility.describes-music-and-sound",URI="subtitles/eng/prog_index.m3u8"
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="AD",LANGUAGE="en",CHARACTERISTICS="public.accessibility.describes-video",URI="ad.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=263851,CODECS="mp4a.40.2, avc1.4d400d",RESOLUTION=416x234,AUDIO="a",SUBTITLES="subs"
                gear1/prog_index.m3u8
                """, URI.create("https://h.example/x/master.m3u8"));
        assertEquals("subtitles/eng/prog_index.m3u8",
                URI.create("https://h.example/x/").relativize(m.group("SUBTITLES", "subs").getFirst().uri()).toString());
        assertEquals("mp4a.40.2, avc1.4d400d", m.variants().getFirst().codecs());
        assertTrue(m.group("AUDIO", "a").getFirst().descriptive());
    }

    @Test
    void audioChoiceRules() {
        AudioTrack orig = new AudioTrack("en.4", "en", "English original", AudioKind.ORIGINAL, false, "u1", null,
                "opus", 130_000, false);
        AudioTrack ruDub = new AudioTrack("ru.3", "ru", "Russian", AudioKind.DUBBED, false, "u2", null, "opus",
                128_000, false);
        AudioTrack ruDesc = new AudioTrack("ru.2", "ru", "Russian (descriptive)", AudioKind.DESCRIPTIVE, false,
                "u3", null, "opus", 140_000, false);
        AudioTrack ptBr = new AudioTrack("pt-br.3", "pt-br", "Portuguese (Brazil)", AudioKind.DUBBED, false, "u4",
                null, "opus", 128_000, false);
        VideoVariant v = new VideoVariant(1920, 1080, 30, 4_000_000, "avc1.640028", "v", true, null, false, null);
        ResolvedMedia m = new ResolvedMedia("t", 600_000, SourceType.YOUTUBE, List.of(v),
                List.of(ruDesc, orig, ruDub, ptBr), List.of(), 0, List.of(), Map.of());
        assertEquals(orig, PlaybackPlan.choose(m, "auto", "default", 1080).audio());
        assertEquals(ruDub, PlaybackPlan.choose(m, "auto", "ru", 1080).audio(), "dub preferred over description");
        assertEquals(ptBr, PlaybackPlan.choose(m, "auto", "pt", 1080).audio(), "primary subtag matches pt-br");
        assertEquals(ptBr, PlaybackPlan.choose(m, "auto", "PT-BR", 1080).audio(), "case-insensitive");
        assertEquals("u2", PlaybackPlan.choose(m, "auto", "ru", 1080).audioUrl());
    }

    @Test
    void youtubeLikeVariantChoice() {
        // 4K must be capped at 1080p; at 1080p prefer 60 fps, then the cheaper codec
        List<VideoVariant> vs = List.of(
                new VideoVariant(3840, 2160, 60, 20_000_000, "vp9", "4k", true, null, false, null),
                new VideoVariant(1920, 1080, 60, 4_000_000, "av01.0.09M.08", "1080av1", true, null, false, null),
                new VideoVariant(1920, 1080, 60, 5_000_000, "vp9", "1080vp9", true, null, false, null),
                new VideoVariant(1920, 1080, 30, 3_000_000, "avc1.640028", "1080avc30", true, null, false, null),
                new VideoVariant(640, 360, 30, 500_000, "avc1.42001E", "360muxed", false, null, false, null));
        AudioTrack a = new AudioTrack("a", "", "", AudioKind.UNKNOWN, true, "aud", null, "opus", 130_000, false);
        ResolvedMedia m = new ResolvedMedia("t", 1, SourceType.YOUTUBE, vs, List.of(a), List.of(), 0, List.of(),
                Map.of());
        assertEquals("1080vp9", PlaybackPlan.choose(m, "auto", "default", 1080).videoUrl());
        assertEquals("1080avc30", PlaybackPlan.choose(m, "1080p30", "default", 1080).videoUrl());
        assertEquals("360muxed", PlaybackPlan.choose(m, "480p", "default", 1080).videoUrl(), "nearest lower");
        assertNull(PlaybackPlan.choose(m, "480p", "default", 1080).audioUrl(), "muxed progressive stream");
        assertEquals("aud", PlaybackPlan.choose(m, "auto", "default", 1080).audioUrl());
    }

    @Test
    void verticalShortsUseTheShortSide() {
        List<VideoVariant> vs = List.of(
                new VideoVariant(2160, 3840, 30, 20_000_000, "vp9", "v2160", true, null, false, null),
                new VideoVariant(1080, 1920, 30, 4_000_000, "avc1.640028", "v1080", true, null, false, null),
                new VideoVariant(720, 1280, 30, 2_000_000, "avc1.4d401f", "v720", true, null, false, null),
                new VideoVariant(480, 854, 30, 1_000_000, "avc1.4d401e", "v480", true, null, false, null));
        AudioTrack a = new AudioTrack("a", "", "", AudioKind.UNKNOWN, true, "aud", null, "opus", 130_000, false);
        ResolvedMedia m = new ResolvedMedia("s", 1, SourceType.YOUTUBE, vs, List.of(a), List.of(), 0, List.of(),
                Map.of());
        assertEquals("1080p", vs.get(1).label());
        assertEquals("v1080", PlaybackPlan.choose(m, "auto", "default", 1080).videoUrl(), "cap on the short side");
        assertEquals("v720", PlaybackPlan.choose(m, "720p", "default", 1080).videoUrl());
    }

    @Test
    void liveSegmentDurationIsTheMedian() {
        String live = """
                #EXTM3U
                #EXT-X-TARGETDURATION:6
                #EXT-X-MEDIA-SEQUENCE:100
                #EXTINF:5.000,
                a.ts
                #EXTINF:5.000,
                b.ts
                #EXT-X-DISCONTINUITY
                #EXTINF:1.200,
                ad.ts
                #EXTINF:5.000,
                c.ts
                """;
        HlsPlaylist.Media m = HlsPlaylist.parseMedia(live, URI.create("https://h/x.m3u8"));
        assertEquals(5000, HlsResolver.liveSegmentMs(m), "the short ad segment does not count");
        HlsPlaylist.Media vod = HlsPlaylist.parseMedia(live + "#EXT-X-ENDLIST\n", URI.create("https://h/x.m3u8"));
        assertEquals(0, HlsResolver.liveSegmentMs(vod));
    }

    @Test
    void codecFamilies() {
        assertEquals(VideoCodecs.H264, VideoCodecs.family("avc1.64002A"));
        assertEquals(VideoCodecs.HEVC, VideoCodecs.family("hvc1.2.4.L153.B0"));
        assertEquals(VideoCodecs.HEVC, VideoCodecs.family("hev1.1.6.L120.90"));
        assertEquals(VideoCodecs.HEVC, VideoCodecs.family("dvh1.05.06"));
        assertEquals(VideoCodecs.AV1, VideoCodecs.family("av01.0.12M.10"));
        assertEquals(VideoCodecs.VP9, VideoCodecs.family("vp09.00.40.08"));
        assertEquals(VideoCodecs.VP9, VideoCodecs.family("vp9"));
        assertEquals("", VideoCodecs.family(""));
        assertEquals("", VideoCodecs.family(null));
        assertEquals("", VideoCodecs.family("mp4a.40.2"));
    }

    /** Twitch Enhanced Broadcasting: HEVC/AV1 renditions next to H.264 ones (a stintik-like master playlist). */
    private static final List<VideoVariant> ENHANCED = List.of(
            new VideoVariant(2560, 1440, 60, 9_000_000, "av01.0.12M.08", "1440av1", false, null, true, "1440p60"),
            new VideoVariant(2560, 1440, 60, 10_000_000, "hvc1.1.2.L150.90", "1440hevc", false, null, true, "1440p60"),
            new VideoVariant(1920, 1080, 60, 6_000_000, "hvc1.1.2.L123.90", "1080hevc", false, null, true, "1080p60"),
            new VideoVariant(1920, 1080, 60, 8_000_000, "avc1.64002A", "1080avc", false, null, true, "1080p60"),
            new VideoVariant(1280, 720, 60, 3_000_000, "avc1.4D401F", "720avc", false, null, true, "720p60"));

    private static String pick(String quality, int maxHeight) {
        ResolvedMedia m = new ResolvedMedia("t", ResolvedMedia.LIVE, SourceType.TWITCH_LIVE, ENHANCED, List.of(),
                List.of(), 0, List.of(), Map.of());
        return PlaybackPlan.choose(m, quality, "default", maxHeight).variant().url();
    }

    @Test
    void undecodableCodecsAreNeverChosen() {
        try {
            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264));
            assertEquals("1080avc", pick("auto", 2160));
            assertEquals("1080avc", pick("1440p60", 2160),
                    "1440p exists only in HEVC/AV1: the nearest decodable lower quality");
            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264, VideoCodecs.HEVC));
            assertEquals("1440hevc", pick("auto", 2160));
            assertEquals("1080avc", pick("auto", 1080),
                    "equal quality: H.264 over HEVC");
            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264, VideoCodecs.HEVC, VideoCodecs.AV1));
            assertEquals("1440hevc", pick("1440p60", 2160),
                    "equal quality: HEVC over AV1");

            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264));
            ResolvedMedia hevcOnly = new ResolvedMedia("t", ResolvedMedia.LIVE, SourceType.TWITCH_LIVE,
                    ENHANCED.subList(1, 3), List.of(), List.of(), 0, List.of(), Map.of());
            assertTrue(PlaybackPlan.undecodable(hevcOnly));
            assertNull(PlaybackPlan.choose(hevcOnly, "auto", "default", 1080));
            assertFalse(PlaybackPlan.undecodable(new ResolvedMedia("t", ResolvedMedia.LIVE,
                    SourceType.TWITCH_LIVE, ENHANCED, List.of(), List.of(), 0, List.of(), Map.of())));
        } finally {
            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264, VideoCodecs.HEVC, VideoCodecs.VP8,
                    VideoCodecs.VP9, VideoCodecs.AV1));
        }
    }

    @Test
    void liveEdgeLagFromTheNewestSegmentPdt() {
        String live = """
                #EXTM3U
                #EXT-X-TARGETDURATION:2
                #EXT-X-MEDIA-SEQUENCE:7
                #EXT-X-PROGRAM-DATE-TIME:2026-12-16T13:00:00.000Z
                #EXTINF:2.000,
                a.mp4
                #EXTINF:2.000,
                b.mp4
                """;
        HlsPlaylist.Media m = HlsPlaylist.parseMedia(live, URI.create("https://h/x.m3u8"));
        long edge = java.time.Instant.parse("2026-12-16T13:00:04Z").toEpochMilli();
        assertEquals(25_000, HlsResolver.liveEdgeLagMs(m, edge + 25_000), "stintik: the edge 25 s behind");
        assertEquals(0, HlsResolver.liveEdgeLagMs(m, edge - 500), "an edge ahead of the clock is no lag");
        HlsPlaylist.Media vod = HlsPlaylist.parseMedia(live + "#EXT-X-ENDLIST\n", URI.create("https://h/x.m3u8"));
        assertEquals(0, HlsResolver.liveEdgeLagMs(vod, edge + 25_000));
    }

    @Test
    void liveLatencyCoversThePublishDelayOnAFiveSecondGrid() {
        assertEquals(8_000, LiveLatency.required(8_000, 2_000, 0));
        assertEquals(18_000, LiveLatency.required(8_000, 6_000, 0), "three segments");
        assertEquals(8_000, LiveLatency.required(8_000, 2_000, 2_500), "a normal channel keeps the target");
        // stintik: 25 s delay + one 2 s segment + 1.5 s margin = 28.5 s → 30 s
        assertEquals(30_000, LiveLatency.required(8_000, 2_000, 25_000));
        // clients that measured 24.6–26.4 s (server-time error, poll granularity) agree
        for (long d = 24_600; d <= 26_400; d += 100) {
            assertEquals(30_000, LiveLatency.required(8_000, 2_000, d), "delay " + d);
        }
        assertEquals(35_000, LiveLatency.required(8_000, 2_000, 26_600));
        assertEquals(10_000, LiveLatency.required(8_000, 2_000, 5_000), "just above the target: next step");
        assertEquals(18_000, LiveLatency.required(8_000, 6_000, 10_000), "covered by three segments");
        assertEquals(20_000, LiveLatency.required(8_000, 6_000, 11_000), "a step above three segments");
    }

    @Test
    void chosenLatencyIsSticky() {
        assertEquals(30_000, LiveLatency.sticky(0, 30_000), "first choice");
        assertEquals(30_000, LiveLatency.sticky(30_000, 25_000), "a small drop keeps it");
        assertEquals(30_000, LiveLatency.sticky(30_000, 30_000));
        assertEquals(35_000, LiveLatency.sticky(30_000, 35_000), "grows when it must");
        assertEquals(20_000, LiveLatency.sticky(30_000, 20_000), "shrinks only by ≥ 10 s");
        assertEquals(8_000, LiveLatency.sticky(30_000, 8_000));
    }
}
