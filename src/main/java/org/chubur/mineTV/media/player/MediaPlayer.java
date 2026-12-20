package org.chubur.mineTV.media.player;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.HardwareDecoder;
import org.chubur.mineTV.media.ffmpeg.VideoDecoders;
import org.chubur.mineTV.media.ffmpeg.FfmpegLayouts;
import org.chubur.mineTV.media.hls.LiveHlsFeed;
import org.chubur.mineTV.media.io.FfmpegHttpIo;
import org.chubur.mineTV.media.resolve.Http;
import org.chubur.mineTV.media.subtitle.SubtitleCue;
import org.chubur.mineTV.media.subtitle.SubtitleText;
import org.chubur.mineTV.media.subtitle.SubtitleTimeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plays one item from one input (muxed) or two inputs (separate video and audio: YouTube DASH, HLS audio
 * renditions), each with its own demux thread, plus a video decode thread and an audio decode thread
 * (MOD_PROMPT §4).
 *
 * <pre>
 *  input(s) ──AVPacket*──► PacketQueue(video) ──► video decode ──sws→RGBA──────────────────► FrameQueue ──► render
 *           └─AVPacket*──► PacketQueue(audio) ──► audio decode ──atempo──swr(S16, comp.)──► AudioOutput (clock)
 * </pre>
 *
 * <p><b>Separate inputs</b> share one timeline: the audio input uses the video input's start time as its base,
 * every seek is applied to both, and each input is bounded by its own packet queue (the decoders are paced by
 * the audio clock), so neither runs free.
 *
 * <p><b>Live HLS</b> ({@link Source#live}): the segments are downloaded by {@link LiveHlsFeed} and read through a
 * custom AVIOContext; every packet is re-timed onto the program-date-time timeline
 * ({@code media time = PDT − liveEpochMs}), so the clock is a PDT and players on different machines can be
 * synchronised to {@code serverNow − latency}. A seek restarts the feed at the target's segment.
 *
 * <p><b>Clock.</b> The render thread calls {@link #pollFrame} once per rendered frame: it samples the audio
 * clock, picks the newest frame with PTS ≤ clock + ½·frame and records the A/V offset. Nothing on the render
 * thread blocks. Without an audio stream the clock is the monotonic system clock, advancing at the same rate
 * (speed × compensation) the audio would.
 *
 * <p><b>Seek (in place).</b> {@link #seek} starts a new <i>generation</i>: the frame queue and the audio
 * output are flushed at once and accept only data of the new generation; the demux thread seeks the open
 * input to the keyframe before the target ({@code avformat_seek_file}) and flushes the packet queues, tagging
 * new packets with the generation; each decoder notices the new serial on the next packet it takes, flushes
 * its codec, filter graph and resampler, and decodes and discards up to the target. A <i>following</i> seek
 * (the server timeline keeps moving) aims at {@code target + elapsed·speed}, evaluated when the first audio
 * sample is kept, so the time the seek takes is already compensated. Decoder threads stay alive after end of
 * stream, so seeking back from the end works without reopening.
 *
 * <p><b>Speed</b> (0.25–2.0): an {@code abuffer → atempo[→ atempo] → abuffersink} graph between the decoder and
 * the resampler; changing it re-seeks in place to the current position. <b>Rate compensation</b> (±4 %):
 * {@code swr_set_compensation} on every conversion. Each audio chunk carries the media time it covers, so the
 * clock accounts for both.
 *
 * <p>All native resources are released by the demux thread when it exits, after {@link #close}.
 */
public final class MediaPlayer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/player");

    /** Lifecycle. */
    public enum State { OPENING, PLAYING, ENDED, FAILED, CLOSED }

    /** Speed range (PROTOCOL.md §10.1 {@code invalid_value}). */
    public static final double MIN_SPEED = 0.25;
    public static final double MAX_SPEED = 2.0;
    /** Rate compensation limit (MOD_PROMPT §4). */
    public static final double MAX_COMPENSATION = 0.04;

    /**
     * Playback options.
     *
     * @param startUs       media position to start at (accurate seek)
     * @param follow        whether the start position moves with time (server timeline in PLAYING state)
     * @param speed         initial playback speed
     * @param maxWidth      decode output cap (MOD_PROMPT §4 maxDecodeResolution)
     * @param maxHeight     decode output cap
     * @param formatOptions avformat/protocol options (HTTP user agent, reconnect, timeouts)
     */
    public record Options(long startUs, boolean follow, double speed, int maxWidth, int maxHeight,
                          Map<String, String> formatOptions, boolean hardwareDecoding, long resumeKeepBytes,
                          long resumeKeepUs) {

        /** Audio-only mode: default limits of the packets kept for an instant video resume. */
        public static final long DEFAULT_RESUME_KEEP_BYTES = 32L << 20;
        public static final long DEFAULT_RESUME_KEEP_US = 10_000_000L;

        /** @return these options with hardware video decoding switched on or off */
        public Options withHardwareDecoding(boolean on) {
            return new Options(startUs, follow, speed, maxWidth, maxHeight, formatOptions, on, resumeKeepBytes,
                    resumeKeepUs);
        }

        /**
         * @return these options with other limits for the video packets kept in audio-only mode (from the last
         *         keyframe; above either limit they are dropped and video resumes at the next keyframe)
         */
        public Options withResumeKeep(long bytes, long us) {
            return new Options(startUs, follow, speed, maxWidth, maxHeight, formatOptions, hardwareDecoding,
                    Math.max(0, bytes), Math.max(0, us));
        }

        /** Options for an HTTP(S) or file input with the MOD_PROMPT §3 network settings. */
        public static Options defaults(long startUs, boolean follow, double speed) {
            Map<String, String> o = new LinkedHashMap<>();
            o.put("user_agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/131.0 Safari/537.36");
            o.put("reconnect", "1");
            o.put("reconnect_streamed", "1");
            o.put("reconnect_on_network_error", "1");
            o.put("reconnect_delay_max", "5");
            o.put("rw_timeout", "15000000");
            return new Options(startUs, follow, speed, 1920, 1080, o, false, DEFAULT_RESUME_KEEP_BYTES,
                    DEFAULT_RESUME_KEEP_US);
        }

        /** Fixed start position at normal speed. */
        public static Options defaults(long startUs) {
            return defaults(startUs, false, 1.0);
        }
    }

    /**
     * What to open.
     *
     * @param url         primary input (video, or everything when muxed); for live: an HLS media playlist
     * @param audioUrl    separate audio input, or null
     * @param live        whether the inputs are live HLS media playlists, played on the PDT timeline
     * @param liveEpochMs PDT (epoch ms) that media time 0 stands for (live only)
     * @param serverNowMs server clock, used to synthesise a PDT when the playlist has none (live only)
     * @param headers     HTTP request headers for the inputs
     */
    public record Source(String url, String audioUrl, boolean live, long liveEpochMs, LongSupplier serverNowMs,
                         Map<String, String> headers) {
        public static Source of(String url) {
            return new Source(url, null, false, 0, null, Map.of());
        }
    }

    /**
     * One seek (generation 0 is the initial open).
     *
     * @param generation   generation started by the seek
     * @param targetUs     requested media position
     * @param follow       whether the target moves on with time while the seek runs
     * @param requestNanos {@link System#nanoTime()} of the request
     * @param rate         media rate at which a following target moves
     */
    record SeekRequest(int generation, long targetUs, boolean follow, long requestNanos, double rate, long leadUs) {
        /** @return the target at {@code nowNanos} */
        long effectiveTarget(long nowNanos) {
            if (!follow) {
                return targetUs;
            }
            return targetUs + Math.round(Math.max(0, nowNanos - requestNanos) / 1000.0 * rate);
        }

        /**
         * @return where the first kept audio sample must be at {@code nowNanos}: the effective target plus the
         *         learned time between that decision and the sample being heard (prebuffer, output start)
         */
        long startTarget(long nowNanos) {
            return follow ? effectiveTarget(nowNanos) + Math.round(leadUs * rate) : targetUs;
        }
    }

    /**
     * Learned start latency of following seeks (decision → audible), shared by all players of the process:
     * after each following seek the residual {@code clock − target} at the first clock sample corrects it.
     */
    private static volatile long followLeadUs;
    private static final long MAX_FOLLOW_LEAD_US = 300_000;

    private static final long QUEUE_TARGET_US = 3_000_000;
    private static final long QUEUE_MAX_BYTES = 48L << 20;
    /** Audio-only mode: the most bytes of one group of pictures kept for an instant resume. */
    private static final int FRAME_SLOTS = 8;
    private static final int SWS_BILINEAR = 2;
    private static final int AVDISCARD_NONREF = 8;
    /** Decoded audio whose PTS jumps by more than this (and is no fillable gap) restarts the media-time bookkeeping. */
    private static final long AUDIO_DISCONTINUITY_US = 100_000;
    /** Forward PTS gaps in the audio from this size up to {@link #MAX_AUDIO_GAP_FILL_US} are played as silence. */
    static final long MIN_AUDIO_GAP_FILL_US = 20_000;
    /** Larger forward jumps are timestamp resets, not missing audio: re-anchor instead of waiting. */
    static final long MAX_AUDIO_GAP_FILL_US = 2_000_000;
    private static final int SILENCE_CHUNK_FRAMES = 4096;
    /** Audio frames this far before the seek target are dropped before filtering (atempo window margin). */
    private static final long PRE_DISCARD_MARGIN_US = 300_000;
    /** Video frames this much before a following target are still converted (render picks among them). */
    private static final long FOLLOW_VIDEO_MARGIN_US = 50_000;

    private final Ffmpeg ff;
    private final String url;
    private final Source source;
    private final Options options;
    private final AudioOutput.Factory audioFactory;
    private final AtomicBoolean closing = new AtomicBoolean();
    /** HTTP status of the last failed request of an input (403/410: the resolved URL expired), 0 if none. */
    private volatile int httpStatus;
    /**
     * Native abort flag read by FFmpeg's interrupt callback: a C string, empty while playing and {@code "\1"}
     * once closing ({@link #INTERRUPT_FN} returns its length). Kept by this player for its whole life, so FFmpeg
     * can never read freed memory through it.
     */
    private final MemorySegment abortFlag = Arena.ofAuto().allocate(8);
    private final FrameQueue frames = new FrameQueue(FRAME_SLOTS);
    private final PacketQueue<MemorySegment> videoPackets;
    private final PacketQueue<MemorySegment> audioPackets;
    private final List<Input> inputs = new ArrayList<>();
    private final AtomicInteger generation = new AtomicInteger();
    /** Start time of the primary input (µs), shared by a separate audio input; set once. */
    private final CompletableFuture<Long> baseUs = new CompletableFuture<>();
    /** Text subtitle streams of the primary input (MOD_PROMPT §6), known once it is open. */
    private volatile List<EmbeddedSubtitle> embeddedSubtitles = List.of();
    /** Cues per embedded subtitle stream index, filled by the demux thread whether or not one is shown. */
    private final Map<Integer, SubtitleTimeline> embeddedCues = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Thread videoThread;
    private volatile Thread audioThread;
    private volatile SeekRequest request;

    private volatile State state = State.OPENING;
    private volatile String error;
    private volatile boolean hasVideo;
    private volatile boolean hasAudio;
    private volatile int videoWidth;
    private volatile int videoHeight;
    private volatile long durationUs = -1;
    private volatile String videoCodec = "";
    private volatile String audioCodec = "";
    private volatile int videoEndedGen = -1;
    private volatile int audioEndedGen = -1;
    private volatile boolean skipNonRef;
    private volatile AudioOutput audioOut;
    private volatile float gain = 1f;
    private volatile boolean spatial;
    private volatile double[] spatialPos = {0, 0, 0};
    private volatile boolean paused;
    /**
     * Start gate: the audio output stays paused until the video has a frame of the current generation (at most
     * {@link #START_GATE_NANOS}), so playback does not begin with a frozen first frame while the video decoder
     * works from the keyframe to the target (seen with 1080p60 network streams: 0.4 s). The following-seek lead
     * learns this time like any other part of the start latency.
     */
    private volatile int videoReadyGen = -1;
    private volatile boolean videoEnabled = true;
    private volatile boolean videoResync;
    /** packets replayed at the last video resume; -1 = none kept (waited for a keyframe), 0 = no resume yet */
    private volatile int lastResumeReplayed;
    /**
     * Software video decoding threads. FFmpeg's automatic count (cores + 1, 13 here) let native memory grow by
     * ~1.65 MB per screen created and deleted, with no plateau (the frame threads' per-thread buffers fragment the
     * C heap); 4 threads reach a plateau and still decode 1080p60 at full rate (M8 measurements).
     * {@code -Dminetv.video.threads} overrides it for measurements.
     */
    private static final int SOFTWARE_VIDEO_THREADS = Integer.getInteger("minetv.video.threads",
            Math.min(4, Runtime.getRuntime().availableProcessors()));
    private volatile int[] hardwarePool;
    private volatile String videoDecoder = "";
    private volatile boolean videoHardwareAttached;
    private volatile long hardwareFrames;
    private volatile long gateStartNanos = System.nanoTime();
    private boolean outPaused;
    static final long START_GATE_NANOS = 3_000_000_000L;
    private volatile double speed;
    private volatile double compensation = 1.0;
    private volatile long decodedVideoFrames;

    // render-thread state
    private final SmoothedClock smoothed = new SmoothedClock(60_000, 0.08);
    private final AvSyncStats stats = new AvSyncStats();
    private boolean shownAny;
    private boolean advancing;
    private long sysAnchorUs = SmoothedClock.NONE;
    private long sysAnchorNanos;
    private long lastClockUs = SmoothedClock.NONE;
    private long lastDropCheckNanos;
    private long lastDropCount;
    private long seekStartNanos;
    private long lastSeekLatencyUs = -1;
    private long lastFollowResidualUs;

    /**
     * Creates and starts a player.
     *
     * @param ff           loaded FFmpeg
     * @param url          input URL or file path
     * @param options      options
     * @param audioFactory opens the audio output once the audio format is known
     */
    public MediaPlayer(Ffmpeg ff, String url, Options options, AudioOutput.Factory audioFactory) {
        this(ff, Source.of(url), options, audioFactory);
    }

    /**
     * Creates and starts a player for one or two inputs.
     *
     * @param ff           loaded FFmpeg
     * @param source       inputs
     * @param options      options
     * @param audioFactory opens the audio output once the audio format is known
     */
    public MediaPlayer(Ffmpeg ff, Source source, Options options, AudioOutput.Factory audioFactory) {
        this.ff = ff;
        this.url = source.url();
        this.source = source;
        this.options = options;
        this.audioFactory = audioFactory;
        this.speed = clampSpeed(options.speed());
        long now = System.nanoTime();
        this.request = new SeekRequest(0, Math.max(0, options.startUs()), options.follow(), now, speed, followLeadUs);
        this.seekStartNanos = now;
        this.smoothed.setSpeed(speed);
        this.videoPackets = new PacketQueue<>(ff::packetFree);
        this.audioPackets = new PacketQueue<>(ff::packetFree);
        if (source.audioUrl() == null) {
            inputs.add(new Input(source.url(), true, true, true));
        } else {
            hasAudio = true; // known up front: the clock must not start on the system clock and jump later
            inputs.add(new Input(source.url(), true, false, true));
            inputs.add(new Input(source.audioUrl(), false, true, false));
        }
        if (source.live()) {
            baseUs.complete(0L); // live packets are re-timed onto PDT − epoch
        }
        for (Input in : inputs) {
            in.start();
        }
    }

    private static double clampSpeed(double s) {
        return Double.isFinite(s) ? Math.clamp(s, MIN_SPEED, MAX_SPEED) : 1.0;
    }

    // ================================================================== render-thread API

    /**
     * Samples the master clock.
     *
     * @param nowNanos {@link System#nanoTime()}
     * @return media time in µs, or {@link SmoothedClock#NONE} while not started (opening, seeking)
     */
    public long clockUs(long nowNanos) {
        long c = sampleClock(nowNanos);
        if (c != SmoothedClock.NONE && seekStartNanos != 0) {
            SeekRequest r = request;
            boolean following = r.follow() && hasAudio && !paused;
            if (following && !advancing) {
                // The first position of a following start can be the frozen head of a queue that has not
                // started playing yet (prebuffer, start gate): measure once it moves, so the output start
                // latency is part of the learned lead.
                return c;
            }
            lastSeekLatencyUs = (nowNanos - seekStartNanos) / 1000;
            seekStartNanos = 0;
            if (following) {
                long residual = c - r.effectiveTarget(nowNanos);
                if (Math.abs(residual) < 4 * MAX_FOLLOW_LEAD_US) { // ignore outliers (stall, device change)
                    followLeadUs = Math.clamp(followLeadUs - residual / 2, 0, MAX_FOLLOW_LEAD_US);
                }
                lastFollowResidualUs = residual;
            }
        }
        return c;
    }

    private long sampleClock(long nowNanos) {
        int g = generation.get();
        AudioOutput out = audioOut;
        if (hasAudio && audioEndedGen != g || out != null && !out.drained()) {
            if (out == null) {
                advancing = false;
                return SmoothedClock.NONE;
            }
            AudioOutput.Position p = out.position();
            advancing = p.advancing() && !paused;
            long c = smoothed.update(p.mediaUs(), advancing, nowNanos);
            if (c != SmoothedClock.NONE) {
                lastClockUs = c;
                sysAnchorUs = SmoothedClock.NONE;
            }
            return c;
        }
        // No audio (or audio finished before video): monotonic system clock at speed × compensation.
        if (sysAnchorUs == SmoothedClock.NONE) {
            long start;
            if (lastClockUs != SmoothedClock.NONE) {
                start = lastClockUs;
            } else {
                long first = frames.peekPts();
                if (first == Long.MIN_VALUE) {
                    advancing = false;
                    return SmoothedClock.NONE;
                }
                SeekRequest r = request;
                start = r.follow() && !paused ? Math.max(first, r.effectiveTarget(nowNanos)) : first;
            }
            sysAnchorUs = start;
            sysAnchorNanos = nowNanos;
        }
        if (paused || state == State.ENDED) {
            sysAnchorUs = lastClockUs == SmoothedClock.NONE ? sysAnchorUs : lastClockUs;
            sysAnchorNanos = nowNanos;
            advancing = false;
            lastClockUs = sysAnchorUs;
            return sysAnchorUs;
        }
        advancing = true;
        lastClockUs = sysAnchorUs + Math.round((nowNanos - sysAnchorNanos) / 1000.0 * speed * compensation);
        return lastClockUs;
    }

    /** Re-anchors the system clock before a rate change so the change applies from now on. */
    private void reanchorSystemClock(long nowNanos) {
        if (sysAnchorUs != SmoothedClock.NONE && lastClockUs != SmoothedClock.NONE) {
            sampleClock(nowNanos);
            sysAnchorUs = lastClockUs;
            sysAnchorNanos = nowNanos;
        }
    }

    /**
     * Picks the frame to show now. The caller uploads it and must then {@link #releaseFrame} it.
     *
     * @param nowNanos {@link System#nanoTime()}
     * @return a new frame, or {@code null} to keep showing the previous one
     */
    public VideoFrame pollFrame(long nowNanos) {
        long clock = clockUs(nowNanos);
        VideoFrame f = frames.pick(clock, !shownAny);
        if (f != null) {
            if (clock != SmoothedClock.NONE && shownAny) {
                stats.record(f.ptsUs() - clock);
            }
            shownAny = true;
        }
        if (state == State.OPENING && clock != SmoothedClock.NONE) {
            state = State.PLAYING;
        }
        checkDecoderSpeed(nowNanos);
        updateEnded();
        if (outPaused && !paused) {
            refreshOutputPause(); // start-gate timeout
        }
        return f;
    }

    /** Returns an uploaded frame to the pool. */
    public void releaseFrame(VideoFrame frame) {
        frames.recycle(frame);
    }

    private void checkDecoderSpeed(long nowNanos) {
        if (nowNanos - lastDropCheckNanos < 1_000_000_000L) {
            return;
        }
        lastDropCheckNanos = nowNanos;
        long dropped = frames.dropped();
        long delta = dropped - lastDropCount;
        lastDropCount = dropped;
        // Several late frames per second while nothing is waiting: the decoder cannot keep up.
        if (delta >= 5 * speed && frames.readyCount() == 0 && !skipNonRef && state == State.PLAYING
                && seekStartNanos == 0) {
            skipNonRef = true;
            LOG.info("Decoder too slow for {} ({} late frames/s): skipping non-reference frames", Http.shorten(url), delta);
        }
    }

    private void updateEnded() {
        if (state != State.PLAYING && state != State.OPENING) {
            return;
        }
        int g = generation.get();
        for (Input in : inputs) {
            if (in.endedGen != g) {
                return;
            }
        }
        if (hasVideo && (videoEndedGen != g || frames.readyCount() > 0)) {
            return;
        }
        AudioOutput out = audioOut;
        if (hasAudio && (audioEndedGen != g || out != null && !out.drained())) {
            return;
        }
        state = State.ENDED;
    }

    /**
     * Seeks in place (no reopen).
     *
     * @param targetUs media position
     * @param follow   whether the target keeps moving at the current speed while the seek runs (following a
     *                 playing server timeline); ignored while paused
     */
    public void seek(long targetUs, boolean follow) {
        State s = state;
        if (s == State.FAILED || s == State.CLOSED) {
            return;
        }
        long now = System.nanoTime();
        int g = generation.incrementAndGet();
        long target = Math.max(0, durationUs > 0 ? Math.min(targetUs, durationUs) : targetUs);
        SeekRequest r = new SeekRequest(g, target, follow && !paused, now, speed, followLeadUs);
        request = r;
        gateStartNanos = now;
        frames.flush(g);
        AudioOutput out = audioOut;
        if (out != null) {
            out.flush(g);
        }
        refreshOutputPause();
        smoothed.reset();
        shownAny = false;
        advancing = false;
        sysAnchorUs = SmoothedClock.NONE;
        lastClockUs = SmoothedClock.NONE;
        seekStartNanos = now;
        if (s == State.ENDED) {
            state = State.PLAYING;
        }
        for (Input in : inputs) {
            in.pending.set(r);
            in.wake();
        }
        LOG.debug("Seek {} to {} ms (generation {}, follow {})", Http.shorten(url), target / 1000, g, r.follow());
    }

    /**
     * Changes the playback speed (atempo). Re-seeks in place to the current position, because audio already
     * queued at the old speed would otherwise put the clock off.
     *
     * @param newSpeed 0.25..2.0
     * @param follow   see {@link #seek}
     */
    public void setSpeed(double newSpeed, boolean follow) {
        double s = clampSpeed(newSpeed);
        if (s == speed) {
            return;
        }
        long now = System.nanoTime();
        long pos = positionUs(now);
        reanchorSystemClock(now);
        speed = s;
        smoothed.setSpeed(s * compensation);
        if (pos != SmoothedClock.NONE) {
            seek(pos, follow);
        }
    }

    /**
     * Sets the rate compensation ratio (media rate factor; 1.02 plays 2 % faster), clamped to ±4 %.
     * Applied to audio by {@code swr_set_compensation} on the next conversion.
     */
    public void setCompensation(double ratio) {
        double k = Double.isFinite(ratio) ? Math.clamp(ratio, 1 - MAX_COMPENSATION, 1 + MAX_COMPENSATION) : 1.0;
        if (k == compensation) {
            return;
        }
        reanchorSystemClock(System.nanoTime());
        compensation = k;
        smoothed.setSpeed(speed * k);
    }

    /**
     * @param nowNanos {@link System#nanoTime()}
     * @return the clock when it runs, else the position a pending seek or open is heading for
     */
    public long positionUs(long nowNanos) {
        long c = clockUs(nowNanos);
        if (c != SmoothedClock.NONE) {
            return c;
        }
        SeekRequest r = request;
        return paused ? r.targetUs() : r.effectiveTarget(nowNanos);
    }

    /** @return the window statistics since the last call (normally once per second) */
    public AvSyncStats.Window drainStats() {
        return stats.drain(frames.dropped());
    }

    /** Pauses or resumes playback (PAUSED state, LOCAL pause, singleplayer pause menu). */
    public void setPaused(boolean paused) {
        if (this.paused == paused) {
            return;
        }
        reanchorSystemClock(System.nanoTime());
        this.paused = paused;
        refreshOutputPause();
    }

    /** @return whether the audio output must be paused now: by the user, or held by the start gate */
    private boolean outputShouldPause() {
        if (paused) {
            return true;
        }
        return hasVideo && hasAudio && videoEnabled && videoReadyGen < generation.get()
                && System.nanoTime() - gateStartNanos < START_GATE_NANOS;
    }

    /** Applies {@link #outputShouldPause} to the output; any thread. */
    /**
     * Audio-only mode (MOD_PROMPT §6, a screen out of view): while video is disabled nothing is decoded or
     * converted and the audio clock runs on. The video thread still takes the video packets as the clock reaches
     * them (so the demuxer keeps its usual lead and the network pace) and keeps those since the last keyframe.
     * When video is enabled again that group of pictures is decoded at full speed, the frames before the clock
     * are discarded, and the picture is back without waiting for the next keyframe.
     */
    public void setVideoEnabled(boolean on) {
        if (on == videoEnabled) {
            return;
        }
        if (on) {
            videoResync = true;
        }
        videoEnabled = on;
        refreshOutputPause();
    }

    /** @return whether video is decoded (false in audio-only mode) */
    public boolean videoEnabled() {
        return videoEnabled;
    }

    /** @return whether video was re-enabled and its first picture is not ready yet */
    public boolean resumingVideo() {
        return videoEnabled && videoResync;
    }

    /** @return the video decoder in use: {@code d3d11va}, or {@code software} with the reason */
    public String videoDecoder() {
        return videoDecoder;
    }

    /** @return frames decoded on the GPU and copied back so far */
    /** @return the GPU surface pool of the hardware decoder: {surfaces, width, height, threads}, or null */
    public int[] hardwarePool() {
        return hardwarePool;
    }

    public long hardwareFrames() {
        return hardwareFrames;
    }

    /** @return the position heard now, for pacing the audio-only mode; any thread */
    private long pacingClockUs() {
        AudioOutput out = audioOut;
        if (out != null) {
            long us = out.position().mediaUs();
            if (us != SmoothedClock.NONE) {
                return us;
            }
        }
        return lastClockUs;
    }

    /**
     * Whether the video packets kept in audio-only mode went over a limit: more bytes than {@code maxBytes}, or a pts
     * span from the keyframe longer than {@code maxUs} (unknown timestamps count as no span).
     */
    public static boolean keepLimitExceeded(long bytes, long startUs, long ptsUs, long maxBytes, long maxUs) {
        if (bytes > maxBytes) {
            return true;
        }
        return startUs != Long.MIN_VALUE && ptsUs != Long.MIN_VALUE && ptsUs - startUs > maxUs;
    }

    private static boolean keyPacket(MemorySegment pkt) {
        return (Ffmpeg.i32(pkt, FfmpegLayouts.PKT_FLAGS) & FfmpegLayouts.PKT_FLAG_KEY) != 0;
    }

    private void refreshOutputPause() {
        synchronized (gateLock) {
            AudioOutput out = audioOut;
            boolean want = outputShouldPause();
            if (out != null && want != outPaused) {
                out.setPaused(want);
                outPaused = want;
            }
        }
    }

    private final Object gateLock = new Object();

    public boolean paused() {
        return paused;
    }

    /** Places the audio output: NORMAL (listener-relative stereo) or SPATIAL at a world position. */
    public void setSpatial(boolean spatial, double x, double y, double z) {
        this.spatial = spatial;
        this.spatialPos = new double[] {x, y, z};
        AudioOutput out = audioOut;
        if (out != null) {
            out.setSpatial(spatial, x, y, z);
        }
    }

    /** Sets the output gain (0..2). */
    public void setGain(float gain) {
        this.gain = gain;
        AudioOutput out = audioOut;
        if (out != null) {
            out.setGain(gain);
        }
    }

    public State state() {
        return state;
    }

    /** @return whether a seek (or the open) has not produced a running clock yet */
    public boolean seeking() {
        return seekStartNanos != 0;
    }

    /**
     * @return whether playback should run but does not: opening, seeking, or the audio output starved
     *         (network stall). Valid after {@link #clockUs} was sampled this frame.
     */
    public boolean buffering() {
        State s = state;
        return (s == State.OPENING || s == State.PLAYING) && !paused && (seekStartNanos != 0 || !advancing);
    }

    /** @return the failure reason when {@link #state} is FAILED */
    /** @return the HTTP status behind the last network failure (e.g. 403 for an expired URL), 0 if none */
    public int httpStatus() {
        return httpStatus;
    }

    public String error() {
        return error;
    }

    public boolean hasVideo() {
        return hasVideo;
    }

    public boolean hasAudio() {
        return hasAudio;
    }

    /** @return decoded (scaled) video width, 0 before the first frame */
    public int videoWidth() {
        return videoWidth;
    }

    public int videoHeight() {
        return videoHeight;
    }

    /** @return duration in µs, -1 if unknown */
    /**
     * A text subtitle stream inside the container.
     *
     * @param index    stream index
     * @param codec    FFmpeg codec name
     * @param language lowercase language tag from the stream metadata ("" if none)
     * @param title    stream title ("" if none)
     */
    public record EmbeddedSubtitle(int index, String codec, String language, String title) {
    }

    /** @return the text subtitle streams of the input (empty until it is open, and for live inputs) */
    public List<EmbeddedSubtitle> embeddedSubtitles() {
        return embeddedSubtitles;
    }

    /** @return the cues demuxed so far for an embedded subtitle stream (media time), never null */
    public SubtitleTimeline embeddedCues(int streamIndex) {
        return embeddedCues.computeIfAbsent(streamIndex, k -> new SubtitleTimeline());
    }

    /**
     * @return the media-time origin in stream timestamps (µs): media time = stream time − this; null until the
     *         input is open
     */
    public Long streamStartUs() {
        return baseUs.isDone() && !baseUs.isCompletedExceptionally() ? baseUs.getNow(0L) : null;
    }

    public long durationUs() {
        return durationUs;
    }

    /** @return whether non-reference frames are being skipped ("decoder too slow") */
    public boolean decoderTooSlow() {
        return skipNonRef;
    }

    public double speed() {
        return speed;
    }

    public double compensation() {
        return compensation;
    }

    /** @return the current seek generation */
    public int generation() {
        return generation.get();
    }

    /** @return time from the last seek (or the open) to a running clock in µs, -1 before the first */
    public long lastSeekLatencyUs() {
        return lastSeekLatencyUs;
    }

    /** @return clock minus target at the start of the last following seek (µs) */
    public long lastFollowResidualUs() {
        return lastFollowResidualUs;
    }

    /** @return the learned start latency of following seeks (µs) */
    public static long followLeadUs() {
        return followLeadUs;
    }

    /** @return video codec name ("" before the decoder is open or without video) */
    public String videoCodec() {
        return videoCodec;
    }

    /** @return audio codec name */
    public String audioCodec() {
        return audioCodec;
    }

    /**
     * @return how the video came back after the last audio-only stretch: the number of kept packets replayed, -1 if
     *         none were kept (over the keep limit: the next keyframe was waited for), 0 before any resume
     */
    public int lastResumeReplayed() {
        return lastResumeReplayed;
    }

    /** @return video frames decoded since the start (for the decode fps in the debug overlay) */
    public long decodedVideoFrames() {
        return decodedVideoFrames;
    }

    /** @return frames the render thread dropped as late since the start */
    public long droppedFrames() {
        return frames.dropped();
    }

    /** @return buffered packet time of the video and audio queues and of the audio output, in µs */
    public long[] bufferLevels() {
        AudioOutput out = audioOut;
        return new long[] {videoPackets.bufferedUs(), audioPackets.bufferedUs(), out == null ? 0 : out.bufferedUs()};
    }

    /** Stops playback. Never blocks: native resources are released by the demux thread on its way out. */
    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        abortFlag.set(JAVA_BYTE, 0, (byte) 1);
        state = State.CLOSED;
        videoPackets.close();
        audioPackets.close();
        frames.close();
        for (Input in : inputs) {
            in.stop();
        }
    }

    // ================================================================== demux thread

    /**
     * The interrupt callback of every format context: the C library's {@code strlen}, applied to
     * {@link #abortFlag}, so FFmpeg's checks (thousands per second inside the HLS demuxer) never call into Java.
     * A Java upcall stub here crashed the JVM (EXCEPTION_ACCESS_VIOLATION / heap or stack corruption, no
     * hs_err) after ~100 HLS players were opened and closed; a native callback did not (PLAN.md, beta.3).
     */
    private static final MemorySegment INTERRUPT_FN = Linker.nativeLinker().defaultLookup().find("strlen")
            .orElseThrow(() -> new ExceptionInInitializerError("no strlen in the C library"));

    /**
     * Keeps the first HTTP client error of any input: with separate video and audio inputs, the input that did
     * not fail must not overwrite the 403 of the one that did, or the owner never re-resolves.
     */
    private void recordHttpStatus(int status) {
        if (status / 100 == 4 && httpStatus / 100 != 4) {
            httpStatus = status;
        }
    }

    private void fail(String message) {
        if (!closing.get()) {
            error = message;
            state = State.FAILED;
            LOG.warn("Playback of {} failed: {}", Http.shorten(url), message);
        }
    }

    /** One demuxed input: a file/URL opened by FFmpeg, or a live HLS feed through custom I/O. */
    private final class Input {
        final String inputUrl;
        final boolean wantVideo;
        final boolean wantAudio;
        final boolean primary;
        final AtomicReference<SeekRequest> pending = new AtomicReference<>();
        final Thread thread;
        volatile int endedGen = -1;
        volatile LiveHlsFeed feed;
        volatile FfmpegHttpIo.Session session;
        // live re-timing: offset (µs) per discontinuity domain of the feed
        private final Map<Long, Long> domainOffsetUs = new HashMap<>();
        private long lastSequence = Long.MIN_VALUE;
        private StreamInfo video;
        private StreamInfo audio;
        /**
         * The context open on this input's thread right now, or null. A live seek closes it and opens a new one
         * inside {@link #loop}; whatever leaves the loop (a normal return, or an exception such as the interrupt
         * of a closing player during a sleep), {@link #main} closes exactly this one, once. Only the demux thread
         * reads or writes it.
         */
        private Opened current;

        Input(String inputUrl, boolean wantVideo, boolean wantAudio, boolean primary) {
            this.inputUrl = inputUrl;
            this.wantVideo = wantVideo;
            this.wantAudio = wantAudio;
            this.primary = primary;
            this.thread = Thread.ofPlatform().daemon().name("MineTV demux" + (primary ? "" : " (audio)"))
                    .unstarted(this::main);
        }

        void start() {
            thread.start();
        }

        void wake() {
            // a live input blocked in the feed's read callback must see the seek: restart the feed
            LiveHlsFeed f = feed;
            if (f != null) {
                f.close();
            }
        }

        void stop() {
            LiveHlsFeed f = feed;
            if (f != null) {
                f.close();
            }
            FfmpegHttpIo.Session h = session;
            if (h != null) {
                h.abort();
            }
            thread.interrupt();
        }

        private void main() {
            boolean ownsDecoders = false;
            Opened opened;
            try {
                long openStart = System.nanoTime();
                opened = openRetrying(request.targetUs());
                current = opened;
                if (opened == null) {
                    return;
                }
                if (!discover(opened.ctx)) {
                    return;
                }
                opened.videoIndex = video != null ? video.index : -1;
                opened.audioIndex = audio != null ? audio.index : -1;
                if (primary && !source.live()) {
                    long startTime = Ffmpeg.i64(opened.ctx, FfmpegLayouts.FMT_START_TIME);
                    baseUs.complete(startTime == FfmpegLayouts.NOPTS ? 0 : startTime);
                }
                long base;
                try {
                    base = baseUs.get(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    fail("the video input did not open");
                    return;
                }
                video = video == null ? null : video.withBase(base);
                audio = audio == null ? null : audio.withBase(base);
                if (primary) {
                    long dur = Ffmpeg.i64(opened.ctx, FfmpegLayouts.FMT_DURATION);
                    durationUs = source.live() || dur == FfmpegLayouts.NOPTS || dur <= 0 ? -1 : dur;
                    if (!source.live()) {
                        subtitles = discoverSubtitles(opened.ctx, base);
                    }
                }
                LOG.info("Opened {} in {} ms: video={} audio={} duration={}s{}", Http.shorten(inputUrl),
                        (System.nanoTime() - openStart) / 1_000_000,
                        video == null ? -1 : video.index, audio == null ? -1 : audio.index,
                        durationUs < 0 ? "?" : String.format(Locale.ROOT, "%.1f", durationUs / 1e6),
                        source.live() ? " (live, PDT timeline)" : "");
                gateStartNanos = System.nanoTime(); // the start gate counts from data flowing, not from opening
                SeekRequest initial = request;
                if (!source.live() && initial.targetUs() > 0 && pending.get() == null) {
                    seekInput(opened.ctx, initial.targetUs() + base);
                }
                if (!startDecoders()) {
                    return;
                }
                ownsDecoders = true;
                loop(opened, base);
            } catch (InterruptedException e) {
                // closing
            } catch (Throwable t) {
                if (!closing.get()) {
                    LOG.error("Demux thread of {} crashed", Http.shorten(inputUrl), t);
                    fail(String.valueOf(t.getMessage()));
                }
            } finally {
                baseUs.complete(0L); // never leave the other input waiting
                shutdown(ownsDecoders); // decoders first: packets in flight may still refer to the context
                Opened last = current;
                current = null;
                closeOpened(last);
            }
        }

        /**
         * Opens the input at {@code targetUs}; when a seek arrives while opening (a live feed is closed by it),
         * opens again at the newer target and applies that generation to the queues.
         */
        private Opened openRetrying(long targetUs) throws InterruptedException {
            long target = targetUs;
            while (!closing.get()) {
                Opened o = open(target);
                if (o != null) {
                    return o;
                }
                SeekRequest newer = pending.getAndSet(null);
                if (newer == null || state == State.FAILED) {
                    return null;
                }
                applyGeneration(newer);
                target = newer.targetUs();
            }
            return null;
        }

        private void applyGeneration(SeekRequest seek) {
            if (wantVideo) {
                videoPackets.flush(seek.generation());
            }
            if (wantAudio) {
                audioPackets.flush(seek.generation());
            }
            applied = seek.generation();
        }

        private int applied;

        /** The demux loop; a live seek reopens the input and keeps {@link #current} up to date. */
        private void loop(Opened first, long base) throws InterruptedException {
            Opened opened = first;
            PacketQueue.Gate gate = new PacketQueue.Gate(QUEUE_TARGET_US, QUEUE_MAX_BYTES);
            PacketQueue<MemorySegment> vq = video != null ? videoPackets : null;
            PacketQueue<MemorySegment> aq = audio != null ? audioPackets : null;
            int again = ff.errorAgain;
            boolean eof = false;
            while (!closing.get()) {
                SeekRequest seek = pending.getAndSet(null);
                if (seek != null) {
                    applyGeneration(seek);
                    if (source.live()) {
                        current = null; // closed now: nothing may close it again if the reopen throws
                        closeOpened(opened);
                        opened = openRetrying(seek.targetUs());
                        current = opened;
                        if (opened == null || !rediscover(opened)) {
                            return;
                        }
                        gateStartNanos = System.nanoTime();
                    } else {
                        seekInput(opened.ctx, seek.targetUs() + base);
                    }
                    eof = false;
                }
                if (eof || gate.full(vq, aq)) {
                    Thread.sleep(eof ? 10 : 5);
                    continue;
                }
                MemorySegment pkt = ff.packetAlloc();
                int r = ff.readFrame(opened.ctx, pkt);
                if (r == again) {
                    ff.packetFree(pkt);
                    Thread.sleep(5);
                    continue;
                }
                if (r < 0) {
                    ff.packetFree(pkt);
                    if (pending.get() != null) {
                        continue; // a live feed closed for a seek: not an end of stream
                    }
                    FfmpegHttpIo.Session h = opened.http;
                    if (h != null && h.lastStatus() / 100 == 4 && !closing.get()) {
                        // the resolved URL expired or was revoked: report it, the owner re-resolves
                        recordHttpStatus(h.lastStatus());
                        fail("HTTP " + h.lastStatus() + " while reading");
                        return;
                    }
                    LiveHlsFeed f = feed;
                    if (f != null && f.failure() != null) {
                        LOG.warn("Live input {} ended: {}", Http.shorten(inputUrl), f.failure());
                    } else if (r != FfmpegLayouts.ERROR_EOF && r != FfmpegLayouts.ERROR_EXIT && !closing.get()) {
                        LOG.warn("Read error on {}: {} — treating as end of stream", Http.shorten(inputUrl),
                                ff.error(r));
                    }
                    // Stay alive after the end: a seek restarts reading.
                    if (vq != null) {
                        vq.putEndOfStream();
                    }
                    if (aq != null) {
                        aq.putEndOfStream();
                    }
                    endedGen = applied;
                    eof = true;
                    continue;
                }
                int index = Ffmpeg.i32(pkt, FfmpegLayouts.PKT_STREAM_INDEX);
                StreamInfo si = video != null && index == opened.videoIndex ? video
                        : audio != null && index == opened.audioIndex ? audio : null;
                if (si == null) {
                    StreamInfo sub = subtitles.get(index);
                    if (sub != null) {
                        routeSubtitle(pkt, sub);
                    }
                    ff.packetFree(pkt);
                    continue;
                }
                long ptsUs;
                if (source.live()) {
                    ptsUs = retime(pkt, si, opened);
                    if (ptsUs == DROP) {
                        ff.packetFree(pkt); // before the first mapped segment
                        continue;
                    }
                } else {
                    long pts = Ffmpeg.i64(pkt, FfmpegLayouts.PKT_PTS);
                    ptsUs = pts == FfmpegLayouts.NOPTS ? Long.MIN_VALUE : si.toUs(pts);
                }
                long durUs = si.durationToUs(Ffmpeg.i64(pkt, FfmpegLayouts.PKT_DURATION));
                int size = Ffmpeg.i32(pkt, FfmpegLayouts.PKT_SIZE);
                (si == video ? videoPackets : audioPackets).put(pkt, ptsUs, durUs, size);
            }
        }

        private static final long DROP = Long.MIN_VALUE + 1;
        private long lastDomain = Long.MIN_VALUE;

        /**
         * Live: moves the packet onto the PDT timeline ({@code PDT − epoch}, in the decoder's time base).
         * Within one discontinuity domain the offset is constant, set by the first packet of the domain from its
         * segment's PDT; it is re-anchored when a new segment's PDT disagrees with the running timestamps by more
         * than 1 s (a splice without a discontinuity tag).
         *
         * @return the new PTS in µs, or {@link #DROP}
         */
        private long retime(MemorySegment pkt, StreamInfo si, Opened opened) {
            LiveHlsFeed f = feed;
            long pos = Ffmpeg.i64(pkt, FfmpegLayouts.PKT_POS);
            LiveHlsFeed.Mark m = f == null || pos < 0 ? null : f.markAt(pos);
            long pts = Ffmpeg.i64(pkt, FfmpegLayouts.PKT_PTS);
            long dts = Ffmpeg.i64(pkt, FfmpegLayouts.PKT_DTS);
            long dur = Ffmpeg.i64(pkt, FfmpegLayouts.PKT_DURATION);
            StreamInfo in = opened.infoFor(si);
            long ref = pts != FfmpegLayouts.NOPTS ? pts : dts;
            if (ref == FfmpegLayouts.NOPTS) {
                return DROP;
            }
            long rawUs = TimeBase.toMicros(ref, in.tbNum, in.tbDen);
            Long offset;
            if (m == null) {
                offset = domainOffsetUs.get(lastDomain);
                if (offset == null) {
                    return DROP;
                }
            } else {
                long segStartUs = (m.pdtMs() - source.liveEpochMs()) * 1000;
                offset = domainOffsetUs.get(m.domain());
                if (offset == null
                        || m.sequence() != lastSequence && Math.abs(rawUs + offset - segStartUs) > 1_000_000) {
                    offset = segStartUs - rawUs;
                    domainOffsetUs.put(m.domain(), offset);
                }
                lastSequence = m.sequence();
                lastDomain = m.domain();
            }
            long newPtsUs = rawUs + offset;
            if (pts != FfmpegLayouts.NOPTS) {
                pkt.set(JAVA_LONG, FfmpegLayouts.PKT_PTS, TimeBase.fromMicros(newPtsUs, si.tbNum, si.tbDen));
            }
            if (dts != FfmpegLayouts.NOPTS) {
                long newDtsUs = TimeBase.toMicros(dts, in.tbNum, in.tbDen) + offset;
                pkt.set(JAVA_LONG, FfmpegLayouts.PKT_DTS, TimeBase.fromMicros(newDtsUs, si.tbNum, si.tbDen));
            }
            if (dur > 0 && (in.tbNum != si.tbNum || in.tbDen != si.tbDen)) {
                pkt.set(JAVA_LONG, FfmpegLayouts.PKT_DURATION,
                        TimeBase.fromMicros(TimeBase.toMicros(dur, in.tbNum, in.tbDen), si.tbNum, si.tbDen));
            }
            return newPtsUs;
        }

        /** Opens the input (live: a new feed starting at {@code targetUs}); null after a failure. */
        private Opened open(long targetUs) throws InterruptedException {
            // Confined, never shared: closing a shared arena makes the JVM walk every thread's stack, and that
            // walk crashes when another input's thread is inside an FFmpeg upcall (I/O and interrupt callbacks).
            // Only this thread uses the memory: the open dictionary, and for live input the read stub.
            Arena arena = Arena.ofConfined();
            MemorySegment ctx = MemorySegment.NULL;
            MemorySegment io = MemorySegment.NULL;
            FfmpegHttpIo.Session http = null;
            try {
                ctx = ff.formatAllocContext();
                ctx.set(ADDRESS, FfmpegLayouts.FMT_INTERRUPT_CALLBACK, INTERRUPT_FN);
                ctx.set(ADDRESS, FfmpegLayouts.FMT_INTERRUPT_CALLBACK + 8, abortFlag);
                MemorySegment dict = arena.allocate(ADDRESS);
                dict.set(ADDRESS, 0, MemorySegment.NULL);
                String openUrl = inputUrl;
                if (source.live()) {
                    LiveHlsFeed f = new LiveHlsFeed(inputUrl, source.headers(), source.serverNowMs(),
                            source.liveEpochMs() + Math.floorDiv(targetUs, 1000));
                    feed = f;
                    domainOffsetUs.clear();
                    lastSequence = Long.MIN_VALUE;
                    byte[] scratch = new byte[LIVE_IO_BUFFER];
                    MemorySegment read = Linker.nativeLinker().upcallStub(
                            MethodHandles.insertArguments(LIVE_READ, 0, f, scratch),
                            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT), arena);
                    io = ff.ioAlloc(LIVE_IO_BUFFER, read);
                    if (io.equals(MemorySegment.NULL)) {
                        throw new IllegalStateException("avio_alloc_context failed");
                    }
                    ctx.set(ADDRESS, FfmpegLayouts.FMT_PB, io);
                    openUrl = "";
                } else if (FfmpegHttpIo.handles(inputUrl)) {
                    http = new FfmpegHttpIo.Session(ff, source.headers());
                    session = http;
                    try {
                        http.install(ctx, inputUrl);
                    } catch (java.io.IOException e) {
                        recordHttpStatus(http.lastStatus());
                        if (!closing.get() && pending.get() == null) {
                            fail("cannot open: " + e.getMessage());
                        }
                        ff.formatFreeContext(ctx);
                        http.close();
                        session = null;
                        arena.close();
                        return null;
                    }
                    // the HLS demuxer must not try FFmpeg's HTTP keep-alive on our streams
                    ff.dictSet(dict, "http_persistent", "0", arena);
                    ff.dictSet(dict, "http_multiple", "0", arena);
                } else {
                    for (Map.Entry<String, String> e : options.formatOptions().entrySet()) {
                        ff.dictSet(dict, e.getKey(), e.getValue(), arena);
                    }
                }
                MemorySegment ctxCell = arena.allocate(ADDRESS);
                ctxCell.set(ADDRESS, 0, ctx);
                int r = ff.openInput(ctxCell, openUrl, dict, arena);
                ff.dictFree(dict);
                if (r < 0) {
                    ctx = MemorySegment.NULL; // freed by avformat_open_input
                    if (!closing.get() && pending.get() == null) {
                        LiveHlsFeed f = feed;
                        String why = f != null && f.failure() != null ? f.failure()
                                : http != null && http.lastError() != null ? http.lastError() : ff.error(r);
                        if (http != null) {
                            recordHttpStatus(http.lastStatus());
                        }
                        fail("cannot open: " + why);
                    }
                    ff.ioFree(io);
                    if (http != null) {
                        http.close();
                        session = null;
                    }
                    arena.close();
                    return null;
                }
                ctx = ctxCell.get(ADDRESS, 0).reinterpret(1024);
                r = ff.findStreamInfo(ctx);
                if (r < 0) {
                    Opened o = new Opened(ctx, io, arena, http);
                    closeOpened(o);
                    if (!closing.get()) {
                        fail("cannot read stream info: " + ff.error(r));
                    }
                    return null;
                }
                return new Opened(ctx, io, arena, http);
            } catch (RuntimeException e) {
                ff.formatFreeContext(ctx);
                ff.ioFree(io);
                if (http != null) {
                    http.close();
                    session = null;
                }
                arena.close();
                throw e;
            }
        }

        /** Finds the wanted streams of a freshly opened input. */
        private boolean discover(MemorySegment ctx) {
            int nbStreams = Ffmpeg.i32(ctx, FfmpegLayouts.FMT_NB_STREAMS);
            MemorySegment streams = Ffmpeg.ptr(ctx, FfmpegLayouts.FMT_STREAMS, (long) nbStreams * 8);
            int vi = wantVideo ? ff.findBestStream(ctx, FfmpegLayouts.MEDIA_VIDEO, -1) : -1;
            int ai = wantAudio ? ff.findBestStream(ctx, FfmpegLayouts.MEDIA_AUDIO, vi >= 0 ? vi : -1) : -1;
            video = vi >= 0 ? StreamInfo.of(streams, vi, 0) : null;
            audio = ai >= 0 ? StreamInfo.of(streams, ai, 0) : null;
            if (primary && source.audioUrl() == null) {
                if (video == null && audio == null) {
                    fail("no audio or video stream");
                    return false;
                }
                hasVideo = video != null;
                hasAudio = audio != null;
            } else if (primary) {
                if (video == null) {
                    fail("no video stream in the video input");
                    return false;
                }
                hasVideo = true;
            } else if (audio == null) {
                fail("no audio stream in the audio input");
                return false;
            }
            return true;
        }

        /** Embedded text subtitle streams by stream index (primary, non-live input only). */
        private Map<Integer, StreamInfo> subtitles = Map.of();
        private final Map<Integer, String> subtitleCodecs = new HashMap<>();

        private Map<Integer, StreamInfo> discoverSubtitles(MemorySegment ctx, long base) {
            int nbStreams = Ffmpeg.i32(ctx, FfmpegLayouts.FMT_NB_STREAMS);
            MemorySegment streams = Ffmpeg.ptr(ctx, FfmpegLayouts.FMT_STREAMS, (long) nbStreams * 8);
            Map<Integer, StreamInfo> found = new HashMap<>();
            List<EmbeddedSubtitle> list = new ArrayList<>();
            for (int i = 0; i < nbStreams; i++) {
                StreamInfo si = StreamInfo.of(streams, i, base);
                if (Ffmpeg.i32(si.par, FfmpegLayouts.PAR_CODEC_TYPE) != FfmpegLayouts.MEDIA_SUBTITLE) {
                    continue;
                }
                String codec = ff.codecName(Ffmpeg.i32(si.par, FfmpegLayouts.PAR_CODEC_ID));
                if (SubtitleText.fromPacket(codec, new byte[0]) == null) {
                    continue; // bitmap subtitles (PGS, DVB, VobSub) are not rendered
                }
                MemorySegment meta = si.stream.get(ADDRESS, FfmpegLayouts.STREAM_METADATA);
                String lang = meta.equals(MemorySegment.NULL) ? null : ff.dictGet(meta, "language");
                String title = meta.equals(MemorySegment.NULL) ? null : ff.dictGet(meta, "title");
                lang = lang == null || lang.equalsIgnoreCase("und") ? "" : lang.toLowerCase(Locale.ROOT);
                list.add(new EmbeddedSubtitle(i, codec, lang, title == null ? "" : title));
                found.put(i, si);
                subtitleCodecs.put(i, codec);
            }
            embeddedSubtitles = List.copyOf(list);
            if (!list.isEmpty()) {
                LOG.info("Text subtitle streams: {}", list);
            }
            return found;
        }

        private void routeSubtitle(MemorySegment pkt, StreamInfo si) {
            long pts = Ffmpeg.i64(pkt, FfmpegLayouts.PKT_PTS);
            int size = Ffmpeg.i32(pkt, FfmpegLayouts.PKT_SIZE);
            if (pts == FfmpegLayouts.NOPTS || size <= 0) {
                return;
            }
            long startUs = si.toUs(pts);
            long durUs = si.durationToUs(Ffmpeg.i64(pkt, FfmpegLayouts.PKT_DURATION));
            byte[] data = Ffmpeg.ptr(pkt, FfmpegLayouts.PKT_DATA, size).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
            String text = SubtitleText.fromPacket(subtitleCodecs.get(si.index), data);
            if (text != null && !text.isEmpty()) {
                // a cue without a duration lasts until replaced; 5 s keeps it from sticking forever
                embeddedCues(si.index).add(new SubtitleCue(startUs, startUs + (durUs > 0 ? durUs : 5_000_000), text));
            }
        }

        /** Live reopen: maps the new context's streams onto the decoders' streams. */
        private boolean rediscover(Opened o) {
            int nbStreams = Ffmpeg.i32(o.ctx, FfmpegLayouts.FMT_NB_STREAMS);
            MemorySegment streams = Ffmpeg.ptr(o.ctx, FfmpegLayouts.FMT_STREAMS, (long) nbStreams * 8);
            int vi = video != null ? ff.findBestStream(o.ctx, FfmpegLayouts.MEDIA_VIDEO, -1) : -1;
            int ai = audio != null ? ff.findBestStream(o.ctx, FfmpegLayouts.MEDIA_AUDIO, vi >= 0 ? vi : -1) : -1;
            if (video != null && vi < 0 || audio != null && ai < 0) {
                fail("live stream changed its streams");
                return false;
            }
            o.videoIndex = vi;
            o.audioIndex = ai;
            o.videoIn = vi >= 0 ? StreamInfo.of(streams, vi, 0) : null;
            o.audioIn = ai >= 0 ? StreamInfo.of(streams, ai, 0) : null;
            return true;
        }

        /**
         * Opens the decoders here, while the format context (which owns the codec parameters) is certainly
         * alive, then starts their threads.
         *
         * @return false when a decoder could not be opened (the player failed)
         */
        private boolean startDecoders() {
            MemorySegment vctx = video != null ? openDecoder(video, true) : MemorySegment.NULL;
            if (video != null && vctx.equals(MemorySegment.NULL)) {
                return false;
            }
            MemorySegment actx = audio != null ? openDecoder(audio, false) : MemorySegment.NULL;
            if (audio != null && actx.equals(MemorySegment.NULL)) {
                ff.codecFreeContext(vctx);
                if (videoHardwareAttached) {
                    HardwareDecoder.releaseDeferred();
                }
                return false;
            }
            if (video != null) {
                final StreamInfo v = video;
                videoThread = Thread.ofPlatform().daemon().name("MineTV video").start(() -> videoMain(v, vctx));
            }
            if (audio != null) {
                final StreamInfo a = audio;
                audioThread = Thread.ofPlatform().daemon().name("MineTV audio").start(() -> audioMain(a, actx));
            }
            return true;
        }

        private void closeOpened(Opened o) {
            if (o == null) {
                return;
            }
            if (o.closed) {
                SECOND_CLOSES.incrementAndGet();
                // never free a context twice: FFmpeg would read freed memory (the beta.5 crash)
                LOG.error("Input {} was already closed; not closing it again", Http.shorten(inputUrl),
                        new IllegalStateException("second close"));
                return;
            }
            o.closed = true;
            ff.closeInput(o.ctx);
            ff.ioFree(o.io);
            if (o.http != null) {
                o.http.close();
                if (session == o.http) {
                    session = null;
                }
            }
            o.arena.close();
            LiveHlsFeed f = feed;
            if (f != null) {
                f.close();
            }
        }

        private void shutdown(boolean ownsDecoders) {
            closing.set(true);
            abortFlag.set(JAVA_BYTE, 0, (byte) 1);
            videoPackets.close();
            audioPackets.close();
            frames.close();
            for (Input other : inputs) {
                if (other != this) {
                    other.stop();
                }
            }
            if (ownsDecoders) {
                if (video != null) {
                    joinQuietly(videoThread);
                }
                if (audio != null) {
                    joinQuietly(audioThread);
                    AudioOutput out = audioOut;
                    audioOut = null;
                    if (out != null) {
                        out.close();
                    }
                }
            }
            if (state != State.FAILED) {
                state = State.CLOSED;
            }
        }

        /** An open AVFormatContext with its custom I/O and stream mapping. */
        private final class Opened {
            final MemorySegment ctx;
            final MemorySegment io;
            final Arena arena;
            final FfmpegHttpIo.Session http;
            int videoIndex;
            int audioIndex;
            boolean closed;
            StreamInfo videoIn;
            StreamInfo audioIn;

            Opened(MemorySegment ctx, MemorySegment io, Arena arena, FfmpegHttpIo.Session http) {
                this.ctx = ctx;
                this.io = io;
                this.arena = arena;
                this.http = http;
                this.videoIndex = video != null ? video.index : -1;
                this.audioIndex = audio != null ? audio.index : -1;
            }

            /** @return the stream of this context that feeds the decoder stream {@code si} */
            StreamInfo infoFor(StreamInfo si) {
                StreamInfo s = si == video ? videoIn : audioIn;
                return s != null ? s : si;
            }
        }
    }

    /** Inputs whose context something tried to close a second time (refused); 0 unless there is a bug. */
    private static final java.util.concurrent.atomic.AtomicInteger SECOND_CLOSES =
            new java.util.concurrent.atomic.AtomicInteger();

    /** @return how many second closes of a format context were refused in this process (for tests) */
    public static int secondCloses() {
        return SECOND_CLOSES.get();
    }

    private static final int LIVE_IO_BUFFER = 64 * 1024;
    private static final MethodHandle LIVE_READ;

    static {
        try {
            LIVE_READ = MethodHandles.lookup().findStatic(MediaPlayer.class, "liveRead",
                    MethodType.methodType(int.class, LiveHlsFeed.class, byte[].class, MemorySegment.class,
                            MemorySegment.class, int.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unused") // AVIO read_packet callback, called from native code through the upcall stub
    private static int liveRead(LiveHlsFeed feed, byte[] scratch, MemorySegment opaque, MemorySegment buf,
                                int size) {
        try {
            int n = feed.read(scratch, Math.min(size, scratch.length));
            if (n < 0) {
                return FfmpegLayouts.ERROR_EOF;
            }
            MemorySegment.copy(scratch, 0, buf.reinterpret(size), java.lang.foreign.ValueLayout.JAVA_BYTE, 0, n);
            return n;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FfmpegLayouts.ERROR_EXIT;
        }
    }

    /** Seeks the input to the keyframe at or before {@code ts} (AV_TIME_BASE units, stream -1). */
    private void seekInput(MemorySegment ctx, long ts) {
        int s = ff.seekFile(ctx, -1, Long.MIN_VALUE, ts, ts, 0);
        if (s < 0) {
            // No keyframe at or before the target (e.g. target before the first one): take the next one.
            s = ff.seekFile(ctx, -1, Long.MIN_VALUE, ts, Long.MAX_VALUE, 0);
        }
        if (s < 0) {
            LOG.warn("Seek of {} to {} µs failed: {}", Http.shorten(url), ts, ff.error(s));
        }
    }

    private static void joinQuietly(Thread t) {
        if (t == null) {
            return;
        }
        t.interrupt();
        // The caller is usually interrupted itself (close() interrupts the demux threads): a plain join would
        // return at once and native resources would be freed under a running decoder.
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (t.isAlive()) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                LOG.error("{} did not stop within 10 s", t.getName());
                break;
            }
            try {
                t.join(Math.max(1, left / 1_000_000));
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stream parameters needed by the decoders. */
    private record StreamInfo(int index, MemorySegment stream, MemorySegment par, int tbNum, int tbDen,
                              long baseUs, double avgFps) {
        static StreamInfo of(MemorySegment streams, int index, long baseUs) {
            MemorySegment st = streams.get(ADDRESS, (long) index * 8).reinterpret(256);
            MemorySegment par = Ffmpeg.ptr(st, FfmpegLayouts.STREAM_CODECPAR, 256);
            int num = Ffmpeg.i32(st, FfmpegLayouts.STREAM_TIME_BASE);
            int den = Ffmpeg.i32(st, FfmpegLayouts.STREAM_TIME_BASE + 4);
            return new StreamInfo(index, st, par, num, den, baseUs,
                    Ffmpeg.rational(st, FfmpegLayouts.STREAM_AVG_FRAME_RATE));
        }

        StreamInfo withBase(long base) {
            return new StreamInfo(index, stream, par, tbNum, tbDen, base, avgFps);
        }

        long toUs(long ts) {
            return TimeBase.toMicros(ts, tbNum, tbDen) - baseUs;
        }

        long durationToUs(long d) {
            return d <= 0 ? 0 : TimeBase.toMicros(d, tbNum, tbDen);
        }
    }

    private MemorySegment openDecoder(StreamInfo si, boolean video) {
        return openDecoder(si, video, video && options.hardwareDecoding());
    }

    /**
     * Opens a decoder for {@code si}. With {@code hardware}, a video decoder gets the shared hardware device
     * ({@link HardwareDecoder}); when that decoder cannot be opened it is opened again in software.
     */
    private MemorySegment openDecoder(StreamInfo si, boolean video, boolean hardware) {
        int codecId = Ffmpeg.i32(si.par, FfmpegLayouts.PAR_CODEC_ID);
        MemorySegment codec = ff.findDecoder(codecId);
        if (!codec.equals(MemorySegment.NULL) && !hardware) {
            codec = VideoDecoders.softwareFor(ff, codec); // FFmpeg's own av1 decoder is hardware-only
        }
        if (codec.equals(MemorySegment.NULL)) {
            fail("no decoder for codec id " + codecId);
            return MemorySegment.NULL;
        }
        MemorySegment cctx = ff.codecAllocContext(codec);
        int r = ff.parametersToContext(cctx, si.par);
        String hwWhy = null;
        if (r >= 0) {
            ff.optSet(cctx, "pkt_timebase", si.tbNum + "/" + si.tbDen);
            ff.optSetInt(cctx, "threads", video ? SOFTWARE_VIDEO_THREADS : 1);
            if (hardware) {
                hwWhy = HardwareDecoder.attach(ff, cctx, codec);
                if (hwWhy == null) {
                    // one thread: frame threads add a GPU surface each and cost ~200 MB of private memory per
                    // decoder (HardwareDecoder); -Dminetv.hw.threads overrides it for measurements
                    ff.optSetInt(cctx, "threads", Integer.getInteger("minetv.hw.threads", 1));
                }
            }
            r = ff.codecOpen(cctx, codec);
        }
        if (hardware && hwWhy != null && !VideoDecoders.softwareFor(ff, codec).equals(codec)) {
            // the hardware-only av1 decoder without a device: open the software one instead
            ff.codecFreeContext(cctx);
            return openDecoder(si, video, false);
        }
        if (r < 0 && hardware && hwWhy == null) {
            ff.codecFreeContext(cctx);
            LOG.warn("Hardware decoder for {} did not open ({}), using software", Http.shorten(url), ff.error(r));
            MemorySegment sw = openDecoder(si, video, false);
            videoDecoder = "software (" + HardwareDecoder.api() + " failed to open)";
            return sw;
        }
        if (r < 0) {
            ff.codecFreeContext(cctx);
            fail("cannot open decoder: " + ff.error(r));
            return MemorySegment.NULL;
        }
        String name = Ffmpeg.decoderName(codec);
        if (video) {
            videoCodec = name;
            videoHardwareAttached = hardware && hwWhy == null;
            videoDecoder = videoHardwareAttached ? HardwareDecoder.api() + " (opening)"
                    : hardware ? "software (" + hwWhy + ")" : "software";
        } else {
            audioCodec = name;
        }
        return cctx;
    }

    /** @return the request that started {@code gen} (or the newest one, which supersedes it anyway) */
    private SeekRequest requestFor(int gen) {
        SeekRequest r = request;
        return r.generation() >= gen ? r : new SeekRequest(gen, 0, false, System.nanoTime(), speed, 0);
    }

    // ================================================================== video thread

    private void videoMain(StreamInfo si, MemorySegment firstCtx) {
        MemorySegment cctx = firstCtx;
        MemorySegment frame = MemorySegment.NULL;
        MemorySegment swFrame = MemorySegment.NULL;
        MemorySegment sws = MemorySegment.NULL;
        boolean waitKey = false;
        boolean decoderKnown = false;
        // audio-only mode: the packets since the last keyframe, replayed when video is enabled again
        ArrayDeque<PacketQueue.Taken<MemorySegment>> gop = new ArrayDeque<>();
        ArrayDeque<PacketQueue.Taken<MemorySegment>> replay = new ArrayDeque<>();
        long gopBytes = 0;
        long gopStartUs = Long.MIN_VALUE;
        boolean gopValid = false;
        boolean wasEnabled = true;
        long resumeFloorUs = Long.MIN_VALUE;
        try (Arena arena = Arena.ofConfined()) {
            frame = ff.frameAlloc();
            swFrame = ff.frameAlloc();
            MemorySegment dstData = arena.allocate(8L * 4);
            MemorySegment dstStride = arena.allocate(4L * 4);
            long defaultDur = si.avgFps > 0 ? Math.round(1_000_000 / si.avgFps) : 40_000;
            int gen = 0;
            SeekRequest req = requestFor(0);
            long nextPts = Long.MIN_VALUE;
            boolean skipping = false;
            boolean draining = false;
            while (!closing.get()) {
                if (skipNonRef && !skipping) {
                    ff.optSetInt(cctx, "skip_frame", AVDISCARD_NONREF);
                    skipping = true;
                }
                if (!draining) {
                    boolean enabled = videoEnabled;
                    if (enabled && !wasEnabled) {
                        ff.flushBuffers(cctx); // video resumes after an audio-only stretch
                        if (gopValid && !gop.isEmpty()) {
                            lastResumeReplayed = gop.size();
                            replay.addAll(gop); // decode the current group of pictures up to the clock
                            resumeFloorUs = pacingClockUs();
                        } else {
                            lastResumeReplayed = -1;
                            waitKey = true; // no complete group kept: start at the next keyframe
                        }
                        gop.clear();
                        gopBytes = 0;
                        gopValid = false;
                        nextPts = Long.MIN_VALUE;
                    }
                    wasEnabled = enabled;
                    PacketQueue.Taken<MemorySegment> t = replay.isEmpty() ? videoPackets.take(100) : replay.poll();
                    if (t == null) {
                        continue;
                    }
                    if (t.serial() != gen) {
                        ff.flushBuffers(cctx); // seek: forget the old position's reference frames
                        gen = t.serial();
                        req = requestFor(gen);
                        nextPts = Long.MIN_VALUE;
                        resumeFloorUs = Long.MIN_VALUE;
                        freeAll(gop);
                        gopBytes = 0;
                        gopValid = false;
                    }
                    if (!enabled && !t.endOfStream()) {
                        if (keyPacket(t.item())) {
                            freeAll(gop);
                            gopBytes = 0;
                            gopStartUs = t.ptsUs();
                            gopValid = true;
                        }
                        if (gopValid) {
                            gop.add(t);
                            gopBytes += Ffmpeg.i32(t.item(), FfmpegLayouts.PKT_SIZE);
                            if (keepLimitExceeded(gopBytes, gopStartUs, t.ptsUs(), options.resumeKeepBytes(),
                                    options.resumeKeepUs())) {
                                freeAll(gop); // too much to keep: resume at the next keyframe instead (§6)
                                gopBytes = 0;
                                gopValid = false;
                            }
                        } else {
                            ff.packetFree(t.item());
                        }
                        // Hold the next packet until the clock reaches this one: the demuxer keeps its usual lead.
                        while (t.ptsUs() != Long.MIN_VALUE && !videoEnabled && !closing.get()
                                && generation.get() == gen) {
                            long c = pacingClockUs();
                            if (c != SmoothedClock.NONE && c >= t.ptsUs()) {
                                break;
                            }
                            Thread.sleep(10);
                        }
                        continue;
                    }
                    if (waitKey && !t.endOfStream()) {
                        if ((Ffmpeg.i32(t.item(), FfmpegLayouts.PKT_FLAGS) & FfmpegLayouts.PKT_FLAG_KEY) == 0) {
                            ff.packetFree(t.item()); // the new software decoder starts at a keyframe
                            continue;
                        }
                        waitKey = false;
                    }
                    int r = ff.sendPacket(cctx, t.endOfStream() ? MemorySegment.NULL : t.item());
                    if (!t.endOfStream()) {
                        ff.packetFree(t.item());
                    } else {
                        draining = true;
                    }
                    if (r < 0 && r != ff.errorAgain && r != FfmpegLayouts.ERROR_EOF) {
                        LOG.debug("video send_packet: {}", ff.error(r));
                    }
                }
                while (!closing.get()) {
                    int r = ff.receiveFrame(cctx, frame);
                    if (r == ff.errorAgain && !draining) {
                        break;
                    }
                    if (r == FfmpegLayouts.ERROR_EOF || r == ff.errorAgain) {
                        videoEndedGen = gen;
                        ff.flushBuffers(cctx); // makes the decoder accept packets again after a seek
                        draining = false;
                        break;
                    }
                    if (r < 0) {
                        LOG.debug("video receive_frame: {}", ff.error(r));
                        break;
                    }
                    if (generation.get() != gen) {
                        ff.frameUnref(frame); // a newer seek is pending: don't spend time converting
                        continue;
                    }
                    decodedVideoFrames++;
                    long best = Ffmpeg.i64(frame, FfmpegLayouts.FRAME_BEST_EFFORT_TIMESTAMP);
                    long dur = si.durationToUs(Ffmpeg.i64(frame, FfmpegLayouts.FRAME_DURATION));
                    if (dur <= 0) {
                        dur = defaultDur;
                    }
                    long pts = best != FfmpegLayouts.NOPTS ? si.toUs(best)
                            : nextPts != Long.MIN_VALUE ? nextPts : 0;
                    nextPts = pts + dur;
                    long discardBefore = req.follow()
                            ? req.effectiveTarget(System.nanoTime()) - FOLLOW_VIDEO_MARGIN_US : req.targetUs();
                    if (resumeFloorUs != Long.MIN_VALUE) {
                        discardBefore = Math.max(discardBefore, resumeFloorUs); // resuming: up to the clock
                    }
                    if (pts + dur <= discardBefore) {
                        ff.frameUnref(frame); // accurate seek: decode and discard up to the target
                        continue;
                    }
                    MemorySegment picture = frame;
                    int fmt = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_FORMAT);
                    boolean hwFrame = fmt >= 0 && fmt == HardwareDecoder.hwPixFmt();
                    if (!decoderKnown) {
                        decoderKnown = true;
                        if (videoHardwareAttached) {
                            videoDecoder = hwFrame ? HardwareDecoder.api()
                                    : "software (" + HardwareDecoder.api() + " declined the stream)";
                            hardwarePool = hwFrame ? HardwareDecoder.pool(ff, cctx) : null;
                            int[] hp = hardwarePool;
                            LOG.info("Video decoder of {}: {} {}{}", Http.shorten(url), videoCodec, videoDecoder,
                                    hp == null ? "" : ", pool of " + hp[0] + " surfaces " + hp[1] + "x" + hp[2]
                                            + ", " + hp[3] + " decoder threads");
                        }
                    }
                    if (hwFrame) {
                        int tr = ff.hwframeTransfer(swFrame, frame); // GPU surface → system memory (NV12/P010)
                        if (tr < 0) {
                            ff.frameUnref(frame);
                            LOG.warn("Hardware frame transfer failed for {} ({}), switching to software decoding",
                                    Http.shorten(url), ff.error(tr));
                            MemorySegment soft = openDecoder(si, true, false);
                            if (soft.equals(MemorySegment.NULL)) {
                                return; // failed (reported by openDecoder)
                            }
                            ff.codecFreeContext(cctx);
                            HardwareDecoder.releaseDeferred();
                            cctx = soft;
                            videoHardwareAttached = false;
                            videoDecoder = "software (" + HardwareDecoder.api() + " failed while decoding)";
                            waitKey = true;
                            break;
                        }
                        picture = swFrame;
                        hardwareFrames++;
                    }
                    sws = convert(picture, sws, dstData, dstStride, pts, dur, gen);
                    resumeFloorUs = Long.MIN_VALUE;
                    videoResync = false;
                    ff.frameUnref(frame);
                    if (picture != frame) {
                        ff.frameUnref(swFrame);
                    }
                }
            }
        } catch (InterruptedException e) {
            // closing
        } catch (Throwable t) {
            if (!closing.get()) {
                LOG.error("Video thread of {} crashed", Http.shorten(url), t);
                fail(String.valueOf(t.getMessage()));
            }
        } finally {
            ff.swsFree(sws);
            ff.frameFree(frame);
            ff.frameFree(swFrame);
            ff.codecFreeContext(cctx);
            if (videoHardwareAttached) {
                HardwareDecoder.releaseDeferred(); // let Direct3D free the surface pool now
            }
            freeAll(gop);
            freeAll(replay);
        }
    }

    /** Frees the packets of {@code list}; @return 0 */
    private long freeAll(ArrayDeque<PacketQueue.Taken<MemorySegment>> list) {
        for (PacketQueue.Taken<MemorySegment> t : list) {
            if (t.item() != null) {
                ff.packetFree(t.item());
            }
        }
        list.clear();
        return 0;
    }

    private MemorySegment convert(MemorySegment frame, MemorySegment sws, MemorySegment dstData,
                                  MemorySegment dstStride, long pts, long dur, int gen) throws InterruptedException {
        int w = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_WIDTH);
        int h = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_HEIGHT);
        int fmt = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_FORMAT);
        if (w <= 0 || h <= 0) {
            return sws;
        }
        int[] size = fitWithin(w, h, options.maxWidth(), options.maxHeight());
        int dw = size[0];
        int dh = size[1];
        VideoFrame slot = frames.acquire(dw, dh);
        if (slot == null) {
            return sws;
        }
        if (generation.get() != gen) {
            frames.recycle(slot); // seeked while waiting for a slot
            return sws;
        }
        MemorySegment next = ff.swsCachedContext(sws, w, h, fmt, dw, dh, ff.pixFmtRgba, SWS_BILINEAR);
        if (next.equals(MemorySegment.NULL)) {
            frames.recycle(slot);
            throw new IllegalStateException("swscale cannot convert pixel format " + fmt);
        }
        // FFmpeg's buffer rules (FrameLayout): 64-byte aligned start and stride, padding after the last row.
        ByteBuffer buffer = slot.buffer();
        dstData.set(ADDRESS, 0, MemorySegment.ofBuffer(buffer));
        dstStride.set(JAVA_INT, 0, slot.stride());
        ff.swsScale(next, frame.asSlice(FfmpegLayouts.FRAME_DATA, 64), frame.asSlice(FfmpegLayouts.FRAME_LINESIZE, 32),
                0, h, dstData, dstStride);
        repeatLastColumn(buffer, slot.layout());
        slot.setTiming(pts, dur, gen);
        videoWidth = dw;
        videoHeight = dh;
        frames.publish(slot);
        if (gen > videoReadyGen) {
            videoReadyGen = gen;
            refreshOutputPause(); // the start gate opens
        }
        return next;
    }

    /**
     * The texture is as wide as the stride and only {@code width} columns are drawn: copying the last column
     * into the first padding column keeps linear filtering at the right edge from blending in stale bytes.
     */
    static void repeatLastColumn(ByteBuffer buffer, FrameLayout layout) {
        int w = layout.width();
        if (layout.stridePixels() <= w) {
            return;
        }
        int stride = layout.stride();
        for (int y = 0, row = 0; y < layout.height(); y++, row += stride) {
            buffer.putInt(row + w * 4, buffer.getInt(row + (w - 1) * 4));
        }
    }

    /** @return {w, h} scaled down to fit {@code maxW × maxH}, keeping the aspect ratio; even sizes */
    static int[] fitWithin(int w, int h, int maxW, int maxH) {
        if (h > w && maxW > maxH) {
            // portrait video (Shorts): the cap is a resolution class, so 1080p allows 1080×1920
            int t = maxW;
            maxW = maxH;
            maxH = t;
        }
        if (w <= maxW && h <= maxH) {
            return new int[] {w, h};
        }
        double scale = Math.min((double) maxW / w, (double) maxH / h);
        int dw = Math.max(2, (int) Math.round(w * scale) & ~1);
        int dh = Math.max(2, (int) Math.round(h * scale) & ~1);
        return new int[] {dw, dh};
    }

    // ================================================================== audio thread

    /** Number of chained atempo instances for {@code tempo} (each accepts 0.5..100). */
    static int atempoStages(double tempo) {
        int n = 1;
        while (Math.pow(tempo, 1.0 / n) < 0.5 - 1e-9) {
            n++;
        }
        return n;
    }

    /**
     * {@code swr_set_compensation} arguments for a media rate factor: output samples become
     * {@code input / ratio}, i.e. {@code delta = distance · (1 − ratio)} over {@code distance} output samples.
     *
     * @return {delta, distance}
     */
    /**
     * Classifies the step between the expected and the actual PTS of the next decoded audio frame.
     *
     * @return the gap to fill with silence (&gt; 0), 0 when the frame continues the stream, or -1 when the
     *         bookkeeping must restart at the new PTS (backward jump, or a forward jump too large to wait for)
     */
    static long audioGapUs(long expectedInUs, long inUs) {
        if (expectedInUs == Long.MIN_VALUE) {
            return 0;
        }
        long gap = inUs - expectedInUs;
        if (gap >= MIN_AUDIO_GAP_FILL_US && gap <= MAX_AUDIO_GAP_FILL_US) {
            return gap;
        }
        return Math.abs(gap) > AUDIO_DISCONTINUITY_US ? -1 : 0;
    }

    static int[] compensationArgs(double ratio, int outRate) {
        int distance = outRate * 4;
        int delta = (int) Math.round(distance * (1.0 - ratio));
        return delta == 0 ? new int[] {0, 0} : new int[] {delta, distance};
    }

    /** Per-generation state of the audio pipeline (audio thread only). */
    private final class AudioPipeline {
        final StreamInfo si;
        final Arena arena;
        final MemorySegment filtered;
        final MemorySegment outLayout;
        final MemorySegment outPtr;
        MemorySegment outBuf = MemorySegment.NULL;
        long outCap;
        int outRate;
        MemorySegment swr = MemorySegment.NULL;
        int swrFmt = -1;
        int swrRate = -1;
        int swrChannels = -1;
        MemorySegment graph = MemorySegment.NULL;
        MemorySegment src = MemorySegment.NULL;
        MemorySegment sink = MemorySegment.NULL;
        double graphTempo = 1.0;
        int graphFmt = -1;
        int graphRate = -1;
        int graphChannels = -1;
        int gen;
        SeekRequest req;
        double mediaCursorUs = Double.NaN;
        long expectedInUs = Long.MIN_VALUE;
        boolean fed;
        boolean started;
        int lastDelta;
        ByteBuffer silence;

        AudioPipeline(StreamInfo si, Arena arena) {
            this.si = si;
            this.arena = arena;
            this.filtered = ff.frameAlloc();
            this.outLayout = arena.allocate(FfmpegLayouts.CHLAYOUT_SIZE, 8);
            ff.channelLayoutDefault(outLayout, 2);
            this.outPtr = arena.allocate(ADDRESS);
            this.req = requestFor(0);
        }

        /** Seek: forget everything buffered and adopt the new target. */
        void startGeneration(int g) {
            gen = g;
            req = requestFor(g);
            resetBookkeeping();
            started = false;
            fed = false;
        }

        /** Drops buffered samples (filter graph, resampler) and the media-time anchor. */
        void resetBookkeeping() {
            freeGraph();
            ff.swrFree(swr);
            swr = MemorySegment.NULL;
            swrFmt = -1;
            lastDelta = 0;
            mediaCursorUs = Double.NaN;
            expectedInUs = Long.MIN_VALUE;
        }

        void freeGraph() {
            ff.filterGraphFree(graph);
            graph = MemorySegment.NULL;
            src = MemorySegment.NULL;
            sink = MemorySegment.NULL;
            graphFmt = -1;
        }

        /** Processes one decoded frame. @return false when the output was closed */
        boolean decoded(MemorySegment frame) throws InterruptedException {
            int nb = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_NB_SAMPLES);
            int fmt = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_FORMAT);
            int rate = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_SAMPLE_RATE);
            MemorySegment layout = frame.asSlice(FfmpegLayouts.FRAME_CH_LAYOUT, FfmpegLayouts.CHLAYOUT_SIZE);
            int channels = Ffmpeg.i32(layout, FfmpegLayouts.CHLAYOUT_NB_CHANNELS);
            if (nb <= 0 || rate <= 0) {
                return true;
            }
            if (outRate == 0 && !openOutput(rate)) {
                return false;
            }
            long best = Ffmpeg.i64(frame, FfmpegLayouts.FRAME_BEST_EFFORT_TIMESTAMP);
            long inUs = best != FfmpegLayouts.NOPTS ? si.toUs(best)
                    : expectedInUs != Long.MIN_VALUE ? expectedInUs : 0;
            long frameUs = (long) nb * 1_000_000L / rate;
            long gap = audioGapUs(expectedInUs, inUs);
            if (gap < 0) {
                resetBookkeeping(); // timestamp jump in the stream: re-anchor media time
            } else if (gap > 0 && fed && !fillSilence(gap)) {
                return false; // missing audio (e.g. at a concatenation seam): keep media time on the timestamps
            }
            expectedInUs = inUs + frameUs;
            if (!started && !fed && inUs + frameUs + PRE_DISCARD_MARGIN_US < req.startTarget(System.nanoTime())) {
                return true; // far before the seek target: skip without filtering
            }
            if (Double.isNaN(mediaCursorUs)) {
                mediaCursorUs = inUs;
            }
            fed = true;
            double tempo = speed;
            if (Math.abs(tempo - 1.0) < 1e-6) {
                if (!graph.equals(MemorySegment.NULL)) {
                    freeGraph();
                }
                return emit(frame, 1.0);
            }
            if (graph.equals(MemorySegment.NULL) || graphTempo != tempo || graphFmt != fmt || graphRate != rate
                    || graphChannels != channels) {
                freeGraph();
                buildGraph(fmt, rate, layout, channels, tempo);
            }
            int r = ff.buffersrcAdd(src, frame);
            if (r < 0) {
                throw new IllegalStateException("atempo input failed: " + ff.error(r));
            }
            return pullGraph();
        }

        /** End of stream of this generation: flush the filter graph and play out. */
        void endOfStream() throws InterruptedException {
            if (!graph.equals(MemorySegment.NULL)) {
                ff.buffersrcAdd(src, MemorySegment.NULL);
                pullGraph();
            }
            AudioOutput out = audioOut;
            if (out != null) {
                out.endOfStream(gen);
            }
            audioEndedGen = gen;
            freeGraph();
        }

        private boolean openOutput(int rate) {
            int g = generation.get();
            AudioOutput out = audioFactory.open(rate, 2, g);
            out.setGain(gain);
            double[] sp = spatialPos;
            out.setSpatial(spatial, sp[0], sp[1], sp[2]);
            synchronized (gateLock) {
                boolean want = outputShouldPause();
                out.setPaused(want);
                outPaused = want;
                audioOut = out;
            }
            outRate = rate;
            // A seek between reading the generation and publishing the output could not flush it: do it now.
            int now = generation.get();
            if (now != g) {
                out.flush(now);
            }
            return true;
        }

        private void buildGraph(int fmt, int rate, MemorySegment layout, int channels, double tempo) {
            MemorySegment g = ff.filterGraphAlloc();
            String args = String.format(Locale.ROOT, "time_base=1/%d:sample_rate=%d:sample_fmt=%s:channel_layout=%s",
                    rate, rate, ff.sampleFmtName(fmt), ff.channelLayoutDescribe(layout));
            MemorySegment in = ff.filterCreate(g, "abuffer", "in", args);
            if (in.equals(MemorySegment.NULL)) {
                ff.filterGraphFree(g);
                throw new IllegalStateException("abuffer rejected " + args);
            }
            int stages = atempoStages(tempo);
            double stageTempo = Math.pow(tempo, 1.0 / stages);
            MemorySegment prev = in;
            for (int i = 0; i < stages; i++) {
                MemorySegment t = ff.filterCreate(g, "atempo", "tempo" + i,
                        String.format(Locale.ROOT, "tempo=%.6f", stageTempo));
                if (t.equals(MemorySegment.NULL) || ff.filterLink(prev, t) < 0) {
                    ff.filterGraphFree(g);
                    throw new IllegalStateException("cannot create atempo=" + stageTempo);
                }
                prev = t;
            }
            MemorySegment out = ff.filterCreate(g, "abuffersink", "out", null);
            int r = out.equals(MemorySegment.NULL) ? -1 : ff.filterLink(prev, out);
            if (r >= 0) {
                r = ff.filterGraphConfig(g);
            }
            if (r < 0) {
                ff.filterGraphFree(g);
                throw new IllegalStateException("cannot configure the atempo graph: " + ff.error(r));
            }
            graph = g;
            src = in;
            sink = out;
            graphTempo = tempo;
            graphFmt = fmt;
            graphRate = rate;
            graphChannels = channels;
        }

        private boolean pullGraph() throws InterruptedException {
            while (true) {
                int r = ff.buffersinkGet(sink, filtered);
                if (r < 0) {
                    return true; // EAGAIN or EOF
                }
                boolean ok = emit(filtered, graphTempo);
                ff.frameUnref(filtered);
                if (!ok) {
                    return false;
                }
            }
        }

        /**
         * Resamples one frame to S16 stereo with the current rate compensation and queues it.
         *
         * @param tempo media seconds per second of {@code frame} (the atempo factor, 1 when unfiltered)
         */
        private boolean emit(MemorySegment frame, double tempo) throws InterruptedException {
            int nb = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_NB_SAMPLES);
            int fmt = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_FORMAT);
            int rate = Ffmpeg.i32(frame, FfmpegLayouts.FRAME_SAMPLE_RATE);
            MemorySegment inLayout = frame.asSlice(FfmpegLayouts.FRAME_CH_LAYOUT, FfmpegLayouts.CHLAYOUT_SIZE);
            int channels = Ffmpeg.i32(inLayout, FfmpegLayouts.CHLAYOUT_NB_CHANNELS);
            if (nb <= 0 || rate <= 0) {
                return true;
            }
            if (swr.equals(MemorySegment.NULL) || fmt != swrFmt || rate != swrRate || channels != swrChannels) {
                ff.swrFree(swr);
                swr = ff.swrAlloc(outLayout, ff.sampleFmtS16, outRate, inLayout, fmt, rate);
                if (swr.equals(MemorySegment.NULL)) {
                    throw new IllegalStateException("swresample cannot convert format " + fmt);
                }
                swrFmt = fmt;
                swrRate = rate;
                swrChannels = channels;
                lastDelta = 0;
            }
            double k = compensation;
            int[] comp = compensationArgs(k, outRate);
            if (comp[0] != 0 || lastDelta != 0) {
                // Re-armed on every conversion: the compensation lapses after `distance` output samples.
                ff.swrCompensate(swr, comp[0], comp[1]);
                lastDelta = comp[0];
            }
            double effectiveK = comp[1] == 0 ? 1.0 : 1.0 - (double) comp[0] / comp[1];
            long need = (long) Math.ceil(nb * (double) outRate / rate * 1.06) + 256;
            if (need > outCap) {
                outCap = need * 2;
                outBuf = arena.allocate(outCap * 4, 16);
            }
            outPtr.set(ADDRESS, 0, outBuf);
            MemorySegment in = frame.get(ADDRESS, FfmpegLayouts.FRAME_EXTENDED_DATA);
            int got = ff.swrConvert(swr, outPtr, (int) outCap, in, nb);
            if (got <= 0) {
                return true;
            }
            double usPerSample = tempo * effectiveK * 1_000_000.0 / outRate;
            double chunkPts = mediaCursorUs;
            mediaCursorUs += got * usPerSample;
            int skip = 0;
            if (!started) {
                long target = heldStartTarget(mediaCursorUs);
                if (mediaCursorUs <= target) {
                    return true; // accurate seek: whole chunk before the target
                }
                if (chunkPts < target) {
                    skip = (int) Math.min(got, Math.floor((target - chunkPts) / usPerSample));
                }
                started = true;
            }
            int frames = got - skip;
            if (frames <= 0) {
                return true;
            }
            long ptsUs = Math.round(chunkPts + skip * usPerSample);
            long mediaUs = Math.round(frames * usPerSample);
            ByteBuffer pcm = outBuf.asSlice((long) skip * 4, (long) frames * 4).asByteBuffer();
            AudioOutput out = audioOut;
            return out != null && out.write(pcm, frames, ptsUs, mediaUs, gen);
        }

        /**
         * The start target for the first kept sample. In a following start the target moves on while the video
         * decoder works up to it; the output stays paused until the first frame is published (start gate), so
         * audio written earlier would start late by that wait. Instead the first chunk that reaches the target
         * is held here until the video is ready, and the target is re-evaluated, so chunks overtaken meanwhile
         * are discarded like any audio before a seek target.
         *
         * @param chunkEndUs media time at the end of the chunk being considered
         */
        private long heldStartTarget(double chunkEndUs) throws InterruptedException {
            long target = req.startTarget(System.nanoTime());
            while (chunkEndUs > target && req.follow() && hasVideo && videoEnabled && videoReadyGen < gen
                    && generation.get() == gen && System.nanoTime() - gateStartNanos < START_GATE_NANOS
                    && !closing.get()) {
                Thread.sleep(2);
                target = req.startTarget(System.nanoTime());
            }
            return target;
        }

        /**
         * Queues {@code gapUs} of media time as silence, so the clock keeps following the timestamps across a
         * hole in the audio track. Goes through the same seek-target discard as decoded audio.
         */
        private boolean fillSilence(long gapUs) throws InterruptedException {
            if (outRate == 0 || Double.isNaN(mediaCursorUs)) {
                return true;
            }
            if (silence == null) {
                silence = ByteBuffer.allocateDirect(SILENCE_CHUNK_FRAMES * 4);
            }
            double usPerSample = speed * 1_000_000.0 / outRate;
            long remaining = Math.round(gapUs / usPerSample);
            while (remaining > 0) {
                int n = (int) Math.min(remaining, SILENCE_CHUNK_FRAMES);
                remaining -= n;
                double chunkPts = mediaCursorUs;
                mediaCursorUs += n * usPerSample;
                int skip = 0;
                if (!started) {
                    long target = heldStartTarget(mediaCursorUs);
                    if (mediaCursorUs <= target) {
                        continue;
                    }
                    if (chunkPts < target) {
                        skip = (int) Math.min(n, Math.floor((target - chunkPts) / usPerSample));
                    }
                    started = true;
                }
                int frames = n - skip;
                if (frames <= 0) {
                    continue;
                }
                AudioOutput out = audioOut;
                ByteBuffer pcm = silence.duplicate().position(0).limit(frames * 4);
                if (out == null || !out.write(pcm.slice(), frames, Math.round(chunkPts + skip * usPerSample),
                        Math.round(frames * usPerSample), gen)) {
                    return false;
                }
            }
            return true;
        }

        void close() {
            freeGraph();
            ff.swrFree(swr);
            swr = MemorySegment.NULL;
            ff.frameFree(filtered);
        }
    }

    private void audioMain(StreamInfo si, MemorySegment cctx) {
        MemorySegment frame = MemorySegment.NULL;
        AudioPipeline pipe = null;
        try (Arena arena = Arena.ofConfined()) {
            frame = ff.frameAlloc();
            pipe = new AudioPipeline(si, arena);
            int gen = 0;
            boolean draining = false;
            try {
                while (!closing.get()) {
                    if (!draining) {
                        PacketQueue.Taken<MemorySegment> t = audioPackets.take(100);
                        if (t == null) {
                            continue;
                        }
                        if (t.serial() != gen) {
                            ff.flushBuffers(cctx);
                            gen = t.serial();
                            pipe.startGeneration(gen);
                        }
                        ff.sendPacket(cctx, t.endOfStream() ? MemorySegment.NULL : t.item());
                        if (!t.endOfStream()) {
                            ff.packetFree(t.item());
                        } else {
                            draining = true;
                        }
                    }
                    while (!closing.get()) {
                        int r = ff.receiveFrame(cctx, frame);
                        if (r == ff.errorAgain && !draining) {
                            break;
                        }
                        if (r == FfmpegLayouts.ERROR_EOF || r == ff.errorAgain) {
                            pipe.endOfStream();
                            ff.flushBuffers(cctx);
                            draining = false;
                            break;
                        }
                        if (r < 0) {
                            LOG.debug("audio receive_frame: {}", ff.error(r));
                            break;
                        }
                        boolean ok = generation.get() != gen || pipe.decoded(frame);
                        ff.frameUnref(frame);
                        if (!ok) {
                            return;
                        }
                    }
                }
            } finally {
                pipe.close();
            }
        } catch (InterruptedException e) {
            // closing
        } catch (Throwable t) {
            if (!closing.get()) {
                LOG.error("Audio thread of {} crashed", Http.shorten(url), t);
                fail(String.valueOf(t.getMessage()));
            }
        } finally {
            ff.frameFree(frame);
            ff.codecFreeContext(cctx);
        }
    }
}
