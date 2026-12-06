// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import org.lwjgl.opengl.ARBMultiDrawIndirect;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryUtil;

import net.cr512.modernopt.ModernOPT;
import net.cr512.modernopt.config.ModernOptSettings;

/**
 * Batches ModernOPT-owned full-screen draws through multi-draw-indirect.
 *
 * <p>The batcher owns one shared full-screen VAO (a {@code BLIT_SCREEN} position-only quad
 * uploaded once: two triangles, vertices {@code (0,0), (1,0), (1,1)} and
 * {@code (0,0), (1,1), (0,1)}, exactly the triangulation {@code BufferUploader} emits for a
 * {@code QUADS} blit) plus a persistent mapped {@code GL_DRAW_INDIRECT_BUFFER} ring. Callers
 * queue single-quad presents with {@link #addDraw} and submit them with {@link #flush}; every
 * flush saves and restores the VAO, array-buffer, indirect-buffer and program bindings exactly
 * like {@code MotionVectorRenderer} does, and never touches the framebuffer binding, the active
 * texture unit or any image unit, so the surrounding {@code ShaderLibrary} pass state is
 * unaffected.</p>
 *
 * <p>Everything is gated on {@link #isAvailable()}: the {@code multiDiEnabled} config flag
 * (resolved reflectively so this class compiles and falls back to direct draws before the
 * parallel config change lands; a missing method disables the path) and the driver capability
 * ({@code OpenGL43} or {@code GL_ARB_multi_draw_indirect} via
 * {@code org.lwjgl.opengl.GL.getCapabilities()}). When either is off, callers must use the
 * direct {@code ShaderLibrary} draws; behaviour is then unchanged.</p>
 */
public final class IndirectBatcher {

    /** One {@code DrawArraysIndirectCommand}: count, instanceCount, first, baseInstance. */
    private static final int COMMAND_INTS = 4;
    private static final int COMMAND_BYTES = COMMAND_INTS * Integer.BYTES;
    /** Commands queued before an automatic flush. The hot chain submits one quad per pass. */
    private static final int MAX_PENDING = 16;
    /**
     * Ring of command slots in the indirect buffer. A frame submits a handful of single-quad
     * presents, so 256 slots cover dozens of frames and a slot is never overwritten while its
     * draw is still in flight.
     */
    private static final int RING_COMMANDS = 256;
    /** Vertices per full-screen quad (two triangles, matching {@code BufferUploader}'s output). */
    public static final int FULLSCREEN_VERTEX_COUNT = 6;

    /** Cached reflective lookup of {@code ModernOptSettings.multiDiEnabled()} (lands in HY4). */
    private static volatile Method multiDiMethod;
    private static volatile boolean multiDiResolved;

    /** Shared full-screen VAO/VBO, uploaded once per GL context. */
    private static int sharedVao;
    private static int sharedVbo;
    private static boolean sharedReady;
    private static boolean sharedFailed;
    private static boolean loggedFallback;

    private final int[] pendingProgram = new int[MAX_PENDING];
    private final int[] pendingCount = new int[MAX_PENDING];
    private final int[] pendingFirst = new int[MAX_PENDING];
    private final int[] pendingBaseInstance = new int[MAX_PENDING];
    private int pending;

    private int indirectBuffer;
    private IntBuffer mappedCommands;
    private int ringCursor;
    private boolean initFailed;

    public IndirectBatcher() {
    }

    /**
     * True when indirect draws may be used: the {@code multiDiEnabled} config flag is on and
     * the driver exposes multi-draw-indirect. Any failure (including the config method not
     * existing yet) disables the path so callers fall back to direct draws.
     */
    public static boolean isAvailable() {
        return configEnabled() && glSupportsIndirect();
    }

    private static boolean configEnabled() {
        try {
            if (!multiDiResolved) {
                multiDiResolved = true;
                try {
                    multiDiMethod = ModernOptSettings.class.getMethod("multiDiEnabled");
                } catch (NoSuchMethodException missing) {
                    multiDiMethod = null;
                }
            }
            if (multiDiMethod == null) {
                return false;
            }
            Object result = multiDiMethod.invoke(null);
            return result instanceof Boolean enabled ? enabled : false;
        } catch (NoSuchMethodError | ReflectiveOperationException | RuntimeException missing) {
            return false;
        }
    }

