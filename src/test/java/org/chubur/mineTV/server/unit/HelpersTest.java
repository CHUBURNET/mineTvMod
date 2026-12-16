package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.chubur.mineTV.server.command.CommandFlags;
import org.chubur.mineTV.server.command.SettingValues;
import org.chubur.mineTV.server.command.TimeParser;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.protocol.data.BlockPos;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.FacingResolver;
import org.chubur.mineTV.server.screen.RayCaster;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.screen.ScreenRegistry;
import org.chubur.mineTV.server.selection.SelectionValidator;
import org.chubur.mineTV.server.source.SourceDetector;
import org.chubur.mineTV.server.source.UrlValidator;
import org.junit.jupiter.api.Test;

class HelpersTest {

    @Test
    void qualityValuesFollowProtocol() {
        // PROTOCOL.md §10.2: "auto", "<height>p" or "<height>p<fps>"
        assertEquals("720p60", SettingValues.quality("720p60"));
        assertEquals("720p60", SettingValues.quality("720P60"), "normalized to lowercase");
        assertEquals("1080p", SettingValues.quality("1080p"));
        assertEquals("2160p120", SettingValues.quality("2160p120"));
        assertEquals("auto", SettingValues.quality("AUTO"));
        assertNull(SettingValues.quality("720p6"));
        assertNull(SettingValues.quality("720p6000"));
        assertNull(SettingValues.quality("720"));
        assertNull(SettingValues.quality("p60"));
        assertNull(SettingValues.quality("720p60fps"));
        assertNull(SettingValues.quality("720p 60"));
    }

    @Test
    void timeParser() {
        assertEquals(new TimeParser.Time(90_000, false), TimeParser.parse("90"));
        assertEquals(new TimeParser.Time(90_000, false), TimeParser.parse("1:30"));
        assertEquals(new TimeParser.Time(3_723_000, false), TimeParser.parse("1:02:03"));
        assertEquals(new TimeParser.Time(10_000, true), TimeParser.parse("+10"));
        assertEquals(new TimeParser.Time(-10_000, true), TimeParser.parse("-10"));
        assertEquals(new TimeParser.Time(60_000, true), TimeParser.parse("+1:00"));
        assertNull(TimeParser.parse("1:60"));
        assertNull(TimeParser.parse("abc"));
        assertNull(TimeParser.parse("1::2"));
        assertNull(TimeParser.parse("1:2:3:4"));
        assertNull(TimeParser.parse(""));
        assertEquals("1:02:03", TimeParser.format(3_723_000));
        assertEquals("1:30", TimeParser.format(90_000));
    }

    @Test
    void commandFlags() {
        assertEquals(new CommandFlags.Parsed("https://a.com/x?y=1", null), CommandFlags.parse("https://a.com/x?y=1"));
        assertEquals(new CommandFlags.Parsed("https://a.com/x", "tv"), CommandFlags.parse("https://a.com/x --screen tv"));
        assertEquals(new CommandFlags.Parsed("1:30", "My TV"), CommandFlags.parse("1:30 --screen \"My TV\""));
        assertEquals(new CommandFlags.Parsed("", "tv"), CommandFlags.parse("--screen tv"));
    }

    @Test
    void sourceDetection() {
        assertEquals(SourceType.YOUTUBE, SourceDetector.detect("https://www.youtube.com/watch?v=abc"));
        assertEquals(SourceType.YOUTUBE, SourceDetector.detect("https://youtu.be/abc"));
        assertEquals(SourceType.YOUTUBE, SourceDetector.detect("https://youtube.com/live/abc"));
        assertEquals(SourceType.YOUTUBE, SourceDetector.detect("https://youtube.com/shorts/abc"));
        assertEquals(SourceType.YOUTUBE, SourceDetector.detect("https://www.youtube.com/playlist?list=PL1"));
        assertEquals(SourceType.YOUTUBE, SourceDetector.detect("https://music.youtube.com/watch?v=abc"));
        assertEquals(SourceType.YOUTUBE, SourceDetector.detect("https://m.youtube.com/watch?v=abc"));
        assertEquals(SourceType.TWITCH_LIVE, SourceDetector.detect("https://www.twitch.tv/somechannel"));
        assertEquals(SourceType.TWITCH_VOD, SourceDetector.detect("https://twitch.tv/videos/123456"));
        assertEquals(SourceType.TWITCH_CLIP, SourceDetector.detect("https://clips.twitch.tv/FunnyClip-abc"));
        assertEquals(SourceType.TWITCH_CLIP, SourceDetector.detect("https://www.twitch.tv/chan/clip/FunnyClip"));
        assertEquals(SourceType.HLS, SourceDetector.detect("https://cdn.example.com/live/index.m3u8?token=1"));
        assertEquals(SourceType.DIRECT, SourceDetector.detect("https://example.com/movie.mp4"));
        assertEquals(SourceType.DIRECT, SourceDetector.detect("https://youtube.com/about"));
        assertTrue(UrlValidator.isValid("http://example.com"));
        assertFalse(UrlValidator.isValid("ftp://example.com/a"));
        assertFalse(UrlValidator.isValid("javascript:alert(1)"));
        assertFalse(UrlValidator.isValid("https://" + "a".repeat(2050)));
        assertFalse(UrlValidator.isValid("https:///path"));
    }

