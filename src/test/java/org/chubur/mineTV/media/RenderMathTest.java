package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.chubur.mineTV.media.ffmpeg.FfmpegLibrary;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.render.AudioFalloff;
import org.chubur.mineTV.render.FitLayout;
import org.chubur.mineTV.render.ScreenGeometry;
import org.chubur.mineTV.render.SmoothedPoint;
import org.junit.jupiter.api.Test;

/** Screen geometry, fit modes, audio falloff and native-loading helpers. */
class RenderMathTest {

    private static void assertPoint(double[] expected, double[] actual) {
        assertArrayEquals(expected, actual, 1e-9);
    }

    @Test
    void northFacingWallIsSeenFromTheNorth() {
        // Wall x 0..7, y 64..68, z 10; picture on the north face (z = 10), viewer looks south.
        ScreenGeometry g = ScreenGeometry.of(0, 64, 10, 7, 68, 10, Facing.NORTH);
        assertEquals(8, g.width());
        assertEquals(5, g.height());
        // Facing south, the viewer's left is east: the picture's bottom-left corner is at x = 8.
        assertPoint(new double[] {8, 64, 10}, g.point(0, 0, 0));
        assertPoint(new double[] {0, 69, 10}, g.point(1, 1, 0));
        assertPoint(new double[] {8, 64, 9.998}, g.point(0, 0, 0.002));
        assertTrue(g.inFront(4, 66, 5));
        assertFalse(g.inFront(4, 66, 12));
    }

    @Test
    void everyFacingHasARightHandedFrontView() {
        for (Facing f : Facing.values()) {
            ScreenGeometry g = ofFlat(f);
            // right × up must equal the normal: the quad is counter-clockwise seen from the front
            assertEquals(f.dx(), g.ry() * g.uz() - g.rz() * g.uy(), f.name());
            assertEquals(f.dy(), g.rz() * g.ux() - g.rx() * g.uz(), f.name());
            assertEquals(f.dz(), g.rx() * g.uy() - g.ry() * g.ux(), f.name());
        }
        ScreenGeometry up = ScreenGeometry.of(0, 70, 0, 3, 70, 1, Facing.UP);
        assertPoint(new double[] {0, 71, 2}, up.point(0, 0, 0)); // floor: top of the picture points north
        assertPoint(new double[] {4, 71, 0}, up.point(1, 1, 0));
    }

    @Test
    void rotationTurnsTheFrameClockwiseAndSwapsTheSize() {
        for (Facing f : Facing.values()) {
            ScreenGeometry base = ofFlat(f);
            for (int k = 0; k < 4; k++) {
                ScreenGeometry g = rotated(f, k);
                // still right-handed and on the same face plane
                assertEquals(f.dx(), g.ry() * g.uz() - g.rz() * g.uy(), f + " " + k);
                assertEquals(f.dy(), g.rz() * g.ux() - g.rx() * g.uz(), f + " " + k);
                assertEquals(f.dz(), g.rx() * g.uy() - g.ry() * g.ux(), f + " " + k);
                assertPoint(base.point(0.5, 0.5, 0), g.point(0.5, 0.5, 0));
                assertEquals(k % 2 == 0 ? base.width() : base.height(), g.width(), f + " " + k);
                assertEquals(k % 2 == 0 ? base.height() : base.width(), g.height(), f + " " + k);
            }
            // one clockwise turn: the top lies along the former right axis
            ScreenGeometry one = rotated(f, 1);
            assertEquals(base.rx(), one.ux(), f.name());
            assertEquals(base.ry(), one.uy(), f.name());
            assertEquals(base.rz(), one.uz(), f.name());
        }
        // a NORTH-facing wall turned once: the viewer looks south, their right is west, so the top points west
        ScreenGeometry wall = ScreenGeometry.of(0, 64, 10, 7, 68, 10, Facing.NORTH, 1);
        assertEquals(-1, wall.ux());
        assertEquals(5, wall.width(), 1e-9);
        assertEquals(8, wall.height(), 1e-9);
    }

