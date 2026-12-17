package org.chubur.mineTV.media.io;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.ffmpeg.FfmpegLayouts;
import org.chubur.mineTV.media.resolve.Http;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Serves every HTTP(S) resource an FFmpeg input reads from {@link HttpSource}s (the JDK HTTP client), never
 * from FFmpeg's own http/tls protocols: the top-level resource through a custom {@code AVIOContext}, and the
 * resources a demuxer opens itself (HLS playlists, segments, init sections) through the context's
 * {@code io_open}/{@code io_close2} callbacks.
 *
 * <p>The upcall stubs are allocated once in the global arena, so FFmpeg can never enter freed code. A stream is
 * identified by its {@code opaque} value (an id, not a pointer: FFmpeg's AVIOContexts made by
 * {@code avio_alloc_context} have no AVClass, so it never interprets {@code opaque}).
 */
public final class FfmpegHttpIo {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/http");

    /** AVIO buffer size of every stream. */
    static final int BUFFER = 64 * 1024;
    private static final int ERROR_EIO = -5;       // AVERROR(EIO)
    private static final int ERROR_ENOSYS = -40;   // AVERROR(ENOSYS)
    private static final int ERROR_EPERM = -1;     // AVERROR(EPERM)
    private static final int AVSEEK_SIZE = 0x10000;
    private static final int AVSEEK_FORCE = 0x20000;

    private static final Map<Long, Stream> STREAMS = new ConcurrentHashMap<>();
    private static final Map<Long, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final AtomicLong IDS = new AtomicLong(1);

