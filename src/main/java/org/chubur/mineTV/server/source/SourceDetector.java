package org.chubur.mineTV.server.source;

import java.net.URI;
import java.util.Locale;
import org.chubur.mineTV.protocol.type.SourceType;

/**
 * Detects the {@link SourceType} of a URL from its pattern only (PLUGIN_PROMPT §8). The plugin never
 * downloads or resolves media. A future upload service would store files and enqueue the resulting
 * {@code DIRECT} URL, so nothing here needs to change for it.
 */
public final class SourceDetector {

    private SourceDetector() {
    }

    /**
     * @param url validated http(s) URL
     * @return detected type ({@link SourceType#UNKNOWN} only if the URL cannot be parsed)
     */
    public static SourceType detect(String url) {
        URI uri;
        try {
            uri = new URI(url.trim());
        } catch (Exception e) {
            return SourceType.UNKNOWN;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) {
            host = host.substring(4);
        } else if (host.startsWith("m.")) {
            host = host.substring(2);
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        String lowerPath = path.toLowerCase(Locale.ROOT);

        if (host.equals("youtu.be")) {
            return SourceType.YOUTUBE;
        }
        if (host.equals("music.youtube.com")) {
            return SourceType.YOUTUBE;
        }
        if (host.equals("youtube.com") || host.equals("youtube-nocookie.com")) {
            if (lowerPath.startsWith("/watch") || lowerPath.startsWith("/live") || lowerPath.startsWith("/shorts")
                    || lowerPath.startsWith("/playlist") || lowerPath.startsWith("/embed")) {
                return SourceType.YOUTUBE;
            }
        }
        if (host.equals("clips.twitch.tv")) {
            return SourceType.TWITCH_CLIP;
        }
        if (host.equals("twitch.tv")) {
            String[] parts = path.replaceAll("^/+|/+$", "").split("/+");
            if (parts.length >= 2 && parts[0].equalsIgnoreCase("videos")) {
                return SourceType.TWITCH_VOD;
            }
            if (parts.length >= 3 && parts[1].equalsIgnoreCase("clip")) {
                return SourceType.TWITCH_CLIP;
            }
            if (parts.length == 1 && !parts[0].isEmpty()) {
                return SourceType.TWITCH_LIVE;
            }
        }
        if (lowerPath.endsWith(".m3u8")) {
            return SourceType.HLS;
        }
        return SourceType.DIRECT;
    }
}
