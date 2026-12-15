package org.chubur.mineTV.media;

import java.time.Instant;

final class HlsPlaylistTestHelper {

    private HlsPlaylistTestHelper() {
    }

    static long epoch(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }
}
