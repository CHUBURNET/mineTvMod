package org.chubur.mineTV.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.protocol.data.BlockPos;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.jspecify.annotations.Nullable;
import org.joml.Vector3f;

/**
 * The wand selection outline (MOD_PROMPT §6, PROTOCOL.md §10.1): the box spanned by both points, or the block
 * of the one point that is set; green when the server reports it valid, red otherwise. No text for any problem
 * (PROTOCOL.md §10.1, v2): the server shows the reason itself, with details such as the maximum size.
 */
public final class SelectionOutline {

    private static final int GREEN = 0xFF40FF40;
    private static final int RED = 0xFFFF4040;
    /** Grown a little so the lines are not hidden inside the block faces. */
    private static final double GROW = 0.004;

    private SelectionOutline() {
    }

    /** @return {minX, minY, minZ, maxX, maxY, maxZ} of the outlined box (block edges), or null */
    public static double @Nullable [] box(S2CPacket.@Nullable Selection sel) {
        if (sel == null) {
            return null;
        }
        BlockPos a = sel.pos1() != null ? sel.pos1() : sel.pos2();
        BlockPos b = sel.pos2() != null ? sel.pos2() : sel.pos1();
        if (a == null) {
            return null;
        }
        return new double[] {Math.min(a.x(), b.x()) - GROW, Math.min(a.y(), b.y()) - GROW, Math.min(a.z(), b.z()) - GROW,
                Math.max(a.x(), b.x()) + 1 + GROW, Math.max(a.y(), b.y()) + 1 + GROW, Math.max(a.z(), b.z()) + 1 + GROW};
    }

    public static void submit(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera,
                              S2CPacket.@Nullable Selection sel, String dimension) {
        double[] box = box(sel);
        if (box == null || !sel.dimension().equals(dimension)) {
            return;
        }
        int color = sel.valid() && sel.pos1() != null && sel.pos2() != null ? GREEN : RED;
        double cx = camera.x;
        double cy = camera.y;
        double cz = camera.z;
        collector.submitCustomGeometry(poseStack, RenderTypes.lines(), (pose, buffer) -> {
            double x0 = box[0] - cx;
            double y0 = box[1] - cy;
            double z0 = box[2] - cz;
            double x1 = box[3] - cx;
            double y1 = box[4] - cy;
            double z1 = box[5] - cz;
            double[][] c = {{x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}, {x0, y0, z1},
                    {x0, y1, z0}, {x1, y1, z0}, {x1, y1, z1}, {x0, y1, z1}};
            int[][] edges = {{0, 1}, {1, 2}, {2, 3}, {3, 0}, {4, 5}, {5, 6}, {6, 7}, {7, 4},
                    {0, 4}, {1, 5}, {2, 6}, {3, 7}};
            Vector3f n = new Vector3f();
            for (int[] e : edges) {
                double[] p = c[e[0]];
                double[] q = c[e[1]];
                n.set((float) (q[0] - p[0]), (float) (q[1] - p[1]), (float) (q[2] - p[2])).normalize();
                line(pose, buffer, p, n, color);
                line(pose, buffer, q, n, color);
            }
        });
    }

    private static void line(PoseStack.Pose pose, VertexConsumer buffer, double[] p, Vector3f n, int color) {
        buffer.addVertex(pose, (float) p[0], (float) p[1], (float) p[2]).setColor(color).setNormal(pose, n)
                .setLineWidth(2.5f);
    }
}
