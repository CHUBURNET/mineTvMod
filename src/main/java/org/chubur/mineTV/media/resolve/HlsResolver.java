package org.chubur.mineTV.media.resolve;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.chubur.mineTV.media.MediaTitles;
import org.chubur.mineTV.media.hls.HlsPlaylist;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioKind;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioTrack;
import org.chubur.mineTV.media.resolve.ResolvedMedia.SubtitleTrack;
import org.chubur.mineTV.media.resolve.ResolvedMedia.VideoVariant;
import org.chubur.mineTV.protocol.type.SourceType;

/**
 * HLS (MOD_PROMPT §3): parses the master playlist itself (variants with BANDWIDTH, RESOLUTION, FRAME-RATE,
 * NAME; audio and subtitle renditions) and looks at one media playlist to tell live from VOD and to get the
 * duration. Also used by the Twitch and YouTube-live resolvers for their manifests.
 */
public final class HlsResolver {

    private HlsResolver() {
    }

    /** Resolves an HLS URL (master or media playlist). */
    public static ResolvedMedia resolve(String url, String title, SourceType type, Map<String, String> headers,
                                        long expiresAtMs) throws IOException, InterruptedException {
        String text = Http.getText(url, headers);
        if (!HlsPlaylist.isPlaylist(text)) {
            throw new IOException("not an HLS playlist");
        }
        return fromText(url, text, title, type, headers, expiresAtMs);
    }

    static ResolvedMedia fromText(String url, String text, String title, SourceType type,
                                  Map<String, String> headers, long expiresAtMs)
            throws IOException, InterruptedException {
        URI base = URI.create(url);
        String name = title == null || title.isEmpty() ? MediaTitles.fromUrl(url) : title;
        if (!HlsPlaylist.isMaster(text)) {
            HlsPlaylist.Media media = HlsPlaylist.parseMedia(text, base);
            VideoVariant only = new VideoVariant(0, 0, 0, 0, "", url, false, null, true, null);
            return new ResolvedMedia(name, durationOf(media), type, List.of(only), List.of(), List.of(),
                    expiresAtMs, List.of(), headers, liveSegmentMs(media),
                    liveEdgeLagMs(media, System.currentTimeMillis()));
        }
        HlsPlaylist.Master master = HlsPlaylist.parseMaster(text, base);
        HlsPlaylist.Media probe = probe(master, headers);
        long probedAtMs = System.currentTimeMillis();
        ResolvedMedia m = fromMaster(master, name, type, headers, expiresAtMs,
                probe == null ? -1 : durationOf(probe));
        long seg = probe == null ? 0 : liveSegmentMs(probe);
        return seg == 0 ? m : new ResolvedMedia(m.title(), m.durationMs(), m.sourceType(), m.variants(),
                m.audioTracks(), m.subtitles(), m.expiresAtMs(), m.playlist(), m.httpHeaders(), seg,
                liveEdgeLagMs(probe, probedAtMs));
    }

    /**
     * @param nowMs local wall clock right after the playlist was loaded
     * @return how long before {@code nowMs} the newest segment of a live playlist ended by its PDT, 0 for VOD, a
     *         playlist without {@code EXT-X-PROGRAM-DATE-TIME} or a PDT in the future
     */
    public static long liveEdgeLagMs(HlsPlaylist.Media media, long nowMs) {
        if (!media.live() || media.segments().isEmpty() || !media.hasProgramDateTime()) {
            return 0;
        }
        HlsPlaylist.Segment last = media.segments().getLast();
        if (last.pdtMs() == Long.MIN_VALUE) {
            return 0;
        }
        return Math.max(0, nowMs - (last.pdtMs() + last.durationUs() / 1000));
    }

    /**
     * The live latency a stream is shown at: the configured target, at least three segments, and far enough
     * behind the newest published segment ({@code edgeLagMs}, rounded up to whole segments, plus two segments of
     * headroom) that the target always lies inside the playlist window. The rounding keeps clients that measured
     * slightly different lags on the same value in most cases.
     *
     * @param targetMs  the client's {@code liveLatencyTarget}
     * @param segmentMs typical segment duration (0 unknown)
     * @param edgeLagMs lag of the playlist edge behind the clock the target is computed from (0 unknown)
     */
    public static long liveLatencyMs(long targetMs, long segmentMs, long edgeLagMs) {
        long latency = Math.max(targetMs, 3 * segmentMs);
        if (edgeLagMs > 0) {
            long step = segmentMs > 0 ? segmentMs : 1000;
            long rounded = (edgeLagMs + step - 1) / step * step;
            latency = Math.max(latency, rounded + 2 * step);
        }
        return latency;
    }

