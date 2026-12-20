package org.chubur.mineTV.media.resolve;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioKind;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioTrack;
import org.chubur.mineTV.media.resolve.ResolvedMedia.VideoVariant;

/**
 * What the player opens for a resolved item: the chosen variant and audio track (PROTOCOL §10.2
 * {@code QUALITY}/{@code AUDIO_TRACK} rules, capped at the decode limit).
 *
 * @param videoUrl primary input (video, or the only input for muxed/audio-only media)
 * @param audioUrl separate audio input, or null when the audio is in the primary input
 * @param hls      whether the inputs are HLS media playlists
 * @param live     whether the media is live
 * @param variant  chosen variant, null for audio-only media
 * @param audio    chosen separate audio track, null when muxed
 * @param headers  request headers for the inputs
 */
public record PlaybackPlan(String videoUrl, String audioUrl, boolean hls, boolean live, VideoVariant variant,
                           AudioTrack audio, Map<String, String> headers) {

    /**
     * Chooses variant and audio track.
     *
     * @param quality    {@code "auto"}, {@code "720p"} or {@code "720p60"}
     * @param audioTrack {@code "default"} or a language code
     * @param maxHeight  decode cap (maxDecodeResolution), e.g. 1080
     * @return the plan, or null when the media has nothing playable
     */
    public static PlaybackPlan choose(ResolvedMedia m, String quality, String audioTrack, int maxHeight) {
        Map<String, Integer> groupCost = new java.util.HashMap<>();
        for (AudioTrack t : m.audioTracks()) {
            if (t.group() != null) {
                groupCost.merge(t.group(), audioCodecCost(t.codec()), Math::min);
            }
        }
        VideoVariant v = chooseVariant(m.variants(), quality, maxHeight,
                x -> x.audioGroup() == null ? 1 : groupCost.getOrDefault(x.audioGroup(), 1));
        if (v == null && undecodable(m)) {
            return null; // video exists but none of it decodes: no audio-only fallback
        }
        AudioTrack a = null;
        if (v == null || v.videoOnly()) {
            List<AudioTrack> candidates = new ArrayList<>();
            for (AudioTrack t : m.audioTracks()) {
                if (v == null || v.audioGroup() == null || v.audioGroup().equals(t.group())) {
                    candidates.add(t);
                }
            }
            a = chooseAudio(candidates, audioTrack);
            if (a == null && v != null) {
                return null; // video-only variant without any audio input
            }
        } else if (v.audioGroup() != null) {
            // HLS variant whose group may still hold a separate rendition for the requested language
            List<AudioTrack> group = new ArrayList<>();
            for (AudioTrack t : m.audioTracks()) {
                if (v.audioGroup().equals(t.group())) {
                    group.add(t);
                }
            }
            AudioTrack chosen = chooseAudio(group, audioTrack);
            a = chosen != null && chosen.url() != null ? chosen : null;
        }
        if (v == null && (a == null || a.url() == null)) {
            return null;
        }
        String primary = v != null ? v.url() : a.url();
        String separate = v != null && a != null && a.url() != null ? a.url() : null;
        boolean hls = v != null ? v.hls() : a.hls();
        return new PlaybackPlan(primary, separate, hls, m.live(), v, a, m.httpHeaders());
    }

    /** Video variant for a QUALITY value (PROTOCOL §10.2), never above {@code maxHeight} unless nothing is below. */
    static VideoVariant chooseVariant(List<VideoVariant> variants, String quality, int maxHeight) {
        return chooseVariant(variants, quality, maxHeight, v -> 1);
    }

    /**
     * @param audioCost audio decode cost of a variant's audio (HLS: the codec of its audio group); among equal
     *                  video variants the cheaper audio wins (AAC over AC-3/E-AC-3)
     */
    static VideoVariant chooseVariant(List<VideoVariant> variants, String quality, int maxHeight,
                                      java.util.function.ToIntFunction<VideoVariant> audioCost) {
        // only what the loaded FFmpeg decodes (Twitch Enhanced Broadcasting adds HEVC/AV1 renditions)
        variants = variants.stream().filter(v -> VideoCodecs.decodable(v.codec())).toList();
        if (variants.isEmpty()) {
            return null;
        }
        List<VideoVariant> allowed = variants.stream().filter(v -> v.quality() <= maxHeight || v.quality() == 0)
                .toList();
        if (allowed.isEmpty()) {
            // everything is above the cap: the smallest one, the decoder output is scaled down anyway
            return variants.stream().min(Comparator.comparingInt(VideoVariant::quality)).orElseThrow();
        }
        int wantHeight = Integer.MAX_VALUE;
        double wantFps = -1;
        String q = quality == null ? "auto" : quality.strip().toLowerCase(Locale.ROOT);
        int p = q.indexOf('p');
        if (!q.equals("auto") && p > 0) {
            try {
                wantHeight = Integer.parseInt(q.substring(0, p));
                if (p + 1 < q.length()) {
                    wantFps = Double.parseDouble(q.substring(p + 1));
                }
            } catch (NumberFormatException e) {
                wantHeight = Integer.MAX_VALUE;
                wantFps = -1;
            }
        }
        final int target = wantHeight;
        // the requested height, else the nearest lower one, else the lowest available
        int height = allowed.stream().mapToInt(VideoVariant::quality).filter(h -> h <= target).max()
                .orElse(allowed.stream().mapToInt(VideoVariant::quality).min().orElseThrow());
        List<VideoVariant> atHeight = allowed.stream().filter(v -> v.quality() == height).toList();
        final double fps = wantFps;
        Comparator<VideoVariant> order = Comparator
                .comparingDouble((VideoVariant v) -> fps > 0 ? -Math.abs(v.fps() - fps) : v.fps())
                .thenComparingInt(v -> -codecCost(v.codec()))
                .thenComparingInt(v -> -audioCost.applyAsInt(v))
                .thenComparingLong(VideoVariant::bitrate);
        return atHeight.stream().max(order).orElseThrow();
    }

    /**
     * @return the distinct heights (short side) of the decodable variants up to {@code maxHeight}, lowest first:
     *         the steps adaptive "auto" quality moves along; empty when there is nothing to choose between
     */
    public static List<Integer> qualitySteps(List<VideoVariant> variants, int maxHeight) {
        List<Integer> out = variants.stream().filter(v -> VideoCodecs.decodable(v.codec()))
                .mapToInt(VideoVariant::quality).filter(h -> h > 0 && h <= maxHeight).distinct().sorted()
                .boxed().toList();
        return out.size() < 2 ? List.of() : out;
    }

    /** @return whether {@code m} has video variants and none of them uses a codec the loaded FFmpeg decodes */
    public static boolean undecodable(ResolvedMedia m) {
        return !m.variants().isEmpty() && m.variants().stream().noneMatch(v -> VideoCodecs.decodable(v.codec()));
    }

    /** Relative software decode cost (higher = more expensive); unknown codecs count as cheap. */
    static int codecCost(String codec) {
        String c = codec == null ? "" : codec.toLowerCase(Locale.ROOT);
        if (c.startsWith("av01") || c.equals("av1")) {
            return 3;
        }
        if (c.startsWith("vp9") || c.startsWith("vp09") || c.startsWith("hev1") || c.startsWith("hvc1")) {
            return 2;
        }
        return 1; // avc1 / h264 / unknown
    }

    /** Relative audio cost: AAC/Opus (stereo, what MineTV outputs) before AC-3/E-AC-3 and unknown codecs. */
    static int audioCodecCost(String codec) {
        String c = codec == null ? "" : codec.toLowerCase(Locale.ROOT);
        if (c.isEmpty() || c.startsWith("mp4a") || c.equals("aac") || c.equals("opus") || c.startsWith("mp3")) {
            return 1;
        }
        return 2;
    }

    /** Audio track for an AUDIO_TRACK value (PROTOCOL §10.2): "default" = original/default, else by language. */
    static AudioTrack chooseAudio(List<AudioTrack> tracks, String wanted) {
        if (tracks.isEmpty()) {
            return null;
        }
        String w = wanted == null ? "default" : wanted.strip().toLowerCase(Locale.ROOT);
        Comparator<AudioTrack> quality = Comparator.comparingLong(AudioTrack::bitrate);
        if (!w.equals("default") && !w.isEmpty()) {
            List<AudioTrack> exact = tracks.stream().filter(t -> t.language().equals(w)).toList();
            if (exact.isEmpty()) {
                String primary = w.contains("-") ? w.substring(0, w.indexOf('-')) : w;
                exact = tracks.stream().filter(t -> t.language().equals(primary)
                        || t.language().startsWith(primary + "-")).toList();
            }
            if (!exact.isEmpty()) {
                // a dub or the original in that language rather than an audio description
                return exact.stream().max(Comparator.comparing((AudioTrack t) -> t.kind() != AudioKind.DESCRIPTIVE)
                        .thenComparing(quality)).orElseThrow();
            }
        }
        return tracks.stream().max(Comparator.comparing((AudioTrack t) -> t.kind() == AudioKind.ORIGINAL)
                .thenComparing(AudioTrack::isDefault)
                .thenComparing((AudioTrack t) -> t.kind() != AudioKind.DESCRIPTIVE)
                .thenComparing(quality)).orElseThrow();
    }
}
