// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.framegen;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;

import net.cr512.modernopt.ModernOPT;
import net.cr512.modernopt.config.ModernOptSettings;
import net.cr512.modernopt.render.HalfFloatTarget;
import net.cr512.modernopt.render.RenderPipeline;
import net.cr512.modernopt.render.ShaderLibrary;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;

/**
 * Frame generation for ModernOPT.
 *
 * <p>Every game frame still renders the world normally. The pipeline keeps the
 * two most recent completed world frames, their depth buffers, the MSR2 entity
 * motion vectors and the camera poses. At presentation time it inserts one or
 * more frames between the previous and current real frames by reprojecting both
 * sources to the intermediate camera pose and blending them.</p>
 *
 * <p>The HUD and first-person hand are not interpolated. The real frame is
 * completed exactly as vanilla renders it (world + hand + HUD); generated frames
 * use the current real frame's interface pixels as an overlay, identified by
 * comparing it with the clean world image. This keeps text and the held item
 * stable without a separate transparent UI target.</p>
 *
 * <p>Frame generation follows the active presentation path. In whole-window
 * mode the history is captured at the internal world resolution and the HUD and
 * hand are composited from the current real frame at that scale; the fast scaled
 * path is kept. With whole-window off, the history is native and the HUD/hand
 * stay native, at extra cost below 100 % scale.</p>
 */
public final class FrameGenPipeline {

    /** Two output-resolution history frames: newest real and the one before it. */
    private static final Frame[] FRAMES = {new Frame(), new Frame()};
    private static int currentSlot = -1;
    private static int validFrames;
    private static int width;
    private static int height;

    private static final Pose pendingPose = new Pose();
    private static boolean pendingPoseValid;

    /** Native final frame: world + hand + HUD for the current real frame. */
    private static RenderTarget presentTarget;
    private static boolean uiActive;
    private static boolean uiReady;

    private static int dummyTexture;
    private static boolean frameArmed;

    private static int lastGeneratedFrames;
    private static int lastEffectiveMultiplier = 1;
    private static double smoothedEffectiveMultiplier = 1.0D;
    private static double smoothedDisplayedFps;
    private static double lastGeneratedCostMs;

    private static long lastGameFrameNanos;
    private static double smoothedGameFrameNanos;

    private static long cachedRefreshNanos;
    private static int cachedRefreshRate = 60;

    private static boolean loggedActive;
    private static boolean loggedFailure;

    private static final Matrix4f scratchProjection = new Matrix4f();
    private static final Matrix4f scratchView = new Matrix4f();
    private static final Matrix4f scratchViewProjection = new Matrix4f();
    private static final Quaternionf scratchRotation = new Quaternionf();

    private FrameGenPipeline() {
    }

    // ------------------------------------------------------------------
    // Real-frame lifecycle
    // ------------------------------------------------------------------

    /** Resets per-frame state at the start of a world frame. History survives. */
    public static void beginFrame() {
        long now = System.nanoTime();
        if (lastGameFrameNanos != 0L) {
            long delta = now - lastGameFrameNanos;
            if (delta > 0L && delta < 1_000_000_000L) {
                smoothedGameFrameNanos = smoothedGameFrameNanos == 0.0D
                        ? delta : smoothedGameFrameNanos * 0.85D + delta * 0.15D;
            }
        }
        lastGameFrameNanos = now;
        frameArmed = false;
        uiActive = false;
        uiReady = false;
        pendingPoseValid = false;
    }

    /** Real game frame rate, independent of generated presentations. */
    public static double realFps() {
        return smoothedGameFrameNanos > 0.0D ? 1.0e9 / smoothedGameFrameNanos : 0.0D;
    }

