package org.chubur.mineTV.media.hls;

import java.net.URI;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HLS playlist parser (RFC 8216 subset used by players): master playlists (variants and {@code EXT-X-MEDIA}
 * renditions) and media playlists (segments with program date time, discontinuities, init sections).
 * Pure: no I/O. Relative URIs are resolved against the playlist URL.
 */
public final class HlsPlaylist {

    private HlsPlaylist() {
    }

    /** {@code EXT-X-STREAM-INF} entry. */
    public record Variant(URI uri, long bandwidth, int width, int height, double frameRate, String codecs,
                          String audioGroup, String subtitleGroup, String videoGroup, String name) {
    }

    /** {@code EXT-X-MEDIA} entry. */
    public record Rendition(String type, String groupId, String language, String name, boolean isDefault,
                            boolean autoselect, URI uri, String characteristics) {
        /** @return whether the rendition describes the video for blind users ({@code public.accessibility...}) */
        public boolean descriptive() {
            return characteristics != null && characteristics.contains("public.accessibility.describes-video");
        }
    }

    /** A master playlist. */
    public record Master(List<Variant> variants, List<Rendition> renditions) {
        /** @return renditions of one type ("AUDIO", "SUBTITLES", "VIDEO") in one group */
        public List<Rendition> group(String type, String groupId) {
            List<Rendition> out = new ArrayList<>();
            for (Rendition r : renditions) {
                if (r.type().equals(type) && (groupId == null || r.groupId().equals(groupId))) {
                    out.add(r);
                }
            }
            return out;
        }
    }

    /**
     * A media segment.
     *
     * @param sequence      media sequence number
     * @param durationUs    {@code EXTINF} duration
     * @param pdtMs         program date time (epoch ms) of the segment start: tagged, or derived from the
     *                      nearest tagged segment and the durations in between; {@link Long#MIN_VALUE} when the
     *                      playlist has no {@code EXT-X-PROGRAM-DATE-TIME} at all
     * @param pdtTagged     whether {@code pdtMs} comes from a tag on this segment
     * @param discontinuity whether {@code EXT-X-DISCONTINUITY} precedes the segment
     * @param discontinuitySequence discontinuity sequence number of the segment
     * @param map           init section ({@code EXT-X-MAP}), or null
     * @param byteRange     {@code {length, offset}} or null
     * @param encrypted     whether an {@code EXT-X-KEY} other than NONE applies
     */
    public record Segment(long sequence, URI uri, long durationUs, long pdtMs, boolean pdtTagged,
                          boolean discontinuity, long discontinuitySequence, URI map, long[] byteRange,
                          boolean encrypted) {
    }

    /** A media playlist. */
    public record Media(long targetDurationUs, long mediaSequence, boolean endList, String playlistType,
                        List<Segment> segments) {
        /** @return whether the playlist is live (no {@code EXT-X-ENDLIST}) */
        public boolean live() {
            return !endList;
        }

        /** @return whether any segment carries a program date time */
        public boolean hasProgramDateTime() {
            return !segments.isEmpty() && segments.getFirst().pdtMs() != Long.MIN_VALUE;
        }

        /** @return total duration of the listed segments */
        public long totalDurationUs() {
            long d = 0;
            for (Segment s : segments) {
                d += s.durationUs();
            }
            return d;
        }
    }

    /** @return whether the text is an HLS playlist ({@code #EXTM3U} first) */
    public static boolean isPlaylist(String text) {
        return text != null && text.stripLeading().startsWith("#EXTM3U");
    }

    /** @return whether the playlist is a master playlist */
    public static boolean isMaster(String text) {
        return text.contains("#EXT-X-STREAM-INF");
    }

