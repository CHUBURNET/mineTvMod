package org.chubur.mineTV.server.core;

import java.util.UUID;
import org.chubur.mineTV.server.screen.Screen;

/** Write-through hook: the core reports changes, the storage layer debounces and writes them. */
public interface ScreenPersistence {

    /** Settings/geometry/owner fields changed. */
    int META = 1;
    /** Queue changed. */
    int QUEUE = 1 << 1;
    /** Timeline anchor changed. */
    int PLAYBACK = 1 << 2;
    /** Trust list changed. */
    int TRUST = 1 << 3;
    /** Everything. */
    int ALL = META | QUEUE | PLAYBACK | TRUST;

    /** A persistence that drops everything (tests). */
    ScreenPersistence NONE = new ScreenPersistence() {
        @Override
        public void changed(Screen screen, int flags) {
        }

        @Override
        public void deleted(UUID screenId) {
        }
    };

    /**
     * Marks parts of a screen as dirty.
     *
     * @param screen screen
     * @param flags  bit set of {@link #META}, {@link #QUEUE}, {@link #PLAYBACK}, {@link #TRUST}
     */
    void changed(Screen screen, int flags);

    /** Schedules deletion of a screen. */
    void deleted(UUID screenId);
}
