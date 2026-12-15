package org.chubur.mineTV.platform.fabric;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

/** Registers {@link MineTvPayload} for the play phase in both directions (common side). */
public final class FabricPayloads {
    private static boolean registered;

    private FabricPayloads() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        PayloadTypeRegistry.serverboundPlay().register(MineTvPayload.TYPE, MineTvPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(MineTvPayload.TYPE, MineTvPayload.CODEC);
    }
}
