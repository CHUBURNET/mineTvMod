package org.chubur.mineTV.client.render;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional Iris integration (MOD_PROMPT §6, shader packs). Iris draws the vanilla pipelines it knows with the
 * shader pack's programs; a pipeline it does not know is drawn outside the pack's buffers and the pack's
 * composite passes paint over it, so the screens vanish. Iris 1.8+ lets a mod name the program that draws a
 * custom pipeline ({@code IrisApi.assignPipeline}); it is called through reflection, so Iris stays an optional
 * dependency and nothing of it is loaded when it is absent.
 */
public final class IrisCompat {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/iris");
    /** The shader-pack program that draws the screen: unlit and colour-true with Complementary (M7 screenshots). */
    static final String PROGRAM = System.getProperty("minetv.irisProgram", "EMISSIVE_ENTITIES");

    private IrisCompat() {
    }

    /** Assigns {@code pipeline} to an Iris program when Iris is installed; client init. */
    public static void register(RenderPipeline pipeline) {
        if (!FabricLoader.getInstance().isModLoaded("iris")) {
            return;
        }
        try {
            Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Class<?> programType = Class.forName("net.irisshaders.iris.api.v0.IrisProgram");
            Object instance = api.getMethod("getInstance").invoke(null);
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object program = Enum.valueOf((Class<Enum>) programType.asSubclass(Enum.class), PROGRAM);
            Method assign = api.getMethod("assignPipeline", RenderPipeline.class, programType);
            assign.invoke(instance, pipeline, program);
            LOG.info("Iris found: screens are drawn with the shader pack's {} program", PROGRAM);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            LOG.warn("Iris found but its pipeline API is not usable; screens may be hidden by shader packs", e);
        }
    }
}