    private static boolean glSupportsIndirect() {
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps == null) {
                return false;
            }
            return caps.OpenGL43 || caps.GL_ARB_multi_draw_indirect;
        } catch (Throwable throwable) {
            return false;
        }
    }

    /** Starts a frame. Clears any draws queued but never flushed by the previous frame. */
    public void beginFrame() {
        pending = 0;
        ensureInit();
    }

    /**
     * Ends a frame. Flushes draws a caller queued without flushing (callers are expected to
     * flush before changing the destination framebuffer; this is only a safety net).
     */
    public void endFrame() {
        flush();
    }

    /**
     * Queues one non-indexed draw against the shared full-screen VAO. {@code baseVertex} is
     * folded into {@code first} because {@code DrawArraysIndirectCommand} has no base-vertex
     * field. Automatically flushes when the queue is full.
     */
    public void addDraw(int program, int firstIndex, int indexCount, int baseVertex, int baseInstance) {
        if (pending >= MAX_PENDING && !flush()) {
            pending = 0;
            return;
        }
        if (pending >= MAX_PENDING) {
            pending = 0;
            return;
        }
        pendingProgram[pending] = program;
        pendingCount[pending] = indexCount;
        pendingFirst[pending] = firstIndex + baseVertex;
        pendingBaseInstance[pending] = baseInstance;
        pending++;
    }

    /** Queues one full-screen quad for {@code program}. */
    public void addFullscreenQuad(int program) {
        addDraw(program, 0, FULLSCREEN_VERTEX_COUNT, 0, 0);
    }

    /**
     * Submits every queued draw with {@code glMultiDrawArraysIndirect} (one call per program
     * group) and restores the previous VAO, array-buffer, indirect-buffer and program
     * bindings. Never touches the framebuffer, texture-unit or image-unit state.
     *
     * @return {@code true} when the draws were submitted; {@code false} when the caller must
     *         fall back to direct draws
     */
    public boolean flush() {
        if (pending == 0) {
            return true;
        }
        if (!ensureInit()) {
            pending = 0;
            return false;
        }
        int drawCount = pending;
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevArray = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        int prevIndirect = GL11C.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
        int prevProgram = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        try {
            int startSlot = ringCursor;
            if (startSlot + drawCount > RING_COMMANDS) {
                startSlot = 0;
            }
            if (mappedCommands != null) {
                for (int i = 0; i < drawCount; i++) {
                    int slot = (startSlot + i) * COMMAND_INTS;
                    mappedCommands.put(slot, pendingCount[i]);
                    mappedCommands.put(slot + 1, 1);
                    mappedCommands.put(slot + 2, pendingFirst[i]);
                    mappedCommands.put(slot + 3, pendingBaseInstance[i]);
                }
                GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT);
            } else {
                IntBuffer commands = MemoryUtil.memAllocInt(drawCount * COMMAND_INTS);
                try {
                    for (int i = 0; i < drawCount; i++) {
                        commands.put(pendingCount[i]).put(1).put(pendingFirst[i])
                                .put(pendingBaseInstance[i]);
                    }
                    commands.flip();
                    GL15C.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectBuffer);
                    GL15C.glBufferSubData(GL40.GL_DRAW_INDIRECT_BUFFER,
                            (long) startSlot * COMMAND_BYTES, commands);
                } finally {
                    MemoryUtil.memFree(commands);
                }
            }
            ringCursor = startSlot + drawCount;
            if (ringCursor >= RING_COMMANDS) {
                ringCursor = 0;
            }

            GL15C.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectBuffer);
            GL30C.glBindVertexArray(sharedVao);
            boolean core43 = glCore43();
            int i = 0;
            while (i < drawCount) {
                int program = pendingProgram[i];
                if (program <= 0) {
                    throw new IllegalStateException("indirect draw with no program");
                }
                int runEnd = i + 1;
                while (runEnd < drawCount && pendingProgram[runEnd] == program) {
                    runEnd++;
                }
                GL20C.glUseProgram(program);
                long offset = (long) (startSlot + i) * COMMAND_BYTES;
                int runLength = runEnd - i;
                if (core43) {
                    GL43.glMultiDrawArraysIndirect(GL11C.GL_TRIANGLES, offset, runLength, 0);
                } else {
                    ARBMultiDrawIndirect.glMultiDrawArraysIndirect(
                            GL11C.GL_TRIANGLES, offset, runLength, 0);
                }
                i = runEnd;
            }
            return true;
        } catch (Throwable throwable) {
            logFallbackOnce(throwable);
            return false;
        } finally {
            pending = 0;
            GL20C.glUseProgram(prevProgram);
            GL30C.glBindVertexArray(prevVao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, prevArray);
            GL15C.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, prevIndirect);
        }
    }

    /** Deletes this batcher's indirect buffer. The shared VAO lives until {@link #destroyShared()}. */
    public void destroy() {
        pending = 0;
        if (indirectBuffer != 0) {
            try {
                if (mappedCommands != null) {
                    int prevIndirect = GL11C.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
                    try {
                        GL15C.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectBuffer);
                        GL30C.glUnmapBuffer(GL40.GL_DRAW_INDIRECT_BUFFER);
                    } finally {
                        GL15C.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, prevIndirect);
                    }
                    mappedCommands = null;
                }
                GL15C.glDeleteBuffers(indirectBuffer);
            } catch (Throwable ignored) {
                // The context may already be gone during shutdown.
            }
            indirectBuffer = 0;
        }
        ringCursor = 0;
        initFailed = false;
    }

    /** Deletes the shared full-screen VAO/VBO (resource reload / shutdown). */
    public static void destroyShared() {
        if (sharedVbo != 0) {
            try {
                GL15C.glDeleteBuffers(sharedVbo);
            } catch (Throwable ignored) {
                // The context may already be gone during shutdown.
            }
            sharedVbo = 0;
        }
        if (sharedVao != 0) {
            try {
                GL30C.glDeleteVertexArrays(sharedVao);
            } catch (Throwable ignored) {
                // The context may already be gone during shutdown.
            }
            sharedVao = 0;
        }
        sharedReady = false;
        sharedFailed = false;
    }

    private boolean ensureInit() {
        if (initFailed || sharedFailed) {
            return false;
        }
        if (indirectBuffer == 0) {
            int prevIndirect = 0;
            try {
                prevIndirect = GL11C.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
            } catch (Throwable ignored) {
                // Capability gate already passed; keep going with a best effort.
            }
            try {
                indirectBuffer = GL15C.glGenBuffers();
                GL15C.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectBuffer);
                long size = (long) RING_COMMANDS * COMMAND_BYTES;
                if (glCore44()) {
                    int flags = GL30C.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT
                            | GL44.GL_MAP_COHERENT_BIT;
                    try {
                        GL44.glBufferStorage(GL40.GL_DRAW_INDIRECT_BUFFER, size, flags);
                        ByteBuffer mapped = GL30C.glMapBufferRange(
                                GL40.GL_DRAW_INDIRECT_BUFFER, 0L, size, flags, null);
                        if (mapped != null) {
                            mappedCommands = mapped.order(ByteOrder.nativeOrder()).asIntBuffer();
                        } else {
                            GL15C.glBufferData(GL40.GL_DRAW_INDIRECT_BUFFER, size,
                                    GL15C.GL_DYNAMIC_DRAW);
                        }
                    } catch (Throwable storageFailed) {
                        mappedCommands = null;
                        GL15C.glBufferData(GL40.GL_DRAW_INDIRECT_BUFFER, size,
                                GL15C.GL_DYNAMIC_DRAW);
                    }
                } else {
                    GL15C.glBufferData(GL40.GL_DRAW_INDIRECT_BUFFER, size,
                            GL15C.GL_DYNAMIC_DRAW);
                }
            } catch (Throwable throwable) {
                if (indirectBuffer != 0) {
                    try {
                        GL15C.glDeleteBuffers(indirectBuffer);
                    } catch (Throwable ignored) {
                        // Best effort only.
                    }
                    indirectBuffer = 0;
                }
                mappedCommands = null;
                initFailed = true;
                logFallbackOnce(throwable);
                return false;
            } finally {
                try {
                    GL15C.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, prevIndirect);
                } catch (Throwable ignored) {
                    // Best effort only.
                }
            }
        }
        if (!sharedReady) {
            ensureSharedVao();
        }
        return indirectBuffer != 0 && sharedReady;
    }

    private static void ensureSharedVao() {
        if (sharedReady || sharedFailed) {
            return;
        }
        int prevVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        int prevArray = GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING);
        try {
            sharedVao = GL30C.glGenVertexArrays();
            sharedVbo = GL15C.glGenBuffers();
            GL30C.glBindVertexArray(sharedVao);
            GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, sharedVbo);
            java.nio.FloatBuffer quad = MemoryUtil.memAllocFloat(
                    FULLSCREEN_VERTEX_COUNT * 3);
            try {
                quad.put(0.0F).put(0.0F).put(0.0F);
                quad.put(1.0F).put(0.0F).put(0.0F);
                quad.put(1.0F).put(1.0F).put(0.0F);
                quad.put(0.0F).put(0.0F).put(0.0F);
                quad.put(1.0F).put(1.0F).put(0.0F);
                quad.put(0.0F).put(1.0F).put(0.0F);
                quad.flip();
                GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, quad, GL15C.GL_STATIC_DRAW);
            } finally {
                MemoryUtil.memFree(quad);
            }
            GL20C.glEnableVertexAttribArray(0);
            GL20C.glVertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, 0, 0L);
            sharedReady = true;
        } catch (Throwable throwable) {
            sharedFailed = true;
            logFallbackOnce(throwable);
        } finally {
            try {
                GL30C.glBindVertexArray(prevVao);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, prevArray);
            } catch (Throwable ignored) {
                // Best effort only.
            }
        }
    }

    private static boolean glCore43() {
        try {
            GLCapabilities caps = GL.getCapabilities();
            return caps != null && caps.OpenGL43;
        } catch (Throwable throwable) {
            return false;
        }
    }

    private static boolean glCore44() {
        try {
            GLCapabilities caps = GL.getCapabilities();
            return caps != null && caps.OpenGL44;
        } catch (Throwable throwable) {
            return false;
        }
    }

    private static void logFallbackOnce(Throwable throwable) {
        if (!loggedFallback) {
            loggedFallback = true;
            ModernOPT.LOG.debug("[ModernOPT] indirect draws unavailable, using direct draws",
                    throwable);
        }
    }
}
