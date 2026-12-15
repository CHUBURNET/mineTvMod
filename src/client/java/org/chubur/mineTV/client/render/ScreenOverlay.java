package org.chubur.mineTV.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.render.FitLayout;
import org.chubur.mineTV.render.ScreenGeometry;
import org.joml.Matrix4f;

/**
 * Text overlays drawn on a screen with the Minecraft font (MOD_PROMPT §6: loading, buffering, "waiting for the
 * next video", errors) and subtitles. Status lines are centred on the picture, on a translucent backdrop, in front of the picture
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
        draw(collector, poseStack, camera, g, 0.5, 0.5, scale, seqs, 0);
    }

    /**
     * Submits subtitle lines (MOD_PROMPT §6) at the bottom of the visible picture: about 5.5 % of the picture
     * height per line, long lines wrapped at 90 % of its width, on a translucent backdrop.
     *
     * @param fit   the picture's placement on the screen
     * @param lines active subtitle lines, top to bottom
     */
    public static void submitSubtitles(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera,
                                       ScreenGeometry g, FitLayout fit, List<String> lines) {
        if (lines.isEmpty()) {
            return;
        }
        double s0 = Math.max(0, fit.s0());
        double s1 = Math.min(1, fit.s1());
        double t0 = Math.max(0, fit.t0());
        double t1 = Math.min(1, fit.t1());
        double picW = (s1 - s0) * g.width();
        double picH = (t1 - t0) * g.height();
        if (picW <= 0 || picH <= 0) {
            return;
        }
        Font font = Minecraft.getInstance().font;
        float scale = (float) (picH * 0.055 / font.lineHeight);
        int wrapWidth = Math.max(40, (int) (picW * 0.9 / scale));
        List<FormattedCharSequence> wrapped = new ArrayList<>();
        for (String line : lines) {
            wrapped.addAll(font.split(Component.literal(line), wrapWidth));
        }
        FormattedCharSequence[] seqs = wrapped.toArray(FormattedCharSequence[]::new);
        float lineStep = font.lineHeight + 2;
        // the block's bottom edge sits 4 % of the picture height above the picture's bottom
        double blockHeight = seqs.length * lineStep * scale;
        double centreT = t0 + (picH * 0.04 + blockHeight / 2) / g.height();
        draw(collector, poseStack, camera, g, (s0 + s1) / 2, centreT, scale, seqs, 0.0005);
    }

    /** Draws lines centred at screen fraction {@code (s, t)}. */
    private static void draw(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera, ScreenGeometry g,
                             double s, double t, float scale, FormattedCharSequence[] seqs, double extraOffset) {
        Font font = Minecraft.getInstance().font;
        double[] c = g.point(s, t, OFFSET + extraOffset);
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
