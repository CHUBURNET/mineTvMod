package org.chubur.mineTV.media.player;

/**
 * Memory layout of one RGBA frame buffer, following FFmpeg's rules for buffers that swscale writes:
 * the row stride is aligned to {@value #LINESIZE_ALIGN} bytes as {@code av_image_fill_linesizes} /
 * {@code av_image_get_buffer_size} do with {@code align = 64}, the buffer start is aligned the same way, and
 * {@value #PADDING} bytes ({@code AV_INPUT_BUFFER_PADDING_SIZE}) follow the last row. swscale's vector code
 * writes whole vectors, so it may touch the bytes between {@code width·4} and the stride, and past the last row
 * into the padding; both stay inside the buffer.
 *
 * @param width  picture width in pixels
 * @param height picture height in pixels
 * @param stride bytes per row (≥ {@code width·4}, a multiple of {@value #LINESIZE_ALIGN})
 */
public record FrameLayout(int width, int height, int stride) {

    /** Row and buffer alignment in bytes (the {@code align} argument of the av_image_* helpers). */
    public static final int LINESIZE_ALIGN = 64;
    /** {@code AV_INPUT_BUFFER_PADDING_SIZE} of FFmpeg 8. */
    public static final int PADDING = 64;
    /** Bytes per RGBA pixel. */
    public static final int BYTES_PER_PIXEL = 4;

    /** @return the layout of a {@code width × height} RGBA picture */
    public static FrameLayout rgba(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("size " + width + "x" + height);
        }
        int stride = align(width * BYTES_PER_PIXEL, LINESIZE_ALIGN);
        return new FrameLayout(width, height, stride);
    }

    /** @return {@code value} rounded up to a multiple of {@code alignment} (a power of two), like FFALIGN */
    public static int align(int value, int alignment) {
        return (value + alignment - 1) & -alignment;
    }

    /** @return the picture bytes, {@code stride · height} ({@code av_image_get_buffer_size} with align 64) */
    public int imageBytes() {
        return stride * height;
    }

    /** @return the whole buffer: picture plus {@link #PADDING} */
    public int bufferBytes() {
        return imageBytes() + PADDING;
    }

    /** @return the row stride in pixels: the width of a texture that takes the rows as they are */
    public int stridePixels() {
        return stride / BYTES_PER_PIXEL;
    }
}
