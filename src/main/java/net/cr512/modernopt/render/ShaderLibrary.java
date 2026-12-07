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
import org.lwjgl.opengl.ARBMultiDrawIndirect;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL40C;
import org.lwjgl.opengl.GL43C;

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
    /** HiZ depth linearize copy (R32F max pyramid level 0). Null when compilation failed. */
    public final ShaderInstance hizCopy;

    private ShaderLibrary(ShaderInstance bilinear, ShaderInstance nearest,
                          ShaderInstance box, ShaderInstance fxaa, ShaderInstance easu, ShaderInstance rcas,
                          ShaderInstance blit, ShaderInstance lanczos,
                          ShaderInstance msrSpatial, ShaderInstance smaaEdge,
                          ShaderInstance smaaBlend, ShaderInstance smaaNeighborhood,
                          ShaderInstance frameGen, ShaderInstance frameGenDepth,
                          ShaderInstance hizCopy) {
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
        this.hizCopy = hizCopy;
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

        // HiZ depth copy is optional: a failure must leave every other mode working.
        // Like Lanczos/MSR2 spatial, HiZ stays disabled when this does not compile.
        ShaderInstance hizCopy = null;
        try {
            hizCopy = create(resources, "hiz_copy");
        } catch (Throwable throwable) {
            ModernOPT.LOG.error("[ModernOPT] HiZ copy shader failed to compile; HiZ will be unavailable",
                    throwable);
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
                frameGenDepth,
                hizCopy);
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
        if (this.hizCopy != null) {
            this.hizCopy.close();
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

    /** True when the HiZ depth copy pass is linked. */
    public boolean hasHiZ() {
        return isProgram(this.hizCopy);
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

    // TODO merge: private MDI quad submitter duplicated here so this class compiles without
    // DeepSeek's IndirectBatcher (which may not exist yet). If/when IndirectBatcher lands,
    // replace tryDrawMdiQuad with the shared batcher.
    private static int mdiVao;
    private static int mdiVbo;
    private static int mdiIndirect;
    private static boolean mdiReady;
    private static volatile java.lang.reflect.Method multiDiMethod;
    private static volatile boolean multiDiLookupDone;
    private static boolean mdiEngagedLogged;
    private static boolean mdiFallbackLogged;

    private static void logMdiEngagedOnce(boolean core43, int program) {
        try {
            if (mdiEngagedLogged) {
                return;
            }
            mdiEngagedLogged = true;
            ModernOPT.LOG.info("[BENCH][MDI] indirect engaged ({} program {})",
                    core43 ? "GL43" : "ARB", program);
        } catch (Throwable ignored) {
            // Observability only; never throw.
        }
    }

    private static void logMdiFallbackOnce(String reason) {
        try {
            if (mdiFallbackLogged) {
                return;
            }
            mdiFallbackLogged = true;
            ModernOPT.LOG.info("[BENCH][MDI] direct fallback reason={}", reason);
        } catch (Throwable ignored) {
            // Observability only; never throw.
        }
    }

    /**
     * Reflective read of {@code ModernOptSettings.multiDiEnabled()}. Returns {@code false} when
     * HY4 has not added the flag yet, so this class compiles and runs either way.
     */
    private static boolean multiDiEnabledReflective() {
        try {
            java.lang.reflect.Method method = multiDiMethod;
            if (method == null) {
                if (multiDiLookupDone) {
                    return false;
                }
                try {
                    method = ModernOptSettings.class.getMethod("multiDiEnabled");
                } catch (NoSuchMethodException missing) {
                    multiDiLookupDone = true;
                    return false;
                }
                multiDiMethod = method;
                multiDiLookupDone = true;
            }
            return Boolean.TRUE.equals(method.invoke(null));
        } catch (NoSuchMethodError missing) {
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when the driver exposes the multi-draw-indirect entry point (core 4.3 or ARB). */
    private static boolean mdiCapsPresent() {
        try {
            org.lwjgl.opengl.GLCapabilities caps = org.lwjgl.opengl.GL.getCapabilities();
            if (caps == null) {
                return false;
            }
            try {
                if (caps.OpenGL43) {
                    return true;
                }
            } catch (Throwable ignored) {
                // Fall through to the ARB flag.
            }
            try {
                return caps.GL_ARB_multi_draw_indirect;
            } catch (Throwable ignored) {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Lazily creates the private BLIT_SCREEN quad (two triangles over {@code 0..1}, matching the
     * direct path's quad triangulation) plus a one-command indirect buffer.
     */
    private static void ensureMdiBuffers() {
        if (mdiReady
                && GL30C.glIsVertexArray(mdiVao)
                && GL15C.glIsBuffer(mdiVbo)
                && GL15C.glIsBuffer(mdiIndirect)) {
            return;
        }
        mdiReady = false;
        int vao = GL30C.glGenVertexArrays();
        int vbo = GL15C.glGenBuffers();
        int indirect = GL15C.glGenBuffers();
        if (vao == 0 || vbo == 0 || indirect == 0) {
            throw new IllegalStateException("MDI quad objects failed to allocate");
        }
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevArray = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        int prevIndirect = GL11C.glGetInteger(GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING);
        try {
            java.nio.FloatBuffer verts = org.lwjgl.BufferUtils.createFloatBuffer(18);
            verts.put(new float[]{
                    0.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F, 1.0F, 0.0F,
                    1.0F, 1.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F, 0.0F, 0.0F});
            verts.flip();
            // DrawArraysIndirectCommand: count=6, instanceCount=1, first=0, baseInstance=0.
            java.nio.IntBuffer command = org.lwjgl.BufferUtils.createIntBuffer(4);
            command.put(new int[]{6, 1, 0, 0});
            command.flip();
            GL30C.glBindVertexArray(vao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, verts, GL15C.GL_STATIC_DRAW);
            GL20C.glEnableVertexAttribArray(0);
            GL20C.glVertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, 3 * Float.BYTES, 0L);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, indirect);
            GL15C.glBufferData(GL40C.GL_DRAW_INDIRECT_BUFFER, command, GL15C.GL_STATIC_DRAW);
        } finally {
            GL30C.glBindVertexArray(prevVao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, prevArray);
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, prevIndirect);
        }
        mdiVao = vao;
        mdiVbo = vbo;
        mdiIndirect = indirect;
        mdiReady = true;
    }

    /**
     * Persistent fullscreen-quad VAO, always available (unlike MDI, which is gated on
     * the multiDi flag). Replaces the per-pass BufferBuilder upload: the quad never
     * changes, so it is uploaded once and drawn with a single call. Pixel-identical
     * to the direct path (same triangulation as the BLIT_SCREEN quad).
     */
    private static int fastVao;
    private static int fastVbo;
    private static boolean fastReady;
    private static boolean fastFallbackLogged;

    private static void ensureFastQuad() {
        if (fastReady
                && GL30C.glIsVertexArray(fastVao)
                && GL15C.glIsBuffer(fastVbo)) {
            return;
        }
        fastReady = false;
        int vao = GL30C.glGenVertexArrays();
        int vbo = GL15C.glGenBuffers();
        if (vao == 0 || vbo == 0) {
            throw new IllegalStateException("fast quad objects failed to allocate");
        }
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevArray = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        try {
            java.nio.FloatBuffer verts = org.lwjgl.BufferUtils.createFloatBuffer(18);
            verts.put(new float[]{
                    0.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F, 1.0F, 0.0F,
                    1.0F, 1.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F, 0.0F, 0.0F});
            verts.flip();
            GL30C.glBindVertexArray(vao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, vbo);
            GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, verts, GL15C.GL_STATIC_DRAW);
            GL20C.glEnableVertexAttribArray(0);
            GL20C.glVertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, 3 * Float.BYTES, 0L);
        } finally {
            GL30C.glBindVertexArray(prevVao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, prevArray);
        }
        fastVao = vao;
        fastVbo = vbo;
        fastReady = true;
    }

    /**
     * Draws the fullscreen quad from the persistent VAO. The caller must have applied
     * its shader. Returns {@code false} when unavailable so the caller falls back to
     * the BufferBuilder path. Never throws.
     */
    private static boolean tryDrawFastQuad(ShaderInstance shader) {
        int prevVao = 0;
        int prevArray = 0;
        boolean haveState = false;
        try {
            if (shader == null) {
                return false;
            }
            prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
            prevArray = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
            haveState = true;
            try {
                ensureFastQuad();
            } catch (Throwable ignored) {
                return false;
            }
            GL30C.glBindVertexArray(fastVao);
            int position = GL20C.glGetAttribLocation(shader.getId(), "Position");
            if (position < 0) {
                return false;
            }
            if (position != 0) {
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, fastVbo);
                GL20C.glEnableVertexAttribArray(position);
                GL20C.glVertexAttribPointer(position, 3, GL11C.GL_FLOAT, false, 3 * Float.BYTES, 0L);
            }
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 6);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (haveState) {
                try {
                    GL30C.glBindVertexArray(prevVao);
                } catch (Throwable ignored) {
                }
                try {
                    GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, prevArray);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Submits the full-screen quad with {@code glMultiDrawArraysIndirect} (one command).
     * The caller must have applied its shader; this only replaces the
     * BufferBuilder+BufferUploader submit. Returns {@code false} when the indirect path is
     * unavailable so the caller falls back to the exact direct path. Never throws.
     */
    private static boolean tryDrawMdiQuad(ShaderInstance shader) {
        int prevVao = 0;
        int prevArray = 0;
        int prevIndirect = 0;
        int prevActive = 0;
        boolean haveState = false;
        boolean core43ForLog = false;
        int programForLog = -1;
        try {
            if (shader == null) {
                logMdiFallbackOnce("exception");
                return false;
            }
            if (!multiDiEnabledReflective()) {
                logMdiFallbackOnce("disabled");
                return false;
            }
            if (!mdiCapsPresent()) {
                logMdiFallbackOnce("caps");
                return false;
            }
            prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
            prevArray = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
            prevIndirect = GL11C.glGetInteger(GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING);
            prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
            haveState = true;
            try {
                ensureMdiBuffers();
            } catch (Throwable ignored) {
                logMdiFallbackOnce("alloc");
                return false;
            }
            GL30C.glBindVertexArray(mdiVao);
            int position = GL20C.glGetAttribLocation(shader.getId(), "Position");
            if (position < 0) {
                logMdiFallbackOnce("attrib");
                return false;
            }
            if (position != 0) {
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, mdiVbo);
                GL20C.glEnableVertexAttribArray(position);
                GL20C.glVertexAttribPointer(position, 3, GL11C.GL_FLOAT, false, 3 * Float.BYTES, 0L);
            }
            GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, mdiIndirect);
            boolean core43 = false;
            try {
                core43 = org.lwjgl.opengl.GL.getCapabilities().OpenGL43;
            } catch (Throwable ignored) {
                // Use the ARB entry point below.
            }
            if (core43) {
                GL43C.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, 1, 0);
            } else {
                ARBMultiDrawIndirect.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, 0L, 1, 0);
            }
            core43ForLog = core43;
            try {
                programForLog = shader.getId();
            } catch (Throwable ignored) {
                programForLog = -1;
            }
            logMdiEngagedOnce(core43ForLog, programForLog);
            return true;
        } catch (Throwable ignored) {
            logMdiFallbackOnce("exception");
            return false;
        } finally {
            if (haveState) {
                try {
                    GL30C.glBindVertexArray(prevVao);
                } catch (Throwable ignored) {
                    // Restore best-effort; the caller falls back to the direct path.
                }
                try {
                    GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, prevArray);
                } catch (Throwable ignored) {
                    // Restore best-effort; the caller falls back to the direct path.
                }
                try {
                    GL15C.glBindBuffer(GL40C.GL_DRAW_INDIRECT_BUFFER, prevIndirect);
                } catch (Throwable ignored) {
                    // Restore best-effort; the caller falls back to the direct path.
                }
                try {
                    GlStateManager._activeTexture(prevActive);
                } catch (Throwable ignored) {
                    // Restore best-effort; the caller falls back to the direct path.
                }
            }
        }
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

        if (!tryDrawMdiQuad(shader) && !tryDrawFastQuad(shader)) {
            BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                    .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
            buffer.addVertex(0.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 1.0F, 0.0F);
            buffer.addVertex(0.0F, 1.0F, 0.0F);
            BufferUploader.draw(buffer.buildOrThrow());
        }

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

        if (!tryDrawMdiQuad(shader) && !tryDrawFastQuad(shader)) {
            BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                    .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
            buffer.addVertex(0.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 1.0F, 0.0F);
            buffer.addVertex(0.0F, 1.0F, 0.0F);
            BufferUploader.draw(buffer.buildOrThrow());
        }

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

        if (!tryDrawMdiQuad(shader) && !tryDrawFastQuad(shader)) {
            BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                    .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
            buffer.addVertex(0.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 1.0F, 0.0F);
            buffer.addVertex(0.0F, 1.0F, 0.0F);
            BufferUploader.draw(buffer.buildOrThrow());
        }

        shader.clear();
    }

    /**
     * HiZ depth linearize copy: scene depth (non-linear 0..1) to linear 0..1 R32F.
     * NaN/Inf and sky (1.0) map to 1.0. Alpha stays 1.0.
     *
     * @param depthReversed 1.0 when the source uses reversed depth (Iris pack texture:
     *                      1 near, 0 far); 0.0 for standard world-target depth (0 near).
     *                      The shader normalizes to standard before linearizing, so both
     *                      conventions produce the same max-pyramid.
     */
    public static void drawHiZCopy(ShaderInstance shader, int depthTexture,
                                   int sourceWidth, int sourceHeight,
                                   float near, float far, float depthReversed) {
        RenderSystem.assertOnRenderThread();

        shader.setSampler("InputSampler", depthTexture);
        Uniform nearFar = shader.getUniform("NearFar");
        if (nearFar != null) {
            nearFar.set(near, far);
        }
        Uniform reversed = shader.getUniform("DepthReversed");
        if (reversed != null) {
            reversed.set(depthReversed);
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

        if (!tryDrawMdiQuad(shader) && !tryDrawFastQuad(shader)) {
            BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                    .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLIT_SCREEN);
            buffer.addVertex(0.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 0.0F, 0.0F);
            buffer.addVertex(1.0F, 1.0F, 0.0F);
            buffer.addVertex(0.0F, 1.0F, 0.0F);
            BufferUploader.draw(buffer.buildOrThrow());
        }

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