    /**
     * @return the median segment duration of a live media playlist in ms (0 for VOD or an empty playlist). The
     *         median ignores the odd short segment at a discontinuity (ad break, stream restart).
     */
    public static long liveSegmentMs(HlsPlaylist.Media media) {
        if (!media.live() || media.segments().isEmpty()) {
            return 0;
        }
        long[] d = media.segments().stream().mapToLong(s -> s.durationUs() / 1000).sorted().toArray();
        return d[d.length / 2];
    }

    /** Builds the model from a parsed master playlist; {@code durationMs} from a probed media playlist. */
    public static ResolvedMedia fromMaster(HlsPlaylist.Master master, String title, SourceType type,
                                           Map<String, String> headers, long expiresAtMs, long durationMs) {
        List<AudioTrack> audio = new ArrayList<>();
        for (HlsPlaylist.Rendition r : master.renditions()) {
            if (!r.type().equals("AUDIO")) {
                continue;
            }
            String lang = r.language() == null ? "" : r.language().toLowerCase(Locale.ROOT);
            AudioKind kind = r.descriptive() ? AudioKind.DESCRIPTIVE : AudioKind.UNKNOWN;
            audio.add(new AudioTrack(r.groupId() + "/" + r.name(), lang, r.name(), kind, r.isDefault(),
                    r.uri() == null ? null : r.uri().toString(), r.groupId(), groupAudioCodec(master, r.groupId()),
                    0, true));
        }
        List<VideoVariant> variants = new ArrayList<>();
        for (HlsPlaylist.Variant v : master.variants()) {
            boolean audioOnly = v.height() == 0 && v.codecs() != null && !v.codecs().isEmpty()
                    && !hasVideoCodec(v.codecs());
            if (audioOnly) {
                continue; // audio-only variant (e.g. Twitch "audio_only")
            }
            // separate audio when the group has renditions with their own playlist
            boolean separate = false;
            if (v.audioGroup() != null) {
                for (AudioTrack t : audio) {
                    if (v.audioGroup().equals(t.group()) && t.url() != null) {
                        separate = true;
                        break;
                    }
                }
            }
            variants.add(new VideoVariant(v.width(), v.height(), v.frameRate(), v.bandwidth(),
                    videoCodec(v.codecs()), v.uri().toString(), separate, v.audioGroup(), true, v.name()));
        }
        List<SubtitleTrack> subs = new ArrayList<>();
        for (HlsPlaylist.Rendition r : master.renditions()) {
            if (r.type().equals("SUBTITLES") && r.uri() != null) {
                subs.add(new SubtitleTrack(r.language() == null ? "" : r.language().toLowerCase(Locale.ROOT),
                        r.name(), false, r.uri().toString(), "hls-webvtt"));
            }
        }
        return new ResolvedMedia(title, durationMs, type, List.copyOf(variants), List.copyOf(audio),
                List.copyOf(subs), expiresAtMs, List.of(), headers);
    }

    /** Fetches one media playlist (the first variant) to tell live from VOD and to get the duration. */
    private static HlsPlaylist.Media probe(HlsPlaylist.Master master, Map<String, String> headers)
            throws IOException, InterruptedException {
        if (master.variants().isEmpty()) {
            return null;
        }
        String u = master.variants().getFirst().uri().toString();
        return HlsPlaylist.parseMedia(Http.getText(u, headers), URI.create(u));
    }

    static long durationOf(HlsPlaylist.Media media) {
        return media.live() ? ResolvedMedia.LIVE : media.totalDurationUs() / 1000;
    }

    /** The audio codec the variants referencing {@code group} declare (CODECS minus the video codec). */
    private static String groupAudioCodec(HlsPlaylist.Master master, String group) {
        for (HlsPlaylist.Variant v : master.variants()) {
            if (group.equals(v.audioGroup()) && v.codecs() != null) {
                for (String c : v.codecs().split(",")) {
                    String s = c.strip();
                    if (!s.isEmpty() && !hasVideoCodec(s)) {
                        return s;
                    }
                }
            }
        }
        return "";
    }

    private static boolean hasVideoCodec(String codecs) {
        for (String c : codecs.split(",")) {
            String s = c.strip().toLowerCase(Locale.ROOT);
            if (s.startsWith("avc") || s.startsWith("hvc") || s.startsWith("hev") || s.startsWith("vp")
                    || s.startsWith("av01") || s.startsWith("dvh")) {
                return true;
            }
        }
        return false;
    }

    private static String videoCodec(String codecs) {
        if (codecs == null) {
            return "";
        }
        for (String c : codecs.split(",")) {
            String s = c.strip();
            if (hasVideoCodec(s)) {
                return s;
            }
        }
        return "";
    }
}
