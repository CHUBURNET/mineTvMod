package org.chubur.mineTV.media.player;

import java.nio.ByteBuffer;

/**
 * Sink for decoded audio and source of the master clock. PCM is signed 16-bit interleaved at the rate and
 * channel count the output was opened with. The output starts playing by itself once it has
 * {@link #PREBUFFER_US} queued (or after {@link #endOfStream}), and restarts by itself after an underrun.
 *
 * <p>Generations: every {@link #flush} (a seek) starts a new generation. Data written for any other
 * generation is dropped, so a decoder that is still busy with pre-seek data can never put stale audio into
 * the queue, and a {@link #write} blocked on a full queue returns as soon as the queue is flushed.
 *
 * <p>Threading: {@link #write} and {@link #endOfStream} are called by the audio decode thread, everything
 * else by the render thread or the player; implementations synchronise.
 */
public interface AudioOutput extends AutoCloseable {

    /** Audio queued before playback starts (and restarts after an underrun). */
    long PREBUFFER_US = 150_000;

    /**
     * Queues PCM. Blocks while the output is full.
     *
     * @param pcm        S16 interleaved samples, position..limit
     * @param frames     sample frames in {@code pcm}
     * @param ptsUs      media time of the first frame
     * @param mediaUs    media time covered by the frames (differs from their play time at speed ≠ 1 or
     *                   with rate compensation)
     * @param generation generation the data belongs to; dropped unless it is the current one
     * @return {@code false} when the output was closed
     * @throws InterruptedException when the calling thread is interrupted
     */
    boolean write(ByteBuffer pcm, int frames, long ptsUs, long mediaUs, int generation) throws InterruptedException;

    /** No more data of {@code generation} will follow: play out whatever is queued. */
    void endOfStream(int generation);

    /** Samples the output position. Cheap; called once per rendered frame. */
    Position position();

    /** @return output time queued but not yet heard, in µs */
    long bufferedUs();

    /** Pauses or resumes output; the clock freezes while paused. */
    void setPaused(boolean paused);

    /**
     * Drops everything queued (seek) and accepts only data of {@code generation} from now on; the position
     * becomes unknown until new data plays.
     */
    void flush(int generation);

    /** Target gain (0..2); implementations ramp to it without clicks. */
    void setGain(float gain);

    /**
     * Positions the output (MOD_PROMPT §5). {@code spatial = false}: stereo, listener-relative, no positioning
     * (NORMAL). {@code spatial = true}: a mono mix placed at world position {@code x, y, z} (SPATIAL). Outputs
     * without positioning ignore it.
     */
    default void setSpatial(boolean spatial, double x, double y, double z) {
    }

    /** @return whether everything written before {@link #endOfStream} has been played */
    boolean drained();

    /** Releases the output. */
    @Override
    void close();

    /**
     * A position sample.
     *
     * @param mediaUs   media time currently heard (output latency already subtracted), or
     *                  {@link SmoothedClock#NONE} when nothing has played since the last flush
     * @param advancing whether the position is moving (playing and not starved or paused)
     */
    record Position(long mediaUs, boolean advancing) {
        /** Unknown position. */
        public static final Position NONE = new Position(SmoothedClock.NONE, false);
    }

    /** Opens outputs. */
    @FunctionalInterface
    interface Factory {
        /**
         * @param sampleRate output rate
         * @param channels   1 or 2
         * @param generation generation accepted initially
         * @return an output; never {@code null} (implementations fall back to a silent output)
         */
        AudioOutput open(int sampleRate, int channels, int generation);
    }
}
