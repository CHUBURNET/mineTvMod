package org.chubur.mineTV.media.resolve;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.chubur.mineTV.media.MediaTitles;
import org.chubur.mineTV.media.io.FfmpegHttpIo;
import org.chubur.mineTV.media.io.HttpSource;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.source.SourceDetector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves media URLs on a small pool of background threads (never on the render thread) and caches the
 * results until shortly before their URLs expire, so several screens and quick reopenings share one
 * resolution.
 */
public final class ResolverService implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/resolve");
    /** Resolutions without an expiry (HLS, direct) are reused for this long. */
    private static final long DEFAULT_TTL_MS = 10 * 60_000L;
    /** Live manifests change: reuse them only briefly. */
    private static final long LIVE_TTL_MS = 30_000L;
    /** A cached result is not handed out closer than this to its expiry. */
    private static final long EXPIRY_MARGIN_MS = 5 * 60_000L;

    private record Cached(CompletableFuture<ResolvedMedia> future, long createdMs) {
    }

    private final ExecutorService pool;
    private final Map<String, Cached> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > 64;
        }
    };

    public ResolverService() {
        AtomicInteger n = new AtomicInteger();
        pool = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "MineTV resolver " + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        ((ThreadPoolExecutor) pool).allowCoreThreadTimeOut(true);
    }

    /**
     * @param url   media URL
     * @param fresh ignore the cache (re-resolve after an HTTP 403/410)
     * @return the resolution (fails with {@link ResolveException} for user-facing errors)
     */
    public synchronized CompletableFuture<ResolvedMedia> resolve(String url, boolean fresh) {
        long now = System.currentTimeMillis();
        Cached e = cache.get(url);
        if (e != null && !fresh && usable(e, now)) {
            return e.future();
        }
        CompletableFuture<ResolvedMedia> f = CompletableFuture.supplyAsync(() -> {
            long t0 = System.nanoTime();
            try {
                ResolvedMedia m = resolveNow(url);
                LOG.info("Resolved {} in {} ms: '{}' {}, {} variants, {} audio tracks, {} subtitles{}",
                        Http.shorten(url), (System.nanoTime() - t0) / 1_000_000, m.title(), m.sourceType(),
                        m.variants().size(), m.audioTracks().size(), m.subtitles().size(),
                        m.live() ? ", live" : m.isPlaylist() ? ", playlist of " + m.playlist().size() : "");
                return m;
            } catch (ResolveException ex) {
                LOG.warn("Cannot resolve {}: {} ({})", Http.shorten(url), ex.getMessage(), ex.key());
                throw new java.util.concurrent.CompletionException(ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CompletionException(
                        new ResolveException(ResolveException.FAILED, "interrupted"));
            } catch (Exception ex) {
                LOG.warn("Cannot resolve {}", Http.shorten(url), ex);
                throw new java.util.concurrent.CompletionException(new ResolveException(ResolveException.FAILED,
                        ex.getMessage() == null ? ex.toString() : ex.getMessage(), ex));
            }
        }, pool);
        cache.put(url, new Cached(f, now));
        return f;
    }

    private static boolean usable(Cached e, long now) {
        if (!e.future().isDone()) {
            return true;
        }
        if (e.future().isCompletedExceptionally()) {
            return now - e.createdMs() < 10_000; // retry failures after a while
        }
        ResolvedMedia m = e.future().join();
        if (m.live()) {
            return now - e.createdMs() < LIVE_TTL_MS;
        }
        if (m.expiresAtMs() > 0) {
            return now < m.expiresAtMs() - EXPIRY_MARGIN_MS;
        }
        return now - e.createdMs() < DEFAULT_TTL_MS;
    }

    /** Playlist size limit (HelloAck {@code playlistImportLimit}); updated by the session. */
    private static volatile int playlistLimit = 200;

    public static void setPlaylistLimit(int limit) {
        playlistLimit = Math.max(1, limit);
    }

    /** Resolves on the calling thread. */
    public static ResolvedMedia resolveNow(String url) throws IOException, InterruptedException {
        SourceType type = SourceDetector.detect(url);
        return switch (type) {
            case YOUTUBE -> org.chubur.mineTV.media.resolve.youtube.YoutubeResolver.resolve(url, playlistLimit);
            case TWITCH_LIVE, TWITCH_VOD, TWITCH_CLIP ->
                    org.chubur.mineTV.media.resolve.twitch.TwitchResolver.resolve(url);
            case HLS -> HlsResolver.resolve(url, null, SourceType.HLS, Map.of(), 0);
            default -> direct(url);
        };
    }

    /** A direct URL: one muxed variant probed by FFmpeg; an HLS playlist without the .m3u8 suffix is detected. */
    static ResolvedMedia direct(String url) throws IOException, InterruptedException {
        if (FfmpegHttpIo.handles(url)) {
            byte[] head = new byte[2048];
            int n = 0;
            try (HttpSource src = new HttpSource(url, Map.of(), 0, head.length)) {
                int r;
                while (n < head.length && (r = src.read(head, n, head.length - n)) > 0) {
                    n += r;
                }
            } catch (Http.StatusException e) {
                throw new ResolveException(ResolveException.UNAVAILABLE, e.getMessage(), e);
            }
            String start = new String(head, 0, n, StandardCharsets.UTF_8).stripLeading();
            if (start.startsWith("﻿")) {
                start = start.substring(1);
            }
            if (start.startsWith("#EXTM3U")) {
                return HlsResolver.resolve(url, null, SourceType.HLS, Map.of(), 0);
            }
        }
        ResolvedMedia.VideoVariant only = new ResolvedMedia.VideoVariant(0, 0, 0, 0, "", url, false, null, false,
                null);
        return new ResolvedMedia(MediaTitles.fromUrl(url), -1, SourceType.DIRECT, List.of(only), List.of(),
                List.of(), 0, List.of(), Map.of());
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
