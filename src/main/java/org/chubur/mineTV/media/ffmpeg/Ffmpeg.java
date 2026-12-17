package org.chubur.mineTV.media.ffmpeg;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.Optional;

/**
 * Downcall handles for the FFmpeg C functions MineTV uses. One instance per process, created by
 * {@link FfmpegLibrary}. Every method is a thin, thread-safe wrapper; pointer arguments are raw
 * {@link MemorySegment}s ({@link MemorySegment#NULL} for {@code NULL}). Struct fields are accessed with the
 * offsets of {@link FfmpegLayouts} through the {@code get*}/{@code set*} helpers, on segments reinterpreted
 * to the needed size.
 */
public final class Ffmpeg {

    private final MethodHandle avutilVersion;
    private final MethodHandle avcodecVersion;
    private final MethodHandle avformatVersion;
    private final MethodHandle swscaleVersion;
    private final MethodHandle swresampleVersion;
    private final MethodHandle avfilterVersion;
    private final MethodHandle avGetSampleFmtName;
    private final MethodHandle avcodecGetName;
    private final MethodHandle avChannelLayoutDescribe;
    private final MethodHandle avfilterGetByName;
    private final MethodHandle avfilterGraphAlloc;
    private final MethodHandle avfilterGraphCreateFilter;
    private final MethodHandle avfilterLink;
    private final MethodHandle avfilterGraphConfig;
    private final MethodHandle avfilterGraphFree;
    private final MethodHandle avBuffersrcAddFrameFlags;
    private final MethodHandle avBuffersinkGetFrame;

    private final MethodHandle avLogSetLevel;
    private final MethodHandle avStrerror;
    private final MethodHandle avDictSet;
    private final MethodHandle avDictFree;
    private final MethodHandle avOptSetInt;
    private final MethodHandle avOptSet;
    private final MethodHandle avGetPixFmt;
    private final MethodHandle avOptPtr;
    private final MethodHandle avHwdeviceFindTypeByName;
    private final MethodHandle avHwdeviceCtxCreate;
    private final MethodHandle avBufferRef;
    private final MethodHandle avBufferUnref;
    private final MethodHandle avHwframeTransferData;
    private final MethodHandle avcodecGetHwConfig;
    private final MethodHandle avGetSampleFmt;
    private final MethodHandle avChannelLayoutDefault;
    private final MethodHandle avChannelLayoutUninit;
    private final MethodHandle avFrameAlloc;
    private final MethodHandle avFrameFree;
    private final MethodHandle avFrameUnref;

    private final MethodHandle avformatNetworkInit;
    private final MethodHandle avformatAllocContext;
    private final MethodHandle avformatOpenInput;
    private final MethodHandle avformatFindStreamInfo;
    private final MethodHandle avFindBestStream;
    private final MethodHandle avReadFrame;
    private final MethodHandle avformatSeekFile;
    private final MethodHandle avformatCloseInput;
    private final MethodHandle avformatFreeContext;
    private final MethodHandle avMalloc;
    private final MethodHandle avFree;
    private final MethodHandle avioAllocContext;
    private final MethodHandle avioContextFree;
    private final MethodHandle avDictGet;

    private final MethodHandle avcodecFindDecoder;
    private final MethodHandle avcodecFindDecoderByName;
    private final MethodHandle avcodecAllocContext3;
    private final MethodHandle avcodecParametersToContext;
    private final MethodHandle avcodecOpen2;
    private final MethodHandle avcodecSendPacket;
    private final MethodHandle avcodecReceiveFrame;
    private final MethodHandle avcodecFlushBuffers;
    private final MethodHandle avcodecFreeContext;
    private final MethodHandle avPacketAlloc;
    private final MethodHandle avPacketFree;
    private final MethodHandle avPacketUnref;

    private final MethodHandle swsGetCachedContext;
    private final MethodHandle swsScale;
    private final MethodHandle swsFreeContext;

    private final MethodHandle swrAllocSetOpts2;
    private final MethodHandle swrInit;
    private final MethodHandle swrConvert;
    private final MethodHandle swrFree;
    private final MethodHandle swrGetDelay;
    private final MethodHandle swrSetCompensation;