    /** Parses a master playlist. */
    public static Master parseMaster(String text, URI base) {
        List<Variant> variants = new ArrayList<>();
        List<Rendition> renditions = new ArrayList<>();
        Map<String, String> pendingStreamInf = null;
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingStreamInf = attributes(line.substring("#EXT-X-STREAM-INF:".length()));
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                Map<String, String> a = attributes(line.substring("#EXT-X-MEDIA:".length()));
                String uri = a.get("URI");
                renditions.add(new Rendition(a.getOrDefault("TYPE", ""), a.getOrDefault("GROUP-ID", ""),
                        a.get("LANGUAGE"), a.getOrDefault("NAME", ""), "YES".equals(a.get("DEFAULT")),
                        "YES".equals(a.get("AUTOSELECT")), uri == null ? null : base.resolve(uri.strip()),
                        a.get("CHARACTERISTICS")));
            } else if (!line.startsWith("#") && pendingStreamInf != null) {
                Map<String, String> a = pendingStreamInf;
                pendingStreamInf = null;
                int w = 0;
                int h = 0;
                String res = a.get("RESOLUTION");
                if (res != null) {
                    int x = res.toLowerCase(Locale.ROOT).indexOf('x');
                    if (x > 0) {
                        w = parseInt(res.substring(0, x));
                        h = parseInt(res.substring(x + 1));
                    }
                }
                long bw = parseLong(a.getOrDefault("BANDWIDTH", a.getOrDefault("AVERAGE-BANDWIDTH", "0")));
                variants.add(new Variant(base.resolve(line), bw, w, h, parseDouble(a.get("FRAME-RATE")),
                        a.getOrDefault("CODECS", ""), a.get("AUDIO"), a.get("SUBTITLES"), a.get("VIDEO"),
                        a.get("NAME")));
            }
        }
        // Twitch names its variants through EXT-X-MEDIA TYPE=VIDEO (NAME="1080p60 (source)").
        List<Variant> named = new ArrayList<>(variants.size());
        for (Variant v : variants) {
            String name = v.name();
            if (name == null && v.videoGroup() != null) {
                for (Rendition r : renditions) {
                    if (r.type().equals("VIDEO") && r.groupId().equals(v.videoGroup()) && !r.name().isEmpty()) {
                        name = r.name();
                        break;
                    }
                }
            }
            named.add(java.util.Objects.equals(name, v.name()) ? v : new Variant(v.uri(), v.bandwidth(), v.width(), v.height(),
                    v.frameRate(), v.codecs(), v.audioGroup(), v.subtitleGroup(), v.videoGroup(), name));
        }
        return new Master(List.copyOf(named), List.copyOf(renditions));
    }

    /** Parses a media playlist. */
    public static Media parseMedia(String text, URI base) {
        long target = 0;
        long sequence = 0;
        long discSeq = 0;
        boolean endList = false;
        String type = null;
        List<Segment> out = new ArrayList<>();
        // per-segment pending state
        long duration = -1;
        long pdt = Long.MIN_VALUE;
        boolean disc = false;
        long[] range = null;
        URI map = null;
        boolean encrypted = false;
        long nextRangeOffset = 0;
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                target = Math.round(parseDouble(line.substring(22)) * 1_000_000);
            } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                sequence = parseLong(line.substring(22));
            } else if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                discSeq = parseLong(line.substring(30));
            } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                type = line.substring(21).strip();
            } else if (line.equals("#EXT-X-ENDLIST")) {
                endList = true;
            } else if (line.startsWith("#EXTINF:")) {
                String v = line.substring(8);
                int comma = v.indexOf(',');
                duration = Math.round(parseDouble(comma >= 0 ? v.substring(0, comma) : v) * 1_000_000);
            } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                pdt = parseDateTime(line.substring(25).strip());
            } else if (line.equals("#EXT-X-DISCONTINUITY")) {
                disc = true;
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                range = byteRange(line.substring(17), nextRangeOffset);
            } else if (line.startsWith("#EXT-X-MAP:")) {
                String uri = attributes(line.substring(11)).get("URI");
                map = uri == null ? null : base.resolve(uri.strip());
            } else if (line.startsWith("#EXT-X-KEY:")) {
                String method = attributes(line.substring(11)).getOrDefault("METHOD", "NONE");
                encrypted = !"NONE".equals(method);
            } else if (!line.startsWith("#")) {
                if (duration < 0) {
                    continue; // URI without EXTINF: not a media segment
                }
                if (disc && !out.isEmpty()) {
                    discSeq++;
                }
                out.add(new Segment(sequence + out.size(), base.resolve(line), duration, pdt,
                        pdt != Long.MIN_VALUE, disc, discSeq, map, range, encrypted));
                if (range != null) {
                    nextRangeOffset = range[1] + range[0];
                }
                duration = -1;
                pdt = Long.MIN_VALUE;
                disc = false;
                range = null;
            }
        }
        return new Media(target, sequence, endList, type, derivePdt(out));
    }

    /** Fills untagged program date times from the nearest tagged segment (forward, then backward). */
    private static List<Segment> derivePdt(List<Segment> in) {
        int firstTagged = -1;
        for (int i = 0; i < in.size(); i++) {
            if (in.get(i).pdtTagged()) {
                firstTagged = i;
                break;
            }
        }
        if (firstTagged < 0) {
            return List.copyOf(in);
        }
        long[] pdt = new long[in.size()];
        pdt[firstTagged] = in.get(firstTagged).pdtMs();
        for (int i = firstTagged + 1; i < in.size(); i++) {
            Segment s = in.get(i);
            pdt[i] = s.pdtTagged() ? s.pdtMs() : pdt[i - 1] + in.get(i - 1).durationUs() / 1000;
        }
        for (int i = firstTagged - 1; i >= 0; i--) {
            pdt[i] = pdt[i + 1] - in.get(i).durationUs() / 1000;
        }
        List<Segment> out = new ArrayList<>(in.size());
        for (int i = 0; i < in.size(); i++) {
            Segment s = in.get(i);
            out.add(new Segment(s.sequence(), s.uri(), s.durationUs(), pdt[i], s.pdtTagged(), s.discontinuity(),
                    s.discontinuitySequence(), s.map(), s.byteRange(), s.encrypted()));
        }
        return List.copyOf(out);
    }

    /** Parses an attribute list ({@code KEY=VALUE,KEY="quoted, value"}). */
    static Map<String, String> attributes(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            int eq = s.indexOf('=', i);
            if (eq < 0) {
                break;
            }
            String key = s.substring(i, eq).strip();
            int j = eq + 1;
            String value;
            if (j < n && s.charAt(j) == '"') {
                int close = s.indexOf('"', j + 1);
                if (close < 0) {
                    close = n;
                }
                value = s.substring(j + 1, close);
                j = close + 1;
                int comma = s.indexOf(',', j);
                j = comma < 0 ? n : comma + 1;
            } else {
                int comma = s.indexOf(',', j);
                value = s.substring(j, comma < 0 ? n : comma).strip();
                j = comma < 0 ? n : comma + 1;
            }
            if (!key.isEmpty()) {
                out.put(key.toUpperCase(Locale.ROOT), value);
            }
            i = j;
        }
        return out;
    }

    private static long[] byteRange(String v, long defaultOffset) {
        int at = v.indexOf('@');
        long length = parseLong(at < 0 ? v : v.substring(0, at));
        long offset = at < 0 ? defaultOffset : parseLong(v.substring(at + 1));
        return new long[] {length, offset};
    }

    /** @return epoch ms of an ISO-8601 date time, {@link Long#MIN_VALUE} if unparsable */
    static long parseDateTime(String s) {
        try {
            String t = s.endsWith("Z") || s.matches(".*[+-]\\d{2}:?\\d{2}$") ? s : s + "Z";
            // "+0000" (no colon) is not ISO_OFFSET_DATE_TIME
            if (t.matches(".*[+-]\\d{4}$")) {
                t = t.substring(0, t.length() - 2) + ":" + t.substring(t.length() - 2);
            }
            return OffsetDateTime.parse(t).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return Long.MIN_VALUE;
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double parseDouble(String s) {
        if (s == null) {
            return 0;
        }
        try {
            return Double.parseDouble(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
