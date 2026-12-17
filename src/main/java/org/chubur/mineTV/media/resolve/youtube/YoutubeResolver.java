package org.chubur.mineTV.media.resolve.youtube;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.chubur.mineTV.media.resolve.HlsResolver;
import org.chubur.mineTV.media.resolve.ResolveException;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioKind;
import org.chubur.mineTV.media.resolve.ResolvedMedia.AudioTrack;
import org.chubur.mineTV.media.resolve.ResolvedMedia.PlaylistEntry;
import org.chubur.mineTV.media.resolve.ResolvedMedia.SubtitleTrack;
import org.chubur.mineTV.media.resolve.ResolvedMedia.VideoVariant;
import org.chubur.mineTV.protocol.type.SourceType;
import org.schabi.newpipe.extractor.ListExtractor;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.Page;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException;
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException;
import org.schabi.newpipe.extractor.exceptions.PaidContentException;
import org.schabi.newpipe.extractor.exceptions.PrivateContentException;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException;
import org.schabi.newpipe.extractor.exceptions.UnsupportedContentInCountryException;
import org.schabi.newpipe.extractor.playlist.PlaylistInfo;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.SubtitlesStream;
import org.schabi.newpipe.extractor.stream.VideoStream;
import org.schabi.newpipe.extractor.MediaFormat;

/**
 * YouTube through NewPipeExtractor (MOD_PROMPT §3): videos, Shorts, youtu.be links, live streams (their HLS
 * manifest), adaptive video-only + audio-only streams with every audio track (dubs), manual and automatic
 * WebVTT subtitles, and playlists with pagination. All YouTube-specific code lives in this package.
 */
public final class YoutubeResolver {

    /** Stream URLs carry {@code expire=<epoch s>}; without it they are assumed to last this long. */
    private static final long DEFAULT_EXPIRY_MS = 5 * 3_600_000L;
    private static boolean initialised;

    private YoutubeResolver() {
    }

    private static synchronized void init() {
        if (!initialised) {
            NewPipe.init(new NewPipeDownloader());
            initialised = true;
        }
    }

