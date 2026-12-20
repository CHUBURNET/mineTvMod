package org.chubur.mineTV.client.audio;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import org.chubur.mineTV.media.player.AudioOutput;
import org.chubur.mineTV.media.player.ChunkTimeline;
import org.chubur.mineTV.media.player.ContextChanges;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALCapabilities;
import org.lwjgl.openal.SOFTSourceLatency;
import org.lwjgl.openal.SOFTSourceSpatialize;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Streaming OpenAL output on Minecraft's OpenAL context (MOD_PROMPT §5: own sources through LWJGL, not the
 * SoundManager). One source, a fixed pool of buffers forming the audio ring; a {@link ChunkTimeline} mirrors
 * the AL buffer queue so the play offset maps back to media time.
 *
 * <p>Master clock (PLAN.md §4): {@code position = timeline(AL_SAMPLE_OFFSET relative to the queue head)
 * − output latency}, where offset and latency come atomically from {@code AL_SAMPLE_OFFSET_LATENCY_SOFT}
 * when the device supports {@code AL_SOFT_source_latency} (OpenAL Soft does), otherwise from
 * {@code AL_SAMPLE_OFFSET} without correction.
 *
 * <p>If Minecraft recreates its OpenAL context (device change, sound reload) the source dies with it; the
 * output notices the context change and reopens on the new one. If OpenAL cannot be used at all, the
 * factory returns a {@link SilentAudioOutput} so the clock keeps running.
 */
public final class OpenAlAudioOutput implements AudioOutput {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/audio");
    /** About 16 × 21 ms of AAC frames: short enough that rate compensation acts within ~0.35 s. */
    private static final int BUFFERS = 16;
    /** sources generated and not yet deleted (debug / M7 leak measurements) */
    private static final java.util.concurrent.atomic.AtomicInteger LIVE = new java.util.concurrent.atomic.AtomicInteger();
    /** Logs a context change once for all sources. */
    private static final ContextChanges CONTEXT_CHANGES = new ContextChanges();

    /** outputs not closed yet, for {@link #closeAllNow()} */
    private static final java.util.Set<OpenAlAudioOutput> OPEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** @return OpenAL sources currently held by MineTV */
    public static int liveSources() {
        return LIVE.get();
    }

    /**
     * Stops and deletes every MineTV source at once, from any thread (disconnect, game exit). The players
     * that wrote to them are released later on the client thread; until then their writes are refused, so
     * nothing can be heard after this returns.
     *
     * @return how many outputs were closed
     */
    public static int closeAllNow() {
        int n = 0;
        for (OpenAlAudioOutput out : OPEN) {
            out.close();
            n++;
        }
        return n;
    }
    private static final long GAIN_RAMP_NANOS = 50_000_000L;

    private final int sampleRate;
    private final int channels;
    private final int format;
    private final ChunkTimeline timeline;
    private final ArrayDeque<Integer> freeBuffers = new ArrayDeque<>();
    private final long[] latencyQuery = new long[2];
    private int generation;
    private long context;
    private boolean latencyExt;
    private int source;
    private int[] buffers = new int[0];
    private boolean playing;
    private boolean paused;
    private boolean resumePlaying;
    private boolean ended;
    private boolean closed;
    private boolean spatialExt;
    private boolean spatial;
    private float px;
    private float py;
    private float pz;
    private static boolean warnedNoSpatialize;
    private float targetGain = 1f;
    private float currentGain = -1f;
    private long lastGainNanos;

    /** Opens an output, or a silent one when OpenAL is unavailable. */
    public static AudioOutput open(int sampleRate, int channels, int generation) {
        try {
            OpenAlAudioOutput out = new OpenAlAudioOutput(sampleRate, channels, generation);
            if (out.init()) {
                return out;
            }
        } catch (RuntimeException e) {
            LOG.warn("OpenAL output unavailable, audio will be silent", e);
        }
        return new SilentAudioOutput(sampleRate, 600_000, System::nanoTime, generation);
    }

    private OpenAlAudioOutput(int sampleRate, int channels, int generation) {
        this.generation = generation;
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.format = channels == 1 ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16;
        this.timeline = new ChunkTimeline(sampleRate);
    }

