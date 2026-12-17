package org.chubur.mineTV.media.resolve.twitch;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.chubur.mineTV.media.resolve.HlsResolver;
import org.chubur.mineTV.media.resolve.Http;
import org.chubur.mineTV.media.resolve.ResolveException;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.VideoCodecs;
import org.chubur.mineTV.protocol.type.SourceType;

/**
 * Twitch (MOD_PROMPT §3), through the public web GQL endpoint the Twitch site itself uses: playback access
 * tokens for live channels and VODs (then the {@code usher.ttvnw.net} HLS master playlist) and the clip access
 * token for clips. Unofficial, so every failure maps to a clear {@link ResolveException}.
 *
 * <p>Ads are not touched: the HLS playlists are played as delivered, including the ad segments Twitch
 * stitches in behind {@code EXT-X-DISCONTINUITY} (the live HLS feed handles the timestamp jumps).
 */
public final class TwitchResolver {

    private static final String GQL = "https://gql.twitch.tv/gql";
    /** The public client id of the Twitch web player. */
    private static final String CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko";
    private static final String DEVICE_ID = UUID.randomUUID().toString().replace("-", "");

    private static final String TOKEN_QUERY = """
            query PlaybackAccessToken($login: String!, $isLive: Boolean!, $vodID: ID!, $isVod: Boolean!) {
              streamPlaybackAccessToken(channelName: $login, params: {platform: "web", playerBackend: "mediaplayer", playerType: "site"}) @include(if: $isLive) {
                value signature
              }
              videoPlaybackAccessToken(id: $vodID, params: {platform: "web", playerBackend: "mediaplayer", playerType: "site"}) @include(if: $isVod) {
                value signature
              }
            }""";
    private static final String STREAM_QUERY = """
            query MineTVStream($login: String!) {
              user(login: $login) { displayName stream { id title type } }
            }""";
    private static final String VIDEO_QUERY = """
            query MineTVVideo($id: ID!) {
              video(id: $id) { title lengthSeconds owner { displayName } }
            }""";
    private static final String CLIP_QUERY = """
            query MineTVClip($slug: ID!) {
              clip(slug: $slug) {
                title durationSeconds broadcaster { displayName }
                playbackAccessToken(params: {platform: "web", playerBackend: "mediaplayer", playerType: "site"}) { value signature }
                videoQualities { quality frameRate sourceURL }
              }
            }""";

    private TwitchResolver() {
    }

    public static ResolvedMedia resolve(String url) throws IOException, InterruptedException {
        TwitchUrl target;
        try {
            target = TwitchUrl.parse(url);
        } catch (IllegalArgumentException e) {
            throw new ResolveException(ResolveException.UNAVAILABLE, e.getMessage());
        }
        try {
            return switch (target.type()) {
                case TWITCH_LIVE -> live(target.id());
                case TWITCH_VOD -> vod(target.id());
                default -> clip(target.id());
            };
        } catch (ResolveException e) {
            throw e;
        } catch (Http.StatusException e) {
            throw new ResolveException(ResolveException.FAILED, "Twitch: " + e.getMessage(), e);
        } catch (IOException | RuntimeException e) {
            throw new ResolveException(ResolveException.FAILED, "Twitch: " + e, e);
        }
    }

    private static ResolvedMedia live(String login) throws IOException, InterruptedException {
        JsonObject user = data(gql(STREAM_QUERY, vars("login", login))).getAsJsonObject().get("user") instanceof
                JsonObject u ? u : null;
        if (user == null) {
            throw new ResolveException(ResolveException.UNAVAILABLE, "Twitch channel '" + login + "' not found");
        }
        JsonObject stream = user.get("stream") instanceof JsonObject s ? s : null;
        if (stream == null) {
            throw new ResolveException(ResolveException.NOT_LIVE, login + " is offline");
        }
        String name = str(user, "displayName", login);
        String title = str(stream, "title", "");
        Token token = token(login, true);
        String master = "https://usher.ttvnw.net/api/channel/hls/" + login + ".m3u8?" + common()
                + "&sig=" + token.signature() + "&token=" + enc(token.value());
        ResolvedMedia m = usher(master, title.isEmpty() ? name : name + " — " + title, SourceType.TWITCH_LIVE,
                token.expiresAtMs());
        if (!m.live()) {
            throw new ResolveException(ResolveException.NOT_LIVE, login + " is not live");
        }
        return m;
    }

