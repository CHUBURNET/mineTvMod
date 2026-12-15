package org.chubur.mineTV.client.render;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.texture.AbstractTexture;

/**
 * The texture of one playing screen, sized to the decoded frame (PLAN.md §5). Created and written only
 * through the Blaze3D abstraction ({@code GpuDevice.createTexture}, {@code CommandEncoder.writeToTexture}),
 * so it works on the OpenGL and the Vulkan backend alike. Render thread only.
 *
 * <p>Triple-buffered (MOD_PROMPT §6): three GPU textures rotate, each new frame is written into the one the
 * GPU used longest ago and then becomes the texture that is drawn. Writing into the texture the previous
 * frame still samples made the OpenGL driver stall {@code glTexSubImage2D} for a whole vsync (~16 ms per
 * 1080p upload measured); with rotation the upload is a plain copy.
 */
public final class VideoTexture extends AbstractTexture {

    private static final int SLOTS = 3;
    /** GPU textures created and not yet closed, all instances (debug / M7 leak measurements) */
    private static final java.util.concurrent.atomic.AtomicInteger LIVE = new java.util.concurrent.atomic.AtomicInteger();

    /** @return GPU textures currently allocated by all video textures */
    public static int liveTextures() {
        return LIVE.get();
    }

    private final String label;
    private final GpuTexture[] slots = new GpuTexture[SLOTS];
    private final GpuTextureView[] views = new GpuTextureView[SLOTS];
    private int next;
    private int width;
    private int height;
    private int textureWidth;

    public VideoTexture(String label) {
        this.label = label;
        this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
    }

    /** @return whether a frame was uploaded and the texture can be drawn */
    public boolean ready() {
        return texture != null;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    /** @return the drawn share of the texture width: rows are uploaded with their stride padding */
    public float contentU() {
        return textureWidth <= 0 ? 1f : (float) width / textureWidth;
    }

    /**
     * Uploads RGBA rows into the next slot and makes it current, recreating the slots when the size changed.
     * Blaze3D's {@code writeToTexture} takes no row length, so the texture is {@code stridePixels} wide and
     * only the left {@code w} columns are drawn ({@link #contentU()}). Must be called outside a render pass
     * (from the level extraction hook).
     *
     * @param rgba         {@code stridePixels · h} pixels, row by row
     * @param w            picture width in pixels
     * @param h            picture height in pixels
     * @param stridePixels row length in pixels (≥ {@code w})
     */
    public void upload(ByteBuffer rgba, int w, int h, int stridePixels) {
        if (slots[0] == null || w != width || h != height || stridePixels != textureWidth) {
            releaseTextures();
            GpuDevice device = RenderSystem.getDevice();
            for (int i = 0; i < SLOTS; i++) {
                final int index = i;
                slots[i] = device.createTexture(() -> label + " #" + index,
                        GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM,
                        stridePixels, h, 1, 1);
                views[i] = device.createTextureView(slots[i]);
                LIVE.incrementAndGet();
            }
            width = w;
            height = h;
            textureWidth = stridePixels;
            next = 0;
        }
        GpuTexture target = slots[next];
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(target, rgba, 0, 0, 0, 0, stridePixels, h);
        texture = target;
        textureView = views[next];
        next = (next + 1) % SLOTS;
    }

    @Override
    protected void releaseTextures() {
        for (int i = 0; i < SLOTS; i++) {
            if (views[i] != null) {
                views[i].close();
                views[i] = null;
            }
            if (slots[i] != null) {
                slots[i].close();
                slots[i] = null;
                LIVE.decrementAndGet();
            }
        }
        texture = null;
        textureView = null;
    }
}
