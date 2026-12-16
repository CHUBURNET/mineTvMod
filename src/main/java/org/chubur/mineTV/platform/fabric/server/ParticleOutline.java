package org.chubur.mineTV.platform.fabric.server;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.screen.ScreenRegistry;

/**
 * Draws a dust outline of the picture side of nearby screens for one player without the mod, sending the
 * particle packets to that player only (port of the plugin's {@code ParticleOutline}).
 */
public final class ParticleOutline {

    /** Upper bound of particles per player per outline run. */
    static final int MAX_PARTICLES = 4096;
    private static final double OFFSET = 0.06;

    private ParticleOutline() {
    }

    /**
     * Draws the outlines (server thread).
     *
     * @param player   player
     * @param registry screens
     * @param config   config
     */
    public static void draw(ServerPlayer player, ScreenRegistry registry, ServerConfig config) {
        ServerConfig.NonModded nm = config.nonModded();
        ServerLevel level = player.level();
        String world = ServerRuntime.worldKey(level);
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double range = nm.particleRange();
        DustParticleOptions dust = new DustParticleOptions(nm.particleColor(), nm.particleSize());
        int[] budget = {MAX_PARTICLES};
        for (Screen screen : registry.all()) {
            if (!screen.world().equals(world) || screen.bounds().distanceSquared(px, py, pz) > range * range) {
                continue;
            }
            drawScreen(level, player, screen, nm.particleSpacing(), dust, budget);
            if (budget[0] <= 0) {
                return;
            }
        }
    }

    private static void drawScreen(ServerLevel level, ServerPlayer player, Screen screen, double spacing,
                                   DustParticleOptions dust, int[] budget) {
        Cuboid b = screen.bounds();
        double x0 = b.minX();
        double x1 = b.maxX() + 1;
        double y0 = b.minY();
        double y1 = b.maxY() + 1;
        double z0 = b.minZ();
        double z1 = b.maxZ() + 1;
        Out out = new Out(level, player, dust, budget);
        switch (screen.facing()) {
            case UP -> rect(out, 'y', y1 + OFFSET, x0, x1, z0, z1, spacing);
            case DOWN -> rect(out, 'y', y0 - OFFSET, x0, x1, z0, z1, spacing);
            case SOUTH -> rect(out, 'z', z1 + OFFSET, x0, x1, y0, y1, spacing);
            case NORTH -> rect(out, 'z', z0 - OFFSET, x0, x1, y0, y1, spacing);
            case EAST -> rect(out, 'x', x1 + OFFSET, z0, z1, y0, y1, spacing);
            case WEST -> rect(out, 'x', x0 - OFFSET, z0, z1, y0, y1, spacing);
        }
    }

    private record Out(ServerLevel level, ServerPlayer player, DustParticleOptions dust, int[] budget) {
    }

    /** Draws the border of a rectangle lying in the plane {@code axis = plane}, spanned by (u, v). */
    private static void rect(Out o, char axis, double plane, double u0, double u1, double v0, double v1,
                             double spacing) {
        line(o, axis, plane, u0, v0, u1, v0, spacing);
        line(o, axis, plane, u0, v1, u1, v1, spacing);
        line(o, axis, plane, u0, v0, u0, v1, spacing);
        line(o, axis, plane, u1, v0, u1, v1, spacing);
    }

    private static void line(Out o, char axis, double plane, double ua, double va, double ub, double vb,
                             double spacing) {
        double length = Math.hypot(ub - ua, vb - va);
        int steps = Math.max(1, (int) Math.round(length / spacing));
        for (int i = 0; i <= steps && o.budget()[0] > 0; i++) {
            double t = (double) i / steps;
            double u = ua + (ub - ua) * t;
            double v = va + (vb - va) * t;
            double x;
            double y;
            double z;
            switch (axis) {
                case 'x' -> {
                    x = plane;
                    z = u;
                    y = v;
                }
                case 'y' -> {
                    y = plane;
                    x = u;
                    z = v;
                }
                default -> {
                    z = plane;
                    x = u;
                    y = v;
                }
            }
            o.level().sendParticles(o.player(), o.dust(), true, false, x, y, z, 1, 0, 0, 0, 0);
            o.budget()[0]--;
        }
    }
}
