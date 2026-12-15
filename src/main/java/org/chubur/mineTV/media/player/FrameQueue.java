package org.chubur.mineTV.media.player;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Bounded decoded-frame queue with its own slot pool (MOD_PROMPT §4: 6–8 frames).
 *
 * <p>Producer (video decode thread): {@link #acquire} → fill → {@link #publish}. Consumer (render thread):
 * {@link #pick} never blocks; the frame it returns is uploaded and then handed back with {@link #recycle}.
 * Selection rule: the newest frame whose PTS ≤ clock + ½·frame duration; older frames are dropped.
 *
 * <p>Generations: {@link #flush(int)} (a seek) moves the queue to a new generation and wakes a producer
 * blocked in {@link #acquire}; frames of any other generation are recycled on {@link #publish}, so pre-seek
 * frames never reach the screen.
 */
public final class FrameQueue {

    private final int capacity;
    private final ArrayDeque<VideoFrame> free = new ArrayDeque<>();
    private final ArrayDeque<VideoFrame> ready = new ArrayDeque<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition slotFreed = lock.newCondition();
    private int created;
    private int generation;
    private boolean closed;
    private long dropped;

    /** @param capacity number of slots, including the one the render thread may hold */
    public FrameQueue(int capacity) {
        if (capacity < 2) {
            throw new IllegalArgumentException("capacity < 2");
        }
        this.capacity = capacity;
    }

    /**
     * Blocks until a slot is free and prepares it for {@code w × h}.
     *
     * @return the slot, or {@code null} when the queue was closed
     * @throws InterruptedException when the decoder thread is interrupted
     */
    public VideoFrame acquire(int w, int h) throws InterruptedException {
        lock.lock();
        try {
            while (!closed) {
                VideoFrame f = free.poll();
                if (f == null && created < capacity) {
                    created++;
                    f = new VideoFrame();
                }
                if (f != null) {
                    f.prepare(w, h);
                    return f;
                }
                slotFreed.await(50, TimeUnit.MILLISECONDS);
            }
            return null;
        } finally {
            lock.unlock();
        }
    }

    /** Appends a filled frame (frames arrive in presentation order). */
    public void publish(VideoFrame frame) {
        lock.lock();
        try {
            if (closed || frame.generation() != generation) {
                free.add(frame);
                slotFreed.signalAll();
                return;
            }
            ready.add(frame);
        } finally {
            lock.unlock();
        }
    }

    /** Returns a slot to the pool. */
    public void recycle(VideoFrame frame) {
        if (frame == null) {
            return;
        }
        lock.lock();
        try {
            free.add(frame);
            slotFreed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Picks the frame to show at {@code clockUs}. Never blocks.
     *
     * @param clockUs current master clock; {@link Long#MIN_VALUE} when the clock is not running yet, in
     *                which case only the very first frame (a poster) may be returned
     * @param nothingShown whether no frame has been shown since the last flush
     * @return the frame to upload (caller must {@link #recycle} it), or {@code null} to keep the current one
     */
    public VideoFrame pick(long clockUs, boolean nothingShown) {
        lock.lock();
        try {
            if (clockUs == Long.MIN_VALUE) {
                return nothingShown ? ready.poll() : null;
            }
            VideoFrame chosen = null;
            while (!ready.isEmpty()) {
                VideoFrame head = ready.peek();
                if (head.ptsUs() > clockUs + head.durationUs() / 2) {
                    break;
                }
                ready.poll();
                if (chosen != null) {
                    free.add(chosen);
                    dropped++;
                }
                chosen = head;
            }
            if (chosen != null) {
                slotFreed.signalAll();
            }
            return chosen;
        } finally {
            lock.unlock();
        }
    }

    /** @return PTS of the next frame waiting, or {@link Long#MIN_VALUE} when none */
    public long peekPts() {
        lock.lock();
        try {
            VideoFrame f = ready.peek();
            return f == null ? Long.MIN_VALUE : f.ptsUs();
        } finally {
            lock.unlock();
        }
    }

    /** @return number of decoded frames waiting */
    public int readyCount() {
        lock.lock();
        try {
            return ready.size();
        } finally {
            lock.unlock();
        }
    }

    /** @return frames dropped by {@link #pick} since creation */
    public long dropped() {
        lock.lock();
        try {
            return dropped;
        } finally {
            lock.unlock();
        }
    }

    /** Drops all waiting frames and accepts only frames of {@code generation} from now on (seek). */
    public void flush(int generation) {
        lock.lock();
        try {
            this.generation = generation;
            free.addAll(ready);
            ready.clear();
            slotFreed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Wakes and releases a blocked producer for good. */
    public void close() {
        lock.lock();
        try {
            closed = true;
            free.addAll(ready);
            ready.clear();
            slotFreed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