    /**
     * Reported FPS for Minecraft's counter. Sodium Extra, F3 and ModernOPT's
     * overlay all read this value; when frame generation is active it is the
     * presented frame rate, otherwise it is the measured real frame rate.
     */
    public static int reportedFps(int original) {
        if (!isRequested() || !ModernOptSettings.frameGenReportFps() || !isActive()) {
            return original;
        }
        double displayed = smoothedDisplayedFps;
        if (displayed <= 0.0D) {
            double real = realFps();
            if (real <= 0.0D) {
                return original;
            }
            displayed = real * Math.max(1.0D, smoothedEffectiveMultiplier);
        }
        return Math.max(original, (int) Math.round(displayed));
    }

    /** True when the user asked for frame generation and the shaders are available. */
    public static boolean isRequested() {
        return ModernOptSettings.enabled() && ModernOptSettings.frameGenEnabled();
    }

    private static ShaderLibrary library() {
        return RenderPipeline.shaderLibrary();
    }

    private static boolean shadersReady() {
        ShaderLibrary library = library();
        return library != null && library.hasFrameGen();
    }

    /**
     * Captures the unjittered camera pose for this frame. Called from
     * {@code RenderPipeline#jitterProjection} before the MSR2 jitter is applied.
     */
    public static void capturePose(Camera camera, Matrix4f projection) {
        if (camera == null || projection == null || !isRequested()
                || !RenderPipeline.frameGenEligible()) {
            return;
        }
        pendingPose.set(camera, projection);
        pendingPoseValid = true;
    }

    /**
     * Copies the completed native-resolution world colour, its depth and the
     * MSR2 motion vectors into the current history slot. Called from
     * {@code RenderPipeline#finishWorldFrame} after reconstruction and before the
     * hand/HUD passes.
     */
    public static void captureWorld(RenderTarget main, RenderTarget world,
                                    int motionTexture, int motionWidth, int motionHeight) {
        if (!isRequested() || !pendingPoseValid || main == null || world == null) {
            return;
        }
        ShaderLibrary library = library();
        if (library == null || !library.hasFrameGen()) {
            return;
        }
        if (main.width <= 0 || main.height <= 0) {
            return;
        }
        if (world instanceof net.cr512.modernopt.render.ScaledRenderTarget scaledTarget
                && scaledTarget.isMultisampled()) {
            // The colour is resolved but the depth buffer is not; there is no
            // single-sampled scene depth for reprojection.
            return;
        }
        if (!ensureTargets(main.width, main.height) || !ensurePresentTarget(main.width, main.height)) {
            frameArmed = false;
            return;
        }

        int nextSlot = validFrames == 0 ? 0 : (currentSlot + 1) & 1;
        Frame frame = FRAMES[nextSlot];
        try {
            copyColor(library, main, frame);
            if (!copyDepth(library, main, world, frame)) {
                frame.valid = false;
                frameArmed = false;
                return;
            }
            copyMotion(library, frame, motionTexture, motionWidth, motionHeight);
            frame.pose.copyFrom(pendingPose);
            frame.capturedNanos = System.nanoTime();
            frame.valid = true;
            frame.motionValid = motionTexture > 0;
            currentSlot = nextSlot;
            validFrames = Math.min(2, validFrames + 1);
            uiReady = false;
            frameArmed = true;
            if (!loggedActive) {
                loggedActive = true;
                ModernOPT.LOG.info("[ModernOPT] frame generation history {}x{} ({} slots)",
                        width, height, validFrames);
            }
        } catch (Throwable throwable) {
            frame.valid = false;
            frameArmed = false;
            if (!loggedFailure) {
                loggedFailure = true;
                ModernOPT.logFrameGenFailure("capture failed", throwable);
            }
        } finally {
            main.bindWrite(true);
        }
    }

    // ------------------------------------------------------------------
    // GUI frame
    // ------------------------------------------------------------------

    /** True when the finished real frame should host the GUI pass. */
    public static boolean wantsUiLayer() {
        return frameArmed && presentTarget != null;
    }

