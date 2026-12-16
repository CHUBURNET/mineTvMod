package org.chubur.mineTV.media.player;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * One pooled RGBA frame slot. The video decoder thread fills it, the render thread uploads it and gives it
 * back to the {@link FrameQueue}. The pixel buffer is direct and reused as long as the size does not change,
 * so the steady-state path allocates nothing.
 */
public final class VideoFrame {
    private ByteBuffer pixels;
    private int width;
    private int height;
    private long ptsUs;
    private long durationUs;
    private int generation;

    /** Ensures a buffer for {@code w × h} RGBA pixels, reallocating only on a size change. */
    void prepare(int w, int h) {
        int bytes = w * h * 4;
        if (pixels == null || pixels.capacity() != bytes) {
            pixels = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        }
        width = w;
        height = h;
        pixels.clear();
    }

    /** Sets the timing after the pixels were written. */
    public void setTiming(long ptsUs, long durationUs, int generation) {
        this.ptsUs = ptsUs;
        this.durationUs = durationUs;
        this.generation = generation;
    }

    /** @return the seek generation the frame was decoded for */
    public int generation() {
        return generation;
    }

    /** @return the RGBA pixels, position 0, limit {@code width·height·4} */
    public ByteBuffer pixels() {
        return pixels.clear();
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    /** @return presentation time in microseconds on the media timeline */
    public long ptsUs() {
        return ptsUs;
    }

    /** @return display duration in microseconds (frame interval) */
    public long durationUs() {
        return durationUs;
    }
}
