package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Map;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.resolve.HlsResolver;
import org.chubur.mineTV.media.resolve.Http;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolveException;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolverService;
import org.chubur.mineTV.protocol.type.SourceType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Twitch cases of the M5 verification table. Needs the internet ({@code -Dminetv.test.network=true}). The live
 * case runs only with {@code -Dminetv.tw.live=<url>}; the clip case defaults to a clip of the most watched stream
 * ({@code -Dminetv.tw.clip=<url>} overrides it). The VOD case runs only with {@code -Dminetv.tw.vod=<url>}, so it does not depend on who is live.
 */
class TwitchNetworkTest {

    private static String liveLogin;

    @BeforeAll
    static void load() throws Exception {
        NetworkMediaTest.load();
        liveLogin = topLiveLogin();
    }

    static void report(String name, String result) {
        System.out.println("[net] Twitch " + name + " | " + result);
    }

    /** The login of the most watched live stream (test fixture only; the mod never browses Twitch). */
    private static String topLiveLogin() throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("query", "query { streams(first: 1) { edges { node { broadcaster { login } } } } }");
        String text = Http.postJson("https://gql.twitch.tv/gql", body.toString(),
                Map.of("Client-ID", "kimne78kx3ncx6brgo4mv6wki5h1ko"));
        return JsonParser.parseString(text).getAsJsonObject().getAsJsonObject("data").getAsJsonObject("streams")
                .getAsJsonArray("edges").get(0).getAsJsonObject().getAsJsonObject("node")
                .getAsJsonObject("broadcaster").get("login").getAsString();
    }

    /** A clip of the live channel from the last week, or null. */
    private static String clipOf(String login) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("query", "query { user(login: \"" + login + "\") { "
                + "clips(first: 1, criteria: { period: LAST_WEEK }) { edges { node { slug } } } } }");
        String text = Http.postJson("https://gql.twitch.tv/gql", body.toString(),
                Map.of("Client-ID", "kimne78kx3ncx6brgo4mv6wki5h1ko"));
        JsonObject user = JsonParser.parseString(text).getAsJsonObject().getAsJsonObject("data")
                .getAsJsonObject("user");
        return user.getAsJsonObject("clips").getAsJsonArray("edges").isEmpty() ? null
                : user.getAsJsonObject("clips").getAsJsonArray("edges").get(0).getAsJsonObject()
                        .getAsJsonObject("node").get("slug").getAsString();
    }

    static String describe(ResolvedMedia m) {
        StringBuilder b = new StringBuilder();
        for (ResolvedMedia.VideoVariant v : m.variants()) {
            b.append(b.isEmpty() ? "" : " ").append(v.name() != null ? v.name() : v.label());
        }
        return String.format("'%s' %s, variants [%s], expires in %d min", m.title(),
                m.live() ? "LIVE" : (m.durationMs() / 1000) + " s", b,
                m.expiresAtMs() == 0 ? -1 : (m.expiresAtMs() - System.currentTimeMillis()) / 60_000);
    }

    /**
     * A live channel given with {@code -Dminetv.tw.live=https://www.twitch.tv/<login>} (skipped without it): resolves,
     * plays at the latency the mod uses ({@link HlsResolver#liveLatencyMs}, which also covers channels whose
     * playlist edge lags their PDT, e.g. fMP4 Enhanced Broadcasting channels) and must show pictures.
     */
    @Test
    void liveStream() throws Exception {
        String url = System.getProperty("minetv.tw.live", "").strip();
        assumeTrue(!url.isEmpty(), "Twitch live case skipped: pass -Dminetv.tw.live=https://www.twitch.tv/<login>");
        long t0 = System.nanoTime();
        ResolvedMedia m = ResolverService.resolveNow(url);
        report("live: resolved", describe(m) + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms, segment "
                + m.liveSegmentMs() + " ms, playlist edge lag " + m.liveEdgeLagMs() + " ms");
        assertTrue(m.live());
        assertEquals(SourceType.TWITCH_LIVE, m.sourceType());
        PlaybackPlan plan = PlaybackPlan.choose(m, "auto", "default", 1080);
        assertNotNull(plan);
        long latency = HlsResolver.liveLatencyMs(8_000, m.liveSegmentMs(), m.liveEdgeLagMs());
        long epoch = System.currentTimeMillis() / 3_600_000 * 3_600_000 - 3_600_000;
        long ms = Long.getLong("minetv.tw.liveMs", 20_000);
        long target = (System.currentTimeMillis() - latency - epoch) * 1000;
        NetworkMediaTest.Run r = NetworkMediaTest.play(new MediaPlayer.Source(plan.videoUrl(), plan.audioUrl(), true,
                epoch, System::currentTimeMillis, plan.headers()), target, true, ms);
        long expected = (System.currentTimeMillis() - latency - epoch) * 1000;
        report("live: played", plan.variant().name() + " [" + plan.variant().codec() + "], latency " + latency
                + " ms, first frame PDT " + java.time.Instant.ofEpochMilli(epoch + r.firstPtsUs() / 1000)
                + ", clock vs target " + (r.lastClockUs() - expected) / 1000 + " ms; " + r.format());
        assertTrue(r.frames() > ms / 1000 * 20);
    }

    @Test
    void vod() throws Exception {
        // A fixed VOD only: whoever is live right now may have no archive, which made the case flaky.
        String url = System.getProperty("minetv.tw.vod", "").strip();
        assumeTrue(!url.isEmpty(), "Twitch VOD case skipped: pass -Dminetv.tw.vod=https://www.twitch.tv/videos/<id>");
        ResolvedMedia m = ResolverService.resolveNow(url);
        report("vod: resolved", describe(m));
        assertEquals(SourceType.TWITCH_VOD, m.sourceType());
        PlaybackPlan plan = PlaybackPlan.choose(m, "auto", "default", 1080);
        NetworkMediaTest.Run r = NetworkMediaTest.play(NetworkMediaTest.sourceOf(plan), 60_000_000L, false, 8_000);
        report("vod: played", plan.variant().name() + " from 60 s, first frame " + r.firstPtsUs() / 1000 + " ms; "
                + r.format());
        assertTrue(r.frames() > 100);
        assertTrue(Math.abs(r.firstPtsUs() - 60_000_000L) < 1_000_000L);
    }

    @Test
    void clip() throws Exception {
        String url = System.getProperty("minetv.tw.clip");
        if (url == null) {
            String slug = clipOf(liveLogin);
            assertNotNull(slug, liveLogin + " has no clip; pass -Dminetv.tw.clip");
            url = "https://clips.twitch.tv/" + slug;
        }
        ResolvedMedia m = ResolverService.resolveNow(url);
        report("clip: resolved", describe(m));
        assertEquals(SourceType.TWITCH_CLIP, m.sourceType());
        PlaybackPlan plan = PlaybackPlan.choose(m, "auto", "default", 1080);
        NetworkMediaTest.Run r = NetworkMediaTest.play(NetworkMediaTest.sourceOf(plan), 0, false, 6_000);
        report("clip: played", plan.variant().name() + "; " + r.format());
        assertTrue(r.frames() > 100);
    }

    @Test
    void offlineAndMissingGiveClearErrors() {
        for (String[] c : new String[][] {
                {"offline", System.getProperty("minetv.tw.offline", "https://www.twitch.tv/twitch"),
                        ResolveException.NOT_LIVE},
                {"missing VOD", "https://www.twitch.tv/videos/1", ResolveException.UNAVAILABLE},
                {"missing clip", "https://clips.twitch.tv/ThisClipDoesNotExistMineTV", ResolveException.UNAVAILABLE}}) {
            try {
                ResolvedMedia m = ResolverService.resolveNow(c[1]);
                report(c[0], "resolved: " + describe(m));
            } catch (ResolveException e) {
                report(c[0], e.key() + " — " + e.getMessage());
            } catch (Exception e) {
                report(c[0], "unexpected " + e);
            }
        }
    }
}
