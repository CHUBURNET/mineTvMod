package org.chubur.mineTV.media;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.chubur.mineTV.media.resolve.Http;
import org.junit.jupiter.api.Test;

class HttpShortenTest {

    @Test
    void dropsQueriesAndLongPathTokens() {
        assertEquals("https://rr1.googlevideo.com/videoplayback?…",
                Http.shorten("https://rr1.googlevideo.com/videoplayback?expire=1&sig=abc"));
        String token = "CvoFcXkWLJEwU1iKbW-A6bX7erBrkZJ4817nTVFIX9YmlXrGLmvemLAVT3pmtEszpA3h5jVyb0cU5cbx";
        assertEquals("https://aps32.playlist.ttvnw.net/v1/playlist/CvoFcXkWLJEw…",
                Http.shorten("https://aps32.playlist.ttvnw.net/v1/playlist/" + token + ".m3u8"));
        assertEquals("http://127.0.0.1:5000/bbb.mp4", Http.shorten("http://127.0.0.1:5000/bbb.mp4"));
        assertEquals("/local/file.mp4", Http.shorten("/local/file.mp4"));
        assertEquals("https://manifest.googlevideo.com/api/manifest/…/index.m3u8",
                Http.shorten("https://manifest.googlevideo.com/api/manifest/hls_playlist/expire/1797348430/ip/"
                        + "203.0.113.7/id/abc.1/itag/270/file/index.m3u8"));
        assertEquals("https://playertest.longtailvideo.com/adaptive/elephants_dream_v4/index.m3u8",
                Http.shorten("https://playertest.longtailvideo.com/adaptive/elephants_dream_v4/index.m3u8"));
    }
}
