package org.chubur.mineTV.media.resolve;

import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Video codec families of the codec strings manifests declare (HLS {@code CODECS=}, RFC 6381; YouTube
 * {@code mimeType} codecs) and which of them this client decodes. The client sets the decodable families once
 * FFmpeg is loaded ({@link #setDecodable}); until then everything counts as decodable.
 */
public final class VideoCodecs {

    public static final String H264 = "h264";
    public static final String HEVC = "hevc";
    public static final String VP8 = "vp8";
    public static final String VP9 = "vp9";
    public static final String AV1 = "av1";

    private static volatile Predicate<String> decodable = f -> true;

    private VideoCodecs() {
    }

    /**
     * @param codec one codec string, e.g. {@code avc1.64002A}, {@code hvc1.2.4.L153.B0}, {@code av01.0.12M.10}
     * @return its family ({@link #H264}, {@link #HEVC}, …), or {@code ""} when unknown or empty
     */
    public static String family(String codec) {
        String c = codec == null ? "" : codec.strip().toLowerCase(Locale.ROOT);
        if (c.startsWith("avc") || c.equals("h264")) {
            return H264;
        }
        // dvh1/dvhe: Dolby Vision over HEVC, decodable as HEVC
        if (c.startsWith("hvc") || c.startsWith("hev") || c.startsWith("dvh") || c.equals("h265")) {
            return HEVC;
        }
        if (c.startsWith("vp09") || c.startsWith("vp9")) {
            return VP9;
        }
        if (c.startsWith("vp08") || c.startsWith("vp8")) {
            return VP8;
        }
        if (c.startsWith("av01") || c.equals("av1") || c.startsWith("dav1")) {
            return AV1;
        }
        return "";
    }

    /** Sets the families this client decodes (from the loaded FFmpeg); unknown codecs stay allowed. */
    public static void setDecodable(Set<String> families) {
        Set<String> copy = Set.copyOf(families);
        decodable = copy::contains;
    }

    /**
     * @return false only for a codec of a known family the loaded FFmpeg cannot decode; unknown or missing codec
     *         strings are left to FFmpeg
     */
    public static boolean decodable(String codec) {
        String f = family(codec);
        return f.isEmpty() || decodable.test(f);
    }
}
