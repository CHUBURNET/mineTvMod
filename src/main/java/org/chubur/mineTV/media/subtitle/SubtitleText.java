package org.chubur.mineTV.media.subtitle;

import java.util.regex.Pattern;

/** Turns styled subtitle text (WebVTT tags, HTML-ish SRT tags, ASS override blocks) into plain lines. */
public final class SubtitleText {

    private static final Pattern TAGS = Pattern.compile("<[^>]*>");
    private static final Pattern ASS_OVERRIDES = Pattern.compile("\\{[^}]*}");
    private static final Pattern SPACES = Pattern.compile("[ \\t\\u00A0]+");
    /**
     * Invisible format characters (bidi marks, zero-width spaces, BOM), private-use and unassigned code points:
     * the Minecraft font draws them as hex boxes.
     */
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\p{Co}\\p{Cn}]");

    private SubtitleText() {
    }

    /** @return plain text, lines separated by {@code \n}, trimmed, empty lines removed */
    public static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        s = s.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "); // ASS line breaks / hard space
        s = ASS_OVERRIDES.matcher(s).replaceAll("");
        s = INVISIBLE.matcher(s).replaceAll("");
        s = TAGS.matcher(s).replaceAll("");
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&lrm;", "")
                .replace("&rlm;", "").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) {
            String l = SPACES.matcher(line).replaceAll(" ").strip();
            if (!l.isEmpty()) {
                if (!out.isEmpty()) {
                    out.append('\n');
                }
                out.append(l);
            }
        }
        return out.toString();
    }

    /**
     * Text of a subtitle packet of a container's text stream (MOD_PROMPT §6: text subtitle streams of direct
     * files).
     *
     * @param codec FFmpeg codec name ({@code subrip}, {@code srt}, {@code text}, {@code webvtt},
     *              {@code mov_text}, {@code ass}, {@code ssa})
     * @param data  packet payload
     * @return plain text, or null for codecs that are not text (bitmap subtitles)
     */
    public static String fromPacket(String codec, byte[] data) {
        switch (codec) {
            case "subrip", "srt", "text", "webvtt", "microdvd", "subviewer", "mpl2", "realtext", "sami", "vplayer",
                 "pjs", "stl", "jacosub", "subviewer1" -> {
                return clean(utf8(data, 0, data.length));
            }
            case "mov_text" -> {
                // 3GPP timed text: 16-bit big-endian length, then UTF-8, then optional style boxes
                if (data.length < 2) {
                    return "";
                }
                int len = Math.min(((data[0] & 0xFF) << 8) | (data[1] & 0xFF), data.length - 2);
                return clean(utf8(data, 2, len));
            }
            case "ass", "ssa" -> {
                // FFmpeg's packet form: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
                String s = utf8(data, 0, data.length);
                int idx = 0;
                for (int i = 0; i < 8 && idx >= 0; i++) {
                    idx = s.indexOf(',', idx);
                    if (idx >= 0) {
                        idx++;
                    }
                }
                return clean(idx > 0 ? s.substring(idx) : s);
            }
            default -> {
                return null;
            }
        }
    }

    private static String utf8(byte[] b, int off, int len) {
        int end = off + len;
        while (end > off && b[end - 1] == 0) {
            end--; // trailing NUL padding
        }
        return new String(b, off, end - off, java.nio.charset.StandardCharsets.UTF_8);
    }
}
