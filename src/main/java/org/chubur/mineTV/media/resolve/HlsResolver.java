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
            long at = System.currentTimeMillis();
            HlsPlaylist.Media media = HlsPlaylist.parseMedia(text, base);
            VideoVariant only = new VideoVariant(0, 0, 0, 0, "", url, false, null, true, null);
            return new ResolvedMedia(name, durationOf(media), type, List.of(only), List.of(), List.of(),
                    expiresAtMs, List.of(), headers, liveSegmentMs(media),
                    publishDelayMs(url, headers, media, at));
        }
        HlsPlaylist.Master master = HlsPlaylist.parseMaster(text, base);
        String probeUrl = master.variants().isEmpty() ? null : master.variants().getFirst().uri().toString();
        HlsPlaylist.Media probe = probeUrl == null ? null
                : HlsPlaylist.parseMedia(Http.getText(probeUrl, headers), URI.create(probeUrl));
        long probedAtMs = System.currentTimeMillis();
        ResolvedMedia m = fromMaster(master, name, type, headers, expiresAtMs,
                probe == null ? -1 : durationOf(probe));
        long seg = probe == null ? 0 : liveSegmentMs(probe);
        return seg == 0 ? m : new ResolvedMedia(m.title(), m.durationMs(), m.sourceType(), m.variants(),
                m.audioTracks(), m.subtitles(), m.expiresAtMs(), m.playlist(), m.httpHeaders(), seg,
                publishDelayMs(probeUrl, headers, probe, probedAtMs));
    }

    /** Poll interval while waiting for the next segment ({@link #publishDelayMs}). */
    static final long PUBLISH_POLL_MS = 200;

    /**
     * The publication delay of a live playlist: how long after its PDT end a segment appears, on the local clock
     * (add the server clock offset to compare with server time). One snapshot only bounds it — the newest
     * segment may have appeared just now or a segment ago — so when the snapshot shows a playlist more than one
     * segment late, the playlist is polled until the next segment appears and the delay is taken at that moment
     * (within half a poll interval plus the request time): the same for every client, whenever it looks.
     *
     * @param first   the playlist as loaded at {@code firstAt}
     * @return the delay in ms; the snapshot lag when it is under one segment + 1 s (the stream is not late, the
     *         value does not change the latency), or when no new segment came within two segments + 2 s; 0 for
     *         VOD or without PDT
     */
    public static long publishDelayMs(String url, Map<String, String> headers, HlsPlaylist.Media first, long firstAt)
            throws IOException, InterruptedException {
        long lag = liveEdgeLagMs(first, firstAt);
        long seg = liveSegmentMs(first);
        if (lag < seg + 1000 || url == null) {
            return lag;
        }
        long lastSeq = first.segments().getLast().sequence();
        long prevAt = firstAt;
        long deadline = firstAt + Math.min(2 * seg + 2000, 15_000);
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(PUBLISH_POLL_MS);
            HlsPlaylist.Media m = HlsPlaylist.parseMedia(Http.getText(url, headers), URI.create(url));
            long at = System.currentTimeMillis();
            if (!m.segments().isEmpty() && m.segments().getLast().sequence() > lastSeq
                    && m.segments().getLast().pdtMs() != Long.MIN_VALUE) {
                HlsPlaylist.Segment s = m.segments().getLast();
                return Math.max(0, (prevAt + at) / 2 - (s.pdtMs() + s.durationUs() / 1000));
            }
            prevAt = at;
        }
        return lag;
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