    /** Creates the source and buffers on the current context. */
    private synchronized boolean init() {
        long ctx = ALC10.alcGetCurrentContext();
        if (ctx == 0L) {
            LOG.warn("No OpenAL context (sound engine not running); audio will be silent");
            return false;
        }
        AL10.alGetError();
        int src = AL10.alGenSources();
        if (AL10.alGetError() != AL10.AL_NO_ERROR) {
            LOG.warn("Cannot allocate an OpenAL source; audio will be silent");
            return false;
        }
        int[] bufs = new int[BUFFERS];
        AL10.alGenBuffers(bufs);
        if (AL10.alGetError() != AL10.AL_NO_ERROR) {
            AL10.alDeleteSources(src);
            LOG.warn("Cannot allocate OpenAL buffers; audio will be silent");
            return false;
        }
        // No positional attenuation (rolloff 0): the distance gain of both modes is computed by us (§5).
        AL10.alSourcef(src, AL10.AL_ROLLOFF_FACTOR, 0f);
        AL10.alSourcef(src, AL10.AL_MAX_GAIN, 2f);
        AL10.alSourcef(src, AL10.AL_GAIN, 0f);
        ALCapabilities caps = AL.getCapabilities();
        context = ctx;
        CONTEXT_CHANGES.firstToSee(ctx); // the context sources open on is no news
        latencyExt = caps.AL_SOFT_source_latency;
        spatialExt = caps.AL_SOFT_source_spatialize;
        source = src;
        LIVE.incrementAndGet();
        OPEN.add(this);
        applySpatial();
        buffers = bufs;
        freeBuffers.clear();
        for (int b : bufs) {
            freeBuffers.add(b);
        }
        currentGain = 0f;
        lastGainNanos = System.nanoTime();
        playing = false;
        timeline.clear();
        return true;
    }

    /** @return false when the context changed under us (the AL objects are gone); reopens on the new one */
    private boolean contextAlive() {
        if (closed) {
            return false;
        }
        long ctx = ALC10.alcGetCurrentContext();
        if (ctx == context && source != 0) {
            return true;
        }
        if (CONTEXT_CHANGES.firstToSee(ctx)) {
            LOG.info(ctx == 0L ? "OpenAL context gone (audio device change); MineTV audio waits for the new one"
                    : "OpenAL context changed; reopening the MineTV audio sources");
        }
        if (source != 0) {
            LIVE.decrementAndGet(); // gone with the old context
        }
        source = 0;
        buffers = new int[0];
        freeBuffers.clear();
        timeline.clear();
        playing = false;
        return ctx != 0L && init();
    }

    @Override
    public boolean write(ByteBuffer pcm, int frames, long ptsUs, long mediaUs, int generation)
            throws InterruptedException {
        int bytes = frames * channels * 2;
        while (true) {
            synchronized (this) {
                if (closed) {
                    return false;
                }
                if (generation != this.generation) {
                    return true; // stale (pre-seek) data
                }
                if (!contextAlive()) {
                    // Device lost and not yet back: drop the data, the clock freezes until audio resumes.
                    return true;
                }
                reclaim();
                Integer buf = freeBuffers.poll();
                if (buf != null) {
                    ByteBuffer data = pcm.duplicate();
                    data.limit(data.position() + bytes);
                    AL10.alBufferData(buf, format, data, sampleRate);
                    AL10.alSourceQueueBuffers(source, buf);
                    timeline.add(ptsUs, frames, mediaUs);
                    ended = false;
                    maybeStart();
                    return true;
                }
                maybeStart();
            }
            Thread.sleep(5);
        }
    }