    /**
     * Copies the finished real frame (world + hand) into the native presentation
     * target; the HUD is then drawn directly on top by the game.
     */
    public static boolean beginUi(Minecraft minecraft) {
        if (!wantsUiLayer()) {
            return false;
        }
        RenderTarget main = RenderPipeline.realMainTarget();
        ShaderLibrary library = library();
        if (main == null || library == null || !library.hasFrameGen()) {
            return false;
        }
        uiActive = true;
        uiReady = false;
        blitColor(main, presentTarget);
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, presentTarget.frameBufferId);
        GL11C.glViewport(0, 0, presentTarget.width, presentTarget.height);
        GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        GL11C.glColorMask(true, true, true, true);
        GL11C.glDepthMask(false);
        GL11C.glDepthMask(true);
        GL11C.glClearDepth(1.0D);
        GL11C.glClear(GL11C.GL_DEPTH_BUFFER_BIT);
        return true;
    }

    /** Keeps the completed frame for presentation and screenshots. */
    public static boolean endUi() {
        if (!uiActive) {
            return false;
        }
        uiActive = false;
        uiReady = true;
        return true;
    }

    /** The native frame used by the GUI pass while it is active. */
    public static RenderTarget activeUiTarget() {
        return uiActive ? presentTarget : null;
    }

    // ------------------------------------------------------------------
    // Interpolation and presentation
    // ------------------------------------------------------------------

    /**
     * Presents the real frame and, when the display has room, interpolates one or
     * more intermediate frames between the previous and current real frame.
     * The real frame is drawn last so Minecraft's own swap presents it.
     */
    public static boolean present(Minecraft minecraft) {
        if (minecraft == null || !frameArmed || !shadersReady() || currentSlot < 0) {
            return false;
        }
        Frame current = FRAMES[currentSlot];
        if (current == null || !current.valid) {
            return false;
        }
        // Whole-window mode redirects Window#getWidth/getHeight to the small internal size.
        // Presentation must still cover the real framebuffer, so use the captured window size.
        int windowWidth = RenderPipeline.realWindowWidth();
        int windowHeight = RenderPipeline.realWindowHeight();
        if (windowWidth <= 0 || windowHeight <= 0) {
            windowWidth = minecraft.getWindow().getWidth();
            windowHeight = minecraft.getWindow().getHeight();
        }
        if (windowWidth <= 0 || windowHeight <= 0) {
            return false;
        }
        boolean wholeWindow = RenderPipeline.wholeWindowActive();
        RenderTarget main = minecraft.getMainRenderTarget();
        if (wholeWindow) {
            if (main == null) {
                return false;
            }
        } else if (presentTarget == null || !uiReady
                || presentTarget.width != windowWidth || presentTarget.height != windowHeight) {
            return false;
        }
        ShaderLibrary library = library();
        if (library == null || !library.hasFrameGen()) {
            return false;
        }
        int uiTexture = wholeWindow
                ? main.getColorTextureId() : presentTarget.getColorTextureId();
        int viewmodelTexture = current.color.getColorTextureId();
        Frame previous = validFrames >= 2 ? FRAMES[(currentSlot + 1) & 1] : current;
        int generated = generatedFrameCount();
        long generatedStart = System.nanoTime();

        try {
            for (int index = 1; index <= generated; index++) {
                float t = index / (float) (generated + 1);
                intermediatePose(previous.pose, current.pose, t);
                drawInterpolated(library, previous, current, t,
                        windowWidth, windowHeight, uiTexture, viewmodelTexture);
                GLFW.glfwSwapBuffers(minecraft.getWindow().getWindow());
            }
            if (!wholeWindow) {
                drawFinal(library, windowWidth, windowHeight);
            }
            double instantMultiplier = generated + 1.0D;
            smoothedEffectiveMultiplier = smoothedEffectiveMultiplier * 0.9D + instantMultiplier * 0.1D;
            lastGeneratedFrames = generated;
            lastEffectiveMultiplier = (int) Math.round(smoothedEffectiveMultiplier);
            double instantDisplayed = realFps() * instantMultiplier;
            smoothedDisplayedFps = smoothedDisplayedFps == 0.0D
                    ? instantDisplayed : smoothedDisplayedFps * 0.9D + instantDisplayed * 0.1D;
            lastGeneratedCostMs = generated > 0
                    ? (System.nanoTime() - generatedStart) / 1_000_000.0 / generated : 0.0;
            // In whole-window mode the real frame is still presented by
            // RenderPipeline.endWholeWindowFrame(). Returning false at this point
            // asks WindowMixin to run that pass after the generated frames.
            return !wholeWindow;
        } catch (Throwable throwable) {
            frameArmed = false;
            if (!loggedFailure) {
                loggedFailure = true;
                ModernOPT.logFrameGenFailure("presentation failed", throwable);
            }
            return false;
        }
    }

    private static void drawInterpolated(ShaderLibrary library, Frame previous, Frame current,
                                         float t, int windowWidth, int windowHeight,
                                         int uiTexture, int viewmodelTexture) {
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        GL11C.glViewport(0, 0, windowWidth, windowHeight);
        ShaderLibrary.beginPassState();
        try {
            ShaderLibrary.drawFrameGen(library.frameGen,
                    previous.color.getColorTextureId(),
                    current.color.getColorTextureId(),
                    previous.depth.getColorTextureId(),
                    current.depth.getColorTextureId(),
                    current.motionValid ? current.motion.getColorTextureId() : dummyTexture(),
                    uiTexture,
                    viewmodelTexture,
                    previous.pose.inverseViewProjection,
                    current.pose.inverseViewProjection,
                    previous.pose.viewProjection,
                    scratchViewProjection,
                    2,
                    (float) ModernOptSettings.msr2DepthThreshold(),
                    t,
                    1.0F,
                    current.motionValid,
                    true,
                    true,
                    true);
        } finally {
            ShaderLibrary.endPassState();
        }
    }

    private static void drawFinal(ShaderLibrary library, int windowWidth, int windowHeight) {
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
        GL11C.glViewport(0, 0, windowWidth, windowHeight);
        blitColor(presentTarget, null);
    }

    private static int generatedFrameCount() {
        int multiplier = Math.max(2, Math.min(4, ModernOptSettings.frameGenMultiplier()));
        int fps = Math.max(1, (int) Math.round(realFps()));
        // Menus, the pause/saving screen and an inactive window should not pay
        // for generated frames; this also keeps world-save screens responsive.
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.screen != null || minecraft.isPaused()
                || !minecraft.isWindowActive()) {
            return 0;
        }
        // Lower bound from settings: never generate below the configured base
        // frame rate. Clamped to [35, ...) so this stays sane even if the
        // config define range changes underneath it.
        int minBaseFps = Math.max(35, ModernOptSettings.frameGenMinBaseFps());
        if (fps < minBaseFps) {
            return 0;
        }
        int hz = displayRefreshRate();
        int freeSlots = Math.max(0, hz / fps - 1);
        int generated = Math.min(multiplier - 1, freeSlots);
        if (Boolean.getBoolean("modernopt.bench.forceFramegen")) {
            generated = multiplier - 1;
        }
        return generated;
    }

    /** Builds the camera pose at fraction {@code t} between two real frames. */
    private static void intermediatePose(Pose previous, Pose current, float t) {
        scratchRotation.set(previous.rotation).slerp(current.rotation, t);
        scratchProjection.set(previous.projection).lerp(current.projection, t);
        float x = (float) (previous.x + (current.x - previous.x) * t);
        float y = (float) (previous.y + (current.y - previous.y) * t);
        float z = (float) (previous.z + (current.z - previous.z) * t);
        scratchView.identity().rotation(scratchRotation.conjugate());
        scratchView.translate(-x, -y, -z);
        scratchViewProjection.set(scratchProjection).mul(scratchView);
    }

    private static int displayRefreshRate() {
        long now = System.nanoTime();
        if (cachedRefreshRate > 0 && now - cachedRefreshNanos < 1_000_000_000L) {
            return cachedRefreshRate;
        }
        try {
            Minecraft minecraft = Minecraft.getInstance();
            long window = minecraft != null ? minecraft.getWindow().getWindow() : 0L;
            long monitor = window != 0L ? GLFW.glfwGetWindowMonitor(window) : 0L;
            if (monitor == 0L && window != 0L) {
                monitor = monitorForWindow(window);
            }
            if (monitor == 0L) {
                monitor = GLFW.glfwGetPrimaryMonitor();
            }
            GLFWVidMode mode = monitor != 0L ? GLFW.glfwGetVideoMode(monitor) : null;
            int rate = mode != null ? mode.refreshRate() : 60;
            cachedRefreshRate = rate > 0 ? rate : 60;
        } catch (Throwable ignored) {
            cachedRefreshRate = 60;
        }
        cachedRefreshNanos = now;
        return cachedRefreshRate;
    }

    /** Finds the monitor under a windowed game so a 144 Hz side screen is not detected as 60 Hz. */
    private static long monitorForWindow(long window) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer x = stack.mallocInt(1);
            IntBuffer y = stack.mallocInt(1);
            IntBuffer width = stack.mallocInt(1);
            IntBuffer height = stack.mallocInt(1);
            GLFW.glfwGetWindowPos(window, x, y);
            GLFW.glfwGetWindowSize(window, width, height);
            int centerX = x.get(0) + width.get(0) / 2;
            int centerY = y.get(0) + height.get(0) / 2;
            PointerBuffer monitors = GLFW.glfwGetMonitors();
            for (int i = 0; i < monitors.limit(); i++) {
                long monitor = monitors.get(i);
                GLFW.glfwGetMonitorPos(monitor, x, y);
                GLFWVidMode mode = GLFW.glfwGetVideoMode(monitor);
                if (mode == null) {
                    continue;
                }
                int monitorX = x.get(0);
                int monitorY = y.get(0);
                if (centerX >= monitorX && centerX < monitorX + mode.width()
                        && centerY >= monitorY && centerY < monitorY + mode.height()) {
                    return monitor;
                }
            }
        } catch (Throwable ignored) {
            // Fall back to the primary monitor.
        }
        return 0L;
    }

    // ------------------------------------------------------------------
    // Targets and copies
    // ------------------------------------------------------------------

    private static boolean ensureTargets(int targetWidth, int targetHeight) {
        if (width == targetWidth && height == targetHeight
                && FRAMES[0].allocated() && FRAMES[1].allocated()) {
            return true;
        }
        destroyFrames();
        try {
            for (Frame frame : FRAMES) {
                frame.allocate(targetWidth, targetHeight);
            }
            width = targetWidth;
            height = targetHeight;
            currentSlot = -1;
            validFrames = 0;
            ModernOPT.LOG.info("[ModernOPT] frame generation history {}x{} (two colour+depth+motion slots)",
                    targetWidth, targetHeight);
            return true;
        } catch (Throwable throwable) {
            destroyFrames();
            if (!loggedFailure) {
                loggedFailure = true;
                ModernOPT.logFrameGenFailure("cannot allocate history targets", throwable);
            }
            return false;
        }
    }

    private static boolean ensurePresentTarget(int targetWidth, int targetHeight) {
        if (presentTarget != null
                && presentTarget.width == targetWidth && presentTarget.height == targetHeight) {
            return true;
        }
        destroyPresentTarget();
        try {
            presentTarget = new TextureTarget(targetWidth, targetHeight, true, Minecraft.ON_OSX);
            presentTarget.setFilterMode(GL11C.GL_LINEAR);
            return true;
        } catch (Throwable throwable) {
            destroyPresentTarget();
            if (!loggedFailure) {
                loggedFailure = true;
                ModernOPT.logFrameGenFailure("cannot allocate native presentation target", throwable);
            }
            return false;
        }
    }

    private static void copyColor(ShaderLibrary library, RenderTarget source, Frame frame) {
        blitColor(source, frame.color);
    }

    /**
     * Full-screen colour copies use the driver blit path instead of a shader. The
     * history targets are written every real frame, so a shader pass here costs
     * more than the generated frame itself when the game already runs near the
     * refresh rate.
     */
    private static void blitColor(RenderTarget source, RenderTarget destination) {
        int drawFramebuffer = destination != null ? destination.frameBufferId : 0;
        GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, source.frameBufferId);
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, drawFramebuffer);
        GL30C.glBlitFramebuffer(0, 0, source.width, source.height,
                0, 0, destination != null ? destination.width : source.width,
                destination != null ? destination.height : source.height,
                GL11C.GL_COLOR_BUFFER_BIT, GL11C.GL_LINEAR);
        // Resynchronise Minecraft's framebuffer cache after the raw read/draw binds above.
        com.mojang.blaze3d.platform.GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
    }

    private static boolean copyDepth(ShaderLibrary library, RenderTarget main,
                                     RenderTarget world, Frame frame) {
        int depthTexture = world.getDepthTextureId();
        int depthWidth = world.width;
        int depthHeight = world.height;
        if (net.cr512.modernopt.compat.IrisCompat.isShaderPackInUse()) {
            int irisDepth = net.cr512.modernopt.compat.IrisCompat.depthTextureId();
            if (irisDepth > 0) {
                depthTexture = irisDepth;
                depthWidth = main.width;
                depthHeight = main.height;
            }
        }
        if (depthTexture <= 0) {
            return false;
        }
        frame.depth.bindWrite(true);
        ShaderLibrary.beginPassState();
        try {
            ShaderLibrary.draw(library.frameGenDepth, depthTexture, depthWidth, depthHeight,
                    width, height, 0.0F, 0.0F);
        } finally {
            ShaderLibrary.endPassState();
        }
        return true;
    }

    private static void copyMotion(ShaderLibrary library, Frame frame,
                                   int motionTexture, int motionWidth, int motionHeight) {
        frame.motion.bindWrite(true);
        if (motionTexture > 0 && motionWidth > 0 && motionHeight > 0) {
            ShaderLibrary.beginPassState();
            try {
                ShaderLibrary.drawBlit(library.blit, motionTexture, motionWidth, motionHeight,
                        width, height);
            } finally {
                ShaderLibrary.endPassState();
            }
        } else {
            GlStateManager._clearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GlStateManager._clear(GL11C.GL_COLOR_BUFFER_BIT, Minecraft.ON_OSX);
        }
    }

    private static int dummyTexture() {
        if (dummyTexture == 0) {
            RenderSystem.assertOnRenderThreadOrInit();
            dummyTexture = GL11C.glGenTextures();
            GlStateManager._bindTexture(dummyTexture);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, 1, 1, 0,
                    GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
            GlStateManager._bindTexture(0);
        }
        return dummyTexture;
    }

    // ------------------------------------------------------------------
    // Diagnostics and cleanup
    // ------------------------------------------------------------------

    public static int generatedFramesLastPresent() {
        return lastGeneratedFrames;
    }

    public static int effectiveMultiplierLastPresent() {
        return lastEffectiveMultiplier;
    }

    /** Smoothed presented frames per real frame; fractional when refresh headroom is partial. */
    public static double effectiveMultiplierAverage() {
        return smoothedEffectiveMultiplier;
    }

    public static double generatedCostMs() {
        return lastGeneratedCostMs;
    }

    public static boolean isActive() {
        return frameArmed && shadersReady();
    }

    /** Last composited real frame for screenshots, or {@code null} when idle. */
    public static RenderTarget presentedFrameTarget() {
        if (!isRequested() || !frameArmed || RenderPipeline.wholeWindowActive()) {
            return null;
        }
        return presentTarget;
    }

    /**
     * Invalidates the history without releasing the large GPU targets. Used for
     * dimension changes, shader reloads and benchmark state changes, where the
     * next frame can reuse the same allocations instead of stalling on a
     * hundred-megabyte destroy/create cycle.
     */
    public static void invalidateHistory() {
        frameArmed = false;
        pendingPoseValid = false;
        uiActive = false;
        uiReady = false;
        lastGameFrameNanos = 0L;
        smoothedGameFrameNanos = 0.0D;
        validFrames = 0;
        currentSlot = -1;
        lastGeneratedFrames = 0;
        lastEffectiveMultiplier = 1;
        smoothedEffectiveMultiplier = 1.0D;
        smoothedDisplayedFps = 0.0D;
    }

    /** Drops the history and the native presentation target. */
    public static void reset() {
        frameArmed = false;
        pendingPoseValid = false;
        uiActive = false;
        uiReady = false;
        lastGameFrameNanos = 0L;
        smoothedGameFrameNanos = 0.0D;
        validFrames = 0;
        currentSlot = -1;
        lastGeneratedFrames = 0;
        lastEffectiveMultiplier = 1;
        smoothedEffectiveMultiplier = 1.0D;
        smoothedDisplayedFps = 0.0D;
        width = 0;
        height = 0;
        destroyFrames();
        destroyPresentTarget();
        if (dummyTexture != 0) {
            GL11C.glDeleteTextures(dummyTexture);
            dummyTexture = 0;
        }
    }

    public static void shutdown() {
        reset();
        loggedActive = false;
        loggedFailure = false;
    }

    private static void destroyFrames() {
        for (Frame frame : FRAMES) {
            frame.destroy();
        }
    }

    private static void destroyPresentTarget() {
        if (presentTarget != null) {
            presentTarget.destroyBuffers();
            presentTarget = null;
        }
        uiActive = false;
    }

    // ------------------------------------------------------------------
    // Nested state
    // ------------------------------------------------------------------

    private static final class Frame {
        private HalfFloatTarget color;
        private HalfFloatTarget depth;
        private HalfFloatTarget motion;
        private final Pose pose = new Pose();
        private boolean valid;
        private boolean motionValid;
        private long capturedNanos;

        private void allocate(int targetWidth, int targetHeight) {
            destroy();
            color = new HalfFloatTarget(targetWidth, targetHeight);
            depth = new HalfFloatTarget(targetWidth, targetHeight);
            motion = new HalfFloatTarget(targetWidth, targetHeight);
            color.setFilterMode(GL11C.GL_LINEAR);
            depth.setFilterMode(GL11C.GL_NEAREST);
            motion.setFilterMode(GL11C.GL_NEAREST);
        }

        private boolean allocated() {
            return color != null && depth != null && motion != null;
        }

        private void destroy() {
            if (color != null) {
                color.destroyBuffers();
                color = null;
            }
            if (depth != null) {
                depth.destroyBuffers();
                depth = null;
            }
            if (motion != null) {
                motion.destroyBuffers();
                motion = null;
            }
            valid = false;
            motionValid = false;
            capturedNanos = 0L;
        }
    }

    private static final class Pose {
        private final Matrix4f projection = new Matrix4f();
        private final Matrix4f viewProjection = new Matrix4f();
        private final Matrix4f inverseViewProjection = new Matrix4f();
        private final Quaternionf rotation = new Quaternionf();
        private double x;
        private double y;
        private double z;

        private void set(Camera camera, Matrix4f projectionIn) {
            projection.set(projectionIn);
            rotation.set(camera.rotation());
            x = camera.getPosition().x;
            y = camera.getPosition().y;
            z = camera.getPosition().z;
            Matrix4f view = new Matrix4f().rotation(new Quaternionf(rotation).conjugate())
                    .translate((float) -x, (float) -y, (float) -z);
            viewProjection.set(projection).mul(view);
            inverseViewProjection.set(viewProjection).invert();
        }

        private void copyFrom(Pose other) {
            projection.set(other.projection);
            viewProjection.set(other.viewProjection);
            inverseViewProjection.set(other.inverseViewProjection);
            rotation.set(other.rotation);
            x = other.x;
            y = other.y;
            z = other.z;
        }
    }
}