    @Test
    void defaultRotationPointsTheTopAwayFromTheCreator() {
        // yaw: 0 = south (+z), 90 = west (-x), 180 = north (-z), 270 = east (+x)
        int[][] look = {{0, 1}, {-1, 0}, {0, -1}, {1, 0}};
        for (Facing f : new Facing[] {Facing.UP, Facing.DOWN}) {
            for (int i = 0; i < 4; i++) {
                for (float jitter : new float[] {-40f, 0f, 40f}) {
                    float yaw = i * 90f + jitter + (i % 2 == 0 ? 360f : -360f);
                    int rotation = org.chubur.mineTV.server.screen.FacingResolver.defaultRotation(f, yaw);
                    ScreenGeometry g = rotated(f, rotation);
                    assertEquals(look[i][0], g.ux(), f + " yaw " + yaw);
                    assertEquals(look[i][1], g.uz(), f + " yaw " + yaw);
                }
            }
        }
        for (Facing f : new Facing[] {Facing.NORTH, Facing.SOUTH, Facing.EAST, Facing.WEST}) {
            assertEquals(0, org.chubur.mineTV.server.screen.FacingResolver.defaultRotation(f, 123f), f.name());
        }
    }

    @Test
    void fitUsesTheTurnedAspect() {
        // a 16x9 wall turned once is 9 wide and 16 high: a 16:9 video letterboxes to a band in the middle
        ScreenGeometry g = ScreenGeometry.of(0, 0, 0, 15, 8, 0, Facing.SOUTH, 1);
        FitLayout fit = FitLayout.compute(org.chubur.mineTV.protocol.type.FitMode.LETTERBOX, g.width(), g.height(),
                1920, 1080);
        assertEquals(0, fit.s0(), 1e-9);
        assertEquals(1, fit.s1(), 1e-9);
        double h = (9.0 / 16) / (16.0 / 9);
        assertEquals((1 - h) / 2, fit.t0(), 1e-9);
        // a 9:16 portrait video fills it exactly
        assertEquals(false, FitLayout.compute(org.chubur.mineTV.protocol.type.FitMode.LETTERBOX, g.width(),
                g.height(), 1080, 1920).hasBars());
    }

    private static ScreenGeometry rotated(Facing f, int k) {
        return switch (f) {
            case NORTH, SOUTH -> ScreenGeometry.of(-2, 10, 3, 2, 12, 3, f, k);
            case EAST, WEST -> ScreenGeometry.of(4, 10, -2, 4, 12, 2, f, k);
            case UP, DOWN -> ScreenGeometry.of(-2, 10, -2, 2, 10, 2, f, k);
        };
    }

    private static ScreenGeometry ofFlat(Facing f) {
        return switch (f) {
            case NORTH, SOUTH -> ScreenGeometry.of(-2, 10, 3, 2, 12, 3, f);
            case EAST, WEST -> ScreenGeometry.of(4, 10, -2, 4, 12, 2, f);
            case UP, DOWN -> ScreenGeometry.of(-2, 10, -2, 2, 10, 2, f);
        };
    }

    @Test
    void facePlaneIsOnThePictureSide() {
        assertEquals(3, ofFlat(Facing.NORTH).point(0.5, 0.5, 0)[2], 1e-9);
        assertEquals(4, ofFlat(Facing.SOUTH).point(0.5, 0.5, 0)[2], 1e-9);
        assertEquals(4, ofFlat(Facing.WEST).point(0.5, 0.5, 0)[0], 1e-9);
        assertEquals(5, ofFlat(Facing.EAST).point(0.5, 0.5, 0)[0], 1e-9);
        assertEquals(11, ofFlat(Facing.UP).point(0.5, 0.5, 0)[1], 1e-9);
        assertEquals(10, ofFlat(Facing.DOWN).point(0.5, 0.5, 0)[1], 1e-9);
        for (Facing f : Facing.values()) {
            ScreenGeometry g = ofFlat(f);
            assertEquals(5, g.width(), f.name());
        }
    }