    /** {@code AV_PIX_FMT_RGBA}, resolved by name. */
    public final int pixFmtRgba;
    /** {@code AV_SAMPLE_FMT_S16}, resolved by name. */
    public final int sampleFmtS16;
    /** {@code AVERROR(EAGAIN)} for this OS. */
    public final int errorAgain = FfmpegLayouts.errorAgain();

    Ffmpeg(SymbolLookup lookup) {
        Linker linker = Linker.nativeLinker();
        Binder b = new Binder(linker, lookup);
        avutilVersion = b.bind("avutil_version", FunctionDescriptor.of(JAVA_INT));
        avcodecVersion = b.bind("avcodec_version", FunctionDescriptor.of(JAVA_INT));
        avformatVersion = b.bind("avformat_version", FunctionDescriptor.of(JAVA_INT));
        swscaleVersion = b.bind("swscale_version", FunctionDescriptor.of(JAVA_INT));
        swresampleVersion = b.bind("swresample_version", FunctionDescriptor.of(JAVA_INT));
        avfilterVersion = b.bind("avfilter_version", FunctionDescriptor.of(JAVA_INT));
        avGetSampleFmtName = b.bind("av_get_sample_fmt_name", FunctionDescriptor.of(ADDRESS, JAVA_INT));
        avcodecGetName = b.bind("avcodec_get_name", FunctionDescriptor.of(ADDRESS, JAVA_INT));
        avChannelLayoutDescribe = b.bind("av_channel_layout_describe",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG));
        avfilterGetByName = b.bind("avfilter_get_by_name", FunctionDescriptor.of(ADDRESS, ADDRESS));
        avfilterGraphAlloc = b.bind("avfilter_graph_alloc", FunctionDescriptor.of(ADDRESS));
        avfilterGraphCreateFilter = b.bind("avfilter_graph_create_filter",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        avfilterLink = b.bind("avfilter_link", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT));
        avfilterGraphConfig = b.bind("avfilter_graph_config", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        avfilterGraphFree = b.bind("avfilter_graph_free", FunctionDescriptor.ofVoid(ADDRESS));
        avBuffersrcAddFrameFlags = b.bind("av_buffersrc_add_frame_flags",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
        avBuffersinkGetFrame = b.bind("av_buffersink_get_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));

        avLogSetLevel = b.bind("av_log_set_level", FunctionDescriptor.ofVoid(JAVA_INT));
        avStrerror = b.bind("av_strerror", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG));
        avDictSet = b.bind("av_dict_set", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
        avDictFree = b.bind("av_dict_free", FunctionDescriptor.ofVoid(ADDRESS));
        avOptSetInt = b.bind("av_opt_set_int", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT));
        avOptSet = b.bind("av_opt_set", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
        avGetPixFmt = b.bind("av_get_pix_fmt", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        avOptPtr = b.bind("av_opt_ptr", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        avHwdeviceFindTypeByName = b.bind("av_hwdevice_find_type_by_name", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        avHwdeviceCtxCreate = b.bind("av_hwdevice_ctx_create", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT,
                ADDRESS, ADDRESS, JAVA_INT));
        avBufferRef = b.bind("av_buffer_ref", FunctionDescriptor.of(ADDRESS, ADDRESS));
        avBufferUnref = b.bind("av_buffer_unref", FunctionDescriptor.ofVoid(ADDRESS));
        avHwframeTransferData = b.bind("av_hwframe_transfer_data", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS,
                JAVA_INT));
        avcodecGetHwConfig = b.bind("avcodec_get_hw_config", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT));
        avGetSampleFmt = b.bind("av_get_sample_fmt", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        avChannelLayoutDefault = b.bind("av_channel_layout_default", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
        avChannelLayoutUninit = b.bind("av_channel_layout_uninit", FunctionDescriptor.ofVoid(ADDRESS));
        avFrameAlloc = b.bind("av_frame_alloc", FunctionDescriptor.of(ADDRESS));
        avFrameFree = b.bind("av_frame_free", FunctionDescriptor.ofVoid(ADDRESS));
        avFrameUnref = b.bind("av_frame_unref", FunctionDescriptor.ofVoid(ADDRESS));

        avformatNetworkInit = b.bind("avformat_network_init", FunctionDescriptor.of(JAVA_INT));
        avformatAllocContext = b.bind("avformat_alloc_context", FunctionDescriptor.of(ADDRESS));
        avformatOpenInput = b.bind("avformat_open_input",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        avformatFindStreamInfo = b.bind("avformat_find_stream_info", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        avFindBestStream = b.bind("av_find_best_stream",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT));
        avReadFrame = b.bind("av_read_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        avformatSeekFile = b.bind("avformat_seek_file",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT));
        avformatCloseInput = b.bind("avformat_close_input", FunctionDescriptor.ofVoid(ADDRESS));
        avformatFreeContext = b.bind("avformat_free_context", FunctionDescriptor.ofVoid(ADDRESS));
        avMalloc = b.bind("av_malloc", FunctionDescriptor.of(ADDRESS, JAVA_LONG));
        avFree = b.bind("av_free", FunctionDescriptor.ofVoid(ADDRESS));
        avioAllocContext = b.bind("avio_alloc_context", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        avioContextFree = b.bind("avio_context_free", FunctionDescriptor.ofVoid(ADDRESS));
        avDictGet = b.bind("av_dict_get", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));

        avcodecFindDecoder = b.bind("avcodec_find_decoder", FunctionDescriptor.of(ADDRESS, JAVA_INT));
        avcodecFindDecoderByName = b.bind("avcodec_find_decoder_by_name", FunctionDescriptor.of(ADDRESS, ADDRESS));
        avcodecAllocContext3 = b.bind("avcodec_alloc_context3", FunctionDescriptor.of(ADDRESS, ADDRESS));
        avcodecParametersToContext = b.bind("avcodec_parameters_to_context",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        avcodecOpen2 = b.bind("avcodec_open2", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        avcodecSendPacket = b.bind("avcodec_send_packet", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        avcodecReceiveFrame = b.bind("avcodec_receive_frame", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        avcodecFlushBuffers = b.bind("avcodec_flush_buffers", FunctionDescriptor.ofVoid(ADDRESS));
        avcodecFreeContext = b.bind("avcodec_free_context", FunctionDescriptor.ofVoid(ADDRESS));
        avPacketAlloc = b.bind("av_packet_alloc", FunctionDescriptor.of(ADDRESS));
        avPacketFree = b.bind("av_packet_free", FunctionDescriptor.ofVoid(ADDRESS));
        avPacketUnref = b.bind("av_packet_unref", FunctionDescriptor.ofVoid(ADDRESS));

        swsGetCachedContext = b.bind("sws_getCachedContext", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT,
                JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        swsScale = b.bind("sws_scale", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT,
                ADDRESS, ADDRESS));
        swsFreeContext = b.bind("sws_freeContext", FunctionDescriptor.ofVoid(ADDRESS));

        swrAllocSetOpts2 = b.bind("swr_alloc_set_opts2", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT,
                JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
        swrInit = b.bind("swr_init", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        swrConvert = b.bind("swr_convert", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS,
                JAVA_INT));
        swrFree = b.bind("swr_free", FunctionDescriptor.ofVoid(ADDRESS));
        swrGetDelay = b.bind("swr_get_delay", FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_LONG));
        swrSetCompensation = b.bind("swr_set_compensation", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT,
                JAVA_INT));

        try (Arena arena = Arena.ofConfined()) {
            pixFmtRgba = (int) avGetPixFmt.invokeExact(arena.allocateFrom("rgba"));
            sampleFmtS16 = (int) avGetSampleFmt.invokeExact(arena.allocateFrom("s16"));
        } catch (Throwable t) {
            throw new IllegalStateException("format lookup failed", t);
        }
        if (pixFmtRgba < 0 || sampleFmtS16 < 0) {
            throw new IllegalStateException("rgba/s16 formats unknown to this FFmpeg build");
        }
    }

    private static final class Binder {
        private final Linker linker;
        private final SymbolLookup lookup;

        Binder(Linker linker, SymbolLookup lookup) {
            this.linker = linker;
            this.lookup = lookup;
        }

        MethodHandle bind(String name, FunctionDescriptor descriptor) {
            Optional<MemorySegment> symbol = lookup.find(name);
            if (symbol.isEmpty()) {
                throw new IllegalStateException("FFmpeg symbol not found: " + name);
            }
            return linker.downcallHandle(symbol.get(), descriptor);
        }
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException r) {
            return r;
        }
        if (t instanceof Error e) {
            throw e;
        }
        return new IllegalStateException(t);
    }

    // ================================================================== versions / misc

    /** @return packed versions {avutil, avcodec, avformat, swscale, swresample, avfilter} */
    public int[] versions() {
        try {
            return new int[] {(int) avutilVersion.invokeExact(), (int) avcodecVersion.invokeExact(),
                    (int) avformatVersion.invokeExact(), (int) swscaleVersion.invokeExact(),
                    (int) swresampleVersion.invokeExact(), (int) avfilterVersion.invokeExact()};
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Sets the FFmpeg log level ({@code AV_LOG_QUIET} = -8, {@code AV_LOG_ERROR} = 16). */
    public void logLevel(int level) {
        try {
            avLogSetLevel.invokeExact(level);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return a readable message for an AVERROR code */
    public String error(int code) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(256);
            int r = (int) avStrerror.invokeExact(code, buf, 256L);
            return (r < 0 ? "error " : buf.getString(0) + " ") + "(" + code + ")";
        } catch (Throwable t) {
            return "error " + code;
        }
    }

    /** {@code av_dict_set(pm, key, value, 0)}. */
    public int dictSet(MemorySegment dictPtr, String key, String value, Arena arena) {
        try {
            return (int) avDictSet.invokeExact(dictPtr, arena.allocateFrom(key), arena.allocateFrom(value), 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_dict_get(dict, key, NULL, 0)}; @return the value or null */
    public String dictGet(MemorySegment dict, String key) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment e = (MemorySegment) avDictGet.invokeExact(dict, arena.allocateFrom(key), MemorySegment.NULL,
                    0);
            if (e.equals(MemorySegment.NULL)) {
                return null;
            }
            MemorySegment v = e.reinterpret(16).get(ADDRESS, 8);
            return v.equals(MemorySegment.NULL) ? null : v.reinterpret(Integer.MAX_VALUE).getString(0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_dict_free(pm)}. */
    public void dictFree(MemorySegment dictPtr) {
        try {
            avDictFree.invokeExact(dictPtr);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_opt_set_int(obj, name, value, 0)}. */
    public int optSetInt(MemorySegment obj, String name, long value) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) avOptSetInt.invokeExact(obj, arena.allocateFrom(name), value, 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_opt_set(obj, name, value, 0)}: sets any option from its string form. */
    public int optSet(MemorySegment obj, String name, String value) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) avOptSet.invokeExact(obj, arena.allocateFrom(name), arena.allocateFrom(value), 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_channel_layout_default(layout, channels)}. */
    public void channelLayoutDefault(MemorySegment layout, int channels) {
        try {
            avChannelLayoutDefault.invokeExact(layout, channels);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_channel_layout_uninit(layout)}. */
    public void channelLayoutUninit(MemorySegment layout) {
        try {
            avChannelLayoutUninit.invokeExact(layout);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return a new AVFrame (reinterpreted to its readable size) */
    public MemorySegment frameAlloc() {
        try {
            return ((MemorySegment) avFrameAlloc.invokeExact()).reinterpret(512);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_frame_free(&frame)}. */
    public void frameFree(MemorySegment frame) {
        if (frame == null || frame.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, frame);
            avFrameFree.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_frame_unref(frame)}. */
    public void frameUnref(MemorySegment frame) {
        try {
            avFrameUnref.invokeExact(frame);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== avformat

    /** {@code avformat_network_init()}; @return its result code */
    public int networkInit() {
        try {
            return (int) avformatNetworkInit.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return a new AVFormatContext */
    public MemorySegment formatAllocContext() {
        try {
            return ((MemorySegment) avformatAllocContext.invokeExact()).reinterpret(1024);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avformat_open_input(&ctx, url, NULL, &options)}; {@code ctxPtr} holds the (preallocated) context. */
    public int openInput(MemorySegment ctxPtr, String url, MemorySegment optionsPtr, Arena arena) {
        try {
            return (int) avformatOpenInput.invokeExact(ctxPtr, arena.allocateFrom(url), MemorySegment.NULL,
                    optionsPtr);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avformat_find_stream_info(ctx, NULL)}. */
    public int findStreamInfo(MemorySegment ctx) {
        try {
            return (int) avformatFindStreamInfo.invokeExact(ctx, MemorySegment.NULL);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_find_best_stream(ctx, type, -1, related, NULL, 0)}. */
    public int findBestStream(MemorySegment ctx, int type, int related) {
        try {
            return (int) avFindBestStream.invokeExact(ctx, type, -1, related, MemorySegment.NULL, 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_read_frame(ctx, pkt)}. */
    public int readFrame(MemorySegment ctx, MemorySegment pkt) {
        try {
            return (int) avReadFrame.invokeExact(ctx, pkt);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avformat_seek_file(ctx, streamIndex, min, ts, max, flags)}. */
    public int seekFile(MemorySegment ctx, int streamIndex, long min, long ts, long max, int flags) {
        try {
            return (int) avformatSeekFile.invokeExact(ctx, streamIndex, min, ts, max, flags);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avformat_close_input(&ctx)}. */
    public void closeInput(MemorySegment ctx) {
        if (ctx == null || ctx.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, ctx);
            avformatCloseInput.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avformat_free_context(ctx)}, for a context that was never opened. */
    public void formatFreeContext(MemorySegment ctx) {
        if (ctx == null || ctx.equals(MemorySegment.NULL)) {
            return;
        }
        try {
            avformatFreeContext.invokeExact(ctx);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== custom I/O

    /**
     * Allocates a read-only {@code AVIOContext} whose data comes from {@code readPacket}
     * ({@code int read(void *opaque, uint8_t *buf, int size)}), not seekable. Free it with {@link #ioFree}.
     *
     * @param bufferSize internal buffer size (allocated with {@code av_malloc}, owned by the context)
     */
    public MemorySegment ioAlloc(int bufferSize, MemorySegment readPacket) {
        return ioAlloc(bufferSize, MemorySegment.NULL, readPacket, MemorySegment.NULL);
    }

    /**
     * {@code avio_alloc_context} for reading with an {@code av_malloc}ed buffer.
     *
     * @param opaque     passed to the callbacks
     * @param readPacket {@code int (*)(void *opaque, uint8_t *buf, int size)}
     * @param seek       {@code int64_t (*)(void *opaque, int64_t offset, int whence)}, or NULL (not seekable)
     * @return the context, or NULL
     */
    public MemorySegment ioAlloc(int bufferSize, MemorySegment opaque, MemorySegment readPacket, MemorySegment seek) {
        try {
            MemorySegment buf = (MemorySegment) avMalloc.invokeExact((long) bufferSize);
            if (buf.equals(MemorySegment.NULL)) {
                return MemorySegment.NULL;
            }
            MemorySegment io = (MemorySegment) avioAllocContext.invokeExact(buf, bufferSize, 0, opaque,
                    readPacket, MemorySegment.NULL, seek);
            if (io.equals(MemorySegment.NULL)) {
                avFree.invokeExact(buf);
                return MemorySegment.NULL;
            }
            return io.reinterpret(64);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Frees a context from {@link #ioAlloc} and its current buffer (which avio may have replaced). */
    public void ioFree(MemorySegment io) {
        if (io == null || io.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = io.get(ADDRESS, FfmpegLayouts.AVIO_BUFFER);
            avFree.invokeExact(buf);
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, io);
            avioContextFree.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== avcodec

    /** @return decoder for a codec id, or NULL */
    public MemorySegment findDecoder(int codecId) {
        try {
            return (MemorySegment) avcodecFindDecoder.invokeExact(codecId);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return the decoder with this name ({@code hevc}, {@code libaom-av1}, …), or NULL */
    public MemorySegment findDecoder(String name) {
        try (Arena a = Arena.ofConfined()) {
            return (MemorySegment) avcodecFindDecoderByName.invokeExact(a.allocateFrom(name));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return the short name of a decoder ({@code AVCodec.name}) */
    public static String decoderName(MemorySegment codec) {
        return codec.reinterpret(64).get(ADDRESS, FfmpegLayouts.CODEC_NAME).reinterpret(64).getString(0);
    }

    /** @return a new codec context */
    public MemorySegment codecAllocContext(MemorySegment codec) {
        try {
            return (MemorySegment) avcodecAllocContext3.invokeExact(codec);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avcodec_parameters_to_context}. */
    public int parametersToContext(MemorySegment ctx, MemorySegment par) {
        try {
            return (int) avcodecParametersToContext.invokeExact(ctx, par);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avcodec_open2(ctx, codec, NULL)}. */
    public int codecOpen(MemorySegment ctx, MemorySegment codec) {
        try {
            return (int) avcodecOpen2.invokeExact(ctx, codec, MemorySegment.NULL);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avcodec_send_packet} (NULL packet = drain). */
    public int sendPacket(MemorySegment ctx, MemorySegment pkt) {
        try {
            return (int) avcodecSendPacket.invokeExact(ctx, pkt);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avcodec_receive_frame}. */
    public int receiveFrame(MemorySegment ctx, MemorySegment frame) {
        try {
            return (int) avcodecReceiveFrame.invokeExact(ctx, frame);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avcodec_flush_buffers}. */
    public void flushBuffers(MemorySegment ctx) {
        try {
            avcodecFlushBuffers.invokeExact(ctx);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avcodec_free_context(&ctx)}. */
    public void codecFreeContext(MemorySegment ctx) {
        if (ctx == null || ctx.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, ctx);
            avcodecFreeContext.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return a new AVPacket (reinterpreted to its readable size) */
    public MemorySegment packetAlloc() {
        try {
            return ((MemorySegment) avPacketAlloc.invokeExact()).reinterpret(128);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_packet_free(&pkt)}. */
    public void packetFree(MemorySegment pkt) {
        if (pkt == null || pkt.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, pkt);
            avPacketFree.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_packet_unref(pkt)}. */
    public void packetUnref(MemorySegment pkt) {
        try {
            avPacketUnref.invokeExact(pkt);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== swscale

    /** @return {@code av_get_pix_fmt(name)}: the pixel format id, or -1 when this build does not know it */
    public int pixFmt(String name) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) avGetPixFmt.invokeExact(arena.allocateFrom(name));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== hardware decoding

    /**
     * {@code av_opt_ptr(obj->av_class, obj, name)}: the address of the field behind an AVOption of {@code obj}
     * (an AVClass-enabled struct such as AVCodecContext), or NULL.
     */
    public MemorySegment optPtr(MemorySegment obj, String name) {
        MemorySegment avClass = obj.reinterpret(8).get(ADDRESS, 0);
        try (Arena arena = Arena.ofConfined()) {
            return (MemorySegment) avOptPtr.invokeExact(avClass, obj, (MemorySegment) arena.allocateFrom(name));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return {@code av_hwdevice_find_type_by_name(name)}: the AVHWDeviceType, or 0 (NONE) when unknown */
    public int hwdeviceType(String name) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) avHwdeviceFindTypeByName.invokeExact((MemorySegment) arena.allocateFrom(name));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * {@code av_hwdevice_ctx_create(&ref, type, NULL, NULL, 0)}.
     *
     * @param out receives the new AVBufferRef* (one pointer)
     * @return 0 or a negative AVERROR
     */
    public int hwdeviceCreate(MemorySegment out, int type) {
        return hwdeviceCreate(out, type, null);
    }

    /** {@code av_hwdevice_ctx_create(out, type, device, NULL, 0)}; {@code device} = adapter index for d3d11va */
    public int hwdeviceCreate(MemorySegment out, int type, String device) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dev = device == null ? MemorySegment.NULL : arena.allocateFrom(device);
            return (int) avHwdeviceCtxCreate.invokeExact(out, type, dev, MemorySegment.NULL, 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return {@code av_buffer_ref(ref)}: a new reference, or NULL */
    public MemorySegment bufferRef(MemorySegment ref) {
        try {
            return (MemorySegment) avBufferRef.invokeExact(ref);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_buffer_unref(&ref)}. */
    public void bufferUnref(MemorySegment ref) {
        if (ref == null || ref.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, ref);
            avBufferUnref.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_hwframe_transfer_data(dst, src, 0)}: copies a hardware frame into system memory. */
    public int hwframeTransfer(MemorySegment dst, MemorySegment src) {
        try {
            return (int) avHwframeTransferData.invokeExact(dst, src, 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * {@code avcodec_get_hw_config(codec, index)}.
     *
     * @return {@code {pix_fmt, methods, device_type}} of the configuration, or {@code null} past the last one
     */
    public int[] codecHwConfig(MemorySegment codec, int index) {
        try {
            MemorySegment c = (MemorySegment) avcodecGetHwConfig.invokeExact(codec, index);
            if (c.equals(MemorySegment.NULL)) {
                return null;
            }
            c = c.reinterpret(12);
            return new int[] {c.get(JAVA_INT, 0), c.get(JAVA_INT, 4), c.get(JAVA_INT, 8)};
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code sws_getCachedContext} without filters. */
    public MemorySegment swsCachedContext(MemorySegment ctx, int srcW, int srcH, int srcFmt, int dstW, int dstH,
                                          int dstFmt, int flags) {
        try {
            return (MemorySegment) swsGetCachedContext.invokeExact(ctx, srcW, srcH, srcFmt, dstW, dstH, dstFmt, flags,
                    MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code sws_scale}. */
    public int swsScale(MemorySegment ctx, MemorySegment srcSlices, MemorySegment srcStrides, int srcY, int srcH,
                        MemorySegment dst, MemorySegment dstStrides) {
        try {
            return (int) swsScale.invokeExact(ctx, srcSlices, srcStrides, srcY, srcH, dst, dstStrides);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code sws_freeContext}. */
    public void swsFree(MemorySegment ctx) {
        if (ctx == null || ctx.equals(MemorySegment.NULL)) {
            return;
        }
        try {
            swsFreeContext.invokeExact(ctx);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== swresample

    /**
     * {@code swr_alloc_set_opts2(&swr, ...)} + {@code swr_init}; returns the context or NULL. The resampler is
     * always enabled ({@code swr_flags=res}) so {@link #swrCompensate} never has to re-initialise it mid-stream.
     */
    public MemorySegment swrAlloc(MemorySegment outLayout, int outFmt, int outRate, MemorySegment inLayout,
                                  int inFmt, int inRate) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, MemorySegment.NULL);
            int r = (int) swrAllocSetOpts2.invokeExact(p, outLayout, outFmt, outRate, inLayout, inFmt, inRate, 0,
                    MemorySegment.NULL);
            if (r < 0) {
                return MemorySegment.NULL;
            }
            MemorySegment swr = p.get(ADDRESS, 0);
            optSetInt(swr, "swr_flags", 1); // SWR_FLAG_RESAMPLE
            if ((int) swrInit.invokeExact(swr) < 0) {
                swrFree(swr);
                return MemorySegment.NULL;
            }
            return swr;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code swr_convert}. */
    public int swrConvert(MemorySegment swr, MemorySegment out, int outCount, MemorySegment in, int inCount) {
        try {
            return (int) swrConvert.invokeExact(swr, out, outCount, in, inCount);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code swr_get_delay(swr, base)}. */
    public long swrDelay(MemorySegment swr, long base) {
        try {
            return (long) swrGetDelay.invokeExact(swr, base);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code swr_set_compensation(swr, delta, distance)} (used by the M4 drift controller). */
    public int swrCompensate(MemorySegment swr, int sampleDelta, int distance) {
        try {
            return (int) swrSetCompensation.invokeExact(swr, sampleDelta, distance);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code swr_free(&swr)}. */
    public void swrFree(MemorySegment swr) {
        if (swr == null || swr.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, swr);
            swrFree.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== avfilter

    /** @return the name of a sample format, e.g. "fltp" */
    /** @return the codec's short name ({@code subrip}, {@code h264}, …), "" if unknown */
    public String codecName(int codecId) {
        try {
            MemorySegment p = (MemorySegment) avcodecGetName.invokeExact(codecId);
            return p.equals(MemorySegment.NULL) ? "" : p.reinterpret(64).getString(0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public String sampleFmtName(int fmt) {
        try {
            MemorySegment p = (MemorySegment) avGetSampleFmtName.invokeExact(fmt);
            return p.equals(MemorySegment.NULL) ? "" : p.reinterpret(64).getString(0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return the description of a channel layout, e.g. "stereo" */
    public String channelLayoutDescribe(MemorySegment layout) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(128);
            int r = (int) avChannelLayoutDescribe.invokeExact(layout, buf, 128L);
            return r < 0 ? "" : buf.getString(0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** @return a new, empty filter graph */
    public MemorySegment filterGraphAlloc() {
        try {
            return (MemorySegment) avfilterGraphAlloc.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * {@code avfilter_graph_create_filter} for the filter {@code filterName}.
     *
     * @return the filter context, or NULL when creation failed
     */
    public MemorySegment filterCreate(MemorySegment graph, String filterName, String instanceName, String args) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment filter = (MemorySegment) avfilterGetByName.invokeExact(arena.allocateFrom(filterName));
            if (filter.equals(MemorySegment.NULL)) {
                return MemorySegment.NULL;
            }
            MemorySegment cell = arena.allocate(ADDRESS);
            cell.set(ADDRESS, 0, MemorySegment.NULL);
            MemorySegment argsSeg = args == null ? MemorySegment.NULL : arena.allocateFrom(args);
            int r = (int) avfilterGraphCreateFilter.invokeExact(cell, filter, arena.allocateFrom(instanceName),
                    argsSeg, MemorySegment.NULL, graph);
            return r < 0 ? MemorySegment.NULL : cell.get(ADDRESS, 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avfilter_link(src, 0, dst, 0)}. */
    public int filterLink(MemorySegment src, MemorySegment dst) {
        try {
            return (int) avfilterLink.invokeExact(src, 0, dst, 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avfilter_graph_config(graph, NULL)}. */
    public int filterGraphConfig(MemorySegment graph) {
        try {
            return (int) avfilterGraphConfig.invokeExact(graph, MemorySegment.NULL);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code avfilter_graph_free(&graph)}. */
    public void filterGraphFree(MemorySegment graph) {
        if (graph == null || graph.equals(MemorySegment.NULL)) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment p = arena.allocate(ADDRESS);
            p.set(ADDRESS, 0, graph);
            avfilterGraphFree.invokeExact(p);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_buffersrc_add_frame_flags(src, frame, AV_BUFFERSRC_FLAG_KEEP_REF)}; NULL frame = end of stream. */
    public int buffersrcAdd(MemorySegment src, MemorySegment frame) {
        try {
            return (int) avBuffersrcAddFrameFlags.invokeExact(src, frame, frame.equals(MemorySegment.NULL) ? 0 : 8);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code av_buffersink_get_frame(sink, frame)}. */
    public int buffersinkGet(MemorySegment sink, MemorySegment frame) {
        try {
            return (int) avBuffersinkGetFrame.invokeExact(sink, frame);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ================================================================== struct fields

    /** @return an int field */
    public static int i32(MemorySegment s, long offset) {
        return s.get(JAVA_INT, offset);
    }

    /** @return a long field */
    public static long i64(MemorySegment s, long offset) {
        return s.get(JAVA_LONG, offset);
    }

    /** @return a pointer field, reinterpreted to {@code size} bytes */
    public static MemorySegment ptr(MemorySegment s, long offset, long size) {
        return s.get(ADDRESS, offset).reinterpret(size);
    }

    /** @return an AVRational field as a double ({@code num/den}), 0 when {@code den == 0} */
    public static double rational(MemorySegment s, long offset) {
        int num = s.get(JAVA_INT, offset);
        int den = s.get(JAVA_INT, offset + 4);
        return den == 0 ? 0 : (double) num / den;
    }
}
