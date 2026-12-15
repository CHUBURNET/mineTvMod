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

    private FrameLayout layout;

    /**
     * Ensures a buffer for {@code w × h} RGBA pixels laid out by {@link FrameLayout} (64-byte aligned start and
     * rows, FFmpeg's padding after the last row), reallocating only on a size change.
     */
    void prepare(int w, int h) {
        if (layout == null || layout.width() != w || layout.height() != h) {
            layout = FrameLayout.rgba(w, h);
            pixels = ByteBuffer.allocateDirect(layout.bufferBytes() + FrameLayout.LINESIZE_ALIGN - 1)
                    .alignedSlice(FrameLayout.LINESIZE_ALIGN).order(ByteOrder.nativeOrder());
        }
        width = w;
        height = h;
        pixels.clear();
    }

    /** @return bytes per row (a multiple of 64, at least {@code width·4}) */
    public int stride() {
        return layout.stride();
    }

    /** @return the buffer layout */
    public FrameLayout layout() {
        return layout;
    }

    /** @return the whole buffer including the padding, position 0 (for the scaler) */
    ByteBuffer buffer() {
        return pixels.clear();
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

    /** @return the RGBA rows, position 0, limit {@code stride·height}; row {@code y} starts at {@code y·stride} */
    public ByteBuffer pixels() {
        return pixels.clear().limit(layout.imageBytes());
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