    @Test
    void distanceToTheNearestPointOfTheRectangle() {
        ScreenGeometry g = ScreenGeometry.of(0, 64, 10, 7, 68, 10, Facing.NORTH);
        assertEquals(0, g.distanceSq(4, 66, 10), 1e-9);
        assertEquals(9, g.distanceSq(4, 66, 7), 1e-9);           // straight in front
        assertEquals(9 + 4, g.distanceSq(-2, 66, 7), 1e-9);      // in front, 2 blocks past the edge
        assertEquals(1, g.distanceSq(4, 70, 10), 1e-9);          // above the top edge
    }

    @Test
    void fitModes() {
        // 16:9 video on a 8×5 (1.6) screen: letterbox bars top and bottom
        FitLayout lb = FitLayout.compute(FitMode.LETTERBOX, 8, 5, 1920, 1080);
        double h = 1.6 / (16.0 / 9);
        assertEquals((1 - h) / 2, lb.t0(), 1e-9);
        assertEquals((1 + h) / 2, lb.t1(), 1e-9);
        assertEquals(0, lb.s0(), 1e-9);
        assertTrue(lb.hasBars());
        // 4:3 video on 16:9 screen: pillar bars
        FitLayout pb = FitLayout.compute(FitMode.LETTERBOX, 16, 9, 640, 480);
        assertEquals(0.5 - (4.0 / 3) / (16.0 / 9) / 2, pb.s0(), 1e-9);
        assertEquals(0, pb.t0(), 1e-9);
        // crop: full quad, horizontal UV cut
        FitLayout crop = FitLayout.compute(FitMode.CROP, 8, 5, 1920, 1080);
        assertFalse(crop.hasBars());
        assertEquals((1 - 1.6 / (16.0 / 9)) / 2, crop.u0(), 1e-6);
        assertEquals(0, crop.v0(), 1e-9);
        FitLayout cropTall = FitLayout.compute(FitMode.CROP, 16, 9, 640, 480);
        assertEquals(0, cropTall.u0(), 1e-9);
        assertTrue(cropTall.v0() > 0);
        FitLayout stretch = FitLayout.compute(FitMode.STRETCH, 8, 5, 1920, 1080);
        assertFalse(stretch.hasBars());
        assertEquals(0, stretch.u0());
        assertEquals(1, stretch.v1());
        // exact aspect: no bars
        assertFalse(FitLayout.compute(FitMode.LETTERBOX, 16, 9, 1920, 1080).hasBars());
    }

    @Test
    void audioFalloffCurves() {
        assertEquals(1f, AudioFalloff.normal(0, 40));
        assertEquals(1f, AudioFalloff.normal(32, 40));
        assertEquals(0.5f, AudioFalloff.normal(36, 40), 1e-6);
        assertEquals(0f, AudioFalloff.normal(40, 40));
        assertEquals(0f, AudioFalloff.normal(100, 40));
        assertEquals(1f, AudioFalloff.spatial(8, 40));
        assertTrue(AudioFalloff.spatial(20, 40) < 1f && AudioFalloff.spatial(20, 40) > 0f);
        float prev = 2f;
        for (double d = 0; d <= 40; d += 0.5) {
            float g = AudioFalloff.normal(d, 40);
            assertTrue(g <= prev, "monotonic");
            prev = g;
        }
        assertEquals(0f, AudioFalloff.normal(0, 0));
    }

