package org.chubur.mineTV.media.subtitle;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WebVTT parser (YouTube captions, HLS subtitle segments). Cue settings, styles, regions and notes are
 * ignored; the text is cleaned with {@link SubtitleText#clean}. Also accepts SRT-style comma decimals.
 */
public final class WebVtt {

    private static final Pattern TIMING = Pattern.compile(
            "^\\s*((?:\\d+:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})\\s+-->\\s+((?:\\d+:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})");
    private static final Pattern MAP = Pattern.compile("X-TIMESTAMP-MAP=(.*)");

    private WebVtt() {
    }

    /**
     * A parsed file.
     *
     * @param cues     cues with the file's own times
     * @param localUs  {@code X-TIMESTAMP-MAP} LOCAL time, or {@code Long.MIN_VALUE} without a map
     * @param mpegtsUs {@code X-TIMESTAMP-MAP} MPEGTS time in µs (90 kHz ticks converted)
     */
    public record Parsed(List<SubtitleCue> cues, long localUs, long mpegtsUs) {

        public boolean hasMap() {
            return localUs != Long.MIN_VALUE;
        }

        /**
         * @param streamStartUs the player's media-time origin in stream timestamps (its first PTS); cues of a
         *                      mapped HLS segment are on the MPEG-TS clock, cues without a map on media time
         * @return the cues on the player's media timeline
         */
        public List<SubtitleCue> onMediaTimeline(long streamStartUs) {
            if (!hasMap()) {
                return cues;
            }
            long shift = mpegtsUs - localUs - streamStartUs;
            List<SubtitleCue> out = new ArrayList<>(cues.size());
            for (SubtitleCue c : cues) {
                out.add(new SubtitleCue(c.startUs() + shift, c.endUs() + shift, c.text()));
            }
            return out;
        }
    }

    public static Parsed parse(String text) {
        List<SubtitleCue> cues = new ArrayList<>();
        long local = Long.MIN_VALUE;
        long mpegts = 0;
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher map = MAP.matcher(line);
            if (map.find()) {
                for (String part : map.group(1).split(",")) {
                    String p = part.strip();
                    if (p.startsWith("LOCAL:")) {
                        long v = time(p.substring(6));
                        local = v >= 0 ? v : local;
                    } else if (p.startsWith("MPEGTS:")) {
                        try {
                            mpegts = Long.parseLong(p.substring(7).strip()) * 1000 / 90;
                        } catch (NumberFormatException e) {
                            mpegts = 0;
                        }
                    }
                }
                if (local == Long.MIN_VALUE) {
                    local = 0;
                }
                continue;
            }
            Matcher m = TIMING.matcher(line);
            if (!m.find()) {
                continue;
            }
            long start = time(m.group(1));
            long end = time(m.group(2));
            StringBuilder body = new StringBuilder();
            while (i + 1 < lines.length && !lines[i + 1].isBlank()) {
                i++;
                if (!body.isEmpty()) {
                    body.append('\n');
                }
                body.append(lines[i]);
            }
            String t = SubtitleText.clean(body.toString());
            if (start >= 0 && end > start && !t.isEmpty()) {
                cues.add(new SubtitleCue(start, end, t));
            }
        }
        return new Parsed(cues, local, mpegts);
    }

    /** @return "hh:mm:ss.ttt" or "mm:ss.ttt" in µs, -1 if malformed */
    static long time(String s) {
        String[] parts = s.strip().replace(',', '.').split(":");
        try {
            double sec = Double.parseDouble(parts[parts.length - 1]);
            long min = Long.parseLong(parts[parts.length - 2]);
            long h = parts.length > 2 ? Long.parseLong(parts[parts.length - 3]) : 0;
            return Math.round(((h * 60 + min) * 60 + sec) * 1_000_000);
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
