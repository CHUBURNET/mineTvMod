package org.chubur.mineTV.client;

import net.fabricmc.api.ClientModInitializer;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.platform.fabric.client.FabricClientHooks;
import org.jspecify.annotations.Nullable;

/** Client entry point. Platform wiring lives in {@link FabricClientHooks}. */
public final class MineTVClient implements ClientModInitializer {
    private static volatile @Nullable ClientSession session;

    @Override
    public void onInitializeClient() {
        FabricClientHooks.init();
    }

    /** The session of the current connection, or null when not connected. */
    public static @Nullable ClientSession session() {
        return session;
    }

    public static void setSession(@Nullable ClientSession newSession) {
        ClientSession old = session;
        session = newSession;
        if (old != null && old != newSession) {
            old.close();
        }
    }

    /** {@code Hello.capabilities}: bit 0 is set once FFmpeg loads (M3), bits 1–2 with the resolvers (M5). */
    public static int capabilities() {
        return org.chubur.mineTV.client.ffmpeg.NativeFfmpeg.get() != null ? 1 : 0;
    }
}
