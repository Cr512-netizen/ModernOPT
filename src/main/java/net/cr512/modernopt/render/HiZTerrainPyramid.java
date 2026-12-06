// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42C;

import java.nio.FloatBuffer;

/**
 * HiZ max-depth pyramid for terrain section culling.
 *
 * <p>Pattern after {@link MSR2HistoryTarget}: single R32F texture with mips down to ~8x8
 * (stops when the next mip would drop below 8px on its short side; the 1x1 tail costs
 * dispatches without helping section tests). Level 0 holds linearized depth 0..1
 * (0 = near, 1 = far/sky) at full source resolution; each smaller mip holds the maximum
 * of its 2x2 parent texels.
 * All framebuffer binds go through {@link GlStateManager} so the vanilla state cache
 * never desynchronises (the MSR2 black-screen lesson).</p>
 *
 * <p>Terrain sections only (no entities/BE/particles). Opaque/cutout layers only, never
 * translucent or the shadow pass. Built from the previous frame's depth (1-frame lag);
 * the first frame after invalidate culls nothing. Hot path is GPU-only; the CPU copy
 * reads one small mip (mip 2 when present, ~1/16th of level 0) so the sync stays tiny.</p>
 */
public final class HiZTerrainPyramid {

    /** Maximum mip count (spec cap; the 8px floor usually stops first). */
    public static final int MAX_MIPS = 11;

    /** Smallest short side kept in the pyramid; smaller tails never feed section tests. */
    private static final int MIN_MIP_SHORT_SIDE = 8;

    private int width;
    private int height;
    private int levels;
    private int texture;
    private int fbo;

    private HiZTerrainPyramid() {}

    public static HiZTerrainPyramid create(int width, int height) {
        HiZTerrainPyramid pyramid = new HiZTerrainPyramid();
        pyramid.allocate(width, height);
        return pyramid;
    }

    public static int mipLevelsFor(int width, int height) {
        int maxDim = Math.max(1, Math.max(width, height));
        int levels = 1;
        while ((maxDim >> levels) > 0 && levels < MAX_MIPS) {
            int w = Math.max(1, width >> levels);
            int h = Math.max(1, height >> levels);
            // Stop when the next mip would drop below the useful floor: the 4x2/1x1 tail
            // costs dispatches + barriers without changing any section verdict.
            if (Math.min(w, h) < MIN_MIP_SHORT_SIDE) {
                break;
            }
            levels++;
        }
        return Math.min(levels, MAX_MIPS);
    }

    private void allocate(int width, int height) {
        this.width = width;
        this.height = height;
        this.levels = mipLevelsFor(width, height);

        RenderSystem.assertOnRenderThreadOrInit();

        texture = GL11C.glGenTextures();
        GlStateManager._bindTexture(texture);
        GlStateManager._texParameter(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, GL12C.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, GL12C.GL_CLAMP_TO_EDGE);
        GlStateManager._texParameter(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GlStateManager._texParameter(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        // Allocate every mip level up front (null data). R32F = single float max depth.
        for (int level = 0; level < levels; level++) {
            int w = Math.max(1, width >> level);
            int h = Math.max(1, height >> level);
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, level, GL30C.GL_R32F, w, h, 0,
                    GL11C.GL_RED, GL11C.GL_FLOAT, (FloatBuffer) null);
        }
        // Base/max mip filtering must stay nearest: linear would average, not max.
        GlStateManager._texParameter(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST_MIPMAP_NEAREST);
        GlStateManager._bindTexture(0);

        fbo = GL30C.glGenFramebuffers();
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL30C.glFramebufferTexture2D(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0,
                GL11C.GL_TEXTURE_2D, texture, 0);
        GL30C.glDrawBuffers(new int[]{GL30C.GL_COLOR_ATTACHMENT0});
        int status = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER);
        if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
            GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            destroy();
            throw new IllegalStateException("HiZ framebuffer incomplete: 0x"
                    + Integer.toHexString(status));
        }
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
    }

    /** Binds level 0 as the draw target for the linearize copy pass. */
    public void bindWriteLevel0() {
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL30C.glDrawBuffers(new int[]{GL30C.GL_COLOR_ATTACHMENT0});
        GlStateManager._viewport(0, 0, width, height);
    }

    public void unbind() {
        GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
    }

    /** Binds one mip level as an image for the downsample compute pass. */
    public void bindImageLevel(int level, int unit, boolean writeOnly) {
        int access = writeOnly ? org.lwjgl.opengl.GL15C.GL_WRITE_ONLY
                : org.lwjgl.opengl.GL15C.GL_READ_ONLY;
        GL42C.glBindImageTexture(unit, texture, level, false, 0, access, GL30C.GL_R32F);
    }

    public static void unbindImage(int unit) {
        GL42C.glBindImageTexture(unit, 0, 0, false, 0, org.lwjgl.opengl.GL15C.GL_WRITE_ONLY, GL30C.GL_R32F);
    }

    public int mipWidth(int level) {
        return Math.max(1, width >> level);
    }

    public int mipHeight(int level) {
        return Math.max(1, height >> level);
    }

    public int getTexture() { return texture; }
    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public int getLevels() { return levels; }

    public void resize(int newWidth, int newHeight) {
        if (newWidth == width && newHeight == height) return;
        destroy();
        allocate(newWidth, newHeight);
    }

    public void destroy() {
        // Detach before delete so a stale image binding can never reference freed storage.
        try {
            GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        } catch (Throwable ignored) {
            // Context may already be gone during shutdown.
        }
        if (fbo != 0) {
            try { GL30C.glDeleteFramebuffers(fbo); } catch (Throwable ignored) {}
            fbo = 0;
        }
        if (texture != 0) {
            try { GL11C.glDeleteTextures(texture); } catch (Throwable ignored) {}
            texture = 0;
        }
        width = 0;
        height = 0;
        levels = 0;
    }
}
