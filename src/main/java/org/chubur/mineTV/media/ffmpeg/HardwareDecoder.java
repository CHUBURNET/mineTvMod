package org.chubur.mineTV.media.ffmpeg;

import static java.lang.foreign.ValueLayout.ADDRESS;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hardware video decoding through FFmpeg's hwcontext (MOD_PROMPT §4): {@code d3d11va} on Windows. One device is
 * created on first use and shared by all decoders (FFmpeg's D3D11 device is internally locked); a decoder
 * gets a reference in {@code AVCodecContext.hw_device_ctx} before it is opened, after which FFmpeg's default
 * {@code get_format} picks the hardware format by itself and falls back to software formats when the
 * hardware cannot take the stream. Decoded hardware frames are copied to system memory with
 * {@link Ffmpeg#hwframeTransfer} before {@code sws_scale}.
 *
 * <p>{@code hw_device_ctx} is not an AVOption, so its offset is derived from its neighbours, which are:
 * in FFmpeg 8.1's {@code AVCodecContext} the fields {@code hw_frames_ctx}, {@code hw_device_ctx}
 * (two pointers), {@code hwaccel_flags}, {@code extra_hw_frames} (two ints) follow each other. The offsets of
 * the two option fields are read with {@code av_opt_ptr}; the pointer is only written when they are 4 bytes
 * apart and both pointer slots in front of them are still NULL on the fresh context.
 *
 * <p>Memory (measured with six 1080p h264 decoders, {@code HwMemoryProbeTest}): FFmpeg sizes the surface pool as
 * 4 + 16 reference frames (h264/hevc; 8 for vp9/av1) + {@code extra_hw_frames} + the frame-thread count. With
 * automatic threads (13 on 12 cores) that is 33 surfaces of 1920×1088 per decoder, and the frame threads kept
 * 1.2 GB more private memory than one thread, growing with every open/close cycle. Hardware decoders therefore run
 * one decoding thread (the GPU does the work). Direct3D 11 also defers releasing a freed pool until the device
 * context is flushed, which nothing does once the last decoder is gone; {@link #releaseDeferred} does it.
 */
public final class HardwareDecoder {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/hwdec");

    /** {@code AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX}. */
    private static final int METHOD_HW_DEVICE_CTX = 0x01;

    private static final Object LOCK = new Object();
    private static MemorySegment device = MemorySegment.NULL;
    private static int deviceType;
    private static int hwPixFmt = -1;
    private static String unavailable;
    /** {@code ID3D11DeviceContext::Flush} is entry 111 of the COM vtable (d3d11.h: ClearState 110, Flush 111). */
    private static final int VTBL_FLUSH = 111;
    private static final MethodHandle VOID_PTR = Linker.nativeLinker().downcallHandle(
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));

    private HardwareDecoder() {
    }

    /** @return the hardware device API this platform uses, or {@code null} when there is none */
    public static String api() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows") ? "d3d11va" : null;
    }

    /**
     * Prepares {@code cctx} (allocated, parameters copied, not yet opened) for hardware decoding.
     *
     * @return {@code null} when the device is attached, otherwise why the decoder stays in software
     */
    public static String attach(Ffmpeg ff, MemorySegment cctx, MemorySegment codec) {
        String api = api();
        if (api == null) {
            return "no hardware decoding on this OS";
        }
        synchronized (LOCK) {
            if (unavailable != null) {
                return unavailable;
            }
            if (device.equals(MemorySegment.NULL)) {
                unavailable = createDevice(ff, api);
                if (unavailable != null) {
                    LOG.warn("Hardware decoding unavailable, using software: {}", unavailable);
                    return unavailable;
                }
            }
        }
        if (!supports(ff, codec)) {
            return "codec not supported by " + api;
        }
        long offset = deviceFieldOffset(ff, cctx);
        if (offset < 0) {
            return "unexpected AVCodecContext layout";
        }
        MemorySegment ref = ff.bufferRef(device);
        if (ref.equals(MemorySegment.NULL)) {
            return "av_buffer_ref failed";
        }
        cctx.reinterpret(offset + 8).set(ADDRESS, offset, ref); // freed with the context (avcodec_free_context)
        return null;
    }

    /**
     * Flushes the shared device's immediate context under FFmpeg's device lock, so that Direct3D releases the
     * surface pools of decoders freed since (it defers destruction until a flush). Call after freeing a decoder
     * context that had the device attached. Layouts (FFmpeg 8.1): {@code AVBufferRef.data} at 8;
     * {@code AVHWDeviceContext.type} at 8, {@code hwctx} at 16; {@code AVD3D11VADeviceContext}: device_context at 8,
     * lock at 32, unlock at 40, lock_ctx at 48.
     */
    public static void releaseDeferred() {
        MemorySegment dev;
        synchronized (LOCK) {
            dev = device;
        }
        if (dev.equals(MemorySegment.NULL)) {
            return;
        }
        try {
            MemorySegment ctx = dev.reinterpret(16).get(ValueLayout.ADDRESS, 8).reinterpret(24);
            if (ctx.get(ValueLayout.JAVA_INT, 8) != deviceType) {
                return; // not the layout this code knows
            }
            MemorySegment hw = ctx.get(ValueLayout.ADDRESS, 16).reinterpret(56);
            MemorySegment context = hw.get(ValueLayout.ADDRESS, 8);
            MemorySegment lock = hw.get(ValueLayout.ADDRESS, 32);
            MemorySegment unlock = hw.get(ValueLayout.ADDRESS, 40);
            MemorySegment lockCtx = hw.get(ValueLayout.ADDRESS, 48);
            if (context.equals(MemorySegment.NULL) || lock.equals(MemorySegment.NULL)
                    || unlock.equals(MemorySegment.NULL)) {
                return;
            }
            MemorySegment flush = context.reinterpret(8).get(ValueLayout.ADDRESS, 0)
                    .reinterpret((VTBL_FLUSH + 1) * 8L).getAtIndex(ValueLayout.ADDRESS, VTBL_FLUSH);
            VOID_PTR.invokeExact(lock, lockCtx);
            try {
                VOID_PTR.invokeExact(flush, context);
            } finally {
                VOID_PTR.invokeExact(unlock, lockCtx);
            }
        } catch (Throwable t) {
            LOG.warn("Cannot flush the {} device", api(), t);
        }
    }

    /** @return the hardware pixel format decoded frames carry ({@code AV_PIX_FMT_D3D11}), or -1 */
    public static int hwPixFmt() {
        return hwPixFmt;
    }

    private static String createDevice(Ffmpeg ff, String api) {
        int type = ff.hwdeviceType(api);
        if (type <= 0) {
            return api + " is not in this FFmpeg build";
        }
        int fmt = ff.pixFmt("d3d11");
        if (fmt < 0) {
            return "pixel format d3d11 unknown";
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ADDRESS);
            String adapter = System.getProperty("minetv.hw.adapter"); // diagnostics: DXGI adapter index
            int r = ff.hwdeviceCreate(out, type, adapter);
            if (r < 0) {
                return "cannot create a " + api + " device: " + ff.error(r);
            }
            device = out.get(ADDRESS, 0);
        }
        deviceType = type;
        hwPixFmt = fmt;
        LOG.info("Hardware decoding: {} device created", api);
        return null;
    }

    private static boolean supports(Ffmpeg ff, MemorySegment codec) {
        for (int i = 0; ; i++) {
            int[] c = ff.codecHwConfig(codec, i);
            if (c == null) {
                return false;
            }
            if ((c[1] & METHOD_HW_DEVICE_CTX) != 0 && c[2] == deviceType && c[0] == hwPixFmt) {
                return true;
            }
        }
    }

    /**
     * Reads the surface pool FFmpeg created for an opened hardware decoder ({@code AVCodecContext.hw_frames_ctx},
     * an {@code AVHWFramesContext} in FFmpeg 8.1: {@code initial_pool_size} at byte 56, {@code format},
     * {@code sw_format}, {@code width}, {@code height} after it).
     *
     * @return {@code {surfaces, width, height, decoder threads}}, or {@code null} when there is no pool (yet)
     */
    public static int[] pool(Ffmpeg ff, MemorySegment cctx) {
        MemorySegment flags = ff.optPtr(cctx, "hwaccel_flags");
        MemorySegment threads = ff.optPtr(cctx, "threads");
        if (flags.equals(MemorySegment.NULL) || threads.equals(MemorySegment.NULL)) {
            return null;
        }
        long framesOff = flags.address() - cctx.address() - 16;
        MemorySegment ref = cctx.reinterpret(framesOff + 8).get(ADDRESS, framesOff);
        if (ref.equals(MemorySegment.NULL)) {
            return null;
        }
        MemorySegment fc = ref.reinterpret(16).get(ADDRESS, 8).reinterpret(76); // AVBufferRef.data
        if (fc.get(java.lang.foreign.ValueLayout.JAVA_INT, 60) != hwPixFmt) {
            return null; // not the layout this code knows
        }
        return new int[] {fc.get(java.lang.foreign.ValueLayout.JAVA_INT, 56),
                fc.get(java.lang.foreign.ValueLayout.JAVA_INT, 68), fc.get(java.lang.foreign.ValueLayout.JAVA_INT, 72),
                threads.reinterpret(4).get(java.lang.foreign.ValueLayout.JAVA_INT, 0)};
    }

    /** @return the byte offset of {@code hw_device_ctx} in {@code cctx}, or -1 when the layout does not match */
    static long deviceFieldOffset(Ffmpeg ff, MemorySegment cctx) {
        MemorySegment flags = ff.optPtr(cctx, "hwaccel_flags");
        MemorySegment extra = ff.optPtr(cctx, "extra_hw_frames");
        if (flags.equals(MemorySegment.NULL) || extra.equals(MemorySegment.NULL)) {
            return -1;
        }
        long base = cctx.address();
        long flagsOff = flags.address() - base;
        if (extra.address() - flags.address() != 4 || flagsOff < 16 || flagsOff % 8 != 0) {
            return -1;
        }
        MemorySegment view = cctx.reinterpret(flagsOff);
        long deviceOff = flagsOff - 8;
        long framesOff = flagsOff - 16;
        if (!view.get(ADDRESS, deviceOff).equals(MemorySegment.NULL)
                || !view.get(ADDRESS, framesOff).equals(MemorySegment.NULL)) {
            return -1;
        }
        return deviceOff;
    }
}
