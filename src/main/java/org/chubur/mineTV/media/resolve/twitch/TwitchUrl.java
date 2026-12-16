package org.chubur.mineTV.media.resolve.twitch;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;
import org.chubur.mineTV.protocol.type.SourceType;

/**
 * What a Twitch URL points at: a channel (live), a VOD id or a clip slug. Pure parsing, no network.
 *
 * @param type {@link SourceType#TWITCH_LIVE}, {@link SourceType#TWITCH_VOD} or {@link SourceType#TWITCH_CLIP}
 * @param id   channel login (lowercase), numeric VOD id or clip slug
 */
public record TwitchUrl(SourceType type, String id) {

    private static final Pattern LOGIN = Pattern.compile("[a-z0-9_]{1,25}");
    private static final Pattern VOD_ID = Pattern.compile("[0-9]{1,20}");
    private static final Pattern SLUG = Pattern.compile("[A-Za-z0-9_-]{1,100}");

    /**
     * @param url a twitch.tv / clips.twitch.tv URL
     * @return the target
     * @throws IllegalArgumentException if the URL is not a supported Twitch URL
     */
    public static TwitchUrl parse(String url) {
        URI uri;
        try {
            uri = new URI(url.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("bad URL");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        for (String prefix : new String[] {"www.", "m.", "player."}) {
            if (host.startsWith(prefix)) {
                host = host.substring(prefix.length());
            }
        }
        String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("^/+|/+$", "");
        String[] parts = path.isEmpty() ? new String[0] : path.split("/+");
        if (host.equals("clips.twitch.tv")) {
            if (parts.length >= 1) {
                // clips.twitch.tv/<slug> or clips.twitch.tv/embed?clip=<slug>
                String slug = parts[0].equals("embed") ? query(uri, "clip") : parts[0];
                return checked(SourceType.TWITCH_CLIP, slug, SLUG);
            }
        } else if (host.equals("twitch.tv")) {
            if (parts.length >= 2 && parts[0].equalsIgnoreCase("videos")) {
                String id = parts[1].startsWith("v") ? parts[1].substring(1) : parts[1];
                return checked(SourceType.TWITCH_VOD, id, VOD_ID);
            }
            if (parts.length >= 3 && parts[1].equalsIgnoreCase("clip")) {
                return checked(SourceType.TWITCH_CLIP, parts[2], SLUG);
            }
            if (parts.length >= 1) {
                // player.twitch.tv/?channel=x and ?video=v123
                return checked(SourceType.TWITCH_LIVE, parts[0].toLowerCase(Locale.ROOT), LOGIN);
            }
            String channel = query(uri, "channel");
            if (channel != null) {
                return checked(SourceType.TWITCH_LIVE, channel.toLowerCase(Locale.ROOT), LOGIN);
            }
            String video = query(uri, "video");
            if (video != null) {
                return checked(SourceType.TWITCH_VOD, video.startsWith("v") ? video.substring(1) : video, VOD_ID);
            }
        }
        throw new IllegalArgumentException("not a Twitch channel, VOD or clip URL");
    }

    private static TwitchUrl checked(SourceType type, String id, Pattern p) {
        if (id == null || !p.matcher(id).matches()) {
            throw new IllegalArgumentException("bad Twitch " + type + " id");
        }
        return new TwitchUrl(type, id);
    }

    private static String query(URI uri, String key) {
        String q = uri.getRawQuery();
        if (q == null) {
            return null;
        }
        for (String kv : q.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0 && kv.substring(0, eq).equals(key)) {
                return java.net.URLDecoder.decode(kv.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }
}
