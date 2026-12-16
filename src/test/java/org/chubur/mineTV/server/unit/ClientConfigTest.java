package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.chubur.mineTV.config.ClientConfig;
import org.chubur.mineTV.config.PersonalSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientConfigTest {

    @Test
    void defaultsAndRoundTrip() {
        ClientConfig d = new ClientConfig();
        assertEquals("auto", d.preferredQuality);
        assertEquals(8_000, d.liveLatencyTarget);
        assertEquals(1080, d.maxDecodeResolution);
        assertFalse(d.hardwareDecoding, "GPU decoding is opt-in until the d3d11va memory spikes are understood");
        assertEquals(32, d.videoResumeKeepMb);
        assertEquals(10, d.videoResumeKeepSeconds);
        ClientConfig r = ClientConfig.parse(d.toJson());
        assertEquals(d.toJson(), r.toJson());
    }

    @Test
    void brokenOrOutOfRangeValuesAreClamped() {
        ClientConfig c = ClientConfig.parse("""
                {"preferredQuality":"best","preferredAudioLanguage":"RU","preferredSubtitleLanguage":42,
                 "maxDecodeResolution":1000,"maxRenderDistance":5000,"maxActiveScreens":0,
                 "liveLatencyTarget":100,"volume":250,"hardwareDecoding":"yes","ffmpegLibraryPath":"  /opt/ff  ",
                 "videoResumeKeepMb":-5,"videoResumeKeepSeconds":1000}""");
        assertEquals("auto", c.preferredQuality);
        assertEquals("ru", c.preferredAudioLanguage);
        assertEquals("off", c.preferredSubtitleLanguage);
        assertEquals(1080, c.maxDecodeResolution, "nearest offered cap");
        assertEquals(ClientConfig.MAX_RENDER_DISTANCE, c.maxRenderDistance);
        assertEquals(1, c.maxActiveScreens);
        assertEquals(ClientConfig.MIN_LIVE_LATENCY_MS, c.liveLatencyTarget);
        assertEquals(100, c.volume);
        assertFalse(c.hardwareDecoding, "mistyped value keeps the default (off)");
        assertEquals(0, c.videoResumeKeepMb);
        assertEquals(ClientConfig.MAX_VIDEO_RESUME_KEEP_SECONDS, c.videoResumeKeepSeconds);
        assertEquals("/opt/ff", c.ffmpegLibraryPath);
        assertEquals("auto", ClientConfig.parse("not json").preferredQuality);
    }

    @Test
    void qualityAndLanguageFormats() {
        assertTrue(ClientConfig.validQuality("1080p60"));
        assertTrue(ClientConfig.validQuality("Auto"));
        assertFalse(ClientConfig.validQuality("hd"));
        assertTrue(ClientConfig.validLanguage("pt-br", "off"));
        assertFalse(ClientConfig.validLanguage("русский", "off"));
    }

    @Test
    void personalSettingsPerServerAndScreen(@TempDir Path dir) throws Exception {
        UUID screen = UUID.randomUUID();
        PersonalSettings s = new PersonalSettings();
        String a = PersonalSettings.key("Play.Example.org:25565", screen);
        String b = PersonalSettings.key("local:New World", screen);
        PersonalSettings.Entry e = s.get(a);
        e.volume = 250;
        e.quality = "720P";
        e.audioTrack = "ru";
        e.subtitles = "not a language!";
        s.put(a, e);
        assertEquals(200, s.get(a).volume);
        assertEquals("720p", s.get(a).quality);
        assertNull(s.get(a).subtitles);
        assertEquals(100, s.get(b).volume, "other server: defaults");
        Path f = dir.resolve("minetv/screens.json");
        s.save(f);
        PersonalSettings r = PersonalSettings.load(f);
        assertEquals("ru", r.get(a).audioTrack);
        assertEquals(1, r.size());
        PersonalSettings.Entry reset = r.get(a);
        reset.volume = 100;
        reset.quality = null;
        reset.audioTrack = null;
        r.put(a, reset);
        assertEquals(0, r.size(), "all-default entries are not stored");
        assertTrue(Files.exists(f));
    }
}
