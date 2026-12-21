package org.chubur.mineTV.server.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.chubur.mineTV.media.resolve.ResolveException;
import org.chubur.mineTV.server.config.LanguageMatch;
import org.chubur.mineTV.server.playback.PlaybackEngine;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.source.SourceDetector;
import org.chubur.mineTV.server.source.YouTubeLinks;
import org.chubur.mineTV.server.source.YouTubeLinks.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Playlist links in {@code /mtv url} and {@code /mtv queue add} (as in the plugin), and the skip notice texts. */
class YouTubeLinksTest {

    /** The cases of {@code youtube-links.tsv}, shared byte for byte with the plugin. */
    static List<Arguments> cases() throws Exception {
        List<Arguments> out = new ArrayList<>();
        try (InputStream in = YouTubeLinksTest.class.getClassLoader().getResourceAsStream("youtube-links.tsv")) {
            assertNotNull(in, "youtube-links.tsv");
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] cols = line.split("\t", -1);
                Kind kind = Kind.valueOf(cols[0]);
                out.add(Arguments.of(kind, cols[1], kind == Kind.OTHER ? cols[2] : null));
            }
        }
        return out;
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("cases")
    void sharedCases(Kind expected, String url, String cleaned) {
        assertEquals(expected, YouTubeLinks.classify(url), url);
        if (expected == Kind.OTHER) {
            assertEquals(cleaned, YouTubeLinks.withoutPlaylist(url), url);
        }
    }

    @Test
    void everyKindIsCovered() throws Exception {
        Set<Kind> seen = EnumSet.noneOf(Kind.class);
        for (Arguments a : cases()) {
            seen.add((Kind) a.get()[0]);
        }
        assertEquals(EnumSet.allOf(Kind.class), seen);
    }

    /** The menu imports every playlist form from its {@code /playlist?list=} page. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("cases")
    void everySharedPlaylistHasAnImportPage(Kind expected, String url, String cleaned) {
        String page = YouTubeLinks.playlistPage(url);
        if (expected == Kind.PLAYLIST) {
            assertNotNull(page, url);
            assertTrue(page.startsWith("https://www.youtube.com/playlist?list="), page);
            assertEquals(Kind.PLAYLIST, YouTubeLinks.classify(page));
        } else {
            assertEquals(null, page, url);
        }
    }

    @Test
    void playlistPagesKeepTheListId() {
        assertEquals("https://www.youtube.com/playlist?list=PL123",
                YouTubeLinks.playlistPage("https://music.youtube.com/browse/VLPL123"));
        assertEquals("https://www.youtube.com/playlist?list=PL123",
                YouTubeLinks.playlistPage("https://www.youtube-nocookie.com/embed/videoseries?list=PL123"));
        assertEquals("https://www.youtube.com/playlist?list=PL123",
                YouTubeLinks.playlistPage("https://youtu.be/?list=PL123"));
    }

    @Test
    void cleanedVideoIsStillAYouTubeVideo() {
        assertEquals(SourceType.YOUTUBE,
                SourceDetector.detect(YouTubeLinks.withoutPlaylist("https://www.youtube.com/watch?v=X1&list=PL1")));
    }

    private static JsonObject lang(String language) throws Exception {
        try (InputStream in = YouTubeLinksTest.class.getResourceAsStream("/minetv-server/lang/" + language + ".json")) {
            assertNotNull(in, language);
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    @Test
    void refusalMessageExistsInEveryLanguage() throws Exception {
        for (String language : LanguageMatch.BUNDLED) {
            JsonObject cmd = lang(language).getAsJsonObject("cmd");
            assertTrue(cmd.has("playlist-via-mod"), language);
            assertTrue(cmd.get("playlist-via-mod").getAsString().contains("+"), language); // Shift+right click
            assertTrue(cmd.has("multiple-videos"), language);
        }
        assertTrue(lang("ru_RU").getAsJsonObject("cmd").get("playlist-via-mod").getAsString()
                .endsWith("Плейлисты импортируются через меню мода (Shift+ПКМ по экрану)."));
    }

    /** The skip notice translates every reason a mod can report ({@code [minetv.error.*] detail}). */
    @Test
    void everyReportedErrorHasASkipReasonInEveryLanguage() throws Exception {
        List<String> keys = new ArrayList<>();
        for (Field f : ResolveException.class.getFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
                String v = (String) f.get(null);
                if (v.startsWith("minetv.error.")) {
                    keys.add(v.substring("minetv.error.".length()));
                }
            }
        }
        assertTrue(keys.size() >= 11, keys.toString());
        for (String language : LanguageMatch.BUNDLED) {
            JsonObject playback = lang(language).getAsJsonObject("playback");
            assertNotNull(playback, language);
            assertTrue(playback.get("skipped").getAsString().contains("<reason>"), language);
            assertTrue(playback.get("stopped").getAsString().contains("<title>"), language);
            JsonObject reasons = playback.getAsJsonObject("reasons");
            for (String key : keys) {
                assertTrue(reasons.has(key), language + ": playback.reasons." + key);
            }
            assertTrue(reasons.has("unknown"), language);
        }
    }

    @Test
    void reportedKeyIsReadFromTheFrontOfTheMessage() {
        assertEquals("minetv.error.not_live", PlaybackEngine.reportedKey("[minetv.error.not_live] twitch: offline"));
        assertEquals("minetv.error.region_blocked", PlaybackEngine.reportedKey("[minetv.error.region_blocked]"));
        assertEquals(null, PlaybackEngine.reportedKey("HTTP 403 [minetv.error.private]"));
        assertEquals(null, PlaybackEngine.reportedKey("[other.key] x"));
        assertEquals(null, PlaybackEngine.reportedKey(null));
    }
}
