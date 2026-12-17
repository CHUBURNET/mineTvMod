package org.chubur.mineTV.media.io;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.chubur.mineTV.media.resolve.Http;

/**
 * A seekable byte stream over HTTP(S) range requests, read by FFmpeg through {@link FfmpegHttpIo}. All of
 * MineTV's network input goes through the JDK client: the TLS code linked into the bundled FFmpeg corrupts
 * memory when several connections run on different threads.
 *
 * <p>Positions are relative to {@code offset} (an HLS byte-range sub-resource is a stream of its own).
 * Small forward seeks are served by skipping; a broken connection is reopened at the current position up to
 * three times; a read that stalls for {@link #STALL_MS} is aborted and retried. One thread reads; {@link #close}
 * may come from any thread.
 */
public final class HttpSource implements Closeable {

    /** A read without progress for this long counts as a broken connection. */
    static final long STALL_MS = 15_000;
    /**
     * Requests ask for at most this many bytes: open-ended requests are throttled to about the playback rate by
     * googlevideo (measured: 0.75 MB/s open-ended against 11.7 MB/s for 10 MB ranges).
     */
    static final long CHUNK = 8L << 20;
    /** Forward seeks up to this distance read and discard instead of opening a new request. */
    static final long SKIP_LIMIT = 256 * 1024;
    private static final int RETRIES = 3;
    /** opening: several pooled connections may be stale at once (players closed mid-download) */
    private static final int CONNECT_RETRIES = 6;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)");
    /**
     * One stall timer per blocking read, cancelled when the read returns. Cancelled timers are removed at once:
     * by default the executor keeps them queued until their delay ends, each holding its source (stream and
     * buffers) for {@link #STALL_MS} — thousands per second while playing, which filled the heap in the player
     * churn stress test.
     */
    private static final ScheduledExecutorService WATCHDOG = watchdog();

    private static ScheduledExecutorService watchdog() {
        java.util.concurrent.ScheduledThreadPoolExecutor e = new java.util.concurrent.ScheduledThreadPoolExecutor(1,
                r -> {
                    Thread t = new Thread(r, "MineTV HTTP watchdog");
                    t.setDaemon(true);
                    return t;
                });
        e.setRemoveOnCancelPolicy(true);
        return e;
    }

    private final String url;
    private final Map<String, String> headers;
    private final long offset;
    private final long endOffset;

    private InputStream in;
    private long inPos;
    private long pos;
    private long size = -1;
    /** relative end (exclusive) of the bounded chunk being read, or -1 when the response is not bounded */
    private long chunkEnd = -1;
    private long chunk = CHUNK;
    private boolean opened;
    private volatile boolean closed;
    private volatile boolean stalled;
    private volatile Thread reader;
    private final Object watch = new Object();
    private int lastStatus;

    /**
     * @param offset    first byte of the resource that is position 0
     * @param endOffset end (exclusive) of the sub-resource, or -1 for the end of the resource
     */
    public HttpSource(String url, Map<String, String> headers, long offset, long endOffset) {
        this.url = url;
        this.headers = headers == null ? Map.of() : headers;
        this.offset = Math.max(0, offset);
        this.endOffset = endOffset;
        if (endOffset >= 0) {
            size = Math.max(0, endOffset - this.offset);
        }
    }

    /** Sets the request size (tests); default {@link #CHUNK}. */
    public HttpSource chunk(long bytes) {
        this.chunk = Math.max(1, bytes);
        return this;
    }

    public String url() {
        return url;
    }

    /** @return the HTTP status of the last response (0 before the first one) */
    public int lastStatus() {
        return lastStatus;
    }

    /** Connects at the current position (to fail early on 403/404); a no-op when already connected. */
    public void connect() throws IOException, InterruptedException {
        // A pooled keep-alive connection the server has already closed fails at once ("header parser received
        // no bytes"): retry like a read does, but never an HTTP status (403/404 must fail the open).
        for (int attempt = 0; ; attempt++) {
            try {
                ensureOpen();
                return;
            } catch (Http.StatusException e) {
                throw e;
            } catch (IOException e) {
                if (closed || attempt >= CONNECT_RETRIES) {
                    throw e;
                }
                dropStream();
                Thread.sleep(Math.min(400L, 25L << attempt));
            }
        }
    }

    /**
     * Reads up to {@code len} bytes.
     *
     * @return bytes read, or -1 at the end
     */
    public int read(byte[] b, int off, int len) throws IOException, InterruptedException {
        try {
            return readOnce(b, off, len);
        } finally {
            if (closed) {
                dropStream(); // closed while this read was blocked
            }
        }
    }

    private int readOnce(byte[] b, int off, int len) throws IOException, InterruptedException {
        if (closed) {
            throw new IOException("closed");
        }
        if (size >= 0 && pos >= size) {
            return -1;
        }
        int want = size >= 0 ? (int) Math.min(len, size - pos) : len;
        IOException last = null;
        for (int attempt = 0; attempt <= RETRIES; attempt++) {
            try {
                ensureOpen();
                if (in == null) {
                    return -1; // range starts at or past the end (416)
                }
                int n = guardedRead(b, off, want);
                if (n < 0 && chunkEnd >= 0 && pos == chunkEnd && (size < 0 || pos < size)) {
                    dropStream(); // end of a bounded chunk: request the next one
                    attempt--;
                    continue;
                }
                if (n < 0) {
                    if (size < 0 || pos >= size) {
                        size = pos;
                        return -1;
                    }
                    throw new EOFException("connection closed at " + pos + " of " + size);
                }
                pos += n;
                inPos = pos;
                return n;
            } catch (Http.StatusException e) {
                throw e;
            } catch (IOException e) {
                if (closed) {
                    throw e;
                }
                last = e;
                dropStream();
                if (attempt < RETRIES) {
                    Thread.sleep(500L << attempt);
                }
            }
        }
        throw last != null ? last : new IOException("read failed");
    }

    private int guardedRead(byte[] b, int off, int len) throws IOException, InterruptedException {
        Thread self = Thread.currentThread();
        synchronized (watch) {
            reader = self;
            stalled = false;
        }
        ScheduledFuture<?> dog = WATCHDOG.schedule(() -> {
            synchronized (watch) {
                if (reader == self) {
                    stalled = true;
                    self.interrupt();
                }
            }
        }, STALL_MS, TimeUnit.MILLISECONDS);
        try {
            return in.read(b, off, len);
        } catch (IOException e) {
            if (stalled) {
                Thread.interrupted(); // our own interrupt: retry instead of giving up
                throw new IOException("no data for " + STALL_MS / 1000 + " s", e);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("read interrupted");
            }
            throw e;
        } finally {
            dog.cancel(false);
            synchronized (watch) {
                reader = null;
                if (stalled) {
                    Thread.interrupted();
                }
            }
        }
    }

    /**
     * Moves to {@code target} (relative position).
     *
     * @return the new position
     */
    public long seek(long target) throws IOException {
        if (target < 0) {
            throw new IOException("negative seek " + target);
        }
        pos = target;
        return pos;
    }

    public long position() {
        return pos;
    }

    /** @return the stream length, connecting first if it is not known yet; -1 when the server does not say */
    public long size() throws IOException, InterruptedException {
        if (size < 0 && !opened) {
            ensureOpen();
        }
        return size;
    }

    private void ensureOpen() throws IOException, InterruptedException {
        if (in != null) {
            if (inPos == pos) {
                return;
            }
            if (pos > inPos && pos - inPos <= SKIP_LIMIT) {
                long skip = pos - inPos;
                byte[] sink = new byte[(int) Math.min(skip, 64 * 1024)];
                while (skip > 0) {
                    int n = guardedRead(sink, 0, (int) Math.min(sink.length, skip));
                    if (n < 0) {
                        break;
                    }
                    skip -= n;
                    inPos += n;
                }
                if (inPos == pos) {
                    return;
                }
            }
            dropStream();
        }
        if (size >= 0 && pos >= size && opened) {
            return; // at the end: nothing to request
        }
        open();
    }

    private void open() throws IOException, InterruptedException {
        long from = offset + pos;
        java.net.http.HttpRequest.Builder b = Http.request(url, headers).GET();
        long to = from + chunk; // exclusive
        if (endOffset >= 0) {
            to = Math.min(to, endOffset);
        }
        if (size >= 0) {
            to = Math.min(to, offset + size);
        }
        b.header("Range", "bytes=" + from + "-" + (to - 1));
        chunkEnd = -1;
        HttpResponse<InputStream> r = Http.client().send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        lastStatus = r.statusCode();
        opened = true;
        if (r.statusCode() == 416) {
            r.body().close();
            size = pos; // nothing at or after this position
            return;
        }
        if (r.statusCode() / 100 != 2) {
            r.body().close();
            throw new Http.StatusException(r.statusCode(), url);
        }
        InputStream body = r.body();
        long resourceStart = 0;
        if (r.statusCode() == 206) {
            Optional<String> cr = r.headers().firstValue("Content-Range");
            Matcher m = cr.map(CONTENT_RANGE::matcher).filter(Matcher::find).orElse(null);
            if (m != null) {
                resourceStart = Long.parseLong(m.group(1));
                if (size < 0 && !m.group(3).equals("*")) {
                    size = Long.parseLong(m.group(3)) - offset;
                    if (endOffset >= 0) {
                        size = Math.min(size, endOffset - offset);
                    }
                }
                chunkEnd = Long.parseLong(m.group(2)) + 1 - offset;
            } else {
                resourceStart = from;
                chunkEnd = to - offset;
            }
        } else {
            // 200: the whole resource, the range was ignored
            long length = r.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (size < 0 && length >= 0) {
                size = length - offset;
            }
        }
        in = body;
        inPos = resourceStart - offset;
        if (inPos > pos) {
            throw new IOException("server answered from " + resourceStart + " for a request from " + from);
        }
        if (inPos < pos) {
            // skip to the position (a server that ignores ranges: costly but correct)
            byte[] sink = new byte[64 * 1024];
            while (inPos < pos) {
                int n = guardedRead(sink, 0, (int) Math.min(sink.length, pos - inPos));
                if (n < 0) {
                    throw new EOFException("resource ended at " + inPos);
                }
                inPos += n;
            }
        }
    }

    private void dropStream() {
        InputStream s = in;
        in = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // closing a broken connection
            }
        }
    }

    /** Closes the connection; a read blocked in another thread fails. */
    @Override
    public void close() {
        closed = true;
        synchronized (watch) {
            Thread t = reader;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
        }
        if (reader == null) {
            dropStream();
        }
    }
}