    @Test
    void decodeSizeCap() throws Exception {
        var m = org.chubur.mineTV.media.player.MediaPlayer.class.getDeclaredMethod("fitWithin", int.class, int.class,
                int.class, int.class);
        m.setAccessible(true);
        assertArrayEquals(new int[] {1280, 720}, (int[]) m.invoke(null, 1280, 720, 1920, 1080));
        assertArrayEquals(new int[] {1920, 1080}, (int[]) m.invoke(null, 3840, 2160, 1920, 1080));
        assertArrayEquals(new int[] {1440, 1080}, (int[]) m.invoke(null, 2880, 2160, 1920, 1080));
        // portrait: the box turns with the video
        assertArrayEquals(new int[] {1080, 1920}, (int[]) m.invoke(null, 1080, 1920, 1920, 1080));
        assertArrayEquals(new int[] {1080, 1920}, (int[]) m.invoke(null, 2160, 3840, 1920, 1080));
    }

    @Test
    void nativeLoadingHelpers() throws Exception {
        var isBundled = FfmpegLibrary.class.getDeclaredMethod("isBundledPlatform", String.class, String.class);
        isBundled.setAccessible(true);
        assertTrue((boolean) isBundled.invoke(null, "Windows 11", "amd64"));
        assertFalse((boolean) isBundled.invoke(null, "Windows 11", "aarch64"));
        assertFalse((boolean) isBundled.invoke(null, "Linux", "amd64"));
        assertFalse((boolean) isBundled.invoke(null, "Mac OS X", "aarch64"));

        var candidates = FfmpegLibrary.class.getDeclaredMethod("systemCandidates", String.class, String.class, int.class);
        candidates.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.List<String> linux = (java.util.List<String>) candidates.invoke(null, "Linux", "avcodec", 62);
        assertEquals("libavcodec.so.62", linux.get(0));
        assertTrue(linux.contains("/usr/lib/x86_64-linux-gnu/libavcodec.so.62"));
        @SuppressWarnings("unchecked")
        java.util.List<String> mac = (java.util.List<String>) candidates.invoke(null, "Mac OS X", "avutil", 60);
        assertEquals("libavutil.60.dylib", mac.get(0));
        assertTrue(mac.contains("/opt/homebrew/lib/libavutil.60.dylib"));

        var check = FfmpegLibrary.class.getDeclaredMethod("checkVersions", int[].class);
        check.setAccessible(true);
        check.invoke(null, (Object) new int[] {60 << 16, 62 << 16 | 28 << 8, 62 << 16, 9 << 16, 6 << 16, 11 << 16});
        var ex = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> check.invoke(null, (Object) new int[] {59 << 16, 61 << 16, 61 << 16, 8 << 16, 5 << 16, 11 << 16}));
        assertTrue(ex.getCause() instanceof FfmpegLibrary.UnavailableException);
        assertTrue(ex.getCause().getMessage().contains("libavutil major 59"));
    }

    @Test
    void spatialSourceSitsAtTheNearestPointAndMovesSmoothly() {
        // 8 x 5 wall in the plane z = 10 (north face at z = 10.0), x 0..8, y 64..69
        ScreenGeometry g = ScreenGeometry.of(0, 64, 10, 7, 68, 10, Facing.NORTH);
        double[] p = g.nearestPoint(3.5, 66, 0);
        assertEquals(3.5, p[0], 1e-9);
        assertEquals(66, p[1], 1e-9);
        double[] corner = g.nearestPoint(-20, 100, 0);
        assertEquals(0, corner[0], 1e-9, "clamped to the left edge");
        assertEquals(69, corner[1], 1e-9, "clamped to the top edge");
        SmoothedPoint sp = new SmoothedPoint();
        double[] a = sp.update(1, 66, 10, 0);
        assertEquals(1, a[0], 1e-9, "first sample taken at once");
        double[] b = sp.update(3, 66, 10, 50_000_000L); // 50 ms later, 2 blocks along the wall
        assertTrue(b[0] > 1.4 && b[0] < 1.8, "follows with a 0.15 s time constant: " + b[0]);
        double[] c = sp.update(3, 66, 10, 1_050_000_000L);
        assertEquals(3, c[0], 0.01, "settled after a second");
        double[] d = sp.update(100, 66, 10, 1_100_000_000L);
        assertEquals(100, d[0], 1e-9, "teleport snaps");
    }
}
