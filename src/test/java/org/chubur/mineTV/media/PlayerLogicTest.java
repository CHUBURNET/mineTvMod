package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.chubur.mineTV.media.player.AudioOutput;
import org.chubur.mineTV.media.player.AvSyncStats;
import org.chubur.mineTV.media.player.ChunkTimeline;
import org.chubur.mineTV.media.player.FrameLayout;
import org.chubur.mineTV.media.player.FrameQueue;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.PacketQueue;
import org.chubur.mineTV.media.player.SilentAudioOutput;
import org.chubur.mineTV.media.player.SmoothedClock;
import org.chubur.mineTV.media.player.TimeBase;
import org.chubur.mineTV.media.player.VideoFrame;
import org.junit.jupiter.api.Test;

/** Pure logic of the playback engine: queues, clocks, statistics. */
class PlayerLogicTest {

    private static VideoFrame frame(FrameQueue q, long pts, long dur) throws InterruptedException {
        return frame(q, pts, dur, 0);
    }

    private static VideoFrame frame(FrameQueue q, long pts, long dur, int gen) throws InterruptedException {
        VideoFrame f = q.acquire(2, 2);
        f.setTiming(pts, dur, gen);
        q.publish(f);
        return f;
    }

    @Test
    void framePickChoosesNewestDueFrameAndDropsOlder() throws Exception {
        FrameQueue q = new FrameQueue(8);
        VideoFrame a = frame(q, 0, 40_000);
        VideoFrame b = frame(q, 40_000, 40_000);
        VideoFrame c = frame(q, 80_000, 40_000);
        // Not running: the first frame is a poster, only once.
        assertSame(a, q.pick(Long.MIN_VALUE, true));
        assertNull(q.pick(Long.MIN_VALUE, false));
        q.recycle(a);
        // Clock 10 ms: b (40 ms) is not due until 40 − 20 = 20 ms.
        assertNull(q.pick(10_000, false));
        assertSame(b, q.pick(20_000, false));
        q.recycle(b);
        frame(q, 120_000, 40_000);
        // Clock 150 ms: c (80) and d (120) are due, d is newest; c is dropped.
        VideoFrame d = q.pick(150_000, false);
        assertEquals(120_000, d.ptsUs());
        assertEquals(1, q.dropped());
        assertNotNull(c);
    }

