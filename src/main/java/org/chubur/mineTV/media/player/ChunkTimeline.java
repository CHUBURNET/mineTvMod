package org.chubur.mineTV.media.player;

import java.util.ArrayDeque;

/**
 * Maps a play offset inside a queue of audio chunks back to media time. The chunks mirror an output queue
 * (OpenAL buffer queue, or the silent output's virtual queue) in order; each knows the media PTS of its first
 * sample, its length in output sample frames and the media time those frames cover. Media time differs from
 * output time when the chunk was produced at a playback speed other than 1 (atempo) or with rate compensation
 * (swr_set_compensation). Chunks need not be contiguous (after a seek they are not).
 * Not thread-safe; owners synchronise.
 */
public final class ChunkTimeline {

    private record Chunk(long ptsUs, int frames, long mediaUs) {
    }

    private final int sampleRate;
    private final ArrayDeque<Chunk> chunks = new ArrayDeque<>();
    private long totalFrames;
    private long lastEndUs = Long.MIN_VALUE;

    /** @param sampleRate output sample rate */
    public ChunkTimeline(int sampleRate) {
        this.sampleRate = sampleRate;
    }

    /** Appends a chunk played at normal rate (media time = output time). */
    public void add(long ptsUs, int frames) {
        add(ptsUs, frames, framesToUs(frames));
    }

    /**
     * Appends a chunk.
     *
     * @param ptsUs   media time of the first frame
     * @param frames  output sample frames
     * @param mediaUs media time covered by the chunk
     */
    public void add(long ptsUs, int frames, long mediaUs) {
        chunks.add(new Chunk(ptsUs, frames, Math.max(0, mediaUs)));
        totalFrames += frames;
    }

    /** Removes the head chunk (its buffer was fully played) and returns its frame count, 0 if empty. */
    public int removeHead() {
        Chunk c = chunks.poll();
        if (c == null) {
            return 0;
        }
        totalFrames -= c.frames;
        lastEndUs = c.ptsUs + c.mediaUs;
        return c.frames;
    }

    /**
     * @param offsetFrames frames played from the start of the head chunk
     * @return media time of that point; the end of the last chunk when the offset is past everything queued,
     *         or {@link Long#MIN_VALUE} when nothing was ever queued
     */
    public long positionAt(long offsetFrames) {
        long remaining = Math.max(0, offsetFrames);
        Chunk last = null;
        for (Chunk c : chunks) {
            if (remaining < c.frames) {
                return c.ptsUs + (c.frames == 0 ? 0 : c.mediaUs * remaining / c.frames);
            }
            remaining -= c.frames;
            last = c;
        }
        if (last != null) {
            return last.ptsUs + last.mediaUs;
        }
        return lastEndUs;
    }

    /** @return frames of the head chunk, 0 if empty */
    public int headFrames() {
        Chunk c = chunks.peek();
        return c == null ? 0 : c.frames;
    }

    /** @return frames of all chunks */
    public long totalFrames() {
        return totalFrames;
    }

    /** @return number of chunks */
    public int size() {
        return chunks.size();
    }

    /** @return output (wall) duration of all queued frames in µs */
    public long totalUs() {
        return framesToUs(totalFrames);
    }

    /** Drops everything; the position becomes unknown. */
    public void clear() {
        chunks.clear();
        totalFrames = 0;
        lastEndUs = Long.MIN_VALUE;
    }

    /** @return {@code frames} expressed in µs of output time at this rate */
    public long framesToUs(long frames) {
        return frames * 1_000_000L / sampleRate;
    }
}
