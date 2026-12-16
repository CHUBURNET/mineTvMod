package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.protocol.LocalSettingValues;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.render.ScreenGeometry;
import org.junit.jupiter.api.Test;

/** M4 helpers: LOCAL_* values, fallback titles, look-at ray, atempo staging, swr compensation arguments. */
class SyncHelpersTest {

    @Test
    void localSeekValues() {
        assertEquals(OptionalLong.of(90_000), LocalSettingValues.seekTarget("90000", 5_000, 600_000));
        assertEquals(OptionalLong.of(15_000), LocalSettingValues.seekTarget("+10000", 5_000, 600_000));
        assertEquals(OptionalLong.of(0), LocalSettingValues.seekTarget("-10000", 5_000, 600_000), "clamped at 0");
        assertEquals(OptionalLong.of(600_000), LocalSettingValues.seekTarget("+999999", 5_000, 600_000),
                "clamped at the duration");
        assertEquals(OptionalLong.of(9_000_000), LocalSettingValues.seekTarget("9000000", 0, -1),
                "unknown duration: no upper bound");
        for (String bad : new String[] {"", "+", "-", "1.5", "abc", "1e3", " 10", "--5", "99999999999999999999"}) {
            assertTrue(LocalSettingValues.seekTarget(bad, 0, 1000).isEmpty(), bad);
        }
    }

    @Test
    void localSpeedValues() {
        assertEquals(OptionalDouble.of(0.25), LocalSettingValues.speed("0.25"));
        assertEquals(OptionalDouble.of(2.0), LocalSettingValues.speed("2.0"));
        assertEquals(OptionalDouble.of(1.0), LocalSettingValues.speed("1.0"), "Float.toString(1f)");
        assertEquals(OptionalDouble.of(1.5), LocalSettingValues.speed("1.5"));
        for (String bad : new String[] {"", "0.2", "2.01", "-1", "1,5", "NaN", "Infinity", "1e0", "abc", "."}) {
            assertTrue(LocalSettingValues.speed(bad).isEmpty(), bad);
        }
    }

    @Test
    void titlesFromUrls() {
        assertEquals("bbb_sunflower_1080p.mp4", MediaTitles.fromUrl("http://h:8090/media/bbb_sunflower_1080p.mp4"));
        assertEquals("My clip.mp4", MediaTitles.fromUrl("https://cdn.example/v/My%20clip.mp4?token=abc#t=5"));
        assertEquals("a+b.webm", MediaTitles.fromUrl("https://x/a+b.webm"));
        assertEquals("example.com", MediaTitles.fromUrl("https://example.com/"));
        assertEquals("bad%zz.mp4", MediaTitles.fromUrl("https://x/bad%zz.mp4"), "malformed escape kept");
        assertEquals(MediaTitles.MAX_LENGTH, MediaTitles.fromUrl("https://x/" + "a".repeat(400)).length());
        assertEquals("", MediaTitles.fromUrl(" "));
    }

    @Test
    void lookRayHitsOnlyTheFrontOfThePicture() {
        // Wall at x = 10..13, y = 64..66, z = 20, picture facing north (towards −z).
        ScreenGeometry g = ScreenGeometry.of(10, 64, 20, 13, 66, 20, Facing.NORTH);
        double d = g.rayHit(11.5, 65, 15, 0, 0, 1);
        assertEquals(5.0, d, 1e-9, "looking south from z = 15 hits the face at z = 20");
        assertEquals(-1, g.rayHit(11.5, 65, 15, 0, 0, -1), 0, "looking away");
        assertEquals(-1, g.rayHit(16, 65, 15, 0, 0, 1), 0, "beside the picture");
        assertEquals(-1, g.rayHit(11.5, 65, 25, 0, 0, -1), 0, "from behind");
        double s = Math.sqrt(0.5);
        assertTrue(g.rayHit(9, 65, 18, s, 0, s) > 0, "diagonal ray hits");
    }

    @Test
    void timelineInMicroseconds() {
        PlaybackState pb = new PlaybackState(3, null, 0, PlayState.PLAYING, 1_000, 5_000, 1.5f);
        // 2.0005 s after the anchor at 1.5x: 5 s + 3.00075 s
        assertEquals(8_000_750, pb.positionUsAt(3_000.5));
        PlaybackState paused = new PlaybackState(3, null, 0, PlayState.PAUSED, 1_000, 5_000, 1.5f);
        assertEquals(5_000_000, paused.positionUsAt(9_999));
    }

    @Test
    void atempoStagesAndCompensationArguments() throws Exception {
        Method stages = MediaPlayer.class.getDeclaredMethod("atempoStages", double.class);
        stages.setAccessible(true);
        assertEquals(1, stages.invoke(null, 2.0));
        assertEquals(1, stages.invoke(null, 0.5));
        assertEquals(2, stages.invoke(null, 0.25), "0.5 × 0.5");
        assertEquals(2, stages.invoke(null, 0.3));
        Method comp = MediaPlayer.class.getDeclaredMethod("compensationArgs", double.class, int.class);
        comp.setAccessible(true);
        assertArrayEquals(new int[] {0, 0}, (int[]) comp.invoke(null, 1.0, 48_000), "neutral");
        // +4 % media rate: 4 % fewer output samples over 4 s of output
        assertArrayEquals(new int[] {-7680, 192_000}, (int[]) comp.invoke(null, 1.04, 48_000));
        assertArrayEquals(new int[] {7680, 192_000}, (int[]) comp.invoke(null, 0.96, 48_000));
        assertArrayEquals(new int[] {-18, 176_400}, (int[]) comp.invoke(null, 1.0001, 44_100));
    }

    @Test
    void audioTimestampGapsAreFilledOrReanchored() throws Exception {
        Method gap = MediaPlayer.class.getDeclaredMethod("audioGapUs", long.class, long.class);
        gap.setAccessible(true);
        assertEquals(0L, gap.invoke(null, Long.MIN_VALUE, 5_000_000L), "nothing expected yet");
        assertEquals(0L, gap.invoke(null, 1_000_000L, 1_000_000L), "continuous");
        assertEquals(0L, gap.invoke(null, 1_000_000L, 1_010_000L), "jitter below 20 ms is ignored");
        assertEquals(0L, gap.invoke(null, 1_000_000L, 950_000L), "small overlap is ignored");
        // the 424 ms hole at a concat seam of the long-run test file (634.176 s → 634.600 s)
        assertEquals(424_000L, gap.invoke(null, 634_176_000L, 634_600_000L), "filled with silence");
        assertEquals(2_000_000L, gap.invoke(null, 0L, 2_000_000L), "up to 2 s");
        assertEquals(-1L, gap.invoke(null, 0L, 2_000_001L), "larger forward jump: timestamp reset");
        assertEquals(-1L, gap.invoke(null, 5_000_000L, 1_000_000L), "backward jump: timestamp reset");
    }
}
