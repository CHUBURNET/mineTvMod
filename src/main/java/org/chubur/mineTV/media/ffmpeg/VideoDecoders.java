package org.chubur.mineTV.media.ffmpeg;

import java.lang.foreign.MemorySegment;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.chubur.mineTV.media.resolve.VideoCodecs;

/**
 * The software video decoders of the loaded FFmpeg, per codec family. FFmpeg's own {@code av1} decoder only
 * drives hardware decoders (it fails without a GPU that decodes AV1), so AV1 needs {@code libdav1d} or
 * {@code libaom-av1}; the bundled build has libaom.
 *
 * @param decoders family → name of the software decoder used for it; families without one are missing
 */
public record VideoDecoders(Map<String, String> decoders) {

    /** Software decoders per family, best first. */
    private static final Map<String, List<String>> CANDIDATES = Map.of(
            VideoCodecs.H264, List.of("h264", "libopenh264"),
            VideoCodecs.HEVC, List.of("hevc"),
            VideoCodecs.VP8, List.of("vp8", "libvpx"),
            VideoCodecs.VP9, List.of("vp9", "libvpx-vp9"),
            VideoCodecs.AV1, List.of("libdav1d", "libaom-av1"));

    private static final List<String> ORDER = List.of(VideoCodecs.H264, VideoCodecs.HEVC, VideoCodecs.VP9,
            VideoCodecs.VP8, VideoCodecs.AV1);

    /** Looks the candidate decoders up in {@code ff}. */
    public static VideoDecoders probe(Ffmpeg ff) {
        Map<String, String> found = new LinkedHashMap<>();
        for (String family : ORDER) {
            for (String name : CANDIDATES.get(family)) {
                if (!ff.findDecoder(name).equals(MemorySegment.NULL)) {
                    found.put(family, name);
                    break;
                }
            }
        }
        return new VideoDecoders(Map.copyOf(found));
    }

    /** @return whether a codec string ({@code hvc1.…}) is decodable; unknown codecs are left to FFmpeg */
    public boolean decodes(String codec) {
        String f = VideoCodecs.family(codec);
        return f.isEmpty() || decoders.containsKey(f);
    }

    /**
     * The decoder to open in software for {@code codec} (from {@code avcodec_find_decoder}): FFmpeg's
     * hardware-only {@code av1} decoder is replaced with a software one.
     */
    public static MemorySegment softwareFor(Ffmpeg ff, MemorySegment codec) {
        if (codec.equals(MemorySegment.NULL) || !Ffmpeg.decoderName(codec).equals("av1")) {
            return codec;
        }
        for (String name : CANDIDATES.get(VideoCodecs.AV1)) {
            MemorySegment c = ff.findDecoder(name);
            if (!c.equals(MemorySegment.NULL)) {
                return c;
            }
        }
        return codec;
    }

    /** @return e.g. {@code h264=h264, hevc=hevc, vp9=vp9, av1=libaom-av1} */
    public String describe() {
        StringBuilder b = new StringBuilder();
        for (String family : ORDER) {
            b.append(b.isEmpty() ? "" : ", ").append(family).append('=').append(decoders.getOrDefault(family, "-"));
        }
        return b.toString();
    }
}
