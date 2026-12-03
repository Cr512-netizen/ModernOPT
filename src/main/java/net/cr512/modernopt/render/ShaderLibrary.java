// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.cr512.modernopt.ModernOPT;
import net.cr512.modernopt.config.ModernOptSettings;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceProvider;
import com.mojang.blaze3d.shaders.Uniform;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

import java.io.IOException;

/**
 * Owns the full-screen shader passes used by the upscaler chain and draws them.
 *
 * <p>Every pass is a plain {@link ShaderInstance} built from
 * {@code assets/modernopt/shaders/core/*.json}. All of them consume the
 * {@link DefaultVertexFormat#BLIT_SCREEN} format, i.e. four vertices with positions in the
 * {@code 0..1} range, which the vertex shader maps straight to NDC.</p>
 */
public final class ShaderLibrary {

    public final ShaderInstance bilinear;
    public final ShaderInstance nearest;
    public final ShaderInstance box;
    public final ShaderInstance fxaa;
    public final ShaderInstance easu;
    public final ShaderInstance rcas;
    public final ShaderInstance blit;
    /** Generic Lanczos reconstruction, usable with any spatial upscaler. */
    public final ShaderInstance lanczos;
    // MSR2 spatial fallback shader (the temporal pass is a raw compute program)
    public final ShaderInstance msrSpatial;

    /** SMAA edge detection, blend-weight and neighbourhood passes. */
    public final ShaderInstance smaaEdge;
    public final ShaderInstance smaaBlend;
    public final ShaderInstance smaaNeighborhood;

    /** Frame generation interpolation pass. */
    public final ShaderInstance frameGen;
    /** Copies scene depth into the filterable history target. */
    public final ShaderInstance frameGenDepth;

    private ShaderLibrary(ShaderInstance bilinear, ShaderInstance nearest,
                          ShaderInstance box, ShaderInstance fxaa, ShaderInstance easu, ShaderInstance rcas,
                          ShaderInstance blit, ShaderInstance lanczos,
                          ShaderInstance msrSpatial, ShaderInstance smaaEdge,
                          ShaderInstance smaaBlend, ShaderInstance smaaNeighborhood,
                          ShaderInstance frameGen, ShaderInstance frameGenDepth) {
        this.bilinear = bilinear;
        this.nearest = nearest;
        this.box = box;
        this.fxaa = fxaa;
        this.easu = easu;
        this.rcas = rcas;
        this.blit = blit;
        this.lanczos = lanczos;
        this.msrSpatial = msrSpatial;
        this.smaaEdge = smaaEdge;
        this.smaaBlend = smaaBlend;
        this.smaaNeighborhood = smaaNeighborhood;
        this.frameGen = frameGen;
        this.frameGenDepth = frameGenDepth;
    }

