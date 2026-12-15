package org.chubur.mineTV;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.chubur.mineTV.platform.fabric.FabricPayloads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Common entry point: runs on the client (integrated server) and on dedicated servers. */
public final class MineTV implements ModInitializer {
    public static final String MOD_ID = "minetv";
    public static final Logger LOG = LoggerFactory.getLogger("MineTV");

    @Override
    public void onInitialize() {
        FabricPayloads.register();
        org.chubur.mineTV.platform.fabric.server.ServerBootstrap.init();
        LOG.info("MineTV {} initialised (protocol v{})", modVersion(),
                org.chubur.mineTV.protocol.Protocol.VERSION);
    }

    public static String modVersion() {
        String v = FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
        return v.length() > 32 ? v.substring(0, 32) : v;
    }
}
