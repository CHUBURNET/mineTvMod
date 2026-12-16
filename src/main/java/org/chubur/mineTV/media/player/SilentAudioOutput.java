package org.chubur.mineTV.media.player;

import java.nio.ByteBuffer;
import java.util.function.LongSupplier;

/**
 * Audio output that plays nothing but consumes its queue in real time from the monotonic clock. It keeps the
 * master clock running when OpenAL is unavailable, when the device was lost, and in tests. Behaviour
 * (prebuffer, underrun, pause, flush, generations) matches the OpenAL output, so the player cannot tell them
 * apart.
 */
public final class SilentAudioOutput implements AudioOutput {

    private final int sampleRate;
    private final long capacityUs;
    private final LongSupplier nanoClock;
    private final ChunkTimeline timeline;
    private int generation;
    private boolean playing;
    private boolean paused;
    private boolean resumePlaying;
    private boolean ended;
    private boolean closed;
    /** Frames of the head chunk consumed before {@link #playStartNanos}. */
    private long consumedBefore;
    private long playStartNanos;

    /**
     * @param sampleRate output rate
     * @param capacityUs queued time above which {@link #write} blocks
     * @param nanoClock  monotonic clock in ns (normally {@code System::nanoTime})
     * @param generation generation accepted initially
     */
    public SilentAudioOutput(int sampleRate, long capacityUs, LongSupplier nanoClock, int generation) {
        this.sampleRate = sampleRate;
        this.capacityUs = capacityUs;
        this.nanoClock = nanoClock;
        this.generation = generation;
        this.timeline = new ChunkTimeline(sampleRate);
    }

    @Override
    public boolean write(ByteBuffer pcm, int frames, long ptsUs, long mediaUs, int generation)
            throws InterruptedException {
        while (true) {
            synchronized (this) {
                if (closed) {
                    return false;
                }
                if (generation != this.generation) {
                    return true; // stale (pre-seek) data
                }
                advance();
                if (timeline.totalUs() - consumedUs() < capacityUs) {
                    timeline.add(ptsUs, frames, mediaUs);
                    ended = false;
                    maybeStart();
                    return true;
                }
            }
            Thread.sleep(5);
        }
    }

    @Override
    public synchronized void endOfStream(int generation) {
        if (generation != this.generation) {
            return;
        }
        ended = true;
        maybeStart();
    }

    private void maybeStart() {
        if (!playing && !paused && timeline.size() > 0
                && (ended || timeline.totalUs() - consumedUs() >= PREBUFFER_US)) {
            playing = true;
            playStartNanos = nanoClock.getAsLong();
        }
    }

    private long consumedUs() {
        return timeline.framesToUs(consumedFrames());
    }

    private long consumedFrames() {
        if (!playing) {
            return consumedBefore;
        }
        return consumedBefore + (nanoClock.getAsLong() - playStartNanos) * sampleRate / 1_000_000_000L;
    }

    /** Folds elapsed play time into the queue: removes played chunks, detects underrun. */
    private void advance() {
        long consumed = consumedFrames();
        if (playing) {
            consumedBefore = consumed;
            playStartNanos = nanoClock.getAsLong();
        }
        while (timeline.size() > 0) {
            if (consumedBefore < timeline.headFrames()) {
                break;
            }
            consumedBefore -= timeline.removeHead();
        }
        if (timeline.size() == 0 && playing) {
            playing = false; // underrun or played out
            consumedBefore = 0;
        }
    }

    @Override
    public synchronized Position position() {
        if (closed) {
            return Position.NONE;
        }
        advance();
        if (timeline.size() == 0) {
            long end = timeline.positionAt(0);
            return end == Long.MIN_VALUE ? Position.NONE : new Position(end, false);
        }
        return new Position(timeline.positionAt(consumedBefore), playing);
    }

    @Override
    public synchronized long bufferedUs() {
        advance();
        return Math.max(0, timeline.totalUs() - timeline.framesToUs(consumedBefore));
    }

    @Override
    public synchronized void setPaused(boolean paused) {
        if (this.paused == paused) {
            return;
        }
        advance();
        this.paused = paused;
        if (paused) {
            resumePlaying = playing;
            playing = false;
        } else if (resumePlaying && timeline.size() > 0) {
            // A pause is not an underrun: continue at once, without waiting for the prebuffer again.
            playing = true;
            playStartNanos = nanoClock.getAsLong();
        } else {
            maybeStart();
        }
    }

    @Override
    public synchronized void flush(int generation) {
        this.generation = generation;
        timeline.clear();
        playing = false;
        resumePlaying = false;
        consumedBefore = 0;
        ended = false;
    }

    @Override
    public void setGain(float gain) {
        // Nothing audible to scale.
    }

    @Override
    public synchronized boolean drained() {
        advance();
        return ended && timeline.size() == 0;
    }

    @Override
    public synchronized void close() {
        closed = true;
        timeline.clear();
    }
}