    public static ShaderLibrary load(ResourceProvider resources) throws IOException {
        // Generic Lanczos reconstruction. A failure must not take the other upscalers down.
        ShaderInstance lanczos = null;
        try {
            lanczos = create(resources, "lanczos");
        } catch (Throwable throwable) {
            ModernOPT.LOG.error("[ModernOPT] Lanczos shader failed to compile; Lanczos will be unavailable",
                    throwable);
        }

        // MSR2 spatial fallback shader
        ShaderInstance msrSpatial = null;
        try {
            msrSpatial = create(resources, "msr_spatial");
        } catch (Throwable throwable) {
            ModernOPT.LOG.error("[ModernOPT] MSR2 spatial shader failed to compile, MSR2 will be unavailable",
                    throwable);
        }

        // SMAA is optional: a failure must leave FXAA and every upscaler working.
        ShaderInstance smaaEdge = null;
        ShaderInstance smaaBlend = null;
        ShaderInstance smaaNeighborhood = null;
        try {
            smaaEdge = create(resources, "smaa_edge");
            smaaBlend = create(resources, "smaa_blend");
            smaaNeighborhood = create(resources, "smaa_neighborhood");
        } catch (Throwable throwable) {
            if (smaaEdge != null) {
                smaaEdge.close();
                smaaEdge = null;
            }
            if (smaaBlend != null) {
                smaaBlend.close();
                smaaBlend = null;
            }
            if (smaaNeighborhood != null) {
                smaaNeighborhood.close();
                smaaNeighborhood = null;
            }
            ModernOPT.LOG.error("[ModernOPT] SMAA shaders failed to compile; FXAA stays available",
                    throwable);
        }

        // Frame generation is optional: a failure must leave every other mode working.
        // Compile its shaders only when the feature is actually enabled. This keeps
        // normal game/world loading free of two extra shader builds.
        ShaderInstance frameGen = null;
        ShaderInstance frameGenDepth = null;
        if (ModernOptSettings.frameGenEnabled()) {
            try {
                frameGen = create(resources, "framegen");
                frameGenDepth = create(resources, "framegen_depth");
            } catch (Throwable throwable) {
                if (frameGen != null) {
                    frameGen.close();
                    frameGen = null;
                }
                if (frameGenDepth != null) {
                    frameGenDepth.close();
                    frameGenDepth = null;
                }
                ModernOPT.LOG.error("[ModernOPT] frame generation shaders failed to compile, frame generation disabled",
                        throwable);
            }
        }

        return new ShaderLibrary(
                create(resources, "bilinear"),
                create(resources, "nearest"),
                create(resources, "box"),
                create(resources, "fxaa"),
                create(resources, "easu"),
                create(resources, "rcas"),
                create(resources, "blit"),
                lanczos,
                msrSpatial,
                smaaEdge,
                smaaBlend,
                smaaNeighborhood,
                frameGen,
                frameGenDepth);
    }

    private static ShaderInstance create(ResourceProvider resources, String name) throws IOException {
        ResourceLocation location = ResourceLocation.fromNamespaceAndPath(ModernOPT.MOD_ID, name);
        return new ShaderInstance(resources, location, DefaultVertexFormat.BLIT_SCREEN);
    }

    public void close() {
        this.bilinear.close();
        this.nearest.close();
        this.box.close();
        this.fxaa.close();
        this.easu.close();
        this.rcas.close();
        this.blit.close();
        if (this.lanczos != null) {
            this.lanczos.close();
        }
        if (this.msrSpatial != null) {
            this.msrSpatial.close();
        }
        if (this.smaaEdge != null) {
            this.smaaEdge.close();
        }
        if (this.smaaBlend != null) {
            this.smaaBlend.close();
        }
        if (this.smaaNeighborhood != null) {
            this.smaaNeighborhood.close();
        }
        if (this.frameGen != null) {
            this.frameGen.close();
        }
        if (this.frameGenDepth != null) {
            this.frameGenDepth.close();
        }
    }

    /** True when MSR2 shaders are available. */
    public boolean hasMsr() {
        return isProgram(this.msrSpatial);
    }

    /** True when all three SMAA passes are linked. */
    public boolean hasSmaa() {
        return isProgram(this.smaaEdge)
                && isProgram(this.smaaBlend)
                && isProgram(this.smaaNeighborhood);
    }

    /** True when the generic Lanczos reconstruction shader is available. */
    public boolean hasLanczos() {
        return isProgram(this.lanczos);
    }

    /** True when both frame generation shaders are linked. */
    public boolean hasFrameGen() {
        return isProgram(this.frameGen) && isProgram(this.frameGenDepth);
    }

    /**
     * True when every pass still owns a linked GL program. Vanilla closes all shader programs on
     * a resource reload (F3+T), so the library is rebuilt when this returns {@code false}.
     */
    public boolean isValid() {
        return isProgram(this.bilinear)
                && isProgram(this.nearest)
                && isProgram(this.box)
                && isProgram(this.fxaa)
                && isProgram(this.easu)
                && isProgram(this.rcas)
                && isProgram(this.blit);
    }

    private static boolean isProgram(@Nullable ShaderInstance shader) {
        return shader != null && shader.getId() != -1 && org.lwjgl.opengl.GL20C.glIsProgram(shader.getId());
    }

