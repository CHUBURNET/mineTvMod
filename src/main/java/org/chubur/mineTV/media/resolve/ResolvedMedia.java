package org.chubur.mineTV.media.resolve;

import java.util.List;
import java.util.Map;
import org.chubur.mineTV.protocol.type.SourceType;

/**
 * Resolver output (MOD_PROMPT §3), common to every source.
 *
 * @param title       display title ("" if unknown)
 * @param durationMs  duration, -1 unknown, -2 live (PROTOCOL §4 {@code QueueItem.durationMs})
 * @param sourceType  detected source type
 * @param variants    video variants; empty for audio-only media
 * @param audioTracks separate audio tracks (DASH audio-only streams, HLS audio renditions); empty when the audio
 *                    is muxed into the variants
 * @param subtitles   subtitle tracks
 * @param expiresAtMs epoch ms after which the URLs must be resolved again, 0 = no expiry known
 * @param playlist    playlist entries when the URL is a playlist (then the other lists may be empty)
 * @param httpHeaders extra request headers for the media URLs (e.g. a Referer), may be empty
 * @param liveSegmentMs typical segment duration of a live HLS stream (median of one media playlist), 0 otherwise;
 *                      identical for every client, so it can set a common minimum live latency
 * @param livePublishDelayMs how long after its PDT end a segment of a live HLS stream appears in its playlist, on
 *                      the local clock ({@link HlsResolver#publishDelayMs}), 0 if unknown. Some channels publish
 *                      segments tens of seconds after their PDT (Twitch: ~25 s seen), so a target of
 *                      {@code now − liveLatencyTarget} would lie beyond the playlist forever ({@link LiveLatency})
 */
public record ResolvedMedia(String title, long durationMs, SourceType sourceType, List<VideoVariant> variants,
                            List<AudioTrack> audioTracks, List<SubtitleTrack> subtitles, long expiresAtMs,
                            List<PlaylistEntry> playlist, Map<String, String> httpHeaders, long liveSegmentMs,
                            long livePublishDelayMs) {

    /** Without a measured live edge lag. */
    public ResolvedMedia(String title, long durationMs, SourceType sourceType, List<VideoVariant> variants,
                         List<AudioTrack> audioTracks, List<SubtitleTrack> subtitles, long expiresAtMs,
                         List<PlaylistEntry> playlist, Map<String, String> httpHeaders, long liveSegmentMs) {
        this(title, durationMs, sourceType, variants, audioTracks, subtitles, expiresAtMs, playlist, httpHeaders,
                liveSegmentMs, 0);
    }

    /** Without a live segment duration (everything but live HLS). */
    public ResolvedMedia(String title, long durationMs, SourceType sourceType, List<VideoVariant> variants,
                         List<AudioTrack> audioTracks, List<SubtitleTrack> subtitles, long expiresAtMs,
                         List<PlaylistEntry> playlist, Map<String, String> httpHeaders) {
        this(title, durationMs, sourceType, variants, audioTracks, subtitles, expiresAtMs, playlist, httpHeaders, 0, 0);
    }

    /** Duration value for live streams. */
    public static final long LIVE = -2;

    public boolean live() {
        return durationMs == LIVE;
    }

    public boolean isPlaylist() {
        return !playlist.isEmpty();
    }

    /** Kind of an audio track (MOD_PROMPT §3). */
    public enum AudioKind { ORIGINAL, DUBBED, DESCRIPTIVE, UNKNOWN }

    /**
     * One video variant.
     *
     * @param url        what FFmpeg opens: a progressive/DASH file URL or an HLS media playlist
     * @param videoOnly  whether the audio comes from a separate {@link AudioTrack}
     * @param audioGroup HLS audio group of the variant (null otherwise)
     * @param hls        whether {@code url} is an HLS media playlist
     * @param name       source-specific label (Twitch "1080p60 (source)"), may be null
     */
    public record VideoVariant(int width, int height, double fps, long bitrate, String codec, String url,
                               boolean videoOnly, String audioGroup, boolean hls, String name) {
        /** @return "1080p60" style label */
        /**
         * @return the quality step: the short side, so a vertical 1080×1920 Short is "1080p" as on YouTube and
         *         falls under the 1080p decode cap (the height when the width is unknown)
         */
        public int quality() {
            return width > 0 && height > 0 ? Math.min(width, height) : height;
        }

        public String label() {
            return quality() + "p" + (fps > 30.5 ? Long.toString(Math.round(fps)) : "");
        }
    }

    /**
     * One audio track.
     *
     * @param language lowercase BCP-47 tag ("" if unknown)
     * @param url      separate audio input (DASH audio-only file, HLS rendition playlist); null when the track is
     *                 muxed into the video variant (HLS rendition without URI)
     * @param group    HLS group id, null otherwise
     */
    public record AudioTrack(String id, String language, String name, AudioKind kind, boolean isDefault,
                             String url, String group, String codec, long bitrate, boolean hls) {
    }

    /** One subtitle track (WebVTT unless {@code format} says otherwise). */
    public record SubtitleTrack(String language, String name, boolean autoGenerated, String url, String format) {
    }

    /** One playlist entry. */
    public record PlaylistEntry(String url, String title, long durationMs) {
    }
}
