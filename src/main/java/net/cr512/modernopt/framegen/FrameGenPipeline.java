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
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;

/**
 * Frame generation for ModernOPT.
 *
 * <p>The renderer already produces a native-resolution world image from the
 * scaled target. This pipeline keeps the last two completed world frames, their
 * depth buffers, the MSR2 entity motion vectors and the camera poses. On a
 * generated frame the world pass is skipped entirely: the previous real frame
 * is reprojected into the current camera pose. The first-person hand is
 * rendered into a native layer and composited over the world; the HUD is then
 * drawn directly into that same native frame, so neither layer is ever warped.
 * The result is a cheap presented frame without a second world render.</p>
 *
 * <p>Frame generation intentionally uses the classic world-only presentation
 * path. Whole-window scaling puts the HUD at the internal world resolution, so
 * it cannot provide the native, unwarped UI layer this feature needs.
 * {@link RenderPipeline} therefore forces world-only while frame generation is
 * active; the player's whole-window setting is not written back to disk.</p>
 *
 * <p>All work happens on the render thread and stays on the GPU. No pixels are
 * read back to the CPU.</p>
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
    private static boolean generatedThisFrame;
    private static int frameCounter;
    /** Real frames to render after a camera movement before generating again. */
    private static int motionPauseFrames;

    private static RenderTarget viewmodelTarget;
    /** Native frame the GUI draws into; it already contains world + hand. */
    private static RenderTarget presentTarget;
    private static boolean uiActive;
    private static boolean uiReady;
    private static boolean viewmodelActive;
    private static boolean viewmodelReady;

    private static int dummyTexture;
    private static boolean frameArmed;
    private static long lastRealCaptureNanos;
    private static long lastRealFrameIntervalNanos;
    private static long realFrameStartNanos;
    private static long lastRealRenderNanos;

    private static int lastGeneratedFrames;
    private static int lastEffectiveMultiplier = 1;
    private static double lastGeneratedCostMs;

    private static boolean loggedActive;
    private static boolean loggedFailure;


    private FrameGenPipeline() {
    }

    // ------------------------------------------------------------------
    // Frame lifecycle
    // ------------------------------------------------------------------

    /** Resets per-frame state at the start of a world frame. History survives. */
    public static void beginFrame() {
        if (motionPauseFrames > 0) {
            motionPauseFrames--;
        }
        frameArmed = false;
        generatedThisFrame = false;
        uiActive = false;
        viewmodelActive = false;
        uiReady = false;
        viewmodelReady = false;
        pendingPoseValid = false;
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
     * Decides whether this world frame is generated instead of rendered.
     *
     * <p>One frame in {@code multiplier} is a real world render; the rest are
     * reprojected. The decision is skipped when there is no history, when the
     * native layers are not ready, in menus and below the configured real frame
     * rate floor.</p>
     */
    public static boolean beginGeneratedFrame(Minecraft minecraft) {
        if (minecraft == null || !isRequested() || !shadersReady()
                || validFrames == 0 || presentTarget == null || viewmodelTarget == null) {
            return false;
        }
        if (minecraft.screen != null || minecraft.isPaused() || minecraft.noRender) {
            return false;
        }
        if (minecraft.getWindow().getWidth() != width
                || minecraft.getWindow().getHeight() != height) {
            // A resize invalidates the history and the native layer sizes.
            return false;
        }
        int period = Math.max(2, Math.min(4, ModernOptSettings.frameGenMultiplier()));
        lastEffectiveMultiplier = period;
        frameCounter++;
        if (frameCounter % period == 0) {
            // This is a real world render. The capture at the end of the frame
            // refreshes the history for the generated frames that follow.
            return false;
        }
        if (motionPauseFrames > 0) {
            return false;
        }
        if (!Boolean.getBoolean("modernopt.bench.forceFramegen")
                && lastRealRenderNanos > 0L) {
            double rawRealFps = 1.0e9 / lastRealRenderNanos;
            if (rawRealFps < ModernOptSettings.frameGenMinBaseFps()) {
                // A generated frame after a slow real frame is a stale image, not
                // smoothness. Let the real renderer catch up instead.
                return false;
            }
            // The measured value covers world + upscale; add a margin for the
            // hand/HUD and presentation work that every frame still pays. Only
            // generate when the display can actually show the extra frames: 60
            // real FPS on 60 Hz has no free slot, 60 real FPS on 144 Hz has 2x.
            double displayFps = rawRealFps / 1.10;
            int hz = displayRefreshRate();
            if (displayFps * period > hz) {
                return false;
            }
        }
        // Quality guard: a large camera change between the source and target
        // reveals screen area the previous frame never contained. Fall back to a
        // real frame instead of stretching the source into the gap.
        if (currentSlot >= 0 && minecraft.gameRenderer != null) {
            Camera camera = minecraft.gameRenderer.getMainCamera();
            if (camera != null) {
                Pose last = FRAMES[currentSlot].pose;
                Quaternionf currentRotation = new Quaternionf(camera.rotation());
                double dot = Math.abs(currentRotation.x * last.rotation.x
                        + currentRotation.y * last.rotation.y
                        + currentRotation.z * last.rotation.z
                        + currentRotation.w * last.rotation.w);
                double angle = Math.toDegrees(2.0 * Math.acos(Math.min(1.0, Math.max(0.0, dot))));
                double dx = camera.getPosition().x - last.x;
                double dy = camera.getPosition().y - last.y;
                double dz = camera.getPosition().z - last.z;
                double movedSq = dx * dx + dy * dy + dz * dz;
                if (angle > 0.10D || movedSq > 0.0004D) {
                    return false;
                }
            }
        }
        generatedThisFrame = true;
        frameArmed = true;
        lastGeneratedFrames = 1;
        if (!loggedActive) {
            loggedActive = true;
            ModernOPT.LOG.info("[ModernOPT] frame generation active: {}x, native UI and hand", period);
        }
        return true;
    }

    /** Marks the start of a real world frame, used to measure the real render cost. */
    public static void noteRealFrameStart() {
        realFrameStartNanos = System.nanoTime();
    }

    /**
     * Captures the unjittered camera pose for this frame. Called from
     * {@code RenderPipeline#jitterProjection} before the MSR/MSR2 jitter is applied.
     */
    public static void capturePose(Camera camera, Matrix4f projection) {
        if (camera == null || projection == null || !isRequested()) {
            return;
        }
        if (!generatedThisFrame && !RenderPipeline.frameGenEligible()) {
            return;
        }
        pendingPose.set(camera, projection);
        pendingPoseValid = true;
        if (currentSlot >= 0) {
            Pose last = FRAMES[currentSlot].pose;
            Quaternionf currentRotation = new Quaternionf(camera.rotation());
            double dot = Math.abs(currentRotation.x * last.rotation.x
                    + currentRotation.y * last.rotation.y
                    + currentRotation.z * last.rotation.z
                    + currentRotation.w * last.rotation.w);
            double angle = Math.toDegrees(2.0 * Math.acos(Math.min(1.0, Math.max(0.0, dot))));
            double dx = camera.getPosition().x - last.x;
            double dy = camera.getPosition().y - last.y;
            double dz = camera.getPosition().z - last.z;
            if (angle > 0.05D || dx * dx + dy * dy + dz * dz > 0.000025D) {
                // Panning and walking reveal geometry the previous frame did not
                // contain. Generate only after the camera has been still for a
                // moment; this is the same quality-first policy as FrameGen's
                // pause-above-speed option.
                motionPauseFrames = 20;
            }
        }
    }

    /**
     * Copies the completed native-resolution world colour, its depth and the
     * MSR2 motion vectors into the current history slot. Called from
     * {@code RenderPipeline#finishWorldFrame} after reconstruction and before the
     * hand/HUD passes clear the main depth buffer.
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
        if (!ensureTargets(main.width, main.height) || !ensurePresentTargets(main.width, main.height)) {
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
            if (realFrameStartNanos != 0L) {
                lastRealRenderNanos = Math.max(1L, frame.capturedNanos - realFrameStartNanos);
                realFrameStartNanos = 0L;
            }
            frame.valid = true;
            frame.motionValid = motionTexture > 0;
            currentSlot = nextSlot;
            validFrames = Math.min(2, validFrames + 1);
            if (lastRealCaptureNanos != 0L) {
                lastRealFrameIntervalNanos =
                        Math.max(1L, frame.capturedNanos - lastRealCaptureNanos);
            }
            lastRealCaptureNanos = frame.capturedNanos;
            uiReady = false;
            viewmodelReady = false;
            frameArmed = true;
            generatedThisFrame = false;
            lastGeneratedFrames = 0;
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
            // The copy passes bind their own targets. Restore the main target
            // before RenderPipeline clears its depth and draws the hand/HUD.
            main.bindWrite(true);
        }
    }

    /**
     * Draws the extrapolated world for a generated frame and returns true when
     * the caller must cancel the normal world render.
     */
    public static boolean drawGeneratedWorld(Minecraft minecraft) {
        if (!generatedThisFrame || !pendingPoseValid || currentSlot < 0
                || minecraft == null) {
            return false;
        }
        ShaderLibrary library = library();
        if (library == null || !library.hasFrameGen()) {
            return false;
        }
        Frame current = FRAMES[currentSlot];
        if (current == null || !current.valid) {
            return false;
        }
        Frame previous = validFrames >= 2 ? FRAMES[(currentSlot + 1) & 1] : current;
        RenderTarget main = RenderPipeline.realMainTarget();
        if (main == null || main.width <= 0 || main.height <= 0) {
            return false;
        }
        long start = System.nanoTime();
        if (pendingPoseValid) {
            // The camera pose used for the generated frame can be newer than the
            // one visible when beginGeneratedFrame() ran (the game updates it
            // during the frame). Re-check here before cancelling the world pass.
            Pose last = current.pose;
            Quaternionf targetRotation = new Quaternionf(pendingPose.rotation);
            double dot = Math.abs(targetRotation.x * last.rotation.x
                    + targetRotation.y * last.rotation.y
                    + targetRotation.z * last.rotation.z
                    + targetRotation.w * last.rotation.w);
            double angle = Math.toDegrees(2.0 * Math.acos(Math.min(1.0, Math.max(0.0, dot))));
            double dx = pendingPose.x - last.x;
            double dy = pendingPose.y - last.y;
            double dz = pendingPose.z - last.z;
            if (angle > 0.08D || dx * dx + dy * dy + dz * dz > 0.0004D) {
                // Hold the last real world for this one frame instead of letting
                // a stale decision cancel the world pass into a native render.
                // The next decision is made with the new pose and will be a real
                // frame; this keeps motion guards cheap and free of holes.
                ShaderLibrary.beginPassState();
                try {
                    ShaderLibrary.drawBlit(library.blit, current.color.getColorTextureId(),
                            width, height, main.width, main.height);
                } finally {
                    ShaderLibrary.endPassState();
                }
                GlStateManager._depthMask(true);
                GlStateManager._clearDepth(1.0D);
                GlStateManager._clear(GL11C.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
                GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, main.frameBufferId);
                GL11C.glViewport(0, 0, main.width, main.height);
                lastGeneratedCostMs = (System.nanoTime() - start) / 1_000_000.0;
                return true;
            }
        }

        try {
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, main.frameBufferId);
            GL11C.glViewport(0, 0, main.width, main.height);
            ShaderLibrary.beginPassState();
            try {
                ShaderLibrary.drawFrameGen(library.frameGen,
                        previous.color.getColorTextureId(),
                        current.color.getColorTextureId(),
                        previous.depth.getColorTextureId(),
                        current.depth.getColorTextureId(),
                        current.motionValid ? current.motion.getColorTextureId() : dummyTexture(),
                        dummyTexture(),
                        dummyTexture(),
                        previous.pose.inverseViewProjection,
                        current.pose.inverseViewProjection,
                        previous.pose.viewProjection,
                        pendingPose.viewProjection,
                        1,
                        (float) ModernOptSettings.msr2DepthThreshold(),
                        1.0F,
                        current.motionValid,
                        false,
                        false,
                        true);
            } finally {
                ShaderLibrary.endPassState();
            }
            // The hand and HUD depth-test against the real main target. The
            // generated world has no matching depth buffer, so clear it before
            // the normal hand pass runs.
            GlStateManager._depthMask(true);
            GlStateManager._clearDepth(1.0D);
            GlStateManager._clear(GL11C.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, main.frameBufferId);
            GL11C.glViewport(0, 0, main.width, main.height);
            lastGeneratedCostMs = (System.nanoTime() - start) / 1_000_000.0;
            return true;
        } catch (Throwable throwable) {
            frameArmed = false;
            if (!loggedFailure) {
                loggedFailure = true;
                ModernOPT.logFrameGenFailure("generated world pass failed", throwable);
            }
            return false;
        }
    }

    // ------------------------------------------------------------------
    // UI and viewmodel layers
    // ------------------------------------------------------------------

    /** True when the finished frame should host the GUI pass. */
    public static boolean wantsUiLayer() {
        return frameArmed && presentTarget != null;
    }

    /** True when the first-person hand must be rendered into the separate native layer. */
    public static boolean wantsSeparateHand() {
        return frameArmed && viewmodelTarget != null;
    }

    /**
     * Builds the native frame the GUI draws into: the completed world plus the
     * first-person hand. The HUD is then drawn directly on top by the game, so
     * there is no transparent UI layer to blend and no alpha ambiguity.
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
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, presentTarget.frameBufferId);
        GL11C.glViewport(0, 0, presentTarget.width, presentTarget.height);
        GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        GL11C.glColorMask(true, true, true, true);
        GL11C.glDepthMask(false);
        ShaderLibrary.beginPassState();
        try {
            ShaderLibrary.drawBlit(library.blit, main.getColorTextureId(),
                    main.width, main.height, presentTarget.width, presentTarget.height);
        } finally {
            ShaderLibrary.endPassState();
        }
        if (viewmodelReady && viewmodelTarget != null) {
            blendLayer(library, viewmodelTarget, presentTarget.width, presentTarget.height);
        }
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

    /** Binds and clears the native first-person-hand target. */
    public static boolean beginViewmodelPass() {
        if (!wantsSeparateHand()) {
            return false;
        }
        viewmodelActive = true;
        viewmodelReady = false;
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, viewmodelTarget.frameBufferId);
        GL11C.glViewport(0, 0, viewmodelTarget.width, viewmodelTarget.height);
        GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        GL11C.glColorMask(true, true, true, true);
        GL11C.glDepthMask(true);
        GL11C.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
        GL11C.glClearDepth(1.0D);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
        GlStateManager._disableScissorTest();
        return true;
    }

    /** Restores the main target after the hand was drawn into its own layer. */
    public static void endViewmodelPass() {
        if (!viewmodelActive) {
            return;
        }
        viewmodelActive = false;
        viewmodelReady = true;
        RenderTarget main = RenderPipeline.realMainTarget();
        if (main != null) {
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, main.frameBufferId);
            GL11C.glViewport(0, 0, main.width, main.height);
        }
    }

    // ------------------------------------------------------------------
    // Presentation
    // ------------------------------------------------------------------

    /**
     * Composites the world (real or generated) with the native HUD and hand
     * layers into the back buffer. The vanilla {@code Window#updateDisplay}
     * swap presents it immediately afterwards.
     */
    public static boolean present(Minecraft minecraft) {
        if (minecraft == null || !frameArmed || !shadersReady()
                || currentSlot < 0 || RenderPipeline.wholeWindowActive()) {
            return false;
        }
        Frame current = FRAMES[currentSlot];
        if (current == null || !current.valid) {
            return false;
        }
        RenderTarget main = RenderPipeline.realMainTarget();
        int windowWidth = minecraft.getWindow().getWidth();
        int windowHeight = minecraft.getWindow().getHeight();
        if (main == null || windowWidth <= 0 || windowHeight <= 0) {
            return false;
        }
        ShaderLibrary library = library();
        if (library == null || !library.hasFrameGen()) {
            return false;
        }

        if (!uiReady || presentTarget == null
                || presentTarget.width != windowWidth || presentTarget.height != windowHeight) {
            return false;
        }
        try {
            // The GUI has already drawn the HUD into this target, which also
            // contains the completed world and the native hand.
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            GL11C.glViewport(0, 0, windowWidth, windowHeight);
            ShaderLibrary.beginPassState();
            try {
                ShaderLibrary.drawBlit(library.blit, presentTarget.getColorTextureId(),
                        windowWidth, windowHeight, windowWidth, windowHeight);
            } finally {
                ShaderLibrary.endPassState();
            }
            GlStateManager._glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            return true;
        } catch (Throwable throwable) {
            frameArmed = false;
            if (!loggedFailure) {
                loggedFailure = true;
                ModernOPT.logFrameGenFailure("presentation failed", throwable);
            }
            return false;
        }
    }

    /** Composites one native RGBA layer over the current target. */
    private static void blendLayer(ShaderLibrary library, RenderTarget layer, int width, int height) {
        ShaderLibrary.beginPassState();
        try {
            GlStateManager._enableBlend();
            GlStateManager._blendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA,
                    GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            ShaderLibrary.drawBlit(library.blit, layer.getColorTextureId(),
                    layer.width, layer.height, width, height);
        } finally {
            GlStateManager._disableBlend();
            ShaderLibrary.endPassState();
        }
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

    private static boolean ensurePresentTargets(int targetWidth, int targetHeight) {
        if (viewmodelTarget != null && presentTarget != null
                && viewmodelTarget.width == targetWidth && viewmodelTarget.height == targetHeight
                && presentTarget.width == targetWidth && presentTarget.height == targetHeight) {
            return true;
        }
        destroyPresentTargets();
        try {
            viewmodelTarget = new TextureTarget(targetWidth, targetHeight, true, Minecraft.ON_OSX);
            presentTarget = new TextureTarget(targetWidth, targetHeight, true, Minecraft.ON_OSX);
            viewmodelTarget.setFilterMode(GL11C.GL_LINEAR);
            presentTarget.setFilterMode(GL11C.GL_LINEAR);
            return true;
        } catch (Throwable throwable) {
            destroyPresentTargets();
            if (!loggedFailure) {
                loggedFailure = true;
                ModernOPT.logFrameGenFailure("cannot allocate native viewmodel/present targets", throwable);
            }
            return false;
        }
    }

    private static void copyColor(ShaderLibrary library, RenderTarget source, Frame frame) {
        frame.color.bindWrite(true);
        ShaderLibrary.beginPassState();
        try {
            ShaderLibrary.drawBlit(library.blit, source.getColorTextureId(),
                    source.width, source.height, width, height);
        } finally {
            ShaderLibrary.endPassState();
        }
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

    public static double generatedCostMs() {
        return lastGeneratedCostMs;
    }

    public static long lastRealFrameIntervalNanos() {
        return lastRealFrameIntervalNanos;
    }

    private static int displayRefreshRate() {
        try {
            long monitor = GLFW.glfwGetPrimaryMonitor();
            GLFWVidMode mode = monitor != 0L ? GLFW.glfwGetVideoMode(monitor) : null;
            int rate = mode != null ? mode.refreshRate() : 60;
            return rate > 0 ? rate : 60;
        } catch (Throwable ignored) {
            return 60;
        }
    }

    public static boolean isActive() {
        return frameArmed && shadersReady();
    }

    public static boolean isGeneratedFrame() {
        return generatedThisFrame;
    }

    /** Last composited frame for screenshots, or {@code null} when frame generation is idle. */
    public static RenderTarget presentedFrameTarget() {
        return isRequested() && frameArmed ? presentTarget : null;
    }

    /** Drops the history and every native layer. Safe to call when nothing is allocated. */
    public static void reset() {
        frameArmed = false;
        generatedThisFrame = false;
        pendingPoseValid = false;
        uiReady = false;
        viewmodelReady = false;
        lastRealCaptureNanos = 0L;
        lastRealFrameIntervalNanos = 0L;
        realFrameStartNanos = 0L;
        lastRealRenderNanos = 0L;
        motionPauseFrames = 0;
        frameCounter = 0;
        validFrames = 0;
        currentSlot = -1;
        width = 0;
        height = 0;
        destroyFrames();
        destroyPresentTargets();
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

    private static void destroyPresentTargets() {
        if (viewmodelTarget != null) {
            viewmodelTarget.destroyBuffers();
            viewmodelTarget = null;
        }
        if (presentTarget != null) {
            presentTarget.destroyBuffers();
            presentTarget = null;
        }
        uiActive = false;
        viewmodelActive = false;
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
            depth.setFilterMode(GL11C.GL_LINEAR);
            motion.setFilterMode(GL11C.GL_LINEAR);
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
