package org.chubur.mineTV;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.chubur.mineTV.platform.fabric.FabricPayloads;
import org.chubur.mineTV.platform.fabric.compat.ProtectionHooks;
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
        warnAboutMissingProtection();
        LOG.info("MineTV {} initialised (protocol v{})", modVersion(),
                org.chubur.mineTV.protocol.Protocol.VERSION);
    }

    /**
     * Loads the target classes of the protection mixins (which applies them) and logs one warning per
     * protection that did not hook in. All mixins are optional, so a changed Minecraft class costs that one
     * protection instead of crashing the game.
     */
    private static void warnAboutMissingProtection() {
        ClassLoader loader = MineTV.class.getClassLoader();
        for (ProtectionHooks.Feature f : ProtectionHooks.unavailable(name -> {
            try {
                Class.forName(name, false, loader);
                return true;
            } catch (ClassNotFoundException | LinkageError e) {
                return false;
            }
        })) {
            LOG.warn("MineTV: {} is not available on this Minecraft version ({} did not apply to {})",
                    f.warning(), f.mixin(), f.target());
        }
    }

    public static String modVersion() {
        String v = FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
        return v.length() > 32 ? v.substring(0, 32) : v;
    }
}
