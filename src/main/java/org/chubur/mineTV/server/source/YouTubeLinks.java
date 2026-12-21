package org.chubur.mineTV.server.source;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * YouTube links that stand for more than one video, for {@code /mtv url} and {@code /mtv queue add}.
 * Commands accept single videos only: a playlist is refused with a pointer to the mod menu (which
 * imports playlists), any other multi-video page (channel, search, feed, an ad-hoc
 * {@code watch_videos} list) is refused as such, and a video link that also carries a playlist is
 * reduced to that one video.
 */
public final class YouTubeLinks {

    /** What a link stands for. */
    public enum Kind {
        /** A single video, or not a YouTube link at all: the normal checks apply. */
        OTHER,
        /** A YouTube playlist without a video to play. */
        PLAYLIST,
        /** A YouTube page with several videos that is not a playlist (channel, search, feed...). */
        MULTIPLE_VIDEOS
    }

    /** Query parameters that only make sense with a playlist. */
    private static final List<String> PLAYLIST_PARAMS = List.of("list", "index");

    /** First path segments of YouTube pages that list many videos. */
    private static final List<String> LISTING_PAGES = List.of("results", "feed", "hashtag", "gaming", "search",
            "watch_videos");

    /** First path segments of channel pages ({@code /channel/ID}, {@code /c/name}, {@code /user/name}). */
    private static final List<String> CHANNEL_PREFIXES = List.of("channel", "c", "user");

    private YouTubeLinks() {
    }

    /**
     * @param url user input
     * @return what the link stands for
     */
    public static Kind classify(String url) {
        URI uri = parse(url);
        if (uri == null) {
            return Kind.OTHER;
        }
        String host = host(uri);
        List<String> path = segments(uri);
        boolean list = hasParam(uri, "list");
        if (host.equals("youtu.be")) {
            return path.isEmpty() && list ? Kind.PLAYLIST : Kind.OTHER;
        }
        if (!isYouTubeHost(host)) {
            return Kind.OTHER;
        }
        if (path.isEmpty()) {
            // The home page; "youtube.com/?list=ID" opens the playlist.
            return list ? Kind.PLAYLIST : Kind.MULTIPLE_VIDEOS;
        }
        String first = path.getFirst().toLowerCase(Locale.ROOT);
        String second = path.size() > 1 ? path.get(1) : "";
        switch (first) {
            case "playlist":
                return list ? Kind.PLAYLIST : Kind.OTHER;
            case "watch":
                return !hasParam(uri, "v") && list ? Kind.PLAYLIST : Kind.OTHER;
            case "embed": {
                // embed/VIDEO is one video; embed/videoseries?list=, embed?list= and the old
                // embed?listType=... forms are lists.
                if (!second.isEmpty() && !second.equalsIgnoreCase("videoseries")) {
                    return Kind.OTHER;
                }
                String listType = param(uri, "listtype");
                if (listType != null && !listType.equalsIgnoreCase("playlist")) {
                    return Kind.MULTIPLE_VIDEOS;
                }
                return list ? Kind.PLAYLIST : Kind.OTHER;
            }
            case "browse":
                // YouTube Music: browse/VL<playlist id> is a playlist; albums, artists and the
                // other browse pages are lists of videos.
                if (second.length() > 2 && second.startsWith("VL")) {
                    return Kind.PLAYLIST;
                }
                return Kind.MULTIPLE_VIDEOS;
            default:
                break;
        }
        if (LISTING_PAGES.contains(first)) {
            return Kind.MULTIPLE_VIDEOS;
        }
        // Channel pages, except their "live" page, which is the one current stream.
        if (first.startsWith("@") && first.length() > 1) {
            return second.equalsIgnoreCase("live") ? Kind.OTHER : Kind.MULTIPLE_VIDEOS;
        }
        if (CHANNEL_PREFIXES.contains(first) && !second.isEmpty()) {
            boolean live = path.size() > 2 && path.get(2).equalsIgnoreCase("live");
            return live ? Kind.OTHER : Kind.MULTIPLE_VIDEOS;
        }
        return Kind.OTHER;
    }

    /**
     * Removes the playlist parameters from a YouTube video link, so {@code watch?v=X&list=Y} becomes
     * {@code watch?v=X}. Other links are returned unchanged. Only meant for links of kind
     * {@link Kind#OTHER}.
     *
     * @param url user input
     * @return the link without {@code list} / {@code index}
     */
    public static String withoutPlaylist(String url) {
        URI uri = parse(url);
        if (uri == null || uri.getRawQuery() == null || !hasParam(uri, "list")) {
            return url;
        }
        String host = host(uri);
        if (!isYouTubeHost(host) && !host.equals("youtu.be")) {
            return url;
        }
        List<String> kept = new ArrayList<>();
        for (String pair : uri.getRawQuery().split("&")) {
            if (!pair.isEmpty() && !PLAYLIST_PARAMS.contains(name(pair))) {
                kept.add(pair);
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(uri.getScheme()).append("://").append(uri.getRawAuthority());
        if (uri.getRawPath() != null) {
            sb.append(uri.getRawPath());
        }
        if (!kept.isEmpty()) {
            sb.append('?').append(String.join("&", kept));
        }
        if (uri.getRawFragment() != null) {
            sb.append('#').append(uri.getRawFragment());
        }
        return sb.toString();
    }

    /**
     * The mod menu imports playlists from their {@code /playlist?list=} page; the other playlist forms
     * ({@code watch?list=}, {@code youtu.be/?list=}, {@code embed/videoseries}, {@code music.youtube.com/browse/VL...})
     * are rewritten to it.
     *
     * @param url user input
     * @return {@code https://www.youtube.com/playlist?list=<id>}, or {@code null} when the link is not a playlist
     */
    public static String playlistPage(String url) {
        if (classify(url) != Kind.PLAYLIST) {
            return null;
        }
        URI uri = parse(url);
        String id = param(uri, "list");
        if (id == null || id.isEmpty()) {
            List<String> path = segments(uri);
            String last = path.isEmpty() ? "" : path.getLast();
            id = last.regionMatches(true, 0, "VL", 0, 2) ? last.substring(2) : null;
        }
        return id == null || id.isEmpty() ? null : "https://www.youtube.com/playlist?list=" + id;
    }

    private static URI parse(String url) {
        try {
            URI uri = new URI(url.trim());
            return uri.getHost() == null ? null : uri;
        } catch (Exception e) {
            return null;
        }
    }

    private static String host(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.startsWith("www.")) {
            return host.substring(4);
        }
        if (host.startsWith("m.")) {
            return host.substring(2);
        }
        return host;
    }

    private static boolean isYouTubeHost(String host) {
        return host.equals("youtube.com") || host.equals("music.youtube.com") || host.equals("youtube-nocookie.com");
    }

    /** @return the non-empty path segments, as written */
    private static List<String> segments(URI uri) {
        List<String> out = new ArrayList<>();
        String path = uri.getRawPath();
        if (path != null) {
            for (String s : path.split("/")) {
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static String name(String pair) {
        int eq = pair.indexOf('=');
        return (eq < 0 ? pair : pair.substring(0, eq)).toLowerCase(Locale.ROOT);
    }

    /** @return the value of a query parameter (name compared case-insensitively), or {@code null} */
    private static String param(URI uri, String param) {
        String query = uri.getRawQuery();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && name(pair).equals(param)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }

    /** @return whether the query has the parameter with a non-empty value */
    private static boolean hasParam(URI uri, String param) {
        String value = param(uri, param);
        return value != null && !value.isEmpty();
    }
}
