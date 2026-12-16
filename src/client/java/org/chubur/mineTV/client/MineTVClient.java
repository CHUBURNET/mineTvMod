package org.chubur.mineTV.client;

import net.fabricmc.api.ClientModInitializer;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.platform.fabric.client.FabricClientHooks;
import org.chubur.mineTV.protocol.Protocol;
import org.jspecify.annotations.Nullable;

/** Client entry point. Platform wiring lives in {@link FabricClientHooks}. */
public final class MineTVClient implements ClientModInitializer {
    private static volatile @Nullable ClientSession session;

    @Override
    public void onInitializeClient() {
        FabricClientHooks.init();
        org.chubur.mineTV.client.render.IrisCompat.register(org.chubur.mineTV.client.render.ScreenRenderer.PIPELINE);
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

    /**
     * {@code Hello.capabilities}: bit 0 once FFmpeg loads; bits 1 (YouTube) and 2 (Twitch) always, since both
     * resolvers are bundled in the jar.
     */
    public static int capabilities() {
        return (org.chubur.mineTV.client.ffmpeg.NativeFfmpeg.get() != null ? Protocol.CAP_DECODE_VIDEO : 0) | Protocol.CAP_YOUTUBE | Protocol.CAP_TWITCH;
    }
}
