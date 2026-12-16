package org.chubur.mineTV.server.command;

/** Parses {@code /mtv seek} arguments: {@code 90}, {@code 1:30}, {@code 1:02:03}, {@code +10}, {@code -10}, {@code +1:00}. */
public final class TimeParser {

    /**
     * Parsed time.
     *
     * @param millis   milliseconds (signed when relative)
     * @param relative whether the value is relative to the current position
     */
    public record Time(long millis, boolean relative) {
    }

    private TimeParser() {
    }

    /**
     * @param text input
     * @return parsed time, or {@code null} if invalid
     */
    public static Time parse(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        if (s.isEmpty()) {
            return null;
        }
        boolean relative = false;
        int sign = 1;
        if (s.charAt(0) == '+' || s.charAt(0) == '-') {
            relative = true;
            sign = s.charAt(0) == '-' ? -1 : 1;
            s = s.substring(1);
        }
        String[] parts = s.split(":", -1);
        if (parts.length > 3) {
            return null;
        }
        long seconds = 0;
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 9 || !p.chars().allMatch(Character::isDigit)) {
                return null;
            }
            long v = Long.parseLong(p);
            if (i > 0 && v >= 60) {
                return null;
            }
            seconds = seconds * 60 + v;
        }
        return new Time(sign * seconds * 1000L, relative);
    }

    /** @return {@code h:mm:ss} or {@code m:ss} */
    public static String format(long millis) {
        if (millis < 0) {
            return "--:--";
        }
        long total = millis / 1000;
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long sec = total % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, sec) : String.format("%d:%02d", m, sec);
    }
}
