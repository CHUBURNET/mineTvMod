package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.chubur.mineTV.media.resolve.ResolveException;
import org.chubur.mineTV.media.resolve.VideoCodecs;
import org.chubur.mineTV.media.resolve.twitch.TwitchResolver;
import org.chubur.mineTV.media.resolve.twitch.TwitchUrl;
import org.chubur.mineTV.protocol.type.SourceType;
import org.junit.jupiter.api.Test;

class TwitchUrlTest {

    private static void is(String url, SourceType type, String id) {
        assertEquals(new TwitchUrl(type, id), TwitchUrl.parse(url), url);
    }

    @Test
    void channels() {
        is("https://www.twitch.tv/Shroud", SourceType.TWITCH_LIVE, "shroud");
        is("https://twitch.tv/xqc/", SourceType.TWITCH_LIVE, "xqc");
        is("https://m.twitch.tv/some_user?referrer=raid", SourceType.TWITCH_LIVE, "some_user");
        is("https://player.twitch.tv/?channel=Foo&parent=example.com", SourceType.TWITCH_LIVE, "foo");
    }

    @Test
    void vods() {
        is("https://www.twitch.tv/videos/2312345678", SourceType.TWITCH_VOD, "2312345678");
        is("https://www.twitch.tv/videos/2312345678?t=1h2m3s", SourceType.TWITCH_VOD, "2312345678");
        is("https://player.twitch.tv/?video=v2312345678&parent=x", SourceType.TWITCH_VOD, "2312345678");
    }

    @Test
    void clips() {
        is("https://clips.twitch.tv/FunnyClipSlug-AbC_123", SourceType.TWITCH_CLIP, "FunnyClipSlug-AbC_123");
        is("https://www.twitch.tv/somebody/clip/FunnyClipSlug-x?filter=clips", SourceType.TWITCH_CLIP,
                "FunnyClipSlug-x");
        is("https://clips.twitch.tv/embed?clip=Slug_1&parent=x", SourceType.TWITCH_CLIP, "Slug_1");
    }

    @Test
    void rejectsOthers() {
        assertThrows(IllegalArgumentException.class, () -> TwitchUrl.parse("https://www.youtube.com/watch?v=x"));
        assertThrows(IllegalArgumentException.class, () -> TwitchUrl.parse("https://www.twitch.tv/"));
        assertThrows(IllegalArgumentException.class, () -> TwitchUrl.parse("https://www.twitch.tv/videos/abc"));
        assertThrows(IllegalArgumentException.class, () -> TwitchUrl.parse("https://www.twitch.tv/bad.name"));
    }

    @Test
    void refusalsMapToTheirOwnMessages() {
        assertEquals(ResolveException.SUBSCRIBERS_ONLY, TwitchResolver.forbiddenKey("UNAUTHORIZED_ENTITLEMENTS"));
        assertEquals(ResolveException.REGION, TwitchResolver.forbiddenKey("GEOBLOCKED RU"));
        assertEquals(ResolveException.REGION, TwitchResolver.forbiddenKey("forbidden"));
    }

    @Test
    void usherGetsOnlyDecodableCodecs() {
        try {
            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264));
            assertEquals("h264", TwitchResolver.supportedCodecs());
            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264, VideoCodecs.HEVC, VideoCodecs.AV1));
            assertEquals("h265,h264", TwitchResolver.supportedCodecs(), "AV1 is not asked for (libaom too slow)");
        } finally {
            VideoCodecs.setDecodable(java.util.Set.of(VideoCodecs.H264, VideoCodecs.HEVC, VideoCodecs.VP8,
                    VideoCodecs.VP9, VideoCodecs.AV1));
        }
    }
}
