package org.chubur.mineTV.media.subtitle;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.chubur.mineTV.media.hls.HlsPlaylist;
import org.chubur.mineTV.media.resolve.Http;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Downloads an external subtitle track (MOD_PROMPT §6) into a {@link SubtitleTimeline} on a virtual thread.
 * <ul>
 *   <li>{@code webvtt}: one file (YouTube captions), loaded once.</li>
 *   <li>{@code hls-webvtt}: an HLS subtitle media playlist of a VOD; its segments are loaded around the playback
 *       position (from 10 s behind to 60 s ahead), nearest first, so a long video needs no burst of requests.
 *       Live HLS subtitle playlists are not loaded (their cues would need the live PDT mapping).</li>
 * </ul>
 */
public final class SubtitleLoader implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/Subtitles");
    private static final long BEHIND_US = 10_000_000;
    private static final long AHEAD_US = 60_000_000;

    private final SubtitleTimeline timeline = new SubtitleTimeline();
    private final Thread thread;
    private volatile boolean closed;
    private volatile String failure;

    /**
     * @param url         track URL
     * @param format      {@code webvtt} or {@code hls-webvtt}
     * @param headers     extra request headers
     * @param position    current media position (µs)
     * @param streamStart the player's media-time origin in stream µs, null until known
     */
    public SubtitleLoader(String url, String format, Map<String, String> headers, LongSupplier position,
                          Supplier<Long> streamStart) {
        this.thread = Thread.ofVirtual().name("MineTV subtitles").start(() -> {
            try {
                if ("hls-webvtt".equals(format)) {
                    loadHls(url, headers, position, streamStart);
                } else {
                    loadFile(url, headers, streamStart);
                }
            } catch (InterruptedException e) {
                // closed
            } catch (IOException | RuntimeException e) {
                if (!closed) {
                    failure = e.getMessage();
                    LOG.warn("Subtitles from {} failed: {}", Http.shorten(url), e.toString());
                }
            }
        });
    }

    public SubtitleTimeline timeline() {
        return timeline;
    }

    /** @return why loading stopped, or null */
    public String failure() {
        return failure;
    }

    private void loadFile(String url, Map<String, String> headers, Supplier<Long> streamStart)
            throws IOException, InterruptedException {
        WebVtt.Parsed parsed = WebVtt.parse(Http.getText(url, headers));
        long start = parsed.hasMap() ? awaitStart(streamStart) : 0;
        parsed.onMediaTimeline(start).forEach(timeline::add);
        LOG.info("Loaded {} subtitle cues", parsed.cues().size());
    }

    private void loadHls(String url, Map<String, String> headers, LongSupplier position, Supplier<Long> streamStart)
            throws IOException, InterruptedException {
        HlsPlaylist.Media media = HlsPlaylist.parseMedia(Http.getText(url, headers), URI.create(url));
        if (!media.endList()) {
            failure = "live subtitles";
            LOG.info("Live HLS subtitles are not shown");
            return;
        }
        List<HlsPlaylist.Segment> segments = media.segments();
        long[] startUs = new long[segments.size()];
        long t = 0;
        for (int i = 0; i < segments.size(); i++) {
            startUs[i] = t;
            t += segments.get(i).durationUs();
        }
        boolean[] loaded = new boolean[segments.size()];
        long streamOrigin = awaitStart(streamStart);
        while (!closed) {
            int next = SubtitleLoader.nextSegment(startUs, loaded, t, position.getAsLong());
            if (next < 0) {
                Thread.sleep(500);
                continue;
            }
            loaded[next] = true;
            String text = Http.getText(segments.get(next).uri().toString(), headers);
            WebVtt.Parsed parsed = WebVtt.parse(text);
            parsed.onMediaTimeline(streamOrigin).forEach(timeline::add);
        }
    }

    /**
     * The not yet loaded segment overlapping {@code [pos − 10 s, pos + 60 s]} that is nearest to {@code pos}.
     *
     * @param startUs start of each segment on the playlist timeline
     * @param endUs   end of the last segment
     * @return its index, or -1 when the window is loaded
     */
    static int nextSegment(long[] startUs, boolean[] loaded, long endUs, long pos) {
        int best = -1;
        long bestDist = Long.MAX_VALUE;
        for (int i = 0; i < startUs.length; i++) {
            long s = startUs[i];
            long e = i + 1 < startUs.length ? startUs[i + 1] : endUs;
            if (loaded[i] || e < pos - BEHIND_US || s > pos + AHEAD_US) {
                continue;
            }
            long dist = pos < s ? s - pos : pos > e ? pos - e : 0;
            if (dist < bestDist) {
                best = i;
                bestDist = dist;
            }
        }
        return best;
    }

    private long awaitStart(Supplier<Long> streamStart) throws InterruptedException {
        while (!closed) {
            Long s = streamStart.get();
            if (s != null) {
                return s;
            }
            Thread.sleep(100);
        }
        throw new InterruptedException();
    }

    @Override
    public void close() {
        closed = true;
        thread.interrupt();
    }
}
