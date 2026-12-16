package org.chubur.mineTV.media;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** Fallback titles for items without one (Report METADATA, PROTOCOL.md §8 "Metadata"). */
public final class MediaTitles {

    /** Maximum title length on the wire (String(256)). */
    public static final int MAX_LENGTH = 256;

    private MediaTitles() {
    }

    /**
     * @return the decoded last path segment of a URL without query or fragment (e.g. {@code "My clip.mp4"}),
     *         the host when the path is empty, or the URL itself; never longer than {@link #MAX_LENGTH}
     */
    public static String fromUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String s = url.strip();
        int cut = indexOfAny(s, '?', '#');
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        int scheme = s.indexOf("://");
        String rest = scheme >= 0 ? s.substring(scheme + 3) : s;
        while (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        int slash = rest.lastIndexOf('/');
        String name = slash >= 0 ? rest.substring(slash + 1) : rest;
        if (name.isEmpty()) {
            name = url.strip();
        }
        try {
            name = URLDecoder.decode(name.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // malformed %-escape: keep it as written
        }
        name = name.replaceAll("\\p{Cntrl}", "").strip();
        return name.length() > MAX_LENGTH ? name.substring(0, MAX_LENGTH) : name;
    }

    private static int indexOfAny(String s, char a, char b) {
        int i = s.indexOf(a);
        int j = s.indexOf(b);
        return i < 0 ? j : j < 0 ? i : Math.min(i, j);
    }
}