    private static ResolvedMedia vod(String id) throws IOException, InterruptedException {
        JsonObject video = data(gql(VIDEO_QUERY, vars("id", id))).getAsJsonObject().get("video") instanceof
                JsonObject v ? v : null;
        if (video == null) {
            throw new ResolveException(ResolveException.UNAVAILABLE, "Twitch VOD " + id + " not found");
        }
        String owner = video.get("owner") instanceof JsonObject o ? str(o, "displayName", "") : "";
        String title = str(video, "title", "VOD " + id);
        Token token = token(id, false);
        String master = "https://usher.ttvnw.net/vod/" + id + ".m3u8?" + common()
                + "&nauthsig=" + token.signature() + "&nauth=" + enc(token.value());
        return usher(master, owner.isEmpty() ? title : owner + " — " + title, SourceType.TWITCH_VOD,
                token.expiresAtMs());
    }

    private static ResolvedMedia clip(String slug) throws IOException, InterruptedException {
        JsonObject clip = data(gql(CLIP_QUERY, vars("slug", slug))).getAsJsonObject().get("clip") instanceof
                JsonObject c ? c : null;
        if (clip == null) {
            throw new ResolveException(ResolveException.UNAVAILABLE, "Twitch clip '" + slug + "' not found");
        }
        JsonObject tok = clip.get("playbackAccessToken") instanceof JsonObject t ? t : null;
        JsonArray qualities = clip.get("videoQualities") instanceof JsonArray a ? a : new JsonArray();
        if (tok == null || qualities.isEmpty()) {
            throw new ResolveException(ResolveException.NOTHING_PLAYABLE, "Twitch clip has no playable files");
        }
        Token token = new Token(str(tok, "value", ""), str(tok, "signature", ""));
        List<ResolvedMedia.VideoVariant> variants = new ArrayList<>();
        for (JsonElement e : qualities) {
            JsonObject q = e.getAsJsonObject();
            String src = str(q, "sourceURL", "");
            int height;
            try {
                height = Integer.parseInt(str(q, "quality", "0"));
            } catch (NumberFormatException ex) {
                height = 0;
            }
            if (src.isEmpty()) {
                continue;
            }
            double fps = q.get("frameRate") instanceof JsonElement f && !f.isJsonNull() ? f.getAsDouble() : 0;
            String signed = src + (src.contains("?") ? "&" : "?") + "sig=" + token.signature()
                    + "&token=" + enc(token.value());
            variants.add(new ResolvedMedia.VideoVariant(0, height, fps, 0, "avc1", signed, false, null, false,
                    height + "p" + (fps > 30.5 ? Math.round(fps) : "")));
        }
        if (variants.isEmpty()) {
            throw new ResolveException(ResolveException.NOTHING_PLAYABLE, "Twitch clip has no playable files");
        }
        variants.sort(Comparator.comparingInt(ResolvedMedia.VideoVariant::height).reversed());
        String by = clip.get("broadcaster") instanceof JsonObject b ? str(b, "displayName", "") : "";
        String title = str(clip, "title", slug);
        long durationMs = clip.get("durationSeconds") instanceof JsonElement d && !d.isJsonNull()
                ? Math.round(d.getAsDouble() * 1000) : -1;
        return new ResolvedMedia(by.isEmpty() ? title : by + " — " + title, durationMs, SourceType.TWITCH_CLIP,
                List.copyOf(variants), List.of(), List.of(), token.expiresAtMs(), List.of(), Map.of());
    }

    /** Fetches and parses the usher master playlist, mapping its refusals to user-facing errors. */
    private static ResolvedMedia usher(String master, String title, SourceType type, long expiresAtMs)
            throws IOException, InterruptedException {
        try {
            return HlsResolver.resolve(master, title, type, Map.of(), expiresAtMs);
        } catch (Http.StatusException e) {
            if (e.status() == 404) {
                throw new ResolveException(type == SourceType.TWITCH_LIVE ? ResolveException.NOT_LIVE
                        : ResolveException.UNAVAILABLE, "usher: HTTP 404", e);
            }
            if (e.status() == 403) {
                // subscriber-only VODs and geo-blocked channels; the body does not say which reliably
                throw new ResolveException(type == SourceType.TWITCH_VOD ? ResolveException.SUBSCRIBERS_ONLY
                        : ResolveException.REGION, "usher: HTTP 403", e);
            }
            throw e;
        }
    }

    private static String common() {
        return "allow_source=true&allow_audio_only=true&fast_bread=true&playlist_include_framerate=true"
                + "&player=twitchweb&p=" + (int) (Math.random() * 999_999) + "&supported_codecs=" + supportedCodecs();
    }

