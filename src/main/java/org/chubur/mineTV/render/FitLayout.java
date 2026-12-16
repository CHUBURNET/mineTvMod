package org.chubur.mineTV.render;

import org.chubur.mineTV.protocol.type.FitMode;

/**
 * Placement of the video inside the screen rectangle: the picture quad in screen fractions
 * ({@code s} left→right, {@code t} bottom→top) and the texture coordinates ({@code v = 0} is the top row).
 */
public record FitLayout(double s0, double t0, double s1, double t1, float u0, float v0, float u1, float v1) {

    /**
     * @param k drawn share of the texture width (the texture carries row padding to the right of the picture)
     * @return this layout with {@code u0}/{@code u1} scaled by {@code k}
     */
    public FitLayout withUScale(float k) {
        return k == 1f ? this : new FitLayout(s0, t0, s1, t1, u0 * k, v0, u1 * k, v1);
    }

    /** Whether the picture leaves bars that must be drawn black. */
    public boolean hasBars() {
        return s0 > 1e-6 || t0 > 1e-6 || s1 < 1 - 1e-6 || t1 < 1 - 1e-6;
    }

    /**
     * @param mode    fit mode
     * @param screenW screen width in blocks
     * @param screenH screen height in blocks
     * @param videoW  video width in pixels
     * @param videoH  video height in pixels
     * @return the layout
     */
    public static FitLayout compute(FitMode mode, double screenW, double screenH, int videoW, int videoH) {
        if (mode == FitMode.STRETCH || videoW <= 0 || videoH <= 0 || screenW <= 0 || screenH <= 0) {
            return new FitLayout(0, 0, 1, 1, 0, 0, 1, 1);
        }
        double screenAspect = screenW / screenH;
        double videoAspect = (double) videoW / videoH;
        if (mode == FitMode.LETTERBOX) {
            if (videoAspect > screenAspect) {
                double h = screenAspect / videoAspect; // fraction of the screen height
                return new FitLayout(0, (1 - h) / 2, 1, (1 + h) / 2, 0, 0, 1, 1);
            }
            double w = videoAspect / screenAspect;
            return new FitLayout((1 - w) / 2, 0, (1 + w) / 2, 1, 0, 0, 1, 1);
        }
        // CROP: fill the screen, cut the overhanging part of the video symmetrically
        if (videoAspect > screenAspect) {
            float w = (float) (screenAspect / videoAspect);
            return new FitLayout(0, 0, 1, 1, (1 - w) / 2, 0, (1 + w) / 2, 1);
        }
        float h = (float) (videoAspect / screenAspect);
        return new FitLayout(0, 0, 1, 1, 0, (1 - h) / 2, 1, (1 + h) / 2);
    }
}