    @Test
    void frameQueueBlocksProducerAtCapacityAndCloseReleasesIt() throws Exception {
        FrameQueue q = new FrameQueue(2);
        frame(q, 0, 1);
        frame(q, 1, 1);
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                assertNull(q.acquire(2, 2));
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        });
        Thread.sleep(100);
        assertTrue(t.isAlive(), "producer must wait for a free slot");
        q.close();
        t.join(2000);
        assertFalse(t.isAlive());
    }

    @Test
    void frameQueueFlushStartsGenerationAndDropsStaleFrames() throws Exception {
        FrameQueue q = new FrameQueue(2);
        frame(q, 0, 40_000);
        frame(q, 40_000, 40_000);
        // A producer blocked on a full queue is released by the flush (seek) ...
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                VideoFrame f = q.acquire(2, 2);
                f.setTiming(80_000, 40_000, 0); // ... and publishes its pre-seek frame
                q.publish(f);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        });
        Thread.sleep(50);
        q.flush(1);
        t.join(2000);
        assertFalse(t.isAlive());
        assertEquals(0, q.readyCount(), "stale frame of generation 0 must not be queued");
        frame(q, 5_000_000, 40_000, 1);
        assertEquals(1, q.readyCount());
        assertEquals(5_000_000, q.pick(Long.MIN_VALUE, true).ptsUs());
    }

    @Test
    void packetQueueFlushWithSerialTagsNewPackets() throws Exception {
        PacketQueue<String> q = new PacketQueue<>(s -> { });
        q.put("old", 0, 1, 1);
        q.flush(7);
        q.put("new", 0, 1, 1);
        PacketQueue.Taken<String> t = q.take(10);
        assertEquals("new", t.item());
        assertEquals(7, t.serial());
    }

    @Test
    void packetQueueMeasuresTimeAndFlushDisposes() throws Exception {
        List<String> disposed = new ArrayList<>();
        PacketQueue<String> q = new PacketQueue<>(disposed::add);
        for (int i = 0; i < 10; i++) {
            q.put("p" + i, i * 100_000L, 100_000L, 1000);
        }
        assertEquals(1_000_000L, q.bufferedUs());
        assertTrue(q.hasEnough(1_000_000L));
        assertFalse(q.hasEnough(1_000_001L));
        assertEquals(10_000, q.bytes());
        PacketQueue.Taken<String> t = q.take(10);
        assertEquals("p0", t.item());
        assertEquals(900_000L, q.bufferedUs());
        int serial = q.flush();
        assertEquals(1, serial);
        assertEquals(9, disposed.size());
        assertEquals(0, q.bufferedUs());
        q.putEndOfStream();
        assertTrue(q.hasEnough(Long.MAX_VALUE), "EOS counts as enough");
        assertTrue(q.take(10).endOfStream());
        assertNull(q.take(10), "timeout returns null");
    }

    @Test
    void packetQueueUsesPtsSpanWhenDurationsMissing() {
        PacketQueue<String> q = new PacketQueue<>(s -> { });
        q.put("a", 0, 0, 1);
        q.put("b", 2_000_000, 0, 1);
        assertEquals(2_000_000, q.bufferedUs());
    }

    @Test
    void gateKeepsReadingWhileOneQueueStarves() {
        PacketQueue<String> video = new PacketQueue<>(s -> { });
        PacketQueue<String> audio = new PacketQueue<>(s -> { });
        PacketQueue.Gate gate = new PacketQueue.Gate(3_000_000, 1_000_000);
        for (int i = 0; i < 100; i++) {
            video.put("v", i * 40_000L, 40_000, 100);
        }
        assertFalse(gate.full(video, audio), "audio is empty: must keep reading although video is full");
        for (int i = 0; i < 200; i++) {
            audio.put("a", i * 20_000L, 20_000, 100);
        }
        assertTrue(gate.full(video, audio));
        PacketQueue<String> big = new PacketQueue<>(s -> { });
        big.put("x", 0, 1, 2_000_000);
        assertTrue(gate.full(big, new PacketQueue<String>(s -> { })), "byte cap stops reading");
        assertTrue(gate.full(video, null), "absent stream is ignored");
    }

    @Test
    void chunkTimelineMapsOffsetsAcrossDiscontinuities() {
        ChunkTimeline t = new ChunkTimeline(48_000);
        assertEquals(Long.MIN_VALUE, t.positionAt(0));
        t.add(1_000_000, 4800);   // 1.0 .. 1.1 s
        t.add(5_000_000, 4800);   // after a seek: 5.0 .. 5.1 s
        assertEquals(1_000_000, t.positionAt(0));
        assertEquals(1_050_000, t.positionAt(2400));
        assertEquals(5_000_000, t.positionAt(4800));
        assertEquals(5_100_000, t.positionAt(100_000), "past the end clamps to the end");
        assertEquals(4800, t.removeHead());
        assertEquals(5_025_000, t.positionAt(1200));
        t.removeHead();
        assertEquals(5_100_000, t.positionAt(0), "empty after play-out reports the end");
        t.clear();
        assertEquals(Long.MIN_VALUE, t.positionAt(0));
    }

    @Test
    void chunkTimelineUsesMediaDurationAtOtherSpeeds() {
        ChunkTimeline t = new ChunkTimeline(48_000);
        t.add(0, 4800, 200_000);        // 100 ms of output at 2x covers 200 ms of media
        t.add(200_000, 4800, 102_000);  // 100 ms at 1.02 compensation
        assertEquals(100_000, t.positionAt(2400));
        assertEquals(200_000 + 51_000, t.positionAt(4800 + 2400));
        assertEquals(302_000, t.positionAt(1_000_000));
        assertEquals(200_000, t.totalUs(), "output time");
        t.removeHead();
        t.removeHead();
        assertEquals(302_000, t.positionAt(0));
    }

    @Test
    void silentOutputPrebuffersPlaysInRealTimeAndUnderruns() throws Exception {
        AtomicLong now = new AtomicLong();
        SilentAudioOutput out = new SilentAudioOutput(48_000, 2_000_000, now::get, 0);
        ByteBuffer pcm = ByteBuffer.allocate(4800 * 4);
        assertEquals(AudioOutput.Position.NONE, out.position());
        out.write(pcm, 4800, 0, 100_000, 0);       // 100 ms < prebuffer 150 ms
        now.addAndGet(50_000_000);
        AudioOutput.Position p = out.position();
        assertEquals(0, p.mediaUs());
        assertFalse(p.advancing(), "not started before the prebuffer is full");
        out.write(pcm, 4800, 100_000, 100_000, 0); // 200 ms queued → starts now
        now.addAndGet(120_000_000);
        p = out.position();
        assertTrue(p.advancing());
        assertEquals(120_000, p.mediaUs(), 1000);
        out.setPaused(true);
        now.addAndGet(500_000_000);
        assertEquals(120_000, out.position().mediaUs(), 1000, "paused output holds");
        out.setPaused(false);
        now.addAndGet(500_000_000);     // way past the 200 ms queued → underrun at the end
        p = out.position();
        assertFalse(p.advancing());
        assertEquals(200_000, p.mediaUs());
        out.endOfStream(0);
        assertTrue(out.drained());
        out.flush(1);
        assertEquals(AudioOutput.Position.NONE, out.position());
        // After the flush only generation 1 is accepted.
        out.write(pcm, 4800, 9_000_000, 100_000, 0);
        assertEquals(AudioOutput.Position.NONE, out.position(), "stale write dropped");
        out.write(pcm, 4800, 5_000_000, 100_000, 1);
        assertEquals(5_000_000, out.position().mediaUs());
        out.endOfStream(0);
        assertFalse(out.drained(), "end of a stale generation is ignored");
    }

    @Test
    void silentOutputBlockedWriteReturnsOnFlush() throws Exception {
        AtomicLong now = new AtomicLong();
        SilentAudioOutput out = new SilentAudioOutput(48_000, 100_000, now::get, 0);
        ByteBuffer pcm = ByteBuffer.allocate(4800 * 4);
        out.write(pcm, 4800, 0, 100_000, 0); // fills the 100 ms capacity; the clock never moves
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                out.write(pcm, 4800, 100_000, 100_000, 0);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        });
        Thread.sleep(50);
        assertTrue(t.isAlive(), "full output blocks the writer");
        out.flush(1);
        t.join(2000);
        assertFalse(t.isAlive(), "flush releases the writer");
        assertEquals(AudioOutput.Position.NONE, out.position(), "and its stale data is dropped");
    }

    @Test
    void smoothedClockRemovesStepsWithoutDrifting() {
        // Source: true position advances continuously but is reported in 21.3 ms steps with ±2 ms jitter.
        SmoothedClock clock = new SmoothedClock(60_000, 0.08);
        Random rnd = new Random(1);
        long maxErr = 0;
        long prev = Long.MIN_VALUE;
        for (int frame = 0; frame < 60 * 30; frame++) {
            long nanos = frame * 16_666_667L;
            long trueUs = nanos / 1000;
            long stepped = (trueUs / 21_333) * 21_333 + rnd.nextInt(4000) - 2000;
            long c = clock.update(Math.max(0, stepped), true, nanos);
            assertTrue(prev == Long.MIN_VALUE || c >= prev, "monotonic");
            prev = c;
            if (frame > 120) {
                // the stepped source lags the true time by ~10.7 ms on average; the clock should sit near
                // that average and never wander off
                maxErr = Math.max(maxErr, Math.abs(c - (trueUs - 10_666)));
            }
        }
        assertTrue(maxErr < 15_000, "error " + maxErr + " µs");
    }

    @Test
    void smoothedClockSnapsOnLargeJumpsAndFreezesWhenStopped() {
        SmoothedClock clock = new SmoothedClock(60_000, 0.08);
        assertEquals(1_000_000, clock.update(1_000_000, true, 0));
        assertEquals(5_000_000, clock.update(5_000_000, true, 10_000_000L), "seek snaps");
        assertEquals(5_000_000, clock.update(5_000_000, false, 500_000_000L), "frozen reports measurement");
        assertEquals(SmoothedClock.NONE, clock.update(SmoothedClock.NONE, false, 0));
    }

    @Test
    void syncStatsSummarise() {
        AvSyncStats s = new AvSyncStats();
        for (int i = 1; i <= 100; i++) {
            s.record(i % 2 == 0 ? i * 100 : -i * 100);
        }
        AvSyncStats.Window w = s.drain(3);
        assertEquals(100, w.frames());
        assertEquals(10_000, w.maxAbsUs());
        assertEquals(9_500, w.p95AbsUs());
        assertEquals(50, w.meanUs());
        assertEquals(3, w.dropped());
        AvSyncStats.Window empty = s.drain(5);
        assertEquals(0, empty.frames());
        assertEquals(2, empty.dropped());
        AvSyncStats.Total total = new AvSyncStats.Total();
        total.add(w);
        total.add(empty);
        assertEquals(100, total.frames());
        assertTrue(total.format().contains("drop=5"));
    }

    @Test
    void timeBaseConversion() {
        assertEquals(1_000_000, TimeBase.toMicros(90_000, 1, 90_000));
        assertEquals(33_367, TimeBase.toMicros(1001, 1, 30_000));
        assertEquals(-23_220, TimeBase.toMicros(-1024, 1, 44_100));
        assertEquals(36_000_000_000L, TimeBase.toMicros(3_240_000_000L, 1, 90_000));
        assertEquals(0, TimeBase.toMicros(5, 1, 0));
        // overflow path
        assertEquals(9.2e12, (double) TimeBase.toMicros(9_200_000_000_000_000L, 1, 1_000_000_000), 1e3);
    }

    @Test
    void timeBaseInverse() {
        assertEquals(90_000, TimeBase.fromMicros(1_000_000, 1, 90_000));
        assertEquals(1001, TimeBase.fromMicros(33_367, 1, 30_000));
        assertEquals(-1024, TimeBase.fromMicros(-23_220, 1, 44_100));
        assertEquals(0, TimeBase.fromMicros(5, 0, 1));
        // live PDT timeline: 2 h of µs in a 90 kHz base, and round trips
        assertEquals(648_000_000L, TimeBase.fromMicros(7_200_000_000L, 1, 90_000));
        for (long ts : new long[] {0, 1, 12_345_678, 648_000_123L, -77}) {
            assertEquals(ts, TimeBase.fromMicros(TimeBase.toMicros(ts, 1, 90_000), 1, 90_000));
        }
        // overflow path
        assertEquals(1e16, (double) TimeBase.fromMicros(10_000_000_000_000L, 1, 1_000_000_000), 1e3);
    }

    /** Odd widths and widths that are not a multiple of the vector size, a portrait and a 1×1 picture. */
    static final int[][] ODD_SIZES = {{426, 240}, {854, 480}, {1080, 1920}, {1366, 768}, {1, 1}};

    @Test
    void frameBuffersFollowFfmpegAlignmentRules() throws Exception {
        FrameQueue q = new FrameQueue(2);
        for (int[] size : ODD_SIZES) {
            int w = size[0];
            int h = size[1];
            FrameLayout l = FrameLayout.rgba(w, h);
            String what = w + "x" + h;
            assertEquals(0, l.stride() % 64, what + ": stride aligned to 64");
            assertTrue(l.stride() >= w * 4 && l.stride() < w * 4 + 64, what + ": smallest aligned stride");
            assertEquals(l.stride() * h, l.imageBytes(), what + ": av_image_get_buffer_size(align 64)");
            assertEquals(l.imageBytes() + 64, l.bufferBytes(), what + ": AV_INPUT_BUFFER_PADDING_SIZE after the rows");
            VideoFrame f = q.acquire(w, h);
            assertEquals(l, f.layout());
            ByteBuffer px = f.pixels();
            assertEquals(0, px.position());
            assertEquals(l.imageBytes(), px.limit(), what + ": the renderer gets the rows with their stride");
            assertEquals(l.bufferBytes(), px.capacity(), what + ": padding is part of the buffer");
            assertEquals(0, java.lang.foreign.MemorySegment.ofBuffer(px).address() % 64, what + ": buffer start aligned");
            q.recycle(f);
        }
        assertEquals(1728, FrameLayout.rgba(426, 240).stride(), "426·4 = 1704 rounds up to 1728");
        assertEquals(64, FrameLayout.rgba(1, 1).stride(), "a 1-pixel row still takes 64 bytes");
        assertEquals(5504, FrameLayout.rgba(1366, 768).stride(), "1366·4 = 5464 rounds up to 5504");
    }

    @Test
    void audioOnlyKeepLimits() {
        long mb32 = MediaPlayer.Options.DEFAULT_RESUME_KEEP_BYTES;
        long s10 = MediaPlayer.Options.DEFAULT_RESUME_KEEP_US;
        assertEquals(32L << 20, mb32);
        assertEquals(10_000_000L, s10);
        assertFalse(MediaPlayer.keepLimitExceeded(mb32, 0, s10, mb32, s10), "exactly at both limits is kept");
        assertTrue(MediaPlayer.keepLimitExceeded(mb32 + 1, 0, 1_000_000, mb32, s10), "over the size");
        assertTrue(MediaPlayer.keepLimitExceeded(1 << 20, 5_000_000, 15_000_001, mb32, s10), "over the duration");
        assertFalse(MediaPlayer.keepLimitExceeded(1 << 20, Long.MIN_VALUE, 99_000_000, mb32, s10),
                "unknown start pts: only the size counts");
        assertTrue(MediaPlayer.keepLimitExceeded(1, 0, 0, 0, s10), "0 MB keeps nothing");
        MediaPlayer.Options o = MediaPlayer.Options.defaults(0, false, 1.0).withResumeKeep(-1, 3_000_000);
        assertEquals(0, o.resumeKeepBytes());
        assertEquals(3_000_000, o.resumeKeepUs());
    }
}
