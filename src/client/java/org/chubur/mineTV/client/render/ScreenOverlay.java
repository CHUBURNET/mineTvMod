package org.chubur.mineTV.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.render.ScreenGeometry;
import org.joml.Matrix4f;

/**
 * Text overlays drawn on a screen with the Minecraft font (MOD_PROMPT §6: loading, buffering, "waiting for the
 * next video", errors). Lines are centred on the picture, on a translucent backdrop, in front of the picture
 * quad, full-bright, and scaled with the screen: a line is about 7 % of the screen height, never wider than
 * 90 % of it.
 */
public final class ScreenOverlay {

    /** Distance in front of the block face (the picture is at {@link ScreenRenderer#PICTURE_OFFSET}). */
    private static final double OFFSET = 0.004;
    private static final int FULL_BRIGHT = 0xF000F0;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int BACKDROP = 0xA0000000;

    private ScreenOverlay() {
    }

    /**
     * Submits centred lines of text on the screen.
     *
     * @param lines lines, top to bottom
     */
    public static void submit(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera, ScreenGeometry g,
                              List<Component> lines) {
        if (lines.isEmpty()) {
            return;
        }
        Font font = Minecraft.getInstance().font;
        int widest = 1;
        FormattedCharSequence[] seqs = new FormattedCharSequence[lines.size()];
        for (int i = 0; i < seqs.length; i++) {
            seqs[i] = lines.get(i).getVisualOrderText();
            widest = Math.max(widest, font.width(seqs[i]));
        }
        float scale = (float) Math.min(g.height() * 0.07 / font.lineHeight, g.width() * 0.9 / widest);
        double[] c = g.point(0.5, 0.5, OFFSET);
        // Local axes: x = picture right, y = picture up, z = towards the viewer; origin at the centre.
        Matrix4f m = new Matrix4f(
                g.rx(), g.ry(), g.rz(), 0,
                g.ux(), g.uy(), g.uz(), 0,
                g.nx(), g.ny(), g.nz(), 0,
                (float) (c[0] - camera.x), (float) (c[1] - camera.y), (float) (c[2] - camera.z), 1);
        poseStack.pushPose();
        poseStack.mulPose(m);
        poseStack.scale(scale, -scale, scale); // font space has y pointing down
        float lineStep = font.lineHeight + 2;
        float top = -(seqs.length * lineStep) / 2f;
        for (int i = 0; i < seqs.length; i++) {
            float x = -font.width(seqs[i]) / 2f;
            collector.submitText(poseStack, x, top + i * lineStep, seqs[i], false, Font.DisplayMode.POLYGON_OFFSET,
                    FULL_BRIGHT, TEXT, BACKDROP, 0);
        }
        poseStack.popPose();
    }
}