    private static final MemorySegment READ_STUB;
    private static final MemorySegment SEEK_STUB;
    private static final MemorySegment IO_OPEN_STUB;
    private static final MemorySegment IO_CLOSE2_STUB;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            Linker linker = Linker.nativeLinker();
            Arena global = Arena.global();
            READ_STUB = linker.upcallStub(l.findStatic(FfmpegHttpIo.class, "read",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, int.class)),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT), global);
            SEEK_STUB = linker.upcallStub(l.findStatic(FfmpegHttpIo.class, "seek",
                    MethodType.methodType(long.class, MemorySegment.class, long.class, int.class)),
                    FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_INT), global);
            IO_OPEN_STUB = linker.upcallStub(l.findStatic(FfmpegHttpIo.class, "ioOpen",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class,
                            int.class, MemorySegment.class)),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS), global);
            IO_CLOSE2_STUB = linker.upcallStub(l.findStatic(FfmpegHttpIo.class, "ioClose2",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), global);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private FfmpegHttpIo() {
    }

    /** @return whether {@code url} is served by this class */
    public static boolean handles(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        return u.startsWith("http://") || u.startsWith("https://");
    }

    /** @return the number of streams open in all sessions (diagnostics and tests) */
    public static int openStreams() {
        return STREAMS.size();
    }

    private record Stream(long id, HttpSource source, Session session, byte[] scratch, MemorySegment pb) {
    }

    /**
     * The HTTP side of one FFmpeg input: create, {@link #install} into a fresh format context before
     * {@code avformat_open_input}, {@link #close} after {@code avformat_close_input} (or a failed open).
     */
    public static final class Session implements AutoCloseable {
        private final Ffmpeg ff;
        private final Map<String, String> headers;
        private final Map<Long, Stream> streams = new ConcurrentHashMap<>();
        private MemorySegment ctx = MemorySegment.NULL;
        private MemorySegment topPb = MemorySegment.NULL;
        private volatile String lastError;
        private volatile int lastStatus;
        private volatile boolean closed;

        public Session(Ffmpeg ff, Map<String, String> headers) {
            this.ff = ff;
            this.headers = headers == null ? Map.of() : headers;
        }

        /**
         * Points {@code ctx} at this session: its pb reads {@code url} (connecting now, so a 403 or 404 fails
         * here), and resources the demuxer opens come from here too.
         *
         * @throws IOException when the top-level resource cannot be opened
         */
        public void install(MemorySegment ctx, String url) throws IOException, InterruptedException {
            this.ctx = ctx;
            SESSIONS.put(ctx.address(), this);
            ctx.set(ADDRESS, FfmpegLayouts.FMT_IO_OPEN, IO_OPEN_STUB);
            ctx.set(ADDRESS, FfmpegLayouts.FMT_IO_CLOSE2, IO_CLOSE2_STUB);
            Stream top = openStream(url, 0, -1);
            topPb = top.pb();
            ctx.set(ADDRESS, FfmpegLayouts.FMT_PB, topPb); // custom I/O: FFmpeg will not close it
        }

        private Stream openStream(String url, long offset, long endOffset) throws IOException, InterruptedException {
            HttpSource src = new HttpSource(url, headers, offset, endOffset);
            try {
                src.connect();
            } catch (IOException e) {
                note(src, e);
                src.close();
                throw e;
            }
            long id = IDS.getAndIncrement();
            MemorySegment pb = ff.ioAlloc(BUFFER, MemorySegment.ofAddress(id), READ_STUB, SEEK_STUB);
            if (pb.equals(MemorySegment.NULL)) {
                src.close();
                throw new IOException("avio_alloc_context failed");
            }
            Stream s = new Stream(id, src, this, new byte[BUFFER], pb);
            STREAMS.put(id, s);
            streams.put(id, s);
            if (closed) {
                closeStream(s);
                throw new IOException("closed");
            }
            return s;
        }

        void note(HttpSource src, Exception e) {
            if (src.lastStatus() != 0) {
                lastStatus = src.lastStatus();
            }
            lastError = e.getMessage();
        }

        private void closeStream(Stream s) {
            if (streams.remove(s.id()) == null) {
                return;
            }
            STREAMS.remove(s.id());
            s.source().close();
            ff.ioFree(s.pb());
        }

        /** @return the last HTTP error status seen (0 if none) */
        public int lastStatus() {
            return lastStatus;
        }

        /** @return the last I/O error message, or null */
        public String lastError() {
            return lastError;
        }

        /**
         * Makes blocked and future reads fail at once (player closing); FFmpeg still closes its streams through
         * {@code io_close2}, and {@link #close} frees what is left.
         */
        public void abort() {
            closed = true;
            for (Stream s : streams.values()) {
                s.source().close();
            }
        }

        /** Frees the top-level pb and anything FFmpeg left open. Call after the format context is gone. */
        @Override
        public void close() {
            closed = true;
            if (!ctx.equals(MemorySegment.NULL)) {
                // The context is already freed: a new player may have got the same address and installed its
                // own session meanwhile, which must stay (its io_open would fail with EPERM otherwise).
                SESSIONS.remove(ctx.address(), this);
            }
            for (Stream s : streams.values()) {
                closeStream(s);
            }
            topPb = MemorySegment.NULL;
        }
    }

    // ============================================================== upcalls (never throw)

    @SuppressWarnings("unused")
    private static int read(MemorySegment opaque, MemorySegment buf, int size) {
        Stream s = STREAMS.get(opaque.address());
        if (s == null) {
            return ERROR_EIO;
        }
        try {
            if (s.session().closed) {
                return FfmpegLayouts.ERROR_EXIT;
            }
            int n = s.source().read(s.scratch(), 0, Math.min(size, s.scratch().length));
            if (n < 0) {
                return FfmpegLayouts.ERROR_EOF;
            }
            MemorySegment.copy(s.scratch(), 0, buf.reinterpret(size), java.lang.foreign.ValueLayout.JAVA_BYTE, 0, n);
            return n;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FfmpegLayouts.ERROR_EXIT;
        } catch (IOException e) {
            if (s.session().closed) {
                return FfmpegLayouts.ERROR_EXIT;
            }
            s.session().note(s.source(), e);
            LOG.warn("HTTP read of {} failed: {}", Http.shorten(s.source().url()), e.getMessage());
            return ERROR_EIO;
        } catch (Throwable t) {
            LOG.error("HTTP read callback failed", t);
            return ERROR_EIO;
        }
    }

    @SuppressWarnings("unused")
    private static long seek(MemorySegment opaque, long offset, int whence) {
        Stream s = STREAMS.get(opaque.address());
        if (s == null) {
            return ERROR_EIO;
        }
        try {
            HttpSource src = s.source();
            if ((whence & AVSEEK_SIZE) != 0) {
                long size = src.size();
                return size >= 0 ? size : ERROR_ENOSYS;
            }
            long target = switch (whence & ~AVSEEK_FORCE) {
                case 0 -> offset;                         // SEEK_SET
                case 1 -> src.position() + offset;        // SEEK_CUR
                case 2 -> {                               // SEEK_END
                    long size = src.size();
                    if (size < 0) {
                        yield Long.MIN_VALUE;
                    }
                    yield size + offset;
                }
                default -> Long.MIN_VALUE;
            };
            if (target < 0) {
                return target == Long.MIN_VALUE ? ERROR_ENOSYS : ERROR_EIO;
            }
            return src.seek(target);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FfmpegLayouts.ERROR_EXIT;
        } catch (IOException e) {
            s.session().note(s.source(), e);
            return ERROR_EIO;
        } catch (Throwable t) {
            LOG.error("HTTP seek callback failed", t);
            return ERROR_EIO;
        }
    }

    @SuppressWarnings("unused")
    private static int ioOpen(MemorySegment s, MemorySegment pbCell, MemorySegment urlPtr, int flags,
                              MemorySegment options) {
        try {
            Session ses = SESSIONS.get(s.address());
            String url = urlPtr.reinterpret(Integer.MAX_VALUE).getString(0);
            if (ses == null) {
                LOG.warn("FFmpeg opened {} outside a MineTV session", Http.shorten(url));
                return ERROR_EPERM;
            }
            if (!handles(url)) {
                // crypto+, data:, file: — MineTV inputs are plain HTTP(S); encrypted HLS is not supported
                ses.lastError = "unsupported nested resource " + url.substring(0, Math.min(url.length(), 16));
                return ERROR_EPERM;
            }
            long offset = 0;
            long end = -1;
            if (!options.equals(MemorySegment.NULL)) {
                MemorySegment dict = options.reinterpret(8).get(ADDRESS, 0);
                if (!dict.equals(MemorySegment.NULL)) {
                    offset = parse(ses.ff.dictGet(dict, "offset"), 0);
                    end = parse(ses.ff.dictGet(dict, "end_offset"), -1);
                }
            }
            if (end == 0) {
                end = -1; // FFmpeg's "no end"
            }
            Stream st = ses.openStream(url, offset, end);
            pbCell.reinterpret(8).set(ADDRESS, 0, st.pb());
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FfmpegLayouts.ERROR_EXIT;
        } catch (IOException e) {
            return ERROR_EIO; // status and message are in the session (openStream noted them)
        } catch (Throwable t) {
            LOG.error("io_open callback failed", t);
            return ERROR_EIO;
        }
    }

    @SuppressWarnings("unused")
    private static int ioClose2(MemorySegment s, MemorySegment pb) {
        try {
            if (pb.equals(MemorySegment.NULL)) {
                return 0;
            }
            long id = pb.reinterpret(64).get(ADDRESS, FfmpegLayouts.AVIO_OPAQUE).address();
            Stream st = STREAMS.get(id);
            if (st == null) {
                LOG.warn("io_close2 for an unknown stream");
                return 0;
            }
            st.session().closeStream(st);
            return 0;
        } catch (Throwable t) {
            LOG.error("io_close2 callback failed", t);
            return 0;
        }
    }

    private static long parse(String v, long dflt) {
        if (v == null || v.isEmpty()) {
            return dflt;
        }
        try {
            return Long.parseLong(v.strip());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }
}