    /**
     * Draws one full-screen pass. The caller is responsible for having bound the destination
     * framebuffer and its viewport.
     *
     * @param source        colour texture to sample
     * @param sourceWidth   width of {@code source}
     * @param sourceHeight  height of {@code source}
     * @param outputWidth   destination width (for texel-size maths inside the shader)
     * @param outputHeight  destination height
     * @param param0        filter-specific parameter, e.g. sharpness, {@code 0..1}
     * @param param1        reserved, always {@code 0} for now
     */
    public static void draw(ShaderInstance shader, int source, int sourceWidth, int sourceHeight,
                            int outputWidth, int outputHeight, float param0, float param1) {
        RenderSystem.assertOnRenderThread();

        shader.setSampler("InputSampler", source);

        Uniform inputSize = shader.getUniform("InputSize");
        if (inputSize != null) {
            inputSize.set((float) sourceWidth, (float) sourceHeight);
        }
        Uniform outputSize = shader.getUniform("OutputSize");
        if (outputSize != null) {
            outputSize.set((float) outputWidth, (float) outputHeight);
        }
        Uniform params = shader.getUniform("Params");
        if (params != null) {
            params.set(param0, param1, (float) sourceWidth, (float) sourceHeight);
        }

        shader.apply();

        BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
        buffer.addVertex(0.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 1.0F, 0.0F);
        buffer.addVertex(0.0F, 1.0F, 0.0F);
        BufferUploader.draw(buffer.buildOrThrow());

        shader.clear();
    }

    /**
     * Draws the generic Lanczos pass with scene depth bound. The depth sampler lets the kernel
     * reject taps from a different surface at silhouettes, which removes the dark halo that a
     * depth-blind Lanczos kernel leaves around foreground objects.
     */
    public static void drawLanczos(ShaderInstance shader, int source, int depth,
                                   int sourceWidth, int sourceHeight,
                                   int outputWidth, int outputHeight,
                                   float radius, boolean depthValid) {
        drawLanczos(shader, source, depth, sourceWidth, sourceHeight, outputWidth, outputHeight,
                radius, depthValid, 0.0F, 0.0F);
    }

    /**
     * Jittered variant used by MSR2's output-resolution current-frame prepass: the spatial
     * Lanczos pass de-jitters the current low-resolution frame once before temporal history
     * sees it. Passing zero is identical to the ordinary spatial FSR 1 path.
     */
    public static void drawLanczos(ShaderInstance shader, int source, int depth,
                                   int sourceWidth, int sourceHeight,
                                   int outputWidth, int outputHeight,
                                   float radius, boolean depthValid,
                                   float jitterX, float jitterY) {
        RenderSystem.assertOnRenderThread();

        shader.setSampler("InputSampler", source);
        shader.setSampler("DepthSampler", depth);
        Uniform inputSize = shader.getUniform("InputSize");
        if (inputSize != null) {
            inputSize.set((float) sourceWidth, (float) sourceHeight);
        }
        Uniform params = shader.getUniform("Params");
        if (params != null) {
            params.set(radius, 0.0F, (float) sourceWidth, (float) sourceHeight);
        }
        Uniform depthValidUniform = shader.getUniform("DepthValid");
        if (depthValidUniform != null) {
            depthValidUniform.set(depth != 0 && depthValid ? 1.0F : 0.0F);
        }
        Uniform jitterUniform = shader.getUniform("Jitter");
        if (jitterUniform != null) {
            jitterUniform.set(jitterX, jitterY);
        }

        shader.apply();

        BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
        buffer.addVertex(0.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 1.0F, 0.0F);
        buffer.addVertex(0.0F, 1.0F, 0.0F);
        BufferUploader.draw(buffer.buildOrThrow());

        shader.clear();
    }

    /**
     * One-texel bilinear copy. Used by the MSR2 spatial pass when the upscale factor is small
     * enough that the fused EASU+RCAS sharpening costs more than it is worth.
     */
    public static void drawBlit(ShaderInstance shader, int source, int sourceWidth, int sourceHeight,
                                int outputWidth, int outputHeight) {
        RenderSystem.assertOnRenderThread();
        shader.setSampler("Source", source);
        shader.apply();

        BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
        buffer.addVertex(0.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 1.0F, 0.0F);
        buffer.addVertex(0.0F, 1.0F, 0.0F);
        BufferUploader.draw(buffer.buildOrThrow());

        shader.clear();
    }


