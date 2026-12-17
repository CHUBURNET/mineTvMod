package org.chubur.mineTV.client.ffmpeg;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.ffmpeg.VideoDecoders;
import org.chubur.mineTV.media.resolve.VideoCodecs;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The single place that loads FFmpeg on the client. Loading (extracting ~60 MB of DLLs on first start) runs on
 * a background thread started at client init, so it never delays the game.
 */
public final class NativeFfmpeg {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/ffmpeg");
    private static volatile @Nullable CompletableFuture<Ffmpeg> loading;
    private static volatile @Nullable String failure;

    private NativeFfmpeg() {
    }

    /**
     * Starts loading.
     *
     * @param gameDir        the game directory; bundled natives go to {@code <gameDir>/minetv/natives/}
     * @param configuredPath client option {@code ffmpegLibraryPath} ("" = none), tried first
     */
    public static synchronized void start(Path gameDir, String configuredPath) {
        if (loading != null) {
            return;
        }
        loading = CompletableFuture.supplyAsync(() -> {
            try {
                long t0 = System.nanoTime();
                Ffmpeg ff = FfmpegLibrary.load(gameDir.resolve("minetv").resolve("natives"), configuredPath);
                if (FfmpegLibrary.configuredFailure() != null) {
                    LOG.warn("ffmpegLibraryPath '{}' not usable: {}", configuredPath,
                            FfmpegLibrary.configuredFailure());
                }
                LOG.info("FFmpeg loaded in {} ms ({}, {})", (System.nanoTime() - t0) / 1_000_000,
                        FfmpegLibrary.usedConfiguredPath() ? "ffmpegLibraryPath"
                                : FfmpegLibrary.usesBundled() ? "bundled" : "system", FfmpegLibrary.describe(ff));
                VideoDecoders decoders = VideoDecoders.probe(ff);
                VideoCodecs.setDecodable(decoders.decoders().keySet());
                LOG.info("FFmpeg video decoders: {}", decoders.describe());
                return ff;
            } catch (FfmpegLibrary.UnavailableException e) {
                failure = e.getMessage();
                LOG.warn("FFmpeg unavailable: {}", e.getMessage(), e.getCause());
                return null;
            } catch (Throwable t) {
                failure = String.valueOf(t);
                LOG.error("FFmpeg failed to load", t);
                return null;
            }
        }, runnable -> Thread.ofPlatform().daemon().name("MineTV FFmpeg loader").start(runnable));
    }

    /** @return FFmpeg when loaded, {@code null} while loading or when unavailable */
    public static @Nullable Ffmpeg get() {
        CompletableFuture<Ffmpeg> f = loading;
        return f != null && f.isDone() ? f.getNow(null) : null;
    }

    /** @return whether loading has finished (successfully or not) */
    public static boolean done() {
        CompletableFuture<Ffmpeg> f = loading;
        return f != null && f.isDone();
    }

    /** @return the reason FFmpeg is unavailable, or {@code null} */
    public static @Nullable String failure() {
        return failure;
    }
}