    @Test
    void facing() {
        Cuboid wallZ = Cuboid.of(0, 64, 10, 3, 66, 10);
        assertEquals(Facing.SOUTH, FacingResolver.resolve(wallZ, 1, 65, 20));
        assertEquals(Facing.NORTH, FacingResolver.resolve(wallZ, 1, 65, 0));
        Cuboid wallX = Cuboid.of(5, 64, 0, 5, 66, 4);
        assertEquals(Facing.EAST, FacingResolver.resolve(wallX, 9, 65, 2));
        assertEquals(Facing.WEST, FacingResolver.resolve(wallX, 1, 65, 2));
        Cuboid floor = Cuboid.of(0, 63, 0, 9, 63, 9);
        assertEquals(Facing.UP, FacingResolver.resolve(floor, 4, 65.6, 4));
        assertEquals(Facing.DOWN, FacingResolver.resolve(floor, 4, 61, 4));
        Cuboid single = Cuboid.of(0, 64, 0, 0, 64, 0);
        assertEquals(Facing.EAST, FacingResolver.resolve(single, 5, 64.5, 0.5));
        assertEquals(Facing.NORTH, FacingResolver.resolve(single, 0.5, 64.5, -5));
        assertEquals(new int[] {4, 3}[0], FacingResolver.pictureSize(wallZ, Facing.SOUTH)[0]);
        assertEquals(3, FacingResolver.pictureSize(wallZ, Facing.SOUTH)[1]);
        assertEquals(Facing.UP, Facing.DOWN.opposite());
    }

    @Test
    void rayCast() {
        Cuboid wall = Cuboid.of(0, 64, 10, 3, 66, 10);
        assertEquals(10.0, RayCaster.intersect(wall, 2, 65, 0, 0, 0, 1, 64), 1e-9);
        assertEquals(-1, RayCaster.intersect(wall, 10, 65, 0, 0, 0, 1, 64));
        assertEquals(-1, RayCaster.intersect(wall, 2, 65, 0, 0, 0, -1, 64));
        assertEquals(-1, RayCaster.intersect(wall, 2, 65, 0, 0, 0, 1, 5));
        ScreenRegistry reg = new ScreenRegistry();
        Screen near = new Screen(java.util.UUID.randomUUID(), "near", java.util.UUID.randomUUID(), "o",
                "minecraft:overworld", wall, Facing.NORTH, 24);
        Screen far = new Screen(java.util.UUID.randomUUID(), "far", java.util.UUID.randomUUID(), "o",
                "minecraft:overworld", Cuboid.of(0, 64, 20, 3, 66, 20), Facing.NORTH, 24);
        reg.add(far);
        reg.add(near);
        assertEquals(near, reg.rayCast("minecraft:overworld", 2, 65, 0, 0, 0, 1, 64));
        assertNull(reg.rayCast("minecraft:the_nether", 2, 65, 0, 0, 0, 1, 64));
        assertEquals(near, reg.at("minecraft:overworld", 3, 66, 10));
        assertNull(reg.at("minecraft:overworld", 4, 66, 10));
        assertEquals(near, reg.resolve("NEAR"));
        assertEquals(far, reg.resolve(far.id().toString()));
        reg.remove(near.id());
        assertNull(reg.at("minecraft:overworld", 3, 66, 10));
    }

    @Test
    void selectionValidation() {
        ServerConfig c = ServerConfig.testDefaults();
        ScreenRegistry reg = new ScreenRegistry();
        String w = "minecraft:overworld";
        assertEquals(ReasonKeys.SEL_INCOMPLETE, SelectionValidator.check(w, new BlockPos(0, 0, 0), null, null, c, reg));
        assertEquals(ReasonKeys.SEL_DIFFERENT_WORLDS, SelectionValidator.check(w, new BlockPos(0, 0, 0),
                "minecraft:the_end", new BlockPos(1, 1, 0), c, reg));
        assertEquals(ReasonKeys.SEL_NOT_FLAT, SelectionValidator.check(w, new BlockPos(0, 0, 0), w,
                new BlockPos(1, 1, 1), c, reg));
        assertEquals(ReasonKeys.SEL_TOO_LARGE, SelectionValidator.check(w, new BlockPos(0, 0, 0), w,
                new BlockPos(50, 10, 0), c, reg));
        assertEquals("", SelectionValidator.check(w, new BlockPos(0, 0, 0), w, new BlockPos(49, 49, 0), c, reg));
        assertEquals("", SelectionValidator.check(w, new BlockPos(0, 0, 0), w, new BlockPos(0, 0, 0), c, reg));
        assertEquals("", SelectionValidator.check(w, new BlockPos(0, 5, 0), w, new BlockPos(49, 5, 49), c, reg));
        reg.add(new Screen(java.util.UUID.randomUUID(), "s", java.util.UUID.randomUUID(), "o", w,
                Cuboid.of(10, 0, 0, 12, 2, 0), Facing.SOUTH, 24));
        assertEquals(ReasonKeys.SEL_OVERLAP, SelectionValidator.check(w, new BlockPos(0, 1, 0), w,
                new BlockPos(20, 1, 0), c, reg));
    }

    @Test
    void cuboidDistance() {
        Cuboid b = Cuboid.of(0, 0, 0, 0, 0, 0);
        assertEquals(0, b.distanceSquared(0.5, 0.5, 0.5));
        assertEquals(4, b.distanceSquared(3, 0.5, 0.5), 1e-9);
        assertEquals(Cuboid.of(0, 0, 0, 5, 5, 5), Cuboid.of(5, 5, 5, 0, 0, 0));
    }
}
