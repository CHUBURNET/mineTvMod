package org.chubur.mineTV.media.player;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Packet queue between the demux thread and one decoder thread. It is bounded by time, not by count: the
 * demuxer asks {@link #hasEnough} and stops reading once every active queue holds {@code targetUs} (or the
 * byte cap of all queues is hit, see {@link Gate}). A queue never blocks the producer by itself, so a starving
 * stream can always be fed even when the other one is full (no demux deadlock).
 *
 * @param <T> packet handle (a native {@code AVPacket*} in production, anything in tests)
 */
public final class PacketQueue<T> {

    /** One entry; {@code item == null} marks end of stream. */
    private record Entry<T>(T item, long ptsUs, long durationUs, int bytes, int serial) {
    }

    /** Result of {@link #take}; {@code ptsUs} is {@link Long#MIN_VALUE} when unknown. */
    public record Taken<T>(T item, boolean endOfStream, int serial, long ptsUs) {
    }

    private final ArrayDeque<Entry<T>> entries = new ArrayDeque<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Consumer<T> disposer;
    private long durationSum;
    private long firstPts = Long.MIN_VALUE;
    private long lastPts = Long.MIN_VALUE;
    private long bytes;
    private int serial;
    private boolean closed;

    /** @param disposer frees an item that is discarded without being taken */
    public PacketQueue(Consumer<T> disposer) {
        this.disposer = disposer;
    }

    /** Appends a packet tagged with the current serial. */
    public void put(T item, long ptsUs, long durationUs, int size) {
        lock.lock();
        try {
            if (closed) {
                disposer.accept(item);
                return;
            }
            entries.add(new Entry<>(item, ptsUs, Math.max(0, durationUs), size, serial));
            durationSum += Math.max(0, durationUs);
            bytes += size;
            if (ptsUs != Long.MIN_VALUE) {
                if (firstPts == Long.MIN_VALUE) {
                    firstPts = ptsUs;
                }
                lastPts = Math.max(lastPts, ptsUs);
            }
            notEmpty.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Appends the end-of-stream marker. */
    public void putEndOfStream() {
        lock.lock();
        try {
            entries.add(new Entry<>(null, Long.MIN_VALUE, 0, 0, serial));
            notEmpty.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes the next entry, waiting up to {@code timeoutMs}.
     *
     * @return the entry, or {@code null} on timeout or when closed
     */
    public Taken<T> take(long timeoutMs) throws InterruptedException {
        lock.lock();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (entries.isEmpty() && !closed) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return null;
                }
                notEmpty.awaitNanos(left);
            }
            if (closed) {
                return null;
            }
            Entry<T> e = entries.poll();
            durationSum -= e.durationUs;
            bytes -= e.bytes;
            if (entries.isEmpty()) {
                firstPts = Long.MIN_VALUE;
                lastPts = Long.MIN_VALUE;
            } else if (e.ptsUs != Long.MIN_VALUE) {
                firstPts = nextPts();
            }
            return new Taken<>(e.item, e.item == null, e.serial, e.ptsUs);
        } finally {
            lock.unlock();
        }
    }

    private long nextPts() {
        for (Entry<T> e : entries) {
            if (e.ptsUs != Long.MIN_VALUE) {
                return e.ptsUs;
            }
        }
        return Long.MIN_VALUE;
    }

    /** @return buffered media time: the larger of the duration sum and the PTS span */
    public long bufferedUs() {
        lock.lock();
        try {
            long span = firstPts == Long.MIN_VALUE ? 0 : lastPts - firstPts;
            return Math.max(durationSum, span);
        } finally {
            lock.unlock();
        }
    }

    /** @return bytes of all queued packets */
    public long bytes() {
        lock.lock();
        try {
            return bytes;
        } finally {
            lock.unlock();
        }
    }

    /** @return whether the queue holds at least {@code targetUs}, or the end-of-stream marker */
    public boolean hasEnough(long targetUs) {
        lock.lock();
        try {
            if (!entries.isEmpty() && entries.peekLast().item == null) {
                return true;
            }
            long span = firstPts == Long.MIN_VALUE ? 0 : lastPts - firstPts;
            return Math.max(durationSum, span) >= targetUs;
        } finally {
            lock.unlock();
        }
    }

    /** Discards everything (seek) and starts a new serial so stale in-flight packets can be recognised. */
    public int flush() {
        lock.lock();
        try {
            drain();
            return ++serial;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Discards everything (seek) and tags packets put from now on with {@code newSerial} (the player's seek
     * generation), so the decoder learns about the seek from the first packet it takes.
     */
    public void flush(int newSerial) {
        lock.lock();
        try {
            drain();
            serial = newSerial;
            notEmpty.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** @return the current serial */
    public int serial() {
        lock.lock();
        try {
            return serial;
        } finally {
            lock.unlock();
        }
    }

    /** Discards everything queued without starting a new serial (audio-only mode, not a seek). */
    public void discardAll() {
        lock.lock();
        try {
            drain();
        } finally {
            lock.unlock();
        }
    }

    /** Discards everything and wakes the consumer for good. */
    public void close() {
        lock.lock();
        try {
            closed = true;
            drain();
            notEmpty.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void drain() {
        for (Entry<T> e : entries) {
            if (e.item != null) {
                disposer.accept(e.item);
            }
        }
        entries.clear();
        durationSum = 0;
        bytes = 0;
        firstPts = Long.MIN_VALUE;
        lastPts = Long.MIN_VALUE;
    }

    /**
     * Demux back-pressure rule shared by all queues of one player: read on while any active queue is short of
     * the target, unless the total size reached the byte cap.
     */
    public static final class Gate {
        private final long targetUs;
        private final long maxBytes;

        /**
         * @param targetUs per-queue buffered time (MOD_PROMPT §4: 2–4 s)
         * @param maxBytes hard cap over all queues
         */
        public Gate(long targetUs, long maxBytes) {
            this.targetUs = targetUs;
            this.maxBytes = maxBytes;
        }

        /** @return whether the demuxer should pause reading */
        public boolean full(PacketQueue<?>... active) {
            long total = 0;
            boolean allEnough = true;
            for (PacketQueue<?> q : active) {
                if (q == null) {
                    continue;
                }
                total += q.bytes();
                allEnough &= q.hasEnough(targetUs);
            }
            return total >= maxBytes || allEnough;
        }
    }
}
