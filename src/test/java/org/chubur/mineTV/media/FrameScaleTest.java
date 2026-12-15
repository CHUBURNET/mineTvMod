package org.chubur.mineTV.media;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.media.player.FrameLayout;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Runs the real swscale into destination buffers laid out by {@link FrameLayout} and checks that nothing is
 * written past the buffer (a canary follows it) and that the picture is right. Before the layout followed
 * FFmpeg's rules, a 426-pixel-wide picture corrupted the native heap.
 */
class FrameScaleTest {

    private static final int CANARY = 4096;
    private static final byte CANARY_BYTE = (byte) 0xA5;
    private static final int SWS_BILINEAR = 2;

    private static Ffmpeg ff;

    @BeforeAll
    static void load() throws Exception {
        assumeTrue(FfmpegLibrary.usesBundled(), "bundled natives are windows-x86_64 only");
        ff = FfmpegLibrary.loadFromDirectory(Path.of(System.getProperty("minetv.test.natives")));
    }

    @Test
    void oddWidthsStayInsideTheBuffer() {
        for (String fmt : new String[] {"yuv420p", "nv12"}) {
            for (int[] size : PlayerLogicTest.ODD_SIZES) {
                scale(fmt, size[0], size[1], size[0], size[1]);
            }
            // the decode cap scales down as well (fitWithin): odd destinations from common sources
            scale(fmt, 1920, 1080, 1366, 768);
            scale(fmt, 1920, 1080, 426, 240);
            scale(fmt, 1280, 720, 854, 480);
        }
    }

    /** Converts a solid red {@code fmt} picture of {@code sw × sh} to RGBA {@code dw × dh} and checks the result. */
    private static void scale(String fmt, int sw, int sh, int dw, int dh) {
        String what = fmt + " " + sw + "x" + sh + " → " + dw + "x" + dh;
        int pixFmt = ff.pixFmt(fmt);
        assertTrue(pixFmt >= 0, fmt + " unknown");
        FrameLayout layout = FrameLayout.rgba(dw, dh);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment srcData = arena.allocate(ADDRESS.byteSize() * 8);
            MemorySegment srcStride = arena.allocate(JAVA_INT.byteSize() * 8);
            int cw = (sw + 1) / 2;
            int ch = (sh + 1) / 2;
            // BT.601 limited range red: Y 81, U 90, V 240
            plane(arena, srcData, srcStride, 0, sw, sh, new byte[] {81});
            if (fmt.equals("nv12")) {
                plane(arena, srcData, srcStride, 1, cw * 2, ch, new byte[] {90, (byte) 240});
            } else {
                plane(arena, srcData, srcStride, 1, cw, ch, new byte[] {90});
                plane(arena, srcData, srcStride, 2, cw, ch, new byte[] {(byte) 240});
            }
            MemorySegment dst = arena.allocate(layout.bufferBytes() + CANARY, FrameLayout.LINESIZE_ALIGN);
            dst.asSlice(layout.bufferBytes()).fill(CANARY_BYTE);
            MemorySegment dstData = arena.allocate(ADDRESS.byteSize() * 4);
            MemorySegment dstStride = arena.allocate(JAVA_INT.byteSize() * 4);
            dstData.set(ADDRESS, 0, dst);
            dstStride.set(JAVA_INT, 0, layout.stride());
            MemorySegment sws = ff.swsCachedContext(MemorySegment.NULL, sw, sh, pixFmt, dw, dh, ff.pixFmtRgba,
                    SWS_BILINEAR);
            assertFalse(sws.equals(MemorySegment.NULL), what + ": no scaler");
            try {
                for (int pass = 0; pass < 3; pass++) {
                    assertEquals(dh, ff.swsScale(sws, srcData, srcStride, 0, sh, dstData, dstStride), what);
                }
            } finally {
                ff.swsFree(sws);
            }
            for (long i = layout.bufferBytes(); i < layout.bufferBytes() + CANARY; i++) {
                assertEquals(CANARY_BYTE, dst.get(JAVA_BYTE, i), what + ": byte " + (i - layout.bufferBytes())
                        + " past the buffer was overwritten");
            }
            for (int y = 0; y < dh; y++) {
                for (int x = 0; x < dw; x++) {
                    long p = (long) y * layout.stride() + x * 4L;
                    int r = dst.get(JAVA_BYTE, p) & 0xFF;
                    int g = dst.get(JAVA_BYTE, p + 1) & 0xFF;
                    int b = dst.get(JAVA_BYTE, p + 2) & 0xFF;
                    int a = dst.get(JAVA_BYTE, p + 3) & 0xFF;
                    if (r < 200 || g > 60 || b > 60 || a != 255) {
                        throw new AssertionError(what + ": pixel " + x + "," + y + " = " + r + "," + g + "," + b
                                + "," + a + ", expected red");
                    }
                }
            }
        }
    }

    /** Allocates plane {@code index} by FFmpeg's rules (64-byte rows, padding) and fills it with {@code pattern}. */
    private static void plane(Arena arena, MemorySegment data, MemorySegment stride, int index, int widthBytes,
                              int rows, byte[] pattern) {
        int linesize = FrameLayout.align(widthBytes, FrameLayout.LINESIZE_ALIGN);
        MemorySegment p = arena.allocate((long) linesize * rows + FrameLayout.PADDING, FrameLayout.LINESIZE_ALIGN);
        for (long i = 0; i < p.byteSize(); i++) {
            p.set(JAVA_BYTE, i, pattern[(int) (i % linesize % pattern.length)]);
        }
        data.setAtIndex(ADDRESS, index, p);
        stride.setAtIndex(JAVA_INT, index, linesize);
    }
}
