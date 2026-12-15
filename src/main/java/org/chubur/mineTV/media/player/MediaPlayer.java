package org.chubur.mineTV.media.player;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLayouts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plays one media input: a demux thread, a video decode thread and an audio decode thread (MOD_PROMPT §4).
 *
 * <pre>
 *  demux ──AVPacket*──► PacketQueue(video) ──► video decode ──sws→RGBA──────────────────► FrameQueue ──► render
 *        └─AVPacket*──► PacketQueue(audio) ──► audio decode ──atempo──swr(S16, comp.)──► AudioOutput (clock)
 * </pre>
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
                          Map<String, String> formatOptions) {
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
            return new Options(startUs, follow, speed, 1920, 1080, o);
        }

        /** Fixed start position at normal speed. */
        public static Options defaults(long startUs) {
            return defaults(startUs, false, 1.0);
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
    private final Options options;
    private final AudioOutput.Factory audioFactory;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final FrameQueue frames = new FrameQueue(FRAME_SLOTS);
    private final PacketQueue<MemorySegment> videoPackets;
    private final PacketQueue<MemorySegment> audioPackets;
    private final Thread demuxThread;
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicReference<SeekRequest> pendingSeek = new AtomicReference<>();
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
    private volatile int demuxEndedGen = -1;
    private volatile int videoEndedGen = -1;
    private volatile int audioEndedGen = -1;
    private volatile boolean skipNonRef;
    private volatile AudioOutput audioOut;
    private volatile float gain = 1f;
    private volatile boolean paused;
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
        this.ff = ff;
        this.url = url;
        this.options = options;
        this.audioFactory = audioFactory;
        this.speed = clampSpeed(options.speed());
        long now = System.nanoTime();
        this.request = new SeekRequest(0, Math.max(0, options.startUs()), options.follow(), now, speed, followLeadUs);
        this.seekStartNanos = now;
        this.smoothed.setSpeed(speed);
        this.videoPackets = new PacketQueue<>(ff::packetFree);
        this.audioPackets = new PacketQueue<>(ff::packetFree);
        this.demuxThread = Thread.ofPlatform().daemon().name("MineTV demux").unstarted(this::demuxMain);
        this.demuxThread.start();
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
            lastSeekLatencyUs = (nowNanos - seekStartNanos) / 1000;
            seekStartNanos = 0;
            SeekRequest r = request;
            if (r.follow() && hasAudio && !paused) {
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
            LOG.info("Decoder too slow for {} ({} late frames/s): skipping non-reference frames", url, delta);
        }
    }

    private void updateEnded() {
        if (state != State.PLAYING && state != State.OPENING) {
            return;
        }
        int g = generation.get();
        if (demuxEndedGen != g || hasVideo && (videoEndedGen != g || frames.readyCount() > 0)) {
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
        frames.flush(g);
        AudioOutput out = audioOut;
        if (out != null) {
            out.flush(g);
        }
        smoothed.reset();
        shownAny = false;
        advancing = false;
        sysAnchorUs = SmoothedClock.NONE;
        lastClockUs = SmoothedClock.NONE;
        seekStartNanos = now;
        if (s == State.ENDED) {
            state = State.PLAYING;
        }
        pendingSeek.set(r);
        LOG.debug("Seek {} to {} ms (generation {}, follow {})", url, target / 1000, g, r.follow());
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
        AudioOutput out = audioOut;
        if (out != null) {
            out.setPaused(paused);
        }
    }

    public boolean paused() {
        return paused;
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
        state = State.CLOSED;
        videoPackets.close();
        audioPackets.close();
        frames.close();
        demuxThread.interrupt();
    }

    // ================================================================== demux thread

    private static final MethodHandle INTERRUPT_CHECK;

    static {
        try {
            INTERRUPT_CHECK = MethodHandles.lookup().findStatic(MediaPlayer.class, "interruptCheck",
                    MethodType.methodType(int.class, AtomicBoolean.class, MemorySegment.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings("unused") // called from native code through the upcall stub
    private static int interruptCheck(AtomicBoolean flag, MemorySegment opaque) {
        return flag.get() ? 1 : 0;
    }

    private void fail(String message) {
        if (!closing.get()) {
            error = message;
            state = State.FAILED;
            LOG.warn("Playback of {} failed: {}", url, message);
        }
    }

    private void demuxMain() {
        MemorySegment ctx = MemorySegment.NULL;
        try (Arena arena = Arena.ofShared()) {
            MemorySegment stub = Linker.nativeLinker().upcallStub(
                    MethodHandles.insertArguments(INTERRUPT_CHECK, 0, closing),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS), arena);
            ctx = ff.formatAllocContext();
            ctx.set(ADDRESS, FfmpegLayouts.FMT_INTERRUPT_CALLBACK, stub);
            ctx.set(ADDRESS, FfmpegLayouts.FMT_INTERRUPT_CALLBACK + 8, MemorySegment.NULL);
            MemorySegment ctxCell = arena.allocate(ADDRESS);
            ctxCell.set(ADDRESS, 0, ctx);
            MemorySegment dict = arena.allocate(ADDRESS);
            dict.set(ADDRESS, 0, MemorySegment.NULL);
            for (Map.Entry<String, String> e : options.formatOptions().entrySet()) {
                ff.dictSet(dict, e.getKey(), e.getValue(), arena);
            }
            int r = ff.openInput(ctxCell, url, dict, arena);
            ff.dictFree(dict);
            if (r < 0) {
                ctx = MemorySegment.NULL; // freed by avformat_open_input
                fail("cannot open: " + ff.error(r));
                return;
            }
            ctx = ctxCell.get(ADDRESS, 0).reinterpret(1024);
            r = ff.findStreamInfo(ctx);
            if (r < 0) {
                fail("cannot read stream info: " + ff.error(r));
                return;
            }
            runDemux(ctx);
        } catch (InterruptedException e) {
            // closing
        } catch (Throwable t) {
            if (!closing.get()) {
                LOG.error("Demux thread of {} crashed", url, t);
                fail(String.valueOf(t.getMessage()));
            }
        } finally {
            shutdown(ctx);
        }
    }

    private void runDemux(MemorySegment ctx) throws InterruptedException {
        long startTime = Ffmpeg.i64(ctx, FfmpegLayouts.FMT_START_TIME);
        long baseUs = startTime == FfmpegLayouts.NOPTS ? 0 : startTime;
        long dur = Ffmpeg.i64(ctx, FfmpegLayouts.FMT_DURATION);
        durationUs = dur == FfmpegLayouts.NOPTS || dur <= 0 ? -1 : dur;

        int videoIndex = ff.findBestStream(ctx, FfmpegLayouts.MEDIA_VIDEO, -1);
        int audioIndex = ff.findBestStream(ctx, FfmpegLayouts.MEDIA_AUDIO, videoIndex >= 0 ? videoIndex : -1);
        int nbStreams = Ffmpeg.i32(ctx, FfmpegLayouts.FMT_NB_STREAMS);
        MemorySegment streams = Ffmpeg.ptr(ctx, FfmpegLayouts.FMT_STREAMS, (long) nbStreams * 8);
        StreamInfo video = videoIndex >= 0 ? StreamInfo.of(streams, videoIndex, baseUs) : null;
        StreamInfo audio = audioIndex >= 0 ? StreamInfo.of(streams, audioIndex, baseUs) : null;
        if (video == null && audio == null) {
            fail("no audio or video stream");
            return;
        }
        hasVideo = video != null;
        hasAudio = audio != null;
        LOG.info("Opened {}: video={} audio={} duration={}s", url, videoIndex, audioIndex,
                durationUs < 0 ? "?" : String.format(Locale.ROOT, "%.1f", durationUs / 1e6));

        int applied = 0;
        SeekRequest initial = request;
        if (initial.targetUs() > 0 && pendingSeek.get() == null) {
            seekInput(ctx, initial.targetUs() + baseUs);
        }
        if (video != null) {
            final StreamInfo v = video;
            videoThread = Thread.ofPlatform().daemon().name("MineTV video").start(() -> videoMain(v));
        }
        if (audio != null) {
            final StreamInfo a = audio;
            audioThread = Thread.ofPlatform().daemon().name("MineTV audio").start(() -> audioMain(a));
        }

        PacketQueue.Gate gate = new PacketQueue.Gate(QUEUE_TARGET_US, QUEUE_MAX_BYTES);
        int again = ff.errorAgain;
        boolean eof = false;
        while (!closing.get()) {
            SeekRequest seek = pendingSeek.getAndSet(null);
            if (seek != null) {
                seekInput(ctx, seek.targetUs() + baseUs);
                // New packets carry the new generation as their serial: that is how the decoders learn of it.
                videoPackets.flush(seek.generation());
                audioPackets.flush(seek.generation());
                applied = seek.generation();
                eof = false;
            }
            if (eof || gate.full(video != null ? videoPackets : null, audio != null ? audioPackets : null)) {
                Thread.sleep(eof ? 10 : 5);
                continue;
            }
            MemorySegment pkt = ff.packetAlloc();
            int r = ff.readFrame(ctx, pkt);
            if (r == again) {
                ff.packetFree(pkt);
                Thread.sleep(5);
                continue;
            }
            if (r < 0) {
                ff.packetFree(pkt);
                if (r != FfmpegLayouts.ERROR_EOF && r != FfmpegLayouts.ERROR_EXIT && !closing.get()) {
                    LOG.warn("Read error on {}: {} — treating as end of stream", url, ff.error(r));
                }
                // Stay alive after the end: a seek restarts reading.
                videoPackets.putEndOfStream();
                audioPackets.putEndOfStream();
                demuxEndedGen = applied;
                eof = true;
                continue;
            }
            int index = Ffmpeg.i32(pkt, FfmpegLayouts.PKT_STREAM_INDEX);
            StreamInfo si = video != null && index == video.index ? video : audio != null && index == audio.index
                    ? audio : null;
            if (si == null) {
                ff.packetFree(pkt);
                continue;
            }
            long pts = Ffmpeg.i64(pkt, FfmpegLayouts.PKT_PTS);
            long ptsUs = pts == FfmpegLayouts.NOPTS ? Long.MIN_VALUE : si.toUs(pts);
            long durUs = si.durationToUs(Ffmpeg.i64(pkt, FfmpegLayouts.PKT_DURATION));
            int size = Ffmpeg.i32(pkt, FfmpegLayouts.PKT_SIZE);
            (si == video ? videoPackets : audioPackets).put(pkt, ptsUs, durUs, size);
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
            LOG.warn("Seek of {} to {} µs failed: {}", url, ts, ff.error(s));
        }
    }

    private void shutdown(MemorySegment ctx) {
        closing.set(true);
        videoPackets.close();
        audioPackets.close();
        frames.close();
        joinQuietly(videoThread);
        joinQuietly(audioThread);
        ff.closeInput(ctx);
        AudioOutput out = audioOut;
        audioOut = null;
        if (out != null) {
            out.close();
        }
        if (state != State.FAILED) {
            state = State.CLOSED;
        }
    }

    private static void joinQuietly(Thread t) {
        if (t == null) {
            return;
        }
        t.interrupt();
        try {
            t.join(5000);
        } catch (InterruptedException e) {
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

        long toUs(long ts) {
            return TimeBase.toMicros(ts, tbNum, tbDen) - baseUs;
        }

        long durationToUs(long d) {
            return d <= 0 ? 0 : TimeBase.toMicros(d, tbNum, tbDen);
        }
    }

    private MemorySegment openDecoder(StreamInfo si, boolean video) {
        int codecId = Ffmpeg.i32(si.par, FfmpegLayouts.PAR_CODEC_ID);
        MemorySegment codec = ff.findDecoder(codecId);
        if (codec.equals(MemorySegment.NULL)) {
            fail("no decoder for codec id " + codecId);
            return MemorySegment.NULL;
        }
        MemorySegment cctx = ff.codecAllocContext(codec);
        int r = ff.parametersToContext(cctx, si.par);
        if (r >= 0) {
            ff.optSet(cctx, "pkt_timebase", si.tbNum + "/" + si.tbDen);
            ff.optSetInt(cctx, "threads", video ? 0 : 1);
            r = ff.codecOpen(cctx, codec);
        }
        if (r < 0) {
            ff.codecFreeContext(cctx);
            fail("cannot open decoder: " + ff.error(r));
            return MemorySegment.NULL;
        }
        String name = codec.reinterpret(64).get(ADDRESS, FfmpegLayouts.CODEC_NAME).reinterpret(64).getString(0);
        if (video) {
            videoCodec = name;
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

    private void videoMain(StreamInfo si) {
        MemorySegment cctx = MemorySegment.NULL;
        MemorySegment frame = MemorySegment.NULL;
        MemorySegment sws = MemorySegment.NULL;
        try (Arena arena = Arena.ofConfined()) {
            cctx = openDecoder(si, true);
            if (cctx.equals(MemorySegment.NULL)) {
                return;
            }
            frame = ff.frameAlloc();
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
                    PacketQueue.Taken<MemorySegment> t = videoPackets.take(100);
                    if (t == null) {
                        continue;
                    }
                    if (t.serial() != gen) {
                        ff.flushBuffers(cctx); // seek: forget the old position's reference frames
                        gen = t.serial();
                        req = requestFor(gen);
                        nextPts = Long.MIN_VALUE;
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
                    if (pts + dur <= discardBefore) {
                        ff.frameUnref(frame); // accurate seek: decode and discard up to the target
                        continue;
                    }
                    sws = convert(frame, sws, dstData, dstStride, pts, dur, gen);
                    ff.frameUnref(frame);
                }
            }
        } catch (InterruptedException e) {
            // closing
        } catch (Throwable t) {
            if (!closing.get()) {
                LOG.error("Video thread of {} crashed", url, t);
                fail(String.valueOf(t.getMessage()));
            }
        } finally {
            ff.swsFree(sws);
            ff.frameFree(frame);
            ff.codecFreeContext(cctx);
        }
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
        ByteBuffer pixels = slot.pixels();
        dstData.set(ADDRESS, 0, MemorySegment.ofBuffer(pixels));
        dstStride.set(JAVA_INT, 0, dw * 4);
        ff.swsScale(next, frame.asSlice(FfmpegLayouts.FRAME_DATA, 64), frame.asSlice(FfmpegLayouts.FRAME_LINESIZE, 32),
                0, h, dstData, dstStride);
        slot.setTiming(pts, dur, gen);
        videoWidth = dw;
        videoHeight = dh;
        frames.publish(slot);
        return next;
    }

    /** @return {w, h} scaled down to fit {@code maxW × maxH}, keeping the aspect ratio; even sizes */
    static int[] fitWithin(int w, int h, int maxW, int maxH) {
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
            out.setPaused(paused);
            audioOut = out;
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
                long target = req.startTarget(System.nanoTime());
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
                    long target = req.startTarget(System.nanoTime());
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

    private void audioMain(StreamInfo si) {
        MemorySegment cctx = MemorySegment.NULL;
        MemorySegment frame = MemorySegment.NULL;
        AudioPipeline pipe = null;
        try (Arena arena = Arena.ofConfined()) {
            cctx = openDecoder(si, false);
            if (cctx.equals(MemorySegment.NULL)) {
                return;
            }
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
                LOG.error("Audio thread of {} crashed", url, t);
                fail(String.valueOf(t.getMessage()));
            }
        } finally {
            ff.frameFree(frame);
            ff.codecFreeContext(cctx);
        }
    }
}