    /** Unqueues played buffers into the free pool. Caller holds the lock. */
    private void reclaim() {
        int state = AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE);
        if (state == AL10.AL_STOPPED && !playing) {
            // A STOPPED source reports every queued buffer as processed, including ones queued after the stop
            // that never played. Back to INITIAL keeps the queue and makes them pending again.
            AL10.alSourceRewind(source);
            state = AL10.AL_INITIAL;
        }
        int processed = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED);
        for (int i = 0; i < processed; i++) {
            int b = AL10.alSourceUnqueueBuffers(source);
            if (b == 0) {
                break;
            }
            freeBuffers.add(b);
            timeline.removeHead();
        }
        if (playing && state == AL10.AL_STOPPED) {
            // Underrun: everything queued has played (and was unqueued above). Restart after the prebuffer
            // refills (or at end of stream); INITIAL so buffers queued meanwhile are not counted as processed.
            playing = false;
            AL10.alSourceRewind(source);
        }
    }

    /** Starts or restarts playback when enough is queued. Caller holds the lock. */
    private void maybeStart() {
        if (playing || paused || timeline.size() == 0) {
            return;
        }
        if (ended || timeline.totalUs() >= PREBUFFER_US || freeBuffers.isEmpty()) {
            AL10.alSourcePlay(source);
            playing = true;
        }
    }

    @Override
    public synchronized void endOfStream(int generation) {
        if (generation != this.generation) {
            return;
        }
        ended = true;
        if (contextAlive()) {
            maybeStart();
        }
    }

    @Override
    public synchronized Position position() {
        if (!contextAlive()) {
            return Position.NONE;
        }
        reclaim();
        maybeStart();
        rampGain();
        if (timeline.size() == 0) {
            long end = timeline.positionAt(0);
            return end == Long.MIN_VALUE ? Position.NONE : new Position(end, false);
        }
        long offsetFrames;
        long latencyUs = 0;
        if (latencyExt) {
            SOFTSourceLatency.alGetSourcei64vSOFT(source, SOFTSourceLatency.AL_SAMPLE_OFFSET_LATENCY_SOFT,
                    latencyQuery);
            offsetFrames = latencyQuery[0] >> 32; // 32.32 fixed point
            latencyUs = latencyQuery[1] / 1000;
        } else {
            offsetFrames = AL10.alGetSourcei(source, AL11.AL_SAMPLE_OFFSET);
        }
        long media = timeline.positionAt(offsetFrames);
        if (!playing) {
            return new Position(media, false);
        }
        return new Position(media - latencyUs, true);
    }

    private void rampGain() {
        long now = System.nanoTime();
        float step = Math.min(1f, (now - lastGainNanos) / (float) GAIN_RAMP_NANOS);
        lastGainNanos = now;
        float g = currentGain + Math.clamp(targetGain - currentGain, -step, step);
        if (g != currentGain) {
            currentGain = g;
            AL10.alSourcef(source, AL10.AL_GAIN, g);
        }
    }

    @Override
    public synchronized long bufferedUs() {
        if (!contextAlive()) {
            return 0;
        }
        reclaim();
        return timeline.totalUs();
    }

    @Override
    public synchronized void setPaused(boolean paused) {
        if (this.paused == paused) {
            return;
        }
        this.paused = paused;
        if (!contextAlive()) {
            return;
        }
        if (paused) {
            resumePlaying = playing;
            if (playing) {
                AL10.alSourcePause(source);
            }
            playing = false;
        } else if (resumePlaying && timeline.size() > 0) {
            AL10.alSourcePlay(source);
            playing = true;
        } else {
            maybeStart();
        }
    }

    @Override
    public synchronized void flush(int generation) {
        this.generation = generation;
        ended = false;
        if (!contextAlive()) {
            return;
        }
        AL10.alSourceStop(source);
        AL10.alSourcei(source, AL10.AL_BUFFER, 0); // detaches the whole queue
        AL10.alSourceRewind(source); // INITIAL: new buffers stay pending until alSourcePlay
        freeBuffers.clear();
        for (int b : buffers) {
            freeBuffers.add(b);
        }
        timeline.clear();
        playing = false;
        resumePlaying = false;
        ended = false;
    }

    @Override
    public synchronized void setSpatial(boolean spatial, double x, double y, double z) {
        boolean modeChanged = spatial != this.spatial;
        this.spatial = spatial;
        px = (float) x;
        py = (float) y;
        pz = (float) z;
        if (!contextAlive()) {
            return;
        }
        if (modeChanged) {
            applySpatial();
        } else if (spatial) {
            AL10.alSource3f(source, AL10.AL_POSITION, px, py, pz);
        }
    }

    /**
     * NORMAL: listener-relative at the listener, stereo as is. SPATIAL: at the world position (Minecraft's
     * listener is in world coordinates); a stereo stream is mixed to mono and panned by OpenAL Soft
     * ({@code AL_SOFT_source_spatialize}), a mono one is positioned anyway.
     */
    private void applySpatial() {
        if (source == 0) {
            return;
        }
        if (spatial) {
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
            AL10.alSource3f(source, AL10.AL_POSITION, px, py, pz);
        } else {
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
            AL10.alSource3f(source, AL10.AL_POSITION, 0f, 0f, 0f);
        }
        if (spatialExt) {
            AL10.alSourcei(source, SOFTSourceSpatialize.AL_SOURCE_SPATIALIZE_SOFT, spatial ? AL10.AL_TRUE : AL10.AL_FALSE);
        } else if (spatial && channels > 1 && !warnedNoSpatialize) {
            warnedNoSpatialize = true;
            LOG.warn("OpenAL lacks AL_SOFT_source_spatialize: SPATIAL screens play unpositioned stereo");
        }
    }

    @Override
    public synchronized void setGain(float gain) {
        targetGain = Math.clamp(gain, 0f, 2f);
    }

    @Override
    public synchronized boolean drained() {
        if (!contextAlive()) {
            return ended;
        }
        reclaim();
        return ended && timeline.size() == 0;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        OPEN.remove(this);
        if (source != 0 && ALC10.alcGetCurrentContext() == context) {
            AL10.alSourceStop(source);
            AL10.alSourcei(source, AL10.AL_BUFFER, 0);
            AL10.alDeleteSources(source);
            AL10.alDeleteBuffers(buffers);
        }
        if (source != 0) {
            LIVE.decrementAndGet();
        }
        source = 0;
        timeline.clear();
    }
}