    /** @return whether {@code url} is a playlist page (and not a video inside a playlist) */
    public static boolean isPlaylistUrl(String url) {
        try {
            URI u = new URI(url.strip());
            String path = u.getPath() == null ? "" : u.getPath().toLowerCase(Locale.ROOT);
            String q = u.getRawQuery() == null ? "" : u.getRawQuery();
            return path.startsWith("/playlist") && q.contains("list=");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Resolves a video, Short, live stream or playlist URL.
     *
     * @param playlistLimit max playlist entries (HelloAck {@code playlistImportLimit})
     */
    public static ResolvedMedia resolve(String url, int playlistLimit) throws IOException, InterruptedException {
        init();
        try {
            if (isPlaylistUrl(url)) {
                return playlist(url, playlistLimit);
            }
            return video(StreamInfo.getInfo(ServiceList.YouTube, url));
        } catch (ExtractionException e) {
            throw translate(e);
        }
    }

    static ResolveException translate(ExtractionException e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (e instanceof AgeRestrictedContentException) {
            return new ResolveException(ResolveException.AGE_RESTRICTED, msg, e);
        }
        if (e instanceof PrivateContentException) {
            return new ResolveException(ResolveException.PRIVATE, msg, e);
        }
        if (e instanceof GeographicRestrictionException || e instanceof UnsupportedContentInCountryException) {
            return new ResolveException(ResolveException.REGION, msg, e);
        }
        if (e instanceof PaidContentException) {
            return new ResolveException(ResolveException.MEMBERS_ONLY, msg, e);
        }
        if (e instanceof SignInConfirmNotBotException || e instanceof ReCaptchaException) {
            return new ResolveException(ResolveException.BOT_CHECK, msg, e);
        }
        if (e instanceof ContentNotAvailableException) {
            // NewPipe reports members-only videos as plain "not available" with this text
            String lower = msg.toLowerCase(Locale.ROOT);
            if (lower.contains("member")) {
                return new ResolveException(ResolveException.MEMBERS_ONLY, msg, e);
            }
            if (lower.contains("private")) {
                return new ResolveException(ResolveException.PRIVATE, msg, e);
            }
            if (lower.contains("age") || lower.contains("inappropriate")) {
                return new ResolveException(ResolveException.AGE_RESTRICTED, msg, e);
            }
            return new ResolveException(ResolveException.UNAVAILABLE, msg, e);
        }
        return new ResolveException(ResolveException.FAILED, "YouTube: " + msg, e);
    }

    static ResolvedMedia video(StreamInfo info) throws IOException, InterruptedException, ResolveException {
        StreamType type = info.getStreamType();
        String title = info.getName() == null ? "" : info.getName();
        if (type == StreamType.LIVE_STREAM || type == StreamType.AUDIO_LIVE_STREAM) {
            String hls = info.getHlsUrl();
            if (hls == null || hls.isEmpty()) {
                throw new ResolveException(ResolveException.NOTHING_PLAYABLE, "live stream without an HLS manifest");
            }
            ResolvedMedia m = HlsResolver.resolve(hls, title, SourceType.YOUTUBE, Map.of(), expiryOf(hls));
            List<SubtitleTrack> subs = subtitles(info);
            return new ResolvedMedia(title, ResolvedMedia.LIVE, SourceType.YOUTUBE, m.variants(), m.audioTracks(),
                    subs.isEmpty() ? m.subtitles() : subs, m.expiresAtMs(), List.of(), m.httpHeaders(), m.liveSegmentMs(),
                    m.livePublishDelayMs());
        }
        List<VideoVariant> variants = new ArrayList<>();
        long expires = Long.MAX_VALUE;
        for (VideoStream v : info.getVideoOnlyStreams()) {
            if (!usable(v.getDeliveryMethod(), v.isUrl())) {
                continue;
            }
            variants.add(new VideoVariant(v.getWidth(), v.getHeight(), v.getFps(), v.getBitrate(), codecOf(v),
                    v.getContent(), true, null, false, null));
            expires = Math.min(expires, expiryOf(v.getContent()));
        }
        for (VideoStream v : info.getVideoStreams()) {
            // muxed (360p itag 18): a fallback when no adaptive stream is usable
            if (!usable(v.getDeliveryMethod(), v.isUrl()) || v.isVideoOnly()) {
                continue;
            }
            variants.add(new VideoVariant(v.getWidth(), v.getHeight(), v.getFps(), v.getBitrate(), codecOf(v),
                    v.getContent(), false, null, false, null));
            expires = Math.min(expires, expiryOf(v.getContent()));
        }
        boolean adaptive = variants.stream().anyMatch(VideoVariant::videoOnly);
        if (adaptive) {
            variants.removeIf(v -> !v.videoOnly()); // never mix a muxed 360p into the adaptive ladder
        }
        List<AudioTrack> audio = new ArrayList<>();
        if (adaptive || variants.isEmpty()) {
            for (AudioStream a : info.getAudioStreams()) {
                if (!usable(a.getDeliveryMethod(), a.isUrl())) {
                    continue;
                }
                audio.add(audioTrack(a));
                expires = Math.min(expires, expiryOf(a.getContent()));
            }
        }
        if (variants.isEmpty() && audio.isEmpty()) {
            throw new ResolveException(ResolveException.NOTHING_PLAYABLE,
                    "no progressive stream (" + info.getVideoOnlyStreams().size() + " video, "
                            + info.getAudioStreams().size() + " audio)");
        }
        long durationMs = info.getDuration() > 0 ? info.getDuration() * 1000 : -1;
        return new ResolvedMedia(title, durationMs, SourceType.YOUTUBE, List.copyOf(variants), List.copyOf(audio),
                subtitles(info), expires == Long.MAX_VALUE ? System.currentTimeMillis() + DEFAULT_EXPIRY_MS : expires,
                List.of(), Map.of());
    }

    private static boolean usable(DeliveryMethod m, boolean isUrl) {
        return isUrl && m == DeliveryMethod.PROGRESSIVE_HTTP;
    }

    private static String codecOf(VideoStream v) {
        String c = v.getCodec();
        if (c != null && !c.isEmpty()) {
            return c;
        }
        MediaFormat f = v.getFormat();
        return f == MediaFormat.WEBM ? "vp9" : f == null ? "" : f.getName().toLowerCase(Locale.ROOT);
    }

    static AudioTrack audioTrack(AudioStream a) {
        Locale loc = a.getAudioLocale();
        String lang = loc == null ? "" : loc.toLanguageTag().toLowerCase(Locale.ROOT);
        if (lang.equals("und")) {
            lang = "";
        }
        AudioKind kind = AudioKind.UNKNOWN;
        if (a.getAudioTrackType() != null) {
            kind = switch (a.getAudioTrackType()) {
                case ORIGINAL -> AudioKind.ORIGINAL;
                case DUBBED -> AudioKind.DUBBED;
                case DESCRIPTIVE -> AudioKind.DESCRIPTIVE;
                default -> AudioKind.UNKNOWN;
            };
        }
        String id = a.getAudioTrackId() == null ? "default" : a.getAudioTrackId();
        String name = a.getAudioTrackName() != null ? a.getAudioTrackName()
                : lang.isEmpty() ? "Audio" : Locale.forLanguageTag(lang).getDisplayLanguage(Locale.ENGLISH);
        String codec = a.getCodec() != null ? a.getCodec()
                : a.getFormat() == null ? "" : a.getFormat().getName().toLowerCase(Locale.ROOT);
        int bitrate = a.getAverageBitrate() > 0 ? a.getAverageBitrate() * 1000 : a.getBitrate();
        return new AudioTrack(id, lang, name, kind, kind == AudioKind.ORIGINAL, a.getContent(), null, codec, bitrate,
                false);
    }

    static List<SubtitleTrack> subtitles(StreamInfo info) {
        List<SubtitleTrack> out = new ArrayList<>();
        for (SubtitlesStream s : info.getSubtitles()) {
            if (!s.isUrl() || s.getFormat() == null) {
                continue;
            }
            // StreamInfo lists TTML; the timedtext URL serves WebVTT with fmt=vtt
            String u = s.getContent().replaceAll("([?&])fmt=[^&]*", "$1fmt=vtt");
            if (!u.contains("fmt=vtt")) {
                u = u + (u.contains("?") ? "&" : "?") + "fmt=vtt";
            }
            String lang = s.getLanguageTag() == null ? "" : s.getLanguageTag().toLowerCase(Locale.ROOT);
            String name = s.getName() != null ? s.getName() : s.getDisplayLanguageName();
            SubtitleTrack t = new SubtitleTrack(lang, name, s.isAutoGenerated(), u, "webvtt");
            if (out.stream().noneMatch(o -> o.language().equals(t.language()) && o.autoGenerated() == t.autoGenerated()
                    && o.name().equals(t.name()))) {
                out.add(t);
            }
        }
        return List.copyOf(out);
    }

    /** @return the {@code expire} query parameter of a googlevideo URL in epoch ms, or now + 5 h */
    static long expiryOf(String url) {
        int i = url.indexOf("expire=");
        if (i < 0) {
            i = url.indexOf("/expire/");
            if (i >= 0) {
                i += 8;
            }
        } else {
            i += 7;
        }
        if (i >= 0) {
            int j = i;
            while (j < url.length() && Character.isDigit(url.charAt(j))) {
                j++;
            }
            if (j > i) {
                try {
                    return Long.parseLong(url.substring(i, j)) * 1000;
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
        }
        return System.currentTimeMillis() + DEFAULT_EXPIRY_MS;
    }

    static ResolvedMedia playlist(String url, int limit) throws IOException, ExtractionException {
        PlaylistInfo info = PlaylistInfo.getInfo(ServiceList.YouTube, url);
        List<PlaylistEntry> entries = new ArrayList<>();
        addItems(entries, info.getRelatedItems(), limit);
        Page next = info.getNextPage();
        while (entries.size() < limit && Page.isValid(next)) {
            ListExtractor.InfoItemsPage<StreamInfoItem> page = PlaylistInfo.getMoreItems(ServiceList.YouTube, url,
                    next);
            addItems(entries, page.getItems(), limit);
            next = page.getNextPage();
        }
        return new ResolvedMedia(info.getName() == null ? "" : info.getName(), -1, SourceType.YOUTUBE, List.of(),
                List.of(), List.of(), 0, List.copyOf(entries), Map.of());
    }

    private static void addItems(List<PlaylistEntry> out, List<StreamInfoItem> items, int limit) {
        for (StreamInfoItem it : items) {
            if (out.size() >= limit) {
                return;
            }
            long d = it.getDuration() > 0 ? it.getDuration() * 1000 : -1;
            if (it.getStreamType() == StreamType.LIVE_STREAM) {
                d = ResolvedMedia.LIVE;
            }
            out.add(new PlaylistEntry(it.getUrl(), it.getName() == null ? "" : it.getName(), d));
        }
    }
}