    /**
     * The {@code supported_codecs} usher gets: H.264 always, HEVC (Enhanced Broadcasting) when the loaded FFmpeg
     * decodes it. AV1 is not asked for: the bundled build decodes it only with libaom, too slow for live 1080p60
     * in software, and usher still lists H.264 renditions next to HEVC ones.
     */
    public static String supportedCodecs() {
        return VideoCodecs.decodable("hvc1") ? "h265,h264" : "h264";
    }

    /** Access token for a live channel ({@code live}) or a VOD. */
    private static Token token(String id, boolean live) throws IOException, InterruptedException {
        JsonObject v = new JsonObject();
        v.addProperty("login", live ? id : "");
        v.addProperty("isLive", live);
        v.addProperty("vodID", live ? "" : id);
        v.addProperty("isVod", !live);
        JsonObject d = data(gql(TOKEN_QUERY, v)).getAsJsonObject();
        JsonElement t = d.get(live ? "streamPlaybackAccessToken" : "videoPlaybackAccessToken");
        if (!(t instanceof JsonObject o)) {
            throw new ResolveException(live ? ResolveException.NOT_LIVE : ResolveException.UNAVAILABLE,
                    "Twitch gave no playback token");
        }
        Token token = new Token(str(o, "value", ""), str(o, "signature", ""));
        String forbidden = token.forbiddenReason();
        if (forbidden != null) {
            throw new ResolveException(forbiddenKey(forbidden), "Twitch refused playback: " + forbidden);
        }
        return token;
    }

    /**
     * Error key for a token's refusal: entitlement reasons ({@code UNAUTHORIZED_ENTITLEMENTS}, sub-only streams)
     * mean subscribers only; geo-blocks and anything else are reported as region restrictions.
     */
    public static String forbiddenKey(String reason) {
        String r = reason.toUpperCase(java.util.Locale.ROOT);
        return r.contains("ENTITLEMENT") || r.contains("SUB") ? ResolveException.SUBSCRIBERS_ONLY
                : ResolveException.REGION;
    }

    private static JsonObject gql(String query, JsonObject variables) throws IOException, InterruptedException {
        JsonObject body = new JsonObject();
        body.addProperty("query", query);
        body.add("variables", variables);
        String text = Http.postJson(GQL, body.toString(), Map.of("Client-ID", CLIENT_ID, "Device-ID", DEVICE_ID,
                "Accept-Language", "en-US"));
        JsonObject r = JsonParser.parseString(text).getAsJsonObject();
        if (r.get("errors") instanceof JsonArray errs && !errs.isEmpty()
                && !(r.get("data") instanceof JsonObject)) {
            String msg = errs.get(0).getAsJsonObject().has("message")
                    ? errs.get(0).getAsJsonObject().get("message").getAsString() : errs.toString();
            throw new ResolveException(ResolveException.FAILED, "Twitch GQL: " + msg);
        }
        return r;
    }

    private static JsonElement data(JsonObject response) throws ResolveException {
        if (!(response.get("data") instanceof JsonObject d)) {
            throw new ResolveException(ResolveException.FAILED, "Twitch GQL: no data");
        }
        return d;
    }

    private static JsonObject vars(String key, String value) {
        JsonObject v = new JsonObject();
        v.addProperty(key, value);
        return v;
    }

    private static String str(JsonObject o, String key, String def) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? def : e.getAsString();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** A playback access token: the signed JSON {@code value} and its signature. */
    record Token(String value, String signature) {

        /** @return the token's {@code expires} (epoch seconds in the JSON value) as epoch ms, 0 if absent */
        long expiresAtMs() {
            try {
                JsonObject o = JsonParser.parseString(value).getAsJsonObject();
                JsonElement e = o.get("expires");
                return e == null || e.isJsonNull() ? 0 : e.getAsLong() * 1000;
            } catch (RuntimeException ex) {
                return 0;
            }
        }

        /** @return why the token forbids playback (geo-block, blackout), or null when it allows it */
        String forbiddenReason() {
            try {
                JsonObject o = JsonParser.parseString(value).getAsJsonObject();
                if (o.get("authorization") instanceof JsonObject a && a.has("forbidden")
                        && a.get("forbidden").getAsBoolean()) {
                    String r = a.has("reason") && !a.get("reason").isJsonNull() ? a.get("reason").getAsString() : "";
                    String geo = o.has("geoblock_reason") && !o.get("geoblock_reason").isJsonNull()
                            ? o.get("geoblock_reason").getAsString() : "";
                    String why = (r + " " + geo).strip();
                    return why.isEmpty() ? "forbidden" : why;
                }
                return null;
            } catch (RuntimeException ex) {
                return null;
            }
        }
    }
}
