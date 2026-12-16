package org.chubur.mineTV.media.hls;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.chubur.mineTV.media.io.HttpSource;
import org.chubur.mineTV.media.resolve.Http;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Downloads the segments of a live HLS media playlist in order and exposes them as one continuous byte stream
 * (MPEG-TS, or fMP4 init + fragments), which FFmpeg reads through a custom AVIOContext. For every segment the
 * feed records where it starts in the stream and its program date time, so the demuxer can map each packet
 * ({@code AVPacket.pos}) to the segment and its PDT: playback then runs on the PDT timeline, and players on
 * different machines show the same PDT at the same server time (MOD_PROMPT §4 live sync).
 *
 * <p>Without {@code EXT-X-PROGRAM-DATE-TIME} the PDT is synthesised: the end of the newest segment at the first
 * playlist load is taken as {@code serverNow}.
 */
public final class LiveHlsFeed implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/hls");
    /** Bytes kept ahead of the reader before the downloader waits. */
    private static final long MAX_BUFFERED = 48L << 20;

    /**
     * Where a segment starts in the byte stream.
     *
     * @param offset   byte offset of the segment's first byte (after a re-sent init section, if any)
     * @param pdtMs    program date time of the segment start (epoch ms)
     * @param domain   discontinuity domain (increments on {@code EXT-X-DISCONTINUITY} and on an init change)
     * @param sequence media sequence number
     */
    public record Mark(long offset, long pdtMs, long domain, long sequence, long durationUs) {
    }

    private final String url;
    private final Map<String, String> headers;
    private final LongSupplier serverNowMs;
    private final long startPdtMs;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Deque<byte[]> chunks = new ArrayDeque<>();
    private final List<Mark> marks = new ArrayList<>();
    private final Thread thread;
    private int headPos;
    private long buffered;
    private long written;
    private boolean ended;
    private volatile boolean closed;
    private volatile HttpSource current;
    private volatile String failure;
    private volatile boolean synthesizedPdt;
    private volatile long edgePdtMs = Long.MIN_VALUE;
    private volatile long windowStartPdtMs = Long.MIN_VALUE;

    /**
     * Starts downloading at the segment that contains {@code startPdtMs} (the first one when the target is
     * before the window, the newest one when it is beyond the live edge).
     */
    public LiveHlsFeed(String url, Map<String, String> headers, LongSupplier serverNowMs, long startPdtMs) {
        this.url = url;
        this.headers = headers;
        this.serverNowMs = serverNowMs;
        this.startPdtMs = startPdtMs;
        this.thread = Thread.ofPlatform().daemon().name("MineTV live HLS").start(this::run);
    }

    /** @return why the feed stopped, or null */
    public String failure() {
        return failure;
    }

    /** @return whether the program date times are synthesised (the playlist has none) */
    public boolean synthesizedPdt() {
        return synthesizedPdt;
    }

    /** @return PDT (epoch ms) of the end of the newest listed segment, {@link Long#MIN_VALUE} before the first load */
    public long edgePdtMs() {
        return edgePdtMs;
    }

    /** @return PDT of the oldest listed segment */
    public long windowStartPdtMs() {
        return windowStartPdtMs;
    }

    /** @return the segment the byte at {@code pos} belongs to, or null if unknown */
    public Mark markAt(long pos) {
        lock.lock();
        try {
            Mark found = null;
            for (int i = marks.size() - 1; i >= 0; i--) {
                Mark m = marks.get(i);
                if (m.offset() <= pos) {
                    found = m;
                    break;
                }
            }
            return found;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Blocking read for the AVIO callback.
     *
     * @return bytes copied, or -1 at the end (playlist ended, feed failed or closed)
     */
    public int read(byte[] dst, int len) throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (buffered == 0) {
                if (ended || closed || failure != null) {
                    return -1;
                }
                changed.await();
            }
            int n = 0;
            while (n < len && !chunks.isEmpty()) {
                byte[] head = chunks.peekFirst();
                int take = Math.min(len - n, head.length - headPos);
                System.arraycopy(head, headPos, dst, n, take);
                n += take;
                headPos += take;
                if (headPos == head.length) {
                    chunks.pollFirst();
                    headPos = 0;
                }
            }
            buffered -= n;
            changed.signalAll();
            return n;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        closed = true;
        HttpSource c = current;
        if (c != null) {
            c.close();
        }
        thread.interrupt();
        lock.lock();
        try {
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    // ================================================================== downloader

    private void run() {
        long nextSeq = Long.MIN_VALUE;
        URI lastMap = null;
        long domain = 0;
        long lastDiscSeq = Long.MIN_VALUE;
        long pdtShiftMs = 0; // synthesised PDT: offset from playlist-relative time to server time
        boolean first = true;
        try {
            while (!closed) {
                HlsPlaylist.Media media = HlsPlaylist.parseMedia(Http.getText(url, headers), URI.create(url));
                List<HlsPlaylist.Segment> segs = media.segments();
                if (segs.isEmpty()) {
                    sleepReload(media);
                    continue;
                }
                if (first) {
                    if (segs.getFirst().encrypted()) {
                        throw new IOException("encrypted live HLS is not supported by the PDT feed");
                    }
                    if (!media.hasProgramDateTime()) {
                        synthesizedPdt = true;
                        long relEnd = 0;
                        for (HlsPlaylist.Segment s : segs) {
                            relEnd += s.durationUs() / 1000;
                        }
                        pdtShiftMs = serverNowMs.getAsLong() - relEnd;
                        LOG.info("Live HLS without EXT-X-PROGRAM-DATE-TIME: PDT synthesised from the live edge");
                    }
                }
                List<long[]> pdts = pdtsOf(segs, pdtShiftMs);
                HlsPlaylist.Segment last = segs.getLast();
                edgePdtMs = pdts.getLast()[0] + last.durationUs() / 1000;
                windowStartPdtMs = pdts.getFirst()[0];
                if (first) {
                    nextSeq = startSequence(segs, pdts, startPdtMs);
                    first = false;
                }
                boolean progressed = false;
                for (int i = 0; i < segs.size() && !closed; i++) {
                    HlsPlaylist.Segment s = segs.get(i);
                    if (s.sequence() < nextSeq) {
                        continue;
                    }
                    if (s.sequence() > nextSeq && nextSeq != Long.MIN_VALUE) {
                        LOG.warn("Live HLS skipped {} segment(s) (fell out of the window)", s.sequence() - nextSeq);
                        domain++;
                    }
                    if (lastDiscSeq != Long.MIN_VALUE && s.discontinuitySequence() != lastDiscSeq) {
                        domain++;
                    }
                    lastDiscSeq = s.discontinuitySequence();
                    if (s.map() != null && !s.map().equals(lastMap)) {
                        write(download(s.map().toString(), null));
                        lastMap = s.map();
                        domain++;
                    }
                    byte[] data = download(s.uri().toString(), s.byteRange());
                    mark(new Mark(written(), pdts.get(i)[0], domain, s.sequence(), s.durationUs()));
                    write(data);
                    nextSeq = s.sequence() + 1;
                    progressed = true;
                }
                if (!media.live() && nextSeq > last.sequence()) {
                    finish(); // the event ended
                    return;
                }
                if (!progressed) {
                    sleepReload(media);
                }
            }
        } catch (InterruptedException e) {
            // closed
        } catch (Exception e) {
            if (!closed) {
                failure = e.getMessage() == null ? e.toString() : e.getMessage();
                LOG.warn("Live HLS feed of {} stopped: {}", Http.shorten(url), failure);
            }
        } finally {
            finish();
        }
    }

    /** @return {pdtMs} per segment (tagged/derived, or synthesised) */
    private static List<long[]> pdtsOf(List<HlsPlaylist.Segment> segs, long shiftMs) {
        List<long[]> out = new ArrayList<>(segs.size());
        long rel = 0;
        for (HlsPlaylist.Segment s : segs) {
            out.add(new long[] {s.pdtMs() != Long.MIN_VALUE ? s.pdtMs() : shiftMs + rel});
            rel += s.durationUs() / 1000;
        }
        return out;
    }

    /** First sequence to download: the segment containing {@code target}, clamped to the window. */
    static long startSequence(List<HlsPlaylist.Segment> segs, List<long[]> pdts, long target) {
        for (int i = 0; i < segs.size(); i++) {
            long start = pdts.get(i)[0];
            long end = start + segs.get(i).durationUs() / 1000;
            if (target < end) {
                return segs.get(i).sequence(); // includes "before the window": the first segment
            }
        }
        return segs.getLast().sequence(); // beyond the edge: the newest segment
    }

    private void sleepReload(HlsPlaylist.Media media) throws InterruptedException {
        long half = Math.max(500, media.targetDurationUs() / 2000);
        Thread.sleep(Math.min(half, 3000));
    }

    /** Downloads a segment ({@code range} = {length, offset} or null) with stall detection and resume. */
    private byte[] download(String u, long[] range) throws IOException, InterruptedException {
        long offset = range == null ? 0 : range[1];
        long end = range == null ? -1 : range[1] + range[0];
        HttpSource src = new HttpSource(u, headers, offset, end);
        current = src;
        try {
            if (closed) {
                throw new IOException("closed");
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(
                    range == null ? 1 << 20 : (int) Math.min(range[0], 64L << 20));
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = src.read(buf, 0, buf.length)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            current = null;
            src.close();
        }
    }

    private long written() {
        lock.lock();
        try {
            return written;
        } finally {
            lock.unlock();
        }
    }

    private void mark(Mark m) {
        lock.lock();
        try {
            marks.add(m);
            // keep the marks of the last few minutes
            while (marks.size() > 512) {
                marks.removeFirst();
            }
        } finally {
            lock.unlock();
        }
    }

    private void write(byte[] data) throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (buffered + data.length > MAX_BUFFERED && buffered > 0 && !closed) {
                changed.await();
            }
            chunks.addLast(data);
            buffered += data.length;
            written += data.length;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void finish() {
        lock.lock();
        try {
            ended = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
