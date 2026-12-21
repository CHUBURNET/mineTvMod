package org.chubur.mineTV.client.render;

import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.render.FitLayout;
import org.chubur.mineTV.render.ScreenGeometry;

/**
 * Draws screen quads through the Blaze3D abstraction (PLAN.md §5). The pipeline reuses the vanilla
 * {@code core/text} shaders with the {@code IS_SEE_THROUGH} define, which samples {@code Sampler0} and
 * multiplies by the vertex colour only — no lightmap, no fog — but unlike the vanilla see-through pipeline
 * it keeps the depth test and depth write. There is no polygon offset: the depth buffer is 32-bit float with
 * reversed Z, precise to about 10⁻⁴ blocks even 1000 blocks away, so the picture's own distance from the face
 * ({@link #PICTURE_OFFSET}) keeps it apart from the block. A slope-scaled offset would pull the picture
 * towards the camera when seen at a grazing angle, through whatever stands right in front of it.
 * Shaders are compiled lazily by both backends on first use.
 */
public final class ScreenRenderer {

    /** Picture offset in front of the block face (MOD_PROMPT §6). */
    public static final double PICTURE_OFFSET = 0.002;
    /** Black bars sit slightly behind the picture. */
    public static final double BARS_OFFSET = 0.0015;

    public static final RenderPipeline PIPELINE = RenderPipeline.builder(RenderPipelines.TEXT_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("minetv", "pipeline/screen"))
            .withVertexShader("core/text")
            .withFragmentShader("core/text")
            .withShaderDefine("IS_SEE_THROUGH")
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
            .build();

    public static final Identifier BLACK = Identifier.fromNamespaceAndPath("minetv", "screen/black");

    private static final Map<Identifier, RenderType> TYPES = new HashMap<>();
    private static VideoTexture black;

    private ScreenRenderer() {
    }

    /** @return the render type sampling {@code texture} (memoised) */
    public static RenderType renderType(Identifier texture) {
        return TYPES.computeIfAbsent(texture, id -> RenderType.create("minetv_screen",
                RenderSetup.builder(PIPELINE).withTexture("Sampler0", id).createRenderSetup()));
    }

    /** Forgets the render type of a released texture. */
    public static void forget(Identifier texture) {
        TYPES.remove(texture);
    }

    /** Creates the 1×1 black texture used for bars and for screens without a frame yet. Render thread. */
    public static void ensureBlack() {
        if (black != null) {
            return;
        }
        black = new VideoTexture("MineTV black");
        ByteBuffer px = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
        px.put(0, (byte) 0).put(1, (byte) 0).put(2, (byte) 0).put(3, (byte) 255);
        black.upload(px, 1, 1, 1);
        Minecraft.getInstance().getTextureManager().register(BLACK, black);
    }

    /**
     * Submits one screen: a black background when the picture leaves bars (or no frame is ready), then the
     * picture quad.
     *
     * @param texture video texture id, or {@code null} to draw only black
     */
    public static void submit(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera, ScreenGeometry g,
                              FitLayout fit, Identifier texture) {
        // Vertices are made camera-relative in double precision (no large translation in the float matrix).
        double cx = camera.x;
        double cy = camera.y;
        double cz = camera.z;
        if (texture == null || fit.hasBars()) {
            FitLayout full = new FitLayout(0, 0, 1, 1, 0, 0, 1, 1);
            collector.submitCustomGeometry(poseStack, renderType(BLACK),
                    (pose, buffer) -> quad(pose, buffer, g, full, BARS_OFFSET, cx, cy, cz));
        }
        if (texture != null) {
            collector.submitCustomGeometry(poseStack, renderType(texture),
                    (pose, buffer) -> quad(pose, buffer, g, fit, PICTURE_OFFSET, cx, cy, cz));
        }
    }

    private static void quad(PoseStack.Pose pose, VertexConsumer buffer, ScreenGeometry g, FitLayout f, double off,
                             double cx, double cy, double cz) {
        // Counter-clockwise as seen from the front: bottom-left, bottom-right, top-right, top-left.
        vertex(pose, buffer, g.point(f.s0(), f.t0(), off), f.u0(), f.v1(), cx, cy, cz);
        vertex(pose, buffer, g.point(f.s1(), f.t0(), off), f.u1(), f.v1(), cx, cy, cz);
        vertex(pose, buffer, g.point(f.s1(), f.t1(), off), f.u1(), f.v0(), cx, cy, cz);
        vertex(pose, buffer, g.point(f.s0(), f.t1(), off), f.u0(), f.v0(), cx, cy, cz);
    }

    private static void vertex(PoseStack.Pose pose, VertexConsumer buffer, double[] p, float u, float v,
                               double cx, double cy, double cz) {
        buffer.addVertex(pose, (float) (p[0] - cx), (float) (p[1] - cy), (float) (p[2] - cz)).setUv(u, v)
                .setColor(-1);
    }
}