    /**
     * Draws one frame generation pass. The caller owns the destination framebuffer
     * and its viewport; this method only binds textures, uploads the pose and submits
     * the full-screen quad.
     */
    public static void drawFrameGen(ShaderInstance shader,
                                    int previousColor, int currentColor,
                                    int previousDepth, int currentDepth,
                                    int motion, int ui, int viewmodel,
                                    Matrix4f previousInverseViewProjection,
                                    Matrix4f currentInverseViewProjection,
                                    Matrix4f previousViewProjection,
                                    Matrix4f intermediateViewProjection,
                                    int mode, float depthThreshold, float t, float motionScale,
                                    boolean motionValid, boolean uiValid,
                                    boolean viewmodelValid, boolean depthValid) {
        RenderSystem.assertOnRenderThread();

        shader.setSampler("PrevColor", previousColor);
        shader.setSampler("CurColor", currentColor);
        shader.setSampler("PrevDepth", previousDepth);
        shader.setSampler("CurDepth", currentDepth);
        shader.setSampler("Motion", motion);
        shader.setSampler("Ui", ui);
        shader.setSampler("Viewmodel", viewmodel);

        setMatrix(shader, "PrevInvVP", previousInverseViewProjection);
        setMatrix(shader, "CurInvVP", currentInverseViewProjection);
        setMatrix(shader, "PrevVP", previousViewProjection);
        setMatrix(shader, "MidVP", intermediateViewProjection);

        Uniform params = shader.getUniform("Params");
        if (params != null) {
            params.set((float) mode, depthThreshold, t, motionScale);
        }
        Uniform valid = shader.getUniform("Valid");
        if (valid != null) {
            valid.set(motionValid ? 1.0F : 0.0F, uiValid ? 1.0F : 0.0F,
                    viewmodelValid ? 1.0F : 0.0F, depthValid ? 1.0F : 0.0F);
        }

        shader.apply();

        BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
        buffer.addVertex(0.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 1.0F, 0.0F);
        buffer.addVertex(0.0F, 1.0F, 0.0F);
        BufferUploader.draw(buffer.buildOrThrow());

        shader.clear();
    }

    private static void setFloat2(ShaderInstance shader, String name, float x, float y) {
        Uniform uniform = shader.getUniform(name);
        if (uniform != null) {
            uniform.set(x, y);
        }
    }

    private static void setFloat3(ShaderInstance shader, String name, float x, float y, float z) {
        Uniform uniform = shader.getUniform(name);
        if (uniform != null) {
            uniform.set(x, y, z);
        }
    }

    private static void setMatrix(ShaderInstance shader, String name, Matrix4f matrix) {
        Uniform uniform = shader.getUniform(name);
        if (uniform != null) {
            uniform.set(matrix);
        }
    }

    /** Common GL state used by every reconstruction pass. */
    public static void beginPassState() {
        GlStateManager._colorMask(true, true, true, false);
        GlStateManager._disableDepthTest();
        GlStateManager._disableBlend();
        GlStateManager._disableScissorTest();
        GlStateManager._disableCull();
        GlStateManager._depthMask(false);
    }

    /** Restores the state the GUI pass expects right after the reconstruction. */
    public static void endPassState() {
        GlStateManager._depthMask(true);
        GlStateManager._colorMask(true, true, true, true);
        // Iris/Sodium leave their own depth compare behind (often GL_GREATER for the reversed
        // depth setup they use internally). Vanilla's GUI assumes the default GL_LEQUAL, so
        // without this reset the hand and every HUD layer fail the depth test against the
        // main target and the screen ends up world-only.
        GlStateManager._depthFunc(org.lwjgl.opengl.GL11C.GL_LEQUAL);
        GlStateManager._enableDepthTest();
        GlStateManager._enableBlend();
    }
}
