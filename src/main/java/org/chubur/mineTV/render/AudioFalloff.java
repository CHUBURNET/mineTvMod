package org.chubur.mineTV.render;

/** Distance gain curves of MOD_PROMPT §5. */
public final class AudioFalloff {

    private AudioFalloff() {
    }

    /**
     * NORMAL mode: full volume inside 80 % of the radius, then a smooth (smoothstep) fade to 0 at the radius.
     *
     * @param distance distance to the nearest point of the screen
     * @param radius   audio radius
     * @return gain factor 0..1
     */
    public static float normal(double distance, double radius) {
        return fade(distance, radius, 0.8);
    }

    /** SPATIAL mode: full volume up to 20 % of the radius, then a smooth falloff to 0 at the radius. */
    public static float spatial(double distance, double radius) {
        return fade(distance, radius, 0.2);
    }

    private static float fade(double distance, double radius, double fullFraction) {
        if (radius <= 0 || distance >= radius) {
            return 0f;
        }
        double full = radius * fullFraction;
        if (distance <= full) {
            return 1f;
        }
        double x = (distance - full) / (radius - full); // 0..1
        double s = x * x * (3 - 2 * x);
        return (float) (1 - s);
    }
}
