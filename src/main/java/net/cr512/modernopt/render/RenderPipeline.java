// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import net.cr512.modernopt.ModernOPT;
import net.cr512.modernopt.config.ModernOptSettings;
import net.cr512.modernopt.config.UpscalerType;
import net.cr512.modernopt.compat.IrisCompat;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.player.LocalPlayer;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraft.world.level.Level;
import net.minecraft.world.entity.Entity;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Drives the whole render scaling pipeline.
 *
 * <p>Frame flow with the mixins attached:</p>
 * <ol>
 *   <li>{@code GameRenderer#renderLevel} HEAD: bind the scaled target and tell
 *       {@code Minecraft#getMainRenderTarget} to answer with it, so the world, entities,
 *       particles, clouds and post effects all land in the smaller/larger image.</li>
 *   <li>Right before {@code LevelRenderer#renderLevel}: for MSR2, offset the projection matrix
 *       by a sub-pixel R2 jitter and remember the camera pose.</li>
 *   <li>Right before the hand pass: finish the MSR2 chain into the real main target, so the
 *       depth buffer is still available for reprojection and the hand is rendered natively.</li>
 *   <li>{@code GameRenderer#render} right before {@code Gui#render}: the remaining filters
 *       resolve MSAA if needed, run the reconstruction filter into the real main target and
 *       bind it again, so the HUD and screens stay at native resolution.</li>
 * </ol>
 */
public final class RenderPipeline {

    private static ScaledRenderTarget scaled;
    /** Minimal target used by plain spatial modes (bilinear / nearest / FSR 1). */
    private static FastWorldTarget fastTarget;
    /** Target the current world frame is drawing into (fast or advanced), or {@code null}. */
    private static RenderTarget frameWorldTarget;
    private static boolean fastWorldActive;
    /** Real {@code Minecraft.mainRenderTarget} while the field is pointing at the world target. */
    private static RenderTarget nativeMainTarget;
    private static boolean worldTargetSwapped;
    private static TextureTarget fsrTarget;
    private static TextureTarget fxaaTarget;
    private static TextureTarget smaaColorTarget;
    private static TextureTarget smaaEdgeTarget;
    private static TextureTarget smaaBlendTarget;
    private static ShaderLibrary shaders;
    private static boolean shaderFailure;
    private static boolean frameGenShaderFailed;
    private static boolean worldActive;
    /**
     * Whether the last started world frame actually used the offscreen/scaled target. This stays
     * true through the HUD pass so the overlay can name the pass that produced the visible frame;
     * at 100 % with no AA the pipeline is bypassed and the label must say "native" instead of
     * naming an upscaler that never ran.
     */
    private static boolean lastFrameScaled;

    /** Bench diagnostics helper: true while the world is being rendered into the scaled target. */
    public static boolean worldActive() {
        return worldActive;
    }

    /**
     * True while Iris' shadow pass runs. Used to keep the "main render target" redirect from
     * confusing Iris' own main-bound/phase tracking during shadow rendering.
     */
    private static volatile boolean shadowPassActive;

    public static void setShadowPassActive(boolean active) {
        shadowPassActive = active;
    }

    public static boolean shadowPassActive() {
        return shadowPassActive;
    }
    private static boolean loggedIrisSkip;
    private static boolean irisThisFrame;
    private static boolean lastIris;
    private static boolean loggedFabulousSkip;
    private static int lastWidth = -1;
    private static int lastHeight = -1;

    /** Temporal upscaling state. */
    private static boolean poseCaptured;
    private static boolean loggedProjectionGuard;
    private static Level lastLevel;
    private static UpscalerType lastUpscaler;
    private static int lastUpscalerPercent = -1;
    private static boolean lastUpscalerSsaa;
    private static boolean lastWholeWindowPath;
    private static boolean lastFrameGenPath;

    // Reusable objects to avoid allocations per frame
    private static final Matrix4f currentProjection = new Matrix4f();
    private static final Matrix4f previousProjection = new Matrix4f();
    private static final Matrix4f currentView = new Matrix4f();
    private static final Matrix4f previousView = new Matrix4f();
    private static final Matrix4f inverseProjection = new Matrix4f();
    private static final Matrix4f tempMatrix = new Matrix4f();
    private static final Quaternionf tempQuat = new Quaternionf();
    private static final Vector3f tempVec3 = new Vector3f();
    
    // Cache for inverse projection to avoid recomputation when projection unchanged
    private static Matrix4f cachedProjection = null;
    private static Matrix4f cachedInverseProjection = null;
    private static double currentCameraX;
    private static double currentCameraY;
    private static double currentCameraZ;
    private static double previousCameraX;
    private static double previousCameraY;
    private static double previousCameraZ;
    private static float jitterX;
    private static float jitterY;
    private static int jitterIndex;

    // R2 (Sobol) jitter sequence - better distribution than Halton, less clustering
    private static final float[][] R2_JITTER = new float[64][2];

    // MSR2 state
    private static boolean msr2ThisFrame;
    /** True only when this frame's MSR2 selection actually runs the temporal compute pass. */
    private static boolean msr2JitterThisFrame;
    private static boolean msr2ActiveThisFrame;
    private static MSR2HistoryTarget msr2History;
    private static HalfFloatTarget msr2CurrentColor;
    private static boolean msrShaderFailure;
    private static boolean msrHistoryValid;
    private static int msrFrameIndex;
    private static MotionVectorRenderer motionVectors;
    private static long motionFrameIndex;
    /** MSR2 entity motion vectors for the current world frame, consumed by frame generation. */
    private static int frameGenMotionTexture;
    private static int frameGenMotionWidth;
    private static int frameGenMotionHeight;
    /**
     * Frames remaining in the MSR2 pre-warm window after a scale/upscaler change. While
     * positive, the frame-start path eagerly (re)allocates every MSR2 target at the current
     * output size (history pair, current-colour buffer, Lanczos table) so the driver-side
     * first-use cost lands here and not in the sampled frames. Counts down in the world-only
     * and whole-window frame-start paths; pixel math is untouched.
     */
    private static int msrWarmupRemaining;
    /** Length of the pre-warm window in frames; small on purpose (allocation, not convergence). */
    private static final int MSR_WARMUP_FRAMES = 3;
    static {
        float phi = 1.324717957244746f; // plastic constant (real root of x^3 = x + 1)
        for (int i = 0; i < 64; i++) {
            float f = (float) i;
            R2_JITTER[i][0] = (0.5f + f * phi) % 1.0f - 0.5f;
            R2_JITTER[i][1] = (0.5f + f * phi * phi) % 1.0f - 0.5f;
        }
    }

    private static int screenshotTextureUnit = -1;
    private static int screenshotTextureId;

    // Cached settings to avoid repeated refresh calls
    private static int cachedRenderScale = -1;
    private static boolean cachedSsaa = false;
    private static boolean cachedFxaa = false;
    private static boolean cachedSmaa = false;
    private static int cachedMsaaSamples = 1;
    private static UpscalerType cachedUpscaler = UpscalerType.FSR1;
    private static int cachedFsrEasuSharpness = 0;
    private static int cachedFsrRcasSharpness = 25;
    private static boolean cachedScaleWholeWindow;
    private static boolean cachedFrameGenEnabled;
    private static boolean loggedFrameGenMsrWorldOnly;
    private static boolean loggedFrameGenWorldOnly;
    private static boolean wholeWindowActive;
    /** True when whole-window uses the split world/UI path with full temporal upscaling. */
    private static boolean wholeWindowTemporalSplit;
    /**
     * True when whole-window renders the HUD into a separate layer instead of the world target.
     * Covers the MSR2 temporal path and every SMAA-enabled spatial path, so the post filter never
     * runs over the HUD.
     */
    private static boolean wholeWindowUiSplit;
    /** Small world target for the current whole-window frame; the UI layer is separate. */
    private static RenderTarget wholeWindowWorldTarget;
    /** Native-resolution output of the whole-window upscaler, presented at the end of the frame. */
    private static TextureTarget wholeWindowOutput;
    private static boolean loggedWholeWindowFallback;
    private static boolean loggedSmaaFailure;
    private static boolean loggedSmaaDepth;
    private static boolean loggedWholeWindowMsr2;
    /** One-shot MSR2 input diagnostics (Iris depth / motion ids); reset with the line above. */
    private static boolean loggedMsrInputs;

    /** MDI-1 batcher for single-quad fullscreen presents; null until first use. */
    private static IndirectBatcher indirectBatcher;
    private static boolean loggedIndirectFallback;

    // MSR2 cached settings
    private static boolean cachedMsrEnabled = false;
    private static double cachedMsrVarianceScale = 2.0;
    private static boolean cachedMsrEdgeAware = true;
    private static int cachedMsrSharpness = 30;
    private static double cachedMsrDepthThreshold = 0.02;
    private static double cachedMsrHistoryWeight = 0.85;

    /** Bench-only diagnostic counter for per-frame GL logging. */
    private static int dbgFrameCounter;

    /**
     * True while the world is being rendered into the scaled target. While set, {@code Window}
     * reports the scaled size, so every subsystem that sizes its own buffers from the window
     * (Iris' post-processing chain, vanilla post effects, helper targets) allocates and draws at
     * the internal resolution instead of the native one. The HUD and the hand stay native.
     */
    private static boolean windowScaled;

    /**
     * Real framebuffer size, captured right before {@link #windowScaled} becomes {@code true}.
     * Once the override is active {@code Window#getWidth()} reports the internal size, so the
     * original values have to be remembered for the stale-viewport check.
     */
    private static int realWindowWidth;
    private static int realWindowHeight;

    /**
     * Set when the world was upscaled and Iris owns the hand pass. Iris draws the first-person
     * hand inside the world pipeline (it cancels vanilla's call), where it ends up in the gbuffer
     * that is then composited at the internal resolution, so at render scales below 100% the hand
     * never reaches the upscaled image. Instead the hand is drawn once more, at native
     * resolution, right where vanilla would have drawn it: after the reconstruction and after the
     * depth buffer of the main target has been cleared.
     */
    private static boolean deferredHandThisFrame;
    /** Benchmark-only override of the native-hand setting; null uses the config. */
    private static Boolean nativeHandOverride;

    /** Benchmark-only override: true keeps the native hand, false scales it with the world. */
    public static void setNativeHandOverride(Boolean value) {
        nativeHandOverride = value;
    }

    private static boolean nativeHand() {
        if (nativeHandOverride != null) {
            return nativeHandOverride;
        }
        if (ModernOptSettings.nativeHand()) {
            return true;
        }
        // Integration contract: the paired pack draws the hand inside its own
        // world pipeline (view-locked geometry, hand-space depth, no temporal AA
        // of its own). Upscaling that with the world smears the hand into
        // transparency, so with the paired pack MSR2 always redraws it natively
        // after the reconstruction instead.
        return IrisCompat.isPairedPackActive();
    }

    /** Whether the deferred native-resolution hand pass should run this frame. */
    public static boolean shouldRenderDeferredHand() {
        return deferredHandThisFrame;
    }

    /** Returns the width {@code Window#getWidth} should report, or {@code -1} for the real one. */
    public static int windowWidthOverride() {
        // In whole-window mode the real main target is the small frame, so Window must describe
        // that frame (not a leftover world target of a different size) or the GUI is laid out for
        // the wrong resolution and the final blit only fills a corner of the window.
        if (wholeWindowActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            return main != null ? main.width : -1;
        }
        RenderTarget target = activeWorldTarget();
        return windowScaled && target != null ? target.viewWidth : -1;
    }
    /** Returns the height {@code Window#getHeight} should report, or {@code -1} for the real one. */
    public static int windowHeightOverride() {
        if (wholeWindowActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            return main != null ? main.height : -1;
        }
        RenderTarget target = activeWorldTarget();
        return windowScaled && target != null ? target.viewHeight : -1;
    }

    /** Target used by the current (or last) world frame. */
    public static RenderTarget activeWorldTarget() {
        if (frameWorldTarget != null) {
            return frameWorldTarget;
        }
        if (fastWorldActive && fastTarget != null) {
            return fastTarget;
        }
        return scaled;
    }

    /** Real framebuffer width, captured when the world frame starts. */
    public static int realWindowWidth() {
        return realWindowWidth;
    }

    /** Real framebuffer height, captured when the world frame starts. */
    public static int realWindowHeight() {
        return realWindowHeight;
    }

    // Compute shader support (GL 4.3+)
    private static boolean computeAvailable = false;
    private static Msr2TemporalCompute msrComputeProgram;
    private static boolean msrComputeFailed;

    // HiZ terrain section culling (terrain sections only: no entities/BE/particles).
    // Uses the previous frame's depth (1-frame lag, like FrameGenPipeline.captureWorld).
    // First frame after invalidate (resize/scale/whole-window switch/lastIris/new level/
    // F3+T/lastUpscaler) has hizValid=0 and culls nothing. Depth sources: world-only
    // scaled/fastTarget single-sample depth (after resolveMsaa); whole-window+Iris
    // IrisCompat.depthTextureId() else small main depth; 2x SSAA depth; never MSAA depth.
    private static HiZTerrainPyramid hizPyramid;
    private static HiZDownsampleCompute hizDownsample;
    private static boolean hizDownsampleFailed;
    private static boolean hizValid;
    private static boolean hizSodiumBypassLogged;
    private static boolean hizSupportLogged;
    private static boolean hizLoggedNoShaders;
    private static Boolean hizSodiumPresent;
    private static int hizTested;
    private static int hizCulled;
    // Temporary bench diagnostics: rejections per gate. No behavior change: every gate keeps
    // its verdict, these only count it. Reset in destroyHiZ, emitted on the [BENCH][HIZ] line.
    private static int hizRejShadow;
    private static int hizRejName;
    private static int hizRejDisabled;
    private static int hizRejInvalid;
    private static int hizRejNoCpu;
    private static int hizRejNoPrev;
    private static int hizRejNoPyramid;
    private static int hizRejNonFinite;
    private static int hizDrawnNear;
    private static int hizDrawnSkyfar;
    private static int hizDrawnVisible;
    /** One-shot verbose trace budget: at most 8 valid-rect verdicts logged per process. */
    private static int hizTraceDone;
    // One-shot copy diagnostics (first valid build per process). Proves the copy quad +
    // downsample dispatches actually executed and the downloaded mip is not blank.
    private static boolean hizCopyLogged;
    private static int hizCopySrcId;
    private static int hizCopySrcW;
    private static int hizCopySrcH;
    private static int hizCopyFboStatus;
    private static int hizCopyDispatches;
    /** Depth convention of the last copy source: 1 = reversed (Iris texture), 0 = standard. */
    private static float hizCopyReversed;
    private static long hizBuildNanos;
    private static int hizBuildFrames;
    /** Last reason HiZ did not cull/build, for the [BENCH][HIZ] line. Never null. */
    private static String hizBypassReason = "uninitialized";
    private static java.nio.FloatBuffer hizCpuPrev;
    private static int hizCpuW;
    private static int hizCpuH;
    private static double hizPrevCamX;
    private static double hizPrevCamY;
    private static double hizPrevCamZ;
    private static final Matrix4f hizPrevViewProj = new Matrix4f();
    private static boolean hizHasPrevViewProj;
    private static final Matrix4f hizCurViewProj = new Matrix4f();
    private static double hizCurCamX;
    private static double hizCurCamY;
    private static double hizCurCamZ;
    private static boolean hizLayerActive;
    private static int hizLastLogTested;
    private static int hizLastLogCulled;
    /**
     * True once the pre-render pose capture ran for the current frame. The post-render build
     * consumes it: a build without a fresh capture culls nothing instead of testing against
     * stale matrices. Set on the GameRenderer path (every mode, Sodium or vanilla), never on
     * the vanilla per-layer path that Sodium merges away.
     */
    private static boolean hizPoseFresh;
    private static net.minecraft.core.BlockPos hizPendingOrigin;
    /**
     * Retained no-op stub for the SelfTest {@code !nohizassist} wiring: the MSR2 HiZ assist was
     * reverted (never built for temporal, never sampled), so the temporal shader always takes
     * the exact pre-assist path and this flag changes nothing. Kept only so the existing
     * wiring keeps compiling; culling never consulted it.
     */
    public static boolean hizAssistMsr = true;

    /** Polyphase Lanczos tables shared with {@code msr_temporal.comp} (129 phases, 6 taps). */
    private static final int LANCZOS_PHASES = 129;
    private static final int LANCZOS_TAPS = 6;
    private static final float[] LANCZOS_WEIGHTS_2 = buildLanczosWeights(2);
    private static final float[] LANCZOS_WEIGHTS_3 = buildLanczosWeights(3);
    private static int lanczosTableTexture;

    private RenderPipeline() {
    }

    /** Internal world resolution, for the overlay and for logging. */
    public static int internalWidth() {
        if (wholeWindowActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            return main != null ? main.width : -1;
        }
        RenderTarget target = activeWorldTarget();
        return target != null ? target.width : -1;
    }

    public static int internalHeight() {
        if (wholeWindowActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            return main != null ? main.height : -1;
        }
        RenderTarget target = activeWorldTarget();
        return target != null ? target.height : -1;
    }

    public static int activeSamples() {
        return fastWorldActive ? 1 : (scaled != null ? scaled.activeSamples() : 1);
    }

    /**
     * Label for the overlay: the upscaler that actually produced the last world frame.
     * Keeps the UI honest when MSR2 fell back to FSR 1 (SSAA or a pass failure).
     */
    public static String activeUpscalerLabel() {
        UpscalerType requested = ModernOptSettings.upscaler();
        if (!lastFrameScaled && !offscreenRequested(requested)) {
            // At 100 % with no AA the world renders straight into the main target. Naming an
            // upscaler here would claim a pass that never ran; this also covers MSR2, whose
            // 100 % path is an intentional passthrough.
            return "native";
        }
        if (ModernOptSettings.ssaa()) {
            // SSAA owns the reconstruction even when MSR2/FSR1 is selected; do not label the
            // box downsample as the temporal upscaler.
            return "SSAA";
        }
        if (requested == UpscalerType.FSR1 || requested == UpscalerType.MSR2) {
            return withLanczos(requested.label());
        }
        return requested.label();
    }

    /** True when the requested settings can use the offscreen target on the next frame. */
    private static boolean offscreenRequested(UpscalerType requested) {
        if (requested == UpscalerType.MSR2
                && ModernOptSettings.renderScalePercent() >= 100
                && !ModernOptSettings.ssaa()
                && !ModernOptSettings.fxaa()
                && !ModernOptSettings.smaa()) {
            // beginWorldFrame short-circuits MSR2 at 100 % only when no post filter needs
            // the off-screen target.
            return false;
        }
        return RenderScaleMath.needsOffscreenPass(ModernOptSettings.renderScalePercent(),
                ModernOptSettings.ssaa(), ModernOptSettings.msaa().samples() > 1,
                ModernOptSettings.fxaa(), ModernOptSettings.smaa());
    }

    /** Shows the shared Lanczos toggle in the overlay and benchmark state label. */
    private static String withLanczos(String label) {
        if (!ModernOptSettings.msr2Lanczos()) {
            return label;
        }
        return label + (ModernOptSettings.msr2Lanczos3() ? " + L3" : " + L2");
    }

    /**
     * Advanced modes still use the call-time redirect so their existing MSAA/FP16/temporal
     * plumbing keeps seeing the scaled target. The fast path never reaches this: its target is
     * installed in the real field instead.
     */
    public static RenderTarget redirectedWorldTarget() {
        if (!worldActive || fastWorldActive) {
            return null;
        }
        return frameWorldTarget;
    }

    /** The target the world should render into, or {@code null} when vanilla rendering is fine. */
    @Deprecated
    public static RenderTarget currentWorldTarget() {
        return redirectedWorldTarget();
    }

    /** Get the current projection matrix (captured during jitterProjection). */
    public static Matrix4f getCurrentProjection() {
        return currentProjection;
    }

    /** Get the current view matrix (captured during jitterProjection). */
    public static Matrix4f getCurrentView() {
        return currentView;
    }

    /**
     * Records one rendered entity for the MSR2 motion-vector buffer.
     *
     * <p>{@code x},{@code y},{@code z} are the camera-relative coordinates Minecraft passes to
     * {@code EntityRenderDispatcher}; the current view matrix is rotation-only, so world
     * coordinates must not be used here.</p>
     */
    public static void recordEntityMotion(Entity entity, double x, double y, double z) {
        if (motionVectors == null || !msr2ThisFrame || shadowPassActive
                || !ModernOptSettings.msr2MotionVectors()) {
            return;
        }
        motionVectors.record(entity, x, y, z, currentView, currentProjection);
    }

    /** Called at the head of {@code GameRenderer#renderLevel}. */
    public static void beginWorldFrame() {
        WorldCpuProfiler.noteWorldFrame();
        WorldCpuProfiler.maybeLog();
        shadowFrameToken++;
        shadowClearWindow = false;
        shadowHoldSkipFrame = false;
        lastFrameScaled = false;
        frameGenMotionTexture = 0;
        frameGenMotionWidth = 0;
        frameGenMotionHeight = 0;
        net.cr512.modernopt.framegen.FrameGenPipeline.beginFrame();
        worldActive = false;
        msr2ThisFrame = false;
        msr2JitterThisFrame = false;
        msr2ActiveThisFrame = false;
        poseCaptured = false;
        // Never let the window-size override leak from a frame that was skipped or aborted:
        // otherwise the next frame reads the *scaled* width back and halves the target again.
        windowScaled = false;
        wholeWindowActive = false;
        wholeWindowTemporalSplit = false;
        wholeWindowUiSplit = false;
        wholeWindowWorldTarget = null;
        frameWorldTarget = null;
        // A previous frame may have been aborted between the field swap and its restore (screen
        // change, exception, cancelled renderLevel). Start from the real target every time.
        restoreMainTarget();

        GpuProfiler.maybeLog();
        RenderStageProfiler.maybeLog();

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.noRender) {
            restoreWindowSizedMainTarget(minecraft);
            resetHistory();
            invalidateHiZ();
            return;
        }

        // A new level invalidates all temporal histories before any frame decision
        // is made; the old world's depth and motion vectors are meaningless. This
        // must run before the whole-window branch returns, otherwise that branch
        // would clear the frame-generation state on every frame.
        if (minecraft.level != lastLevel) {
            lastLevel = minecraft.level;
            net.cr512.modernopt.framegen.FrameGenPipeline.invalidateHistory();
            resetHistory();
            resetMsr2HistoryAndWarmup();
            invalidateHiZ();
            lastUpscaler = null;
            // Do not carry a held shadow map across a dimension/world change.
            shadowHoldResetTargets();
        }

        // Cache settings once per frame
        ModernOptSettings.refresh();
        if (!ModernOptSettings.enabled()) {
            // A whole-window frame may have left the main target small; disabling the mod must
            // restore the real window size instead of leaving the game locked at the old scale.
            restoreWindowSizedMainTarget(minecraft);
            resetHistory();
            invalidateHiZ();
            // Disabled means vanilla shadows (every frame). Keep the stats display honest:
            // the effective interval is stale here (only refreshed on the enabled path).
            shadowStatsInterval = 1.0;
            return;
        }

        // The hold decision is intentionally made only from the update interval and the camera
        // block, checked again at beginLevelRendering after the current camera is installed.
        // World time and entity motion do not force extra redraws: an irregular extra draw makes
        // a held sequence look like flicker, while the interval already refreshes both.

        // Fast settings cache - only refresh when actually changed
        cacheSettings();

        // Whole-window and world-only feed different pixels into the temporal history (the
        // whole-window path includes the hand/HUD). Frame generation also changes what the
        // history contains, so switching either path must not reuse the old accumulation.
        boolean pathChanged = cachedScaleWholeWindow != lastWholeWindowPath
                || cachedFrameGenEnabled != lastFrameGenPath;
        if (pathChanged) {
            lastWholeWindowPath = cachedScaleWholeWindow;
            lastFrameGenPath = cachedFrameGenEnabled;
            resetHistory();
            resetMsr2HistoryAndWarmup();
            invalidateHiZ();
        }

        updateShadowEffectiveInterval();
        // Detection alone does not compile the program: the first switch to MSR2 after launch
        // used to fall through to the spatial fallback until a resource reload. Load it here.
        if (cachedMsrEnabled && computeAvailable && msrComputeProgram == null && !msrComputeFailed) {
            if (minecraft.getResourceManager() instanceof ResourceProvider resources) {
                loadMsrCompute(resources);
            }
        }
        double shadowInterval = shadowEffectiveInterval;
        if (shadowInterval != shadowStatsInterval) {
            boolean wasHolding = shadowStatsInterval > 1.0;
            boolean nowHolding = shadowInterval > 1.0;
            shadowStatsInterval = shadowInterval;
            // A held map and its matrices stay valid across small interval changes. Only reset
            // when entering/leaving the hold, or when no map has been captured yet; otherwise a
            // 0.25-step FPS adjustment would force an unnecessary redraw.
            if (!nowHolding || !wasHolding || !shadowHoldHaveMap) {
                shadowHoldResetTargets();
            }
            if (Boolean.getBoolean("modernopt.bench")) {
                ModernOPT.LOG.info("[BENCH][SHADOW] interval={} fps={} target={}/s dynamic={}",
                        shadowInterval, Math.round(
                                net.cr512.modernopt.framegen.FrameGenPipeline.realFps()),
                        ModernOptSettings.shadowTargetUpdates(),
                        ModernOptSettings.shadowDynamicSkip());
            }
        }
        if (cachedScaleWholeWindow && beginWholeWindowFrame(minecraft)) {
            return;
        }
        restoreWindowSizedMainTarget(minecraft);

        int windowWidth = minecraft.getWindow().getWidth();
        int windowHeight = minecraft.getWindow().getHeight();
        if (windowWidth <= 0 || windowHeight <= 0) {
            resetHistory();
            invalidateHiZ();
            return;
        }

        UpscalerType requested = cachedUpscaler;
        boolean iris = IrisCompat.isShaderPackInUse();
        irisThisFrame = iris;
        if (iris != lastIris) {
            lastIris = iris;
            resetHistory();
            resetMsr2HistoryAndWarmup();
            invalidateHiZ();
        }
        int samples = cachedMsaaSamples;
        if (cachedSsaa) {
            // SSAA supersedes MSAA: the 2x target is already single sampled and downsampled.
            samples = 1;
        }
        if (samples > 1) {
            if (isFabulous(minecraft)) {
                samples = 1;
                if (!loggedFabulousSkip) {
                    loggedFabulousSkip = true;
                    ModernOPT.LOG.info("[ModernOPT] Fabulous graphics mode is on, MSAA is disabled (it needs a single sampled depth buffer)");
                }
            } else if (iris) {
                samples = 1;
                logIrisOnce("MSAA is off while an Iris shader pack is active");
            }
        }
        if (iris) {
            logIrisOnce("shader pack detected, scaling the Iris pipeline as well");
        }

        int[] size = RenderScaleMath.targetSize(windowWidth, windowHeight, cachedRenderScale,
                cachedSsaa, RenderSystem.maxSupportedTextureSize());

        // MSR2's temporal pass needs a single-sampled depth buffer.
        if (cachedMsrEnabled && !cachedSsaa) {
            // Force a single sample for the MSR2 temporal pass.
            samples = 1;
            // At 100% render scale there is nothing to reconstruct: MSR2 must be a pure
            // passthrough here so it can never be slower than native rendering. SSAA is the
            // exception: it deliberately allocates a 2x target even though the scale is 100%.
            if (!cachedFrameGenEnabled && !cachedSsaa && !cachedFxaa && !cachedSmaa
                    && size[0] >= windowWidth && size[1] >= windowHeight) {
                resetHistory();
                resetMsr2History();
                invalidateHiZ();
                rememberUpscalerSettings(requested);
                return;
            }
        }

        boolean useful = size[0] != windowWidth || size[1] != windowHeight || samples > 1
                || cachedFxaa || cachedSmaa || cachedMsrEnabled || cachedFrameGenEnabled;
        if (!useful) {
            resetHistory();
            resetMsr2History();
            invalidateHiZ();
            rememberUpscalerSettings(requested);
            return;
        }

        ensureScaledTarget(size[0], size[1], samples);
        if (scaled == null) {
            resetHistory();
            resetMsr2History();
            invalidateHiZ();
            return;
        }

        // The invalidation only clears the accumulation flags; the output-sized history
        // pair is reused when the size still matches (see resetMsr2History), so invalidation
        // before ensureMSR2HistoryTargets() never destroys a freshly created pair.
        int outputWidth = minecraft.getMainRenderTarget().width;
        int outputHeight = minecraft.getMainRenderTarget().height;
        boolean settingsChanged = requested != lastUpscaler
                || cachedRenderScale != lastUpscalerPercent
                || cachedSsaa != lastUpscalerSsaa;
        if (requested != lastUpscaler) {
            ModernOPT.LOG.info("[ModernOPT] upscaler {} -> {} (Lanczos {})",
                    lastUpscaler, requested,
                    ModernOptSettings.msr2Lanczos() ? "on" : "off");
        }
        rememberUpscalerSettings(requested);
        if (settingsChanged) {
            resetHistory();
            resetMsr2HistoryAndWarmup();
            invalidateHiZ();
        }

        // Initialize MSR2 history targets if needed. The colour/depth history lives at the
        // output resolution (RGBA16F + R16UI), so the temporal pass does not throw away the
        // detail it just accumulated when the spatial pass upsamples. SSAA owns the
        // reconstruction (box downsample), so it must not allocate or run MSR2.
        // The temporal pass also needs compute and a real upscale factor; below ~1.11x (100 %
        // with SMAA/FXAA, 90-99 %) reconstructMsr2() takes the spatial path, so the output-sized
        // history pair would be allocated only to be ignored (and the jitter would never be
        // removed). Gate both on the same predicate.
        boolean msr2Temporal = cachedMsrEnabled && !cachedSsaa && computeAvailable
                && msrComputeProgram != null
                && (float) outputWidth > size[0] * 1.11F
                && (float) outputHeight > size[1] * 1.11F;
        if (cachedMsrEnabled && !cachedSsaa) {
            if (msr2Temporal) {
                ensureMSR2HistoryTargets(outputWidth, outputHeight);
            }
            msr2ThisFrame = true;
            msr2JitterThisFrame = msr2Temporal;
        }
        // Pre-warm window: eagerly allocate every MSR2 target at the current output size so
        // the first-use cost lands here instead of in the sampled frames. Pixel math below
        // is untouched; the temporal gate above still decides whether this frame dispatches.
        primeMsrTargets(outputWidth, outputHeight, msr2Temporal);

        scaled.setLinearFilter(requested != UpscalerType.NEAREST);
        // Plain spatial modes do not need the MSAA/FP16/history plumbing of ScaledRenderTarget.
        // Use the minimal target for those and keep the advanced target dormant as a fallback.
        boolean useFastTarget = !cachedMsrEnabled
                && !cachedSsaa
                && samples == 1
                && !ModernOptSettings.fp16World();
        if (useFastTarget) {
            ensureFastTarget(size[0], size[1]);
            useFastTarget = fastTarget != null;
        }
        RenderTarget worldTarget = useFastTarget ? fastTarget : scaled;
        frameWorldTarget = worldTarget;
        fastWorldActive = useFastTarget;
        if (worldTarget != null) {
            int filterMode = requested != UpscalerType.NEAREST
                    ? GL11C.GL_LINEAR : GL11C.GL_NEAREST;
            if (worldTarget.filterMode != filterMode) {
                worldTarget.setFilterMode(filterMode);
            }
        }
        worldActive = true;
        lastFrameScaled = true;
        motionFrameIndex++;
        if (cachedMsrEnabled && !cachedSsaa && ModernOptSettings.msr2MotionVectors()
                && motionVectors != null && worldTarget != null) {
            motionVectors.beginFrame(motionFrameIndex, worldTarget.width, worldTarget.height);
        }
        if (useFastTarget) {
            // Plain spatial modes: install the small target in the real field. This is the hot
            // path and must not pay for a per-call getter redirect.
            swapMainTarget(minecraft, worldTarget);
        }
        if (worldTarget != null) {
            // The frame-start clear in Minecraft#run targeted the native main target. Clear the
            // small target here so plain rendering and packs that do not cover every pixel both
            // start from a valid colour/depth buffer.
            worldTarget.bindWrite(true);
            GlStateManager._clearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GlStateManager._clear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        }
        realWindowWidth = minecraft.getWindow().getWidth();
        realWindowHeight = minecraft.getWindow().getHeight();
        // Only the advanced path keeps the window override; the fast path leaves the window
        // native and relies on the swapped main target.
        windowScaled = !useFastTarget;
        wholeWindowActive = cachedScaleWholeWindow
                && worldTarget != null
                && (worldTarget.width < realWindowWidth || worldTarget.height < realWindowHeight);
        if (wholeWindowActive && worldTarget != null) {
            // The scaled target *is* this frame's target; one blit at the end of Minecraft#run
            // puts it on the window. Linear filtering keeps the upscale smooth.
            worldTarget.setFilterMode(GL11C.GL_LINEAR);
        }
        GpuProfiler.beginCpuWorld();
        GpuProfiler.begin(GpuProfiler.WORLD);
        if ((++dbgFrameCounter % 240) == 0) {
            ModernOPT.LOG.info("[BENCH][GL] begin {}", debugGlState());
        }

    }
    
    /** Cache settings to avoid repeated field access */
    private static void cacheSettings() {
        cachedRenderScale = ModernOptSettings.renderScalePercent();
        cachedSsaa = ModernOptSettings.ssaa();
        cachedSmaa = ModernOptSettings.smaa();
        cachedFxaa = ModernOptSettings.fxaa() && !cachedSmaa;
        cachedMsaaSamples = ModernOptSettings.msaa().samples();
        cachedUpscaler = ModernOptSettings.upscaler();
        cachedFsrEasuSharpness = ModernOptSettings.fsrEasuSharpness();
        cachedFsrRcasSharpness = ModernOptSettings.fsrRcasSharpness();
        cachedScaleWholeWindow = ModernOptSettings.scaleWholeWindow();
        cachedFrameGenEnabled = ModernOptSettings.frameGenEnabled();
        cachedMsrEnabled = cachedUpscaler == UpscalerType.MSR2;
        boolean frameGenNeedsWorldOnly = cachedSmaa
                || cachedUpscaler == UpscalerType.FSR1
                || cachedUpscaler == UpscalerType.NEAREST
                || cachedMsrEnabled;
        if (cachedFrameGenEnabled && cachedScaleWholeWindow && frameGenNeedsWorldOnly) {
            // The whole-window path presents raw low-resolution frames, while the real frame uses
            // the selected upscaler and/or SMAA. Use the world-only path so generated and real
            // frames share the same reconstruction filter.
            cachedScaleWholeWindow = false;
            if (!loggedFrameGenWorldOnly) {
                loggedFrameGenWorldOnly = true;
                ModernOPT.LOG.info("[ModernOPT] frame generation uses the world-only path "
                        + "with the selected upscaler/post filter so generated frames match");
            }
        }

        // MSR2
        if (cachedFrameGenEnabled && cachedScaleWholeWindow && cachedMsrEnabled
                && IrisCompat.isShaderPackInUse()) {
            // The split MSR2 UI layer has its own native HUD target. Frame
            // generation keeps its proven world-only path there instead of
            // compositing a second UI copy before the temporal reconstruction.
            cachedScaleWholeWindow = false;
            if (!loggedFrameGenMsrWorldOnly) {
                loggedFrameGenMsrWorldOnly = true;
                ModernOPT.LOG.info("[ModernOPT] frame generation uses the world-only path "
                        + "with MSR2 + Iris so the HUD and hand stay native");
            }
        }
        cachedMsrVarianceScale = ModernOptSettings.msr2VarianceScale();
        cachedMsrEdgeAware = ModernOptSettings.msr2EdgeAware();
        cachedMsrSharpness = ModernOptSettings.msr2Sharpness();
        cachedMsrDepthThreshold = ModernOptSettings.msr2DepthThreshold();
        cachedMsrHistoryWeight = ModernOptSettings.msr2HistoryWeight();
        if (cachedMsrEnabled && !computeAvailable) {
            try {
                computeAvailable = org.lwjgl.opengl.GL.getCapabilities().OpenGL43;
                if (computeAvailable) {
                    ModernOPT.LOG.info("[ModernOPT] MSR2: GL 4.3+ compute shaders available");
                } else {
                    ModernOPT.LOG.info("[ModernOPT] MSR2: GL 4.3+ not available, using spatial fallback");
                }
            } catch (Throwable t) {
                computeAvailable = false;
                ModernOPT.LOG.warn("[ModernOPT] MSR2: compute detection failed", t);
            }
        }
    }

    /**
     * HiZ pose capture: stores the current frame's world-to-clip matrix, camera position and
     * near/far for the post-render build step. Called unconditionally from
     * {@link #jitterProjection} (GameRenderer path, pre-world-render), so it runs for every
     * mode and with or without Sodium. Only marks the pose fresh when the result is finite;
     * otherwise the build culls nothing that frame. Never throws.
     */
    private static void hizCapturePose(Camera camera, Matrix4f projection) {
        try {
            if (camera == null || projection == null || !projection.isFinite()) {
                return;
            }
            double cx = camera.getPosition().x;
            double cy = camera.getPosition().y;
            double cz = camera.getPosition().z;
            if (!Double.isFinite(cx) || !Double.isFinite(cy) || !Double.isFinite(cz)) {
                return;
            }
            // World-to-view from the live camera (rotation conjugate + position), then
            // world-to-clip with the unjittered world projection handed to the world pass.
            tempQuat.set(camera.rotation()).conjugate();
            tempMatrix.identity();
            tempMatrix.rotate(tempQuat);
            tempMatrix.translate((float) -cx, (float) -cy, (float) -cz);
            hizCurViewProj.set(projection).mul(tempMatrix);
            if (!hizCurViewProj.isFinite()) {
                return;
            }
            hizCurCamX = cx;
            hizCurCamY = cy;
            hizCurCamZ = cz;
            float[] nearFar = extractNearFar(projection);
            hizLastNear = nearFar[0];
            hizLastFar = nearFar[1];
            hizPoseFresh = true;
        } catch (Throwable ignored) {
            // Fresh flag stays false: the build culls nothing instead of testing stale data.
        }
    }

    /**
     * Applies the MSR2 sub-pixel jitter to the projection matrix that is about to be used by the
     * world pass and records the pose needed for reprojection.
     *
     * <p>Called from the {@code LevelRenderer#renderLevel} call site, i.e. after vanilla applied
     * view bobbing and nausea to the projection. The returned copy is only used by the world
     * pass; the hand pass gets the untouched matrix.</p>
     */
    public static Matrix4f jitterProjection(Matrix4f projection, Camera camera) {
        net.cr512.modernopt.framegen.FrameGenPipeline.capturePose(camera, projection);
        // HiZ pose capture, unconditional: this hook runs pre-LevelRenderer.renderLevel for
        // every mode (world-only + whole-window, Sodium or vanilla), unlike hizBeginLayer
        // which needs the vanilla per-layer path Sodium merges away. The post-render build
        // commits these as the previous frame.
        hizCapturePose(camera, projection);
        RenderTarget source = wholeWindowActive
                ? Minecraft.getInstance().getMainRenderTarget() : scaled;
        if (!msr2JitterThisFrame || source == null) {
            return projection;
        }

        // Capture the MSR2 camera pose for reprojection and jitter.
        tempQuat.set(camera.rotation()).conjugate();
        currentView.set(tempQuat);
        currentProjection.set(projection);
        currentCameraX = camera.getPosition().x;
        currentCameraY = camera.getPosition().y;
        currentCameraZ = camera.getPosition().z;

        if (!isUsableProjection(projection)) {
            resetHistory();
            jitterX = 0.0F;
            jitterY = 0.0F;
            if (!loggedProjectionGuard) {
                loggedProjectionGuard = true;
                ModernOPT.LOG.debug("[ModernOPT] skipping MSR2 on a degenerate projection matrix (first frame)");
            }
            return projection;
        }

        if (irisThisFrame && ModernOptSettings.msr2PackTaa()
                && !net.cr512.modernopt.compat.IrisCompat.isPairedPackActive()) {
            // The pack's temporal AA already resolves sub-pixel detail. Adding MSR2 jitter on
            // top makes both stages compensate the same offset and costs static sharpness.
            // MSR2 supplies jitter only when the user says the pack has TAA disabled.
            // Exception: the paired pack ships no TAA of its own, so MSR2 must jitter
            // even with packTaa left on.
            jitterX = 0.0F;
            jitterY = 0.0F;
            // The pack owns the jitter, but MSR2 still needs the captured pose to accumulate
            // the pack's stable current frame. Without this the temporal path falls back to
            // spatial whenever packTaa is on.
            poseCaptured = true;
            return projection;
        }

        float offsetX;
        float offsetY;
        if (Boolean.getBoolean("modernopt.bench.fixedJitter")) {
            // Audit-only: one known diagonal sub-pixel offset, repeated every frame. This
            // separates the spatial cost of jitter from the temporal variation it creates.
            offsetX = 0.25F;
            offsetY = -0.25F;
        } else {
            int index = jitterIndex;
            jitterIndex = (jitterIndex + 1) & 63; // 64-sample R2 sequence
            offsetX = R2_JITTER[index][0];
            offsetY = R2_JITTER[index][1];
        }
        jitterX = 2.0F * offsetX / source.width;
        jitterY = 2.0F * offsetY / source.height;

        tempMatrix.set(projection);
        // clip.x += jitter * clip.w is equivalent to row0 += jitter * row3; for a perspective
        // matrix row3.z is -1, hence the subtraction of the z coefficients.
        tempMatrix.m20(tempMatrix.m20() - jitterX);
        tempMatrix.m21(tempMatrix.m21() - jitterY);
        RenderSystem.setProjectionMatrix(tempMatrix, VertexSorting.DISTANCE_TO_ORIGIN);
        poseCaptured = true;
        return tempMatrix;
    }

    /**
     * Called right before the vanilla hand pass. Both temporal upscalers have to finish here:
     * the hand pass clears the depth buffer, which the temporal pass still needs, and the hand
     * itself should stay at native resolution. An earlier temporal implementation ran after the
     * hand and therefore read an already-cleared (all-sky) depth buffer.
     */
    public static void finishBeforeHand() {
        if (!worldActive || frameWorldTarget == null) {
            return;
        }
        // Finish for every upscaler. The hand is rendered into whatever target is bound right
        // after this point; letting it run before the reconstruction would draw it into the
        // small target and then overwrite it with the upscaled world (the hand simply
        // disappeared in FSR 1 / bilinear / off modes).
        finishWorldFrame();
    }

    /** Called right before {@code Gui#render}, i.e. after the world and before the HUD. */
    public static void endWorldFrame() {
        finishWorldFrame();
    }

    // ------------------------------------------------------------------
    // Downscaled HUD pass
    // ------------------------------------------------------------------

    private static RenderTarget hudTarget;
    private static boolean hudActive;
    /** True when the last whole-window HUD pass left a valid UI layer to composite. */
    private static boolean wholeWindowUiReady;

    /** True while the HUD is being rendered into the downscaled GUI target. */
    public static boolean hudActive() {
        return hudActive;
    }

    /** The downscaled GUI target while the HUD is being rendered, otherwise {@code null}. */
    public static RenderTarget activeHudTarget() {
        RenderTarget frameGenUi = net.cr512.modernopt.framegen.FrameGenPipeline.activeUiTarget();
        if (frameGenUi != null) {
            return frameGenUi;
        }
        return hudActive ? hudTarget : null;
    }

    /**
     * Redirects the GUI pass into a downscaled target when {@code hudScalePercent} is below 100.
     *
     * <p>A full-frame scaler does the same by making the window report the scaled size for the
     * whole frame. ModernOPT keeps the window native (so the game window and mouse stay untouched)
     * and instead binds a dedicated GUI target of {@code hudScalePercent} of the window; the HUD is
     * laid out in the same GUI units as before and upscaled with the rest of the frame, so it looks
     * identical in size, only softer. Costs one extra textured blit at the end of the frame.</p>
     */
    public static void beginHudFrame(Minecraft minecraft) {
        hudActive = false;
        wholeWindowUiReady = false;
        if (!ModernOptSettings.enabled()) {
            return;
        }
        if (!wholeWindowActive
                && net.cr512.modernopt.framegen.FrameGenPipeline.beginUi(minecraft)) {
            // Frame generation has already composed the native world + hand frame;
            // the GUI now draws the HUD directly into that same frame.
            hudActive = false;
            return;
        }
        if (wholeWindowActive) {
            if (!wholeWindowUiSplit) {
                // Old whole-frame path: the HUD is drawn into the world target and upscaled with
                // it by the spatial chain.
                return;
            }
            // Split path: the world keeps its temporal history (MSR2) or its pre-SMAA image, and
            // the HUD/menus are rendered here with a transparent background and composited over
            // the native world output after the post filter at the end of the frame.
            RenderTarget world = minecraft.getMainRenderTarget();
            if (world == null || world.width <= 0 || world.height <= 0) {
                return;
            }
            int width = world.width;
            int height = world.height;
            try {
                if (hudTarget == null) {
                    hudTarget = new TextureTarget(width, height, true, Minecraft.ON_OSX);
                }
                if (hudTarget.width != width || hudTarget.height != height) {
                    hudTarget.resize(width, height, Minecraft.ON_OSX);
                }
                hudTarget.setFilterMode(GL11C.GL_LINEAR);
            } catch (Throwable throwable) {
                ModernOPT.LOG.warn("[ModernOPT] cannot allocate the {}x{} whole-window UI target",
                        width, height, throwable);
                hudTarget = null;
                return;
            }
            hudTarget.bindWrite(true);
            GlStateManager._colorMask(true, true, true, true);
            GlStateManager._depthMask(true);
            GlStateManager._clearColor(0.0F, 0.0F, 0.0F, 0.0F);
            GlStateManager._clear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT, true);
            hudActive = true;
            GpuProfiler.begin(GpuProfiler.HUD);
            return;
        }
        int percent = Math.max(50, Math.min(100, ModernOptSettings.hudScalePercent()));
        if (percent >= 100) {
            return;
        }
        RenderTarget main = minecraft.getMainRenderTarget();
        if (main == null || main.width <= 0 || main.height <= 0) {
            return;
        }
        int width = Math.max(1, (int) Math.round(main.width * (percent / 100.0)));
        int height = Math.max(1, (int) Math.round(main.height * (percent / 100.0)));
        try {
            if (hudTarget == null) {
                hudTarget = new TextureTarget(width, height, true, Minecraft.ON_OSX);
            }
            if (hudTarget.width != width || hudTarget.height != height) {
                hudTarget.resize(width, height, Minecraft.ON_OSX);
            }
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] cannot allocate the {}x{} HUD target, HUD scaling disabled",
                    width, height, throwable);
            hudTarget = null;
            return;
        }
        hudTarget.bindWrite(true);
        // Transparent clear: the HUD is composited over the already upscaled world.
        GlStateManager._clearColor(0.0F, 0.0F, 0.0F, 0.0F);
        GlStateManager._clear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT, true);
        hudActive = true;
        GpuProfiler.begin(GpuProfiler.HUD);
    }

    /** Composites the downscaled HUD over the world in the real main target. */
    public static void endHudFrame(Minecraft minecraft) {
        if (net.cr512.modernopt.framegen.FrameGenPipeline.endUi()) {
            // The HUD is already in the frame-generation presentation target.
            return;
        }
        if (wholeWindowActive) {
            // Keep the split UI layer for endWholeWindowFrame(); the old whole-frame path draws
            // the HUD directly into the world target and has nothing to save here.
            if (wholeWindowUiSplit && hudActive) {
                hudActive = false;
                wholeWindowUiReady = hudTarget != null;
                GpuProfiler.end(GpuProfiler.HUD);
            }
            return;
        }
        if (!hudActive) {
            return;
        }
        hudActive = false;
        RenderTarget hud = hudTarget;
        RenderTarget main = minecraft.getMainRenderTarget();
        if (hud == null || main == null) {
            GpuProfiler.end(GpuProfiler.HUD);
            return;
        }
        main.bindWrite(true);
        GlStateManager._enableBlend();
        GlStateManager._blendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA,
                GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        hud.blitToScreen(main.width, main.height, false);
        GlStateManager._disableBlend();
        // The composite blit is presentation work for the HUD and belongs in its section.
        GpuProfiler.end(GpuProfiler.HUD);
    }

    /** True while the whole frame (world + HUD) is being rendered into the scaled target. */
    public static boolean wholeWindowActive() {
        return wholeWindowActive;
    }

    /** The target the world renders into, or {@code null} while scaling is inactive. */
    public static RenderTarget scaledTarget() {
        return activeWorldTarget();
    }

    /** Shader library currently in use, for the optional frame generation pass. */
    public static ShaderLibrary shaderLibrary() {
        return shaders;
    }

    /**
     * The real main target field, bypassing the HUD redirection in
     * {@code MinecraftMixin}. Frame generation needs the actual world attachment
     * while the GUI target is being used as the presentation frame.
     */
    public static RenderTarget realMainTarget() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return null;
        }
        return ((net.cr512.modernopt.mixin.MinecraftAccessor) minecraft)
                .modernopt$getMainRenderTargetField();
    }

    /**
     * True when this frame has the ingredients frame generation needs: an
     * off-screen world target and a single-sampled depth buffer. Both the
     * world-only and whole-window presentation paths are supported.
     */
    public static boolean frameGenEligible() {
        if (!worldActive || frameWorldTarget == null) {
            return false;
        }
        return fastWorldActive || scaled == null || !scaled.isMultisampled();
    }

    /** Entity motion vectors produced by MSR2 for the current frame (0 when unavailable). */
    public static int frameGenMotionTexture() {
        return frameGenMotionTexture;
    }

    public static int frameGenMotionWidth() {
        return frameGenMotionWidth;
    }

    public static int frameGenMotionHeight() {
        return frameGenMotionHeight;
    }

    // ------------------------------------------------------------------
    // Shadow map hold (update every N frames)
    // ------------------------------------------------------------------

    private static double shadowHoldCarry;
    private static boolean shadowHoldHaveMap;
    private static int shadowHoldFramebuffer = -1;
    private static int shadowHoldDrawnFrames;
    private static int shadowHoldSkippedFrames;
    private static int shadowHoldForcedCamera;
    private static int shadowHoldForcedTime;
    private static int shadowHoldForcedCaster;
    private static int shadowHoldForceReasons;
    private static double shadowStatsInterval = -1.0;
    /** Cached frames-per-rebuild after applying the FPS-driven mode; stable for one frame. */
    private static double shadowEffectiveInterval = 1.0;
    /** Last interval chosen by the FPS-driven mode; kept across frames for hysteresis. */
    private static double shadowDynamicInterval;
    private static boolean shadowHoldFboWarned;
    private static boolean shadowClearWindow;
    private static boolean shadowClearWindowLogged;
    private static boolean shadowHoldSkipFrame;
    private static long shadowFrameToken;
    private static long shadowDecisionToken = -1L;
    private static boolean shadowProbe;
    private static long shadowHoldBlockX;
    private static long shadowHoldBlockY;
    private static long shadowHoldBlockZ;
    private static boolean shadowHoldForceDraw;
    private static long shadowHoldWorldTime = Long.MIN_VALUE;
    private static double shadowHoldCasterRadius = 128.0;
    private static long shadowHoldCasterSum;
    private static final java.util.Map<Integer, double[]> shadowHoldEntities = new java.util.HashMap<>();

    private static final int SHADOW_FORCE_CAMERA = 1;
    private static final int SHADOW_FORCE_TIME = 2;
    private static final int SHADOW_FORCE_CASTER = 4;

    /**
     * A living caster moving more than this invalidates the held map (blocks, squared). Mobs and
     * players are the casters whose frozen shadows are actually noticeable. Non-living casters
     * (boats, minecarts, ...) use the looser value below so ordinary physics does not force a
     * rebuild every frame.
     */
    private static final double SHADOW_HOLD_LIVING_MOVE_SQ = 0.01;
    private static final double SHADOW_HOLD_OTHER_MOVE_SQ = 0.25;
    /** A large sun/time jump forces a rebuild; normal daylight movement is handled by the interval. */
    private static final long SHADOW_HOLD_TIME_STEP = 40;

    /** Marks the Iris level-start window, where direct shadow-target clears are issued. */
    public static void beginShadowClearWindow() {
        // The frame-start camera check runs before GameRenderer#renderLevel installs the current
        // camera, so it sees the previous frame's position. Check again here, after the camera is
        // current and before the clear decision and the shadow pass are made. A block crossing
        // must force the draw on this frame; otherwise a held map is translated by more than one
        // block for a frame and the shadows visibly jump.
        shadowHoldCheckCameraNow();
        if (shadowDecisionToken != shadowFrameToken) {
            shadowDecisionToken = shadowFrameToken;
            decideShadowFrame();
        }
        shadowClearWindow = true;
        if (Boolean.getBoolean("modernopt.bench") && !shadowClearWindowLogged) {
            shadowClearWindowLogged = true;
            ModernOPT.LOG.info("[BENCH][SHADOWGL] level-start clear window active");
        }
    }

    /**
     * Resolves the manual interval once per frame, or derives it from the measured FPS when the
     * dynamic mode is enabled. The result is quantised to 0.25-frame steps and kept with a small
     * hysteresis: a 0.25 step is only adopted when the current interval is more than 12 % away
     * from the requested rate, so FPS noise at a quantisation boundary cannot flap the map.
     */
    private static void updateShadowEffectiveInterval() {
        double configured = Math.max(1.0, ModernOptSettings.shadowUpdateInterval());
        if (!ModernOptSettings.shadowDynamicSkip()) {
            shadowEffectiveInterval = configured;
            shadowDynamicInterval = 0.0;
            return;
        }
        int fps = Math.max(1, (int) Math.round(
                net.cr512.modernopt.framegen.FrameGenPipeline.realFps()));
        if (fps <= 0) {
            // No measurement yet: keep drawing every frame rather than holding a map for an
            // arbitrary configured interval.
            shadowEffectiveInterval = 1.0;
            return;
        }
        int target = Math.max(1, ModernOptSettings.shadowTargetUpdates());
        double raw = fps / (double) target;
        double clamped = Math.max(1.0, Math.min(20.0, raw));
        double candidate = Math.round(clamped * 4.0) / 4.0;
        if (shadowDynamicInterval <= 0.0) {
            shadowDynamicInterval = candidate;
        } else {
            double currentRate = fps / shadowDynamicInterval;
            double rateError = Math.abs(currentRate - target);
            double tolerance = Math.max(2.0, target * 0.12);
            if (Math.abs(candidate - shadowDynamicInterval) >= 0.5 || rateError > tolerance) {
                shadowDynamicInterval = candidate;
            }
        }
        shadowEffectiveInterval = shadowDynamicInterval;
    }

    /** Effective average frames per shadow rebuild, including the FPS-driven mode. */
    public static double effectiveShadowUpdateInterval() {
        return shadowEffectiveInterval;
    }

    /**
     * Fractional update scheduler. Each frame adds one to a carry and rebuilds when the carry
     * reaches the configured average interval; the surplus is kept for the next frame. An
     * interval of 1.5 therefore produces draw, draw, skip, draw, draw, skip. Integer intervals
     * keep their old every-N-frames cadence.
     */
    private static void decideShadowFrame() {
        double interval = Math.max(1.0, shadowEffectiveInterval);
        // Disabled mod must mean vanilla behaviour: draw every frame. The effective
        // interval is only refreshed on the enabled path, so without this gate a stale
        // default (2.0) would keep holding shadows in OFF runs while enabled states
        // pay full-rate shadows.
        boolean forced = !ModernOptSettings.enabled()
                || !shadowHoldHaveMap || shadowHoldForceDraw || shadowHoldFramebuffer <= 0
                || net.cr512.modernopt.compat.ShadowClearRegistry.holdDisabled()
                || interval <= 1.0;
        double next = shadowHoldCarry + 1.0;
        if (forced) {
            shadowHoldCarry = 0.0;
            shadowHoldSkipFrame = false;
        } else if (next + 1.0e-9 >= interval) {
            shadowHoldCarry = Math.max(0.0, next - interval);
            shadowHoldSkipFrame = false;
        } else {
            shadowHoldCarry = next;
            shadowHoldSkipFrame = true;
        }
    }

    private static void shadowHoldCheckCameraNow() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return;
        }
        net.minecraft.client.Camera camera = minecraft.gameRenderer.getMainCamera();
        if (camera == null) {
            return;
        }
        net.minecraft.world.phys.Vec3 position = camera.getPosition();
        shadowHoldCheckCamera(position.x, position.y, position.z);
    }

    public static void endShadowClearWindow() {
        shadowClearWindow = false;
    }

    public static boolean inShadowClearWindow() {
        return shadowClearWindow;
    }

    /** Enables the shadow-depth readback used by the {@code !pairs} flicker diagnostic. */
    public static void setShadowProbe(boolean enabled) {
        shadowProbe = enabled;
    }

    public static boolean shadowProbeEnabled() {
        return shadowProbe;
    }

    /** Frame-global shadow decision, fixed before the clear passes and the shadow pass run. */
    public static boolean shadowHoldSkipFrame() {
        return shadowHoldSkipFrame;
    }

    /** Camera position of the last frame that actually drew the map. */
    public static void shadowHoldSetCamera(double x, double y, double z) {
        shadowHoldBlockX = (long) Math.floor(x);
        shadowHoldBlockY = (long) Math.floor(y);
        shadowHoldBlockZ = (long) Math.floor(z);
    }

    /**
     * Forces a rebuild when the camera leaves the integer block it occupied when the map was
     * drawn. This is the same conservative rule the held-map idea uses: a sub-block move can be
     * corrected by translating the light matrix, crossing a block boundary is a real change and
     * gets a fresh map. It also bounds the translation to less than one block.
     */
    public static void shadowHoldCheckCamera(double x, double y, double z) {
        if (!shadowHoldHaveMap || effectiveShadowUpdateInterval() <= 1) {
            return;
        }
        long blockX = (long) Math.floor(x);
        long blockY = (long) Math.floor(y);
        long blockZ = (long) Math.floor(z);
        if (blockX != shadowHoldBlockX || blockY != shadowHoldBlockY
                || blockZ != shadowHoldBlockZ) {
            shadowHoldForceDraw = true;
            shadowHoldForceReasons |= SHADOW_FORCE_CAMERA;
            if (Boolean.getBoolean("modernopt.bench")) {
                ModernOPT.LOG.info("[BENCH][SHADOWGL] camera left the drawn block: "
                                + "({},{},{}) -> ({},{},{})",
                        shadowHoldBlockX, shadowHoldBlockY, shadowHoldBlockZ,
                        blockX, blockY, blockZ);
            }
        }
    }

    /** Any sun/time change since the drawn frame requires a fresh shadow map. */
    public static void shadowHoldCheckWorldTime(long worldTime) {
        if (!shadowHoldHaveMap || effectiveShadowUpdateInterval() <= 1) {
            return;
        }
        if (shadowHoldWorldTime != Long.MIN_VALUE && worldTime != shadowHoldWorldTime) {
            long delta = Math.abs(worldTime - shadowHoldWorldTime);
            delta = Math.min(delta, 24000L - Math.min(delta, 24000L));
            if (delta > SHADOW_HOLD_TIME_STEP) {
                shadowHoldForceDraw = true;
                shadowHoldForceReasons |= SHADOW_FORCE_TIME;
            }
        }
    }

    public static void shadowHoldSetWorldTime(long worldTime) {
        shadowHoldWorldTime = worldTime;
    }

    /**
     * Shadow distance from the active pack, in blocks. Iris computes separate terrain and entity
     * culling distances; the entity one is what matters here because only entities are tracked
     * for caster motion. Falls back to 128 when the pack value cannot be read.
     */
    public static void shadowHoldSetCasterRadius(double radius) {
        if (Double.isFinite(radius) && radius >= 16.0) {
            shadowHoldCasterRadius = Math.min(radius, 512.0);
        }
    }

    /** Entities that do not meaningfully contribute to the shadow map and move constantly. */
    private static boolean shadowHoldCountsAsCaster(net.minecraft.world.entity.Entity entity) {
        return !(entity instanceof net.minecraft.world.entity.item.ItemEntity)
                && !(entity instanceof net.minecraft.world.entity.projectile.AbstractArrow)
                && !(entity instanceof net.minecraft.world.entity.ExperienceOrb);
    }

    /** Remembers the casters that were visible when the map was drawn. */
    public static void shadowHoldCaptureEntities(net.minecraft.client.multiplayer.ClientLevel level,
            double cameraX, double cameraY, double cameraZ) {
        shadowHoldEntities.clear();
        shadowHoldCasterSum = 0L;
        if (level == null || effectiveShadowUpdateInterval() <= 1
                || net.cr512.modernopt.compat.ShadowClearRegistry.holdDisabled()) {
            return;
        }
        double radius = shadowHoldCasterRadius;
        double radiusSq = radius * radius;
        long sum = 0L;
        Minecraft minecraft = Minecraft.getInstance();
        try {
            for (net.minecraft.world.entity.Entity entity : level.entitiesForRendering()) {
                if (!entity.isAlive() || !shadowHoldCountsAsCaster(entity)) {
                    continue;
                }
                if (entity == minecraft.player && minecraft.options.getCameraType().isFirstPerson()) {
                    // The local player is not drawn into the shadow map in first person; tracking
                    // its walk would force a redraw on every step for no visual gain.
                    continue;
                }
                double dx = entity.getX() - cameraX;
                double dy = entity.getY() - cameraY;
                double dz = entity.getZ() - cameraZ;
                if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                    shadowHoldEntities.put(entity.getId(),
                            new double[]{entity.getX(), entity.getY(), entity.getZ()});
                    sum += entity.getId();
                }
            }
        } catch (Throwable ignored) {
            // A concurrent entity update only means less precision for one hold window.
        }
        shadowHoldCasterSum = sum;
    }

    /**
     * Detection order matters for a held map:
     * <ol>
     *   <li>a caster entering or leaving the tracked radius changes the signature;</li>
     *   <li>a living caster moving more than 0.1 blocks forces a redraw, because a frozen mob
     *       shadow is the most visible artefact of the held map;</li>
     *   <li>non-living casters (boats, minecarts, ...) use a looser 0.5-block threshold.</li>
     * </ol>
     */
    public static void shadowHoldCheckEntities(net.minecraft.client.multiplayer.ClientLevel level,
            double cameraX, double cameraY, double cameraZ) {
        if (level == null || effectiveShadowUpdateInterval() <= 1
                || net.cr512.modernopt.compat.ShadowClearRegistry.holdDisabled()) {
            return;
        }
        double radius = shadowHoldCasterRadius;
        double radiusSq = radius * radius;
        long sum = 0L;
        int count = 0;
        Minecraft minecraft = Minecraft.getInstance();
        try {
            for (net.minecraft.world.entity.Entity entity : level.entitiesForRendering()) {
                if (!entity.isAlive() || !shadowHoldCountsAsCaster(entity)) {
                    continue;
                }
                if (entity == minecraft.player && minecraft.options.getCameraType().isFirstPerson()) {
                    continue;
                }
                double dx = entity.getX() - cameraX;
                double dy = entity.getY() - cameraY;
                double dz = entity.getZ() - cameraZ;
                if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                    sum += entity.getId();
                    count++;
                }
            }
        } catch (Throwable ignored) {
            return;
        }
        if (count != shadowHoldEntities.size() || sum != shadowHoldCasterSum) {
            shadowHoldForceDraw = true;
            shadowHoldForceReasons |= SHADOW_FORCE_CASTER;
            return;
        }
        for (java.util.Map.Entry<Integer, double[]> entry : shadowHoldEntities.entrySet()) {
            net.minecraft.world.entity.Entity entity = level.getEntity(entry.getKey());
            if (entity == null) {
                continue;
            }
            double[] position = entry.getValue();
            double dx = entity.getX() - position[0];
            double dy = entity.getY() - position[1];
            double dz = entity.getZ() - position[2];
            double limit = entity instanceof net.minecraft.world.entity.LivingEntity
                    ? SHADOW_HOLD_LIVING_MOVE_SQ : SHADOW_HOLD_OTHER_MOVE_SQ;
            if (dx * dx + dy * dy + dz * dz > limit) {
                shadowHoldForceDraw = true;
                shadowHoldForceReasons |= SHADOW_FORCE_CASTER;
                return;
            }
        }
    }

    /** Marks a frame that skipped the shadow pass. */
    public static void shadowHoldNoteSkipped() {
        shadowHoldSkippedFrames++;
    }

    /** Marks a frame that drew the shadow map. */
    public static void shadowHoldNoteDrawn() {
        shadowHoldHaveMap = true;
        shadowHoldForceDraw = false;
        shadowHoldDrawnFrames++;
        if (shadowHoldFramebuffer <= 0 && effectiveShadowUpdateInterval() > 1
                && !shadowHoldFboWarned) {
            shadowHoldFboWarned = true;
            ModernOPT.LOG.warn("[ModernOPT] Iris shadow depth FBO id is unavailable; shadow-map "
                    + "hold is disabled for this session to prevent flicker");
        }
        if ((shadowHoldForceReasons & SHADOW_FORCE_CAMERA) != 0) {
            shadowHoldForcedCamera++;
        }
        if ((shadowHoldForceReasons & SHADOW_FORCE_TIME) != 0) {
            shadowHoldForcedTime++;
        }
        if ((shadowHoldForceReasons & SHADOW_FORCE_CASTER) != 0) {
            shadowHoldForcedCaster++;
        }
        shadowHoldForceReasons = 0;
    }

    /** One shared snapshot for the profiler, the overlay and any future UI. */
    public static ShadowHoldStats shadowHoldStats() {
        int drawn = shadowHoldDrawnFrames;
        int held = shadowHoldSkippedFrames;
        boolean disabled = net.cr512.modernopt.compat.ShadowClearRegistry.holdDisabled();
        double interval = disabled ? 1.0 : (shadowStatsInterval > 0.0
                ? shadowStatsInterval : effectiveShadowUpdateInterval());
        return new ShadowHoldStats(drawn, held, drawn + held, interval,
                shadowHoldForcedCamera, shadowHoldForcedTime, shadowHoldForcedCaster);
    }

    /** Frames that actually redrew the shadow map since the last stats reset. */
    public static int shadowHoldDrawnFrames() {
        return shadowHoldDrawnFrames;
    }

    /** Frames that reused the held shadow map since the last stats reset. */
    public static int shadowHoldSkippedFrames() {
        return shadowHoldSkippedFrames;
    }

    /** Drawn + held frames, i.e. the denominator of the hold ratio. */
    public static int shadowHoldTotalFrames() {
        return shadowHoldDrawnFrames + shadowHoldSkippedFrames;
    }

    /** Fraction of frames that drew the shadow map (1.0 when no sample exists yet). */
    public static double shadowHoldDrawnShare() {
        int total = shadowHoldTotalFrames();
        return total <= 0 ? 1.0 : (double) shadowHoldDrawnFrames / total;
    }

    private static void shadowHoldResetStats() {
        shadowHoldDrawnFrames = 0;
        shadowHoldSkippedFrames = 0;
        shadowHoldForcedCamera = 0;
        shadowHoldForcedTime = 0;
        shadowHoldForcedCaster = 0;
        shadowHoldForceReasons = 0;
    }

    /**
     * Forgets the held map when Iris recreates its shadow targets (pack reload, resolution
     * change). The old framebuffer id and clear passes are no longer valid, so the next frame must
     * rebuild the map.
     */
    public static void shadowHoldResetTargets() {
        shadowHoldCarry = 0.0;
        shadowHoldHaveMap = false;
        shadowHoldForceDraw = false;
        shadowHoldFramebuffer = -1;
        shadowHoldWorldTime = Long.MIN_VALUE;
        shadowHoldCasterSum = 0L;
        shadowHoldResetStats();
        shadowHoldEntities.clear();
    }

    /** GL id of the shadow framebuffer the pack samples, or -1 when unknown. */
    public static int shadowHoldFramebuffer() {
        return shadowHoldFramebuffer;
    }

    public static void shadowHoldSetFramebuffer(int framebuffer) {
        shadowHoldFramebuffer = framebuffer;
    }

    /**
     * Re-draws the first-person hand at native resolution after the world has been upscaled.
     *
     * <p>Called from {@code GameRenderer#renderItemInHand} right where vanilla submits the hand,
     * i.e. with the hand projection, the bobbing pose and the light texture already set up and
     * with the main target bound and its depth buffer freshly cleared. Iris cancels vanilla's own
     * call when a shader pack is active, so this does not draw the hand twice.</p>
     */
    public static void renderDeferredHand(GameRenderer gameRenderer, Camera camera, float partialTick,
            PoseStack poseStack) {
        if (!deferredHandThisFrame) {
            return;
        }
        deferredHandThisFrame = false;
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        if (player == null || camera.getEntity() == null) {
            return;
        }
        if (minecraft.level != null) {
            // The deferred hand runs after the world pass, where the GUI's flat
            // item lighting is still installed. Restore the level lighting the
            // hand was rendered with in vanilla.
            if (minecraft.level.effects().constantAmbientLight()) {
                com.mojang.blaze3d.platform.Lighting.setupNetherLevel();
            } else {
                com.mojang.blaze3d.platform.Lighting.setupLevel();
            }
        }
        com.mojang.blaze3d.vertex.ByteBufferBuilder builder =
                new com.mojang.blaze3d.vertex.ByteBufferBuilder(8192);
        MultiBufferSource.BufferSource buffers = MultiBufferSource.immediate(builder);
        // Iris throws away every vanilla shader while a pack is active, and its hand mixin also
        // cancels the draw unless HandRenderer's solid flag matches the item type. Outside of
        // Iris' own hand pass that test rejects everything, so ModernOPT claims the hand pass
        // here and draws it exactly the way Iris does: solid items first, translucent items next.
        Boolean previousShaders = IrisCompat.setAllowUnknownShaders(true);
        Boolean previousSolid = IrisCompat.setRenderingHandSolid(true);
        try {
            int light = minecraft.getEntityRenderDispatcher().getPackedLightCoords(camera.getEntity(), partialTick);
            gameRenderer.itemInHandRenderer.renderHandsWithItems(partialTick, poseStack, buffers, player, light);
            buffers.endBatch();
            // Iris hides one half of the hand for each pass. Without Iris the same
            // call already rendered both halves, and a second call would draw the
            // hand twice (visible as a darker, doubled viewmodel).
            if (IrisCompat.isShaderPackInUse()) {
                IrisCompat.setRenderingHandSolid(false);
                gameRenderer.itemInHandRenderer.renderHandsWithItems(partialTick, poseStack, buffers, player, light);
                buffers.endBatch();
            }
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] deferred first-person hand failed", throwable);
        } finally {
            builder.close();
            if (previousSolid != null) {
                IrisCompat.setRenderingHandSolid(previousSolid);
            }
            if (previousShaders != null) {
                IrisCompat.setAllowUnknownShaders(previousShaders);
            }
        }
    }

    private static void finishWorldFrame() {
        RenderTarget world = frameWorldTarget;
        if (!worldActive || world == null) {
            return;
        }
        // Close the CPU span before reading the GPU query: a driver-side query wait must not be
        // charged to world submission time.
        GpuProfiler.endCpuWorld();
        GpuProfiler.end(GpuProfiler.WORLD);
        if (!wholeWindowActive) {
            GpuProfiler.begin(GpuProfiler.UPSCALE);
            GpuProfiler.beginCpuUpscale();
        }
        if ((dbgFrameCounter % 240) == 0) {
            ModernOPT.LOG.info("[BENCH][GL] end {}", debugGlState());
        }

        boolean jittered = poseCaptured;

        if (wholeWindowActive) {
            // Capture the clean world before the hand and HUD are drawn. Frame
            // generation uses the small whole-window targets, so it keeps the fast
            // scaled presentation path instead of forcing a native world-only frame.
            if (cachedFrameGenEnabled) {
                net.cr512.modernopt.framegen.FrameGenPipeline.captureWorld(
                        world, world, frameGenMotionTexture,
                        frameGenMotionWidth, frameGenMotionHeight);
            }
            // HiZ uses the previous frame's depth (1-frame lag). Build from the small main
            // now, before the hand/HUD overwrite its depth. Hand/HUD stay untouched.
            try {
                hizBuildFromWholeWindow(world);
            } catch (Throwable ignored) {
            }
            // The whole frame (world + hand + HUD) is still being drawn into the small main
            // target. Reconstruction is deferred to endWholeWindowFrame(), after the HUD has
            // been submitted, so the selected upscaler sees the complete frame instead of being
            // bypassed by a plain window blit.
            worldActive = false;
            restoreProjection(jittered);
            return;
        }

        worldActive = false;
        windowScaled = false;
        // Put the real target back before reading it: reconstruction, the hand and the HUD all
        // have to see the native target, not the small world field.
        restoreMainTarget();
        poseCaptured = false;

        if (msr2ThisFrame) {
            msr2ActiveThisFrame = true;
            msr2ThisFrame = false;
        }

        Minecraft minecraft = Minecraft.getInstance();
        RenderTarget main = minecraft.getMainRenderTarget();
        if (!ensureShaders(minecraft)) {
            restoreProjection(jittered);
            main.bindWrite(true);
            frameWorldTarget = null;
            GpuProfiler.endCpuUpscale();
            GpuProfiler.end(GpuProfiler.UPSCALE);
            return;
        }

        boolean worldReady = false;
        try {
            if (world == scaled && scaled != null) {
                scaled.resolveMsaa();
            }
            // HiZ depth source: scaled/fastTarget depth at internal size (world-only).
            // MSAA is resolved above; never sample the multisampled depth.
            // Uses the previous frame's depth for culling (1-frame lag); hand/HUD untouched
            // because the build runs before reconstruction and the depth clear below.
            try {
                hizBuildFromWorld(world);
            } catch (Throwable ignored) {
            }
            if (msr2ActiveThisFrame) {
                try {
                    reconstructMsr2(main, world);
                } catch (Throwable throwable) {
                    msrShaderFailure = true;
                    // Never leave the MSR2 history FBO / compute program / image units bound:
                    // the spatial fallback below must draw into the real main target.
                    releaseMsrState(main);
                    resetMsr2History();
                    ModernOPT.LOG.error("[ModernOPT] MSR2 pass failed, falling back to spatial", throwable);
                    try {
                        reconstructSpatial(main, world);
                    } catch (Throwable fallbackFailure) {
                        ModernOPT.LOG.error("[ModernOPT] spatial fallback after MSR2 failure also failed",
                                fallbackFailure);
                    }
                }
                msr2ActiveThisFrame = false;
            } else {
                reconstructSpatial(main, world);
            }
            applySmaa(main, world);
            worldReady = true;
        } catch (Throwable throwable) {
            ModernOPT.LOG.error("[ModernOPT] reconstruction failed, falling back to a plain blit", throwable);
            shaderFailure = true;
        } finally {
            restoreProjection(jittered);
            main.bindWrite(true);
            if (worldReady) {
                net.cr512.modernopt.framegen.FrameGenPipeline.captureWorld(
                        main, world, frameGenMotionTexture,
                        frameGenMotionWidth, frameGenMotionHeight);
            }
            // The real main target is only used for the final composite now, so vanilla never
            // clears its depth buffer (its frame-start clear goes to the scaled target). A stale
            // all-zero depth buffer then fails the hand and HUD depth tests: the first-person
            // hand and the entire HUD simply do not appear. Clear it here, after the last
            // reconstruction pass and before the hand/GUI passes run.
            GlStateManager._depthMask(true);
            org.lwjgl.opengl.GL11C.glClearDepth(1.0D);
            org.lwjgl.opengl.GL11C.glClear(org.lwjgl.opengl.GL11C.GL_DEPTH_BUFFER_BIT);
            // World-only mode keeps the native hand: the scaled world has already been
            // reconstructed into the native target here, so there is no scaled target left for
            // Iris' in-world hand. The scaled-hand setting applies to whole-window mode.
            deferredHandThisFrame = irisThisFrame;
            frameWorldTarget = null;
            GpuProfiler.endCpuUpscale();
            GpuProfiler.end(GpuProfiler.UPSCALE);
        }
    }

    private static void restoreProjection(boolean jittered) {
        if (jittered) {
            RenderSystem.setProjectionMatrix(currentProjection, VertexSorting.DISTANCE_TO_ORIGIN);
        }
    }


    /** Spatial reconstruction used by every non-temporal mode, and by the MSR2 fallback. */
    private static void reconstructSpatial(RenderTarget main, RenderTarget source) {
        if (source == null) {
            throw new IllegalStateException("world target is not allocated");
        }
        int outWidth = main.width;
        int outHeight = main.height;
        int sourceTexture = source.getColorTextureId();
        int sourceWidth = source.width;
        int sourceHeight = source.height;

        UpscalerType upscaler = cachedUpscaler;
        float rcasSharpness = (upscaler == UpscalerType.MSR2
                ? cachedMsrSharpness : cachedFsrRcasSharpness) / 100.0F;
        // SMAA owns the post-AA slot when enabled; FXAA is the fallback only.
        boolean fxaa = cachedFxaa && !cachedSmaa;
        ShaderLibrary library = shaders;
        // FSR 1 / MSR2 render an unjittered frame; only the MSR2 temporal prepass de-jitters EASU.
        setUniform2f(library.easu, "Jitter", 0.0F, 0.0F);
        boolean lanczosAvailable = library != null && library.hasLanczos();
        boolean useLanczos = (upscaler == UpscalerType.FSR1
                || upscaler == UpscalerType.MSR2) && ModernOptSettings.msr2Lanczos() && lanczosAvailable;
        float lanczosRadius = ModernOptSettings.msr2Lanczos3() ? 3.0F : 2.0F;
        boolean fsr1Path = !cachedSsaa
                && (upscaler == UpscalerType.FSR1 || upscaler == UpscalerType.MSR2);

        // At small upscale factors (~1.25x), EASU is slower than bilinear - use simpler filter
        float upscale = (float) outWidth / (float) sourceWidth;
        boolean simpleUpscale = upscale < 1.11F && fsr1Path && !useLanczos;
        ShaderInstance fsrPrimary = useLanczos ? library.lanczos : library.easu;
        float fsrPrimaryParam = useLanczos ? lanczosRadius : 0.0F;

        ShaderLibrary.beginPassState();
        try {
            if (fsr1Path) {
                if (simpleUpscale) {
                    // Simple bilinear + optional RCAS for small upscales
                    ShaderInstance filter = cachedSsaa ? library.box : filterFor(library, upscaler);
                    if (fxaa) {
                        TextureTarget post = ensureIntermediates(outWidth, outHeight, false);
                        post.bindWrite(true);
                        drawFilterSingle(filter, sourceTexture, sourceWidth, sourceHeight, outWidth, outHeight, 0.0F, 0.0F);
                        main.bindWrite(true);
                        ShaderLibrary.draw(library.fxaa, post.getColorTextureId(), outWidth, outHeight, outWidth, outHeight, 0.0F, 0.0F);
                    } else {
                        main.bindWrite(true);
                        drawFilterSingle(filter, sourceTexture, sourceWidth, sourceHeight, outWidth, outHeight, 0.0F, 0.0F);
                    }
                } else if (!fxaa && rcasSharpness <= 0.0F) {
                    // No sharpening requested: EASU can write straight into the real main target.
                    // The intermediate full-resolution buffer and the RCAS pass exist only to
                    // sharpen, so running them with a zero lobe was pure overhead.
                    main.bindWrite(true);
                    if (useLanczos) {
                        drawLanczosSingle(fsrPrimary, sourceTexture,
                                source.getDepthTextureId(), sourceWidth, sourceHeight,
                                outWidth, outHeight, fsrPrimaryParam, true);
                    } else {
                        drawFilterSingle(fsrPrimary, sourceTexture, sourceWidth, sourceHeight,
                                outWidth, outHeight, fsrPrimaryParam, 0.0F);
                    }
                } else {
                    // Full FSR 1 EASU (or generic Lanczos) + RCAS path
                    TextureTarget easu = ensureIntermediates(outWidth, outHeight, true);
                    easu.bindWrite(true);
                    if (useLanczos) {
                        drawLanczosSingle(fsrPrimary, sourceTexture,
                                source.getDepthTextureId(), sourceWidth, sourceHeight,
                                outWidth, outHeight, fsrPrimaryParam, true);
                    } else {
                        drawFilterSingle(fsrPrimary, sourceTexture, sourceWidth, sourceHeight,
                                outWidth, outHeight, fsrPrimaryParam, 0.0F);
                    }

                    if (fxaa) {
                        TextureTarget post = ensureIntermediates(outWidth, outHeight, false);
                        post.bindWrite(true);
                        drawFilterSingle(library.rcas, easu.getColorTextureId(), outWidth, outHeight, outWidth, outHeight, rcasSharpness, 0.0F);
                        main.bindWrite(true);
                        ShaderLibrary.draw(library.fxaa, post.getColorTextureId(), outWidth, outHeight, outWidth, outHeight, 0.0F, 0.0F);
                    } else {
                        main.bindWrite(true);
                        drawFilterSingle(library.rcas, easu.getColorTextureId(), outWidth, outHeight, outWidth, outHeight, rcasSharpness, 0.0F);
                    }
                }
            } else {
                ShaderInstance filter = cachedSsaa ? library.box : filterFor(library, upscaler);
                if (fxaa) {
                    TextureTarget post = ensureIntermediates(outWidth, outHeight, false);
                    post.bindWrite(true);
                    drawFilterSingle(filter, sourceTexture, sourceWidth, sourceHeight, outWidth, outHeight, 0.0F, 0.0F);
                    main.bindWrite(true);
                    ShaderLibrary.draw(library.fxaa, post.getColorTextureId(), outWidth, outHeight, outWidth, outHeight, 0.0F, 0.0F);
                } else {
                    main.bindWrite(true);
                    drawFilterSingle(filter, sourceTexture, sourceWidth, sourceHeight, outWidth, outHeight, 0.0F, 0.0F);
                }
            }
        } finally {
            ShaderLibrary.endPassState();
            main.bindWrite(true);
        }

        if (outWidth != lastWidth || outHeight != lastHeight) {
            lastWidth = outWidth;
            lastHeight = outHeight;
            int samples = source == scaled && scaled != null ? scaled.activeSamples() : 1;
            ModernOPT.LOG.info("[ModernOPT] presenting {}x{} world image at {}x{} (samples={})",
                    sourceWidth, sourceHeight, outWidth, outHeight, samples);
        }
    }

    private static ShaderInstance filterFor(ShaderLibrary library, UpscalerType type) {
        return switch (type) {
            case NEAREST -> library.nearest;
            case BILINEAR, FSR1, MSR2 -> library.bilinear;
        };
    }

    /**
     * True when single-quad presents may go through the MDI-1 batcher. Gated on the
     * {@code multiDiEnabled} flag and the driver capability; with the flag off (the default
     * until HY4) every present below uses the direct path unchanged.
     */
    private static boolean useIndirectDraws() {
        try {
            return IndirectBatcher.isAvailable();
        } catch (Throwable throwable) {
            return false;
        }
    }

    private static IndirectBatcher indirectBatcher() {
        if (indirectBatcher == null) {
            indirectBatcher = new IndirectBatcher();
        }
        return indirectBatcher;
    }

    private static void logIndirectFallback(Throwable throwable) {
        if (!loggedIndirectFallback) {
            loggedIndirectFallback = true;
            ModernOPT.LOG.debug("[ModernOPT] indirect present failed, using direct draws",
                    throwable);
        }
    }

    /**
     * Single-quad present mirroring {@code ShaderLibrary.draw}, submitted through the
     * batcher when available. Uniforms, program and destination framebuffer are identical,
     * so the pixels (including alpha 1.0 handling in the shaders) are unchanged.
     */
    private static void drawFilterSingle(ShaderInstance filter, int source, int sourceWidth,
            int sourceHeight, int outputWidth, int outputHeight, float param0, float param1) {
        IndirectBatcher batcher = useIndirectDraws() ? indirectBatcher() : null;
        if (batcher == null || filter == null || filter.getId() == -1) {
            ShaderLibrary.draw(filter, source, sourceWidth, sourceHeight,
                    outputWidth, outputHeight, param0, param1);
            return;
        }
        batcher.beginFrame();
        try {
            filter.setSampler("InputSampler", source);
            setUniform2f(filter, "InputSize", (float) sourceWidth, (float) sourceHeight);
            setUniform2f(filter, "OutputSize", (float) outputWidth, (float) outputHeight);
            setUniform4f(filter, "Params", param0, param1, (float) sourceWidth,
                    (float) sourceHeight);
            filter.apply();
            try {
                batcher.addFullscreenQuad(filter.getId());
                if (!batcher.flush()) {
                    throw new IllegalStateException("indirect flush failed");
                }
            } finally {
                filter.clear();
            }
            batcher.endFrame();
        } catch (Throwable throwable) {
            logIndirectFallback(throwable);
            try {
                batcher.endFrame();
            } catch (Throwable ignored) {
                // The direct fallback below redraws the same quad; nothing is lost.
            }
            ShaderLibrary.draw(filter, source, sourceWidth, sourceHeight,
                    outputWidth, outputHeight, param0, param1);
        }
    }

    /** Single-quad present mirroring {@code ShaderLibrary.drawLanczos}. */
    private static void drawLanczosSingle(ShaderInstance shader, int source, int depth,
            int sourceWidth, int sourceHeight, int outputWidth, int outputHeight,
            float radius, boolean depthValid) {
        drawLanczosSingle(shader, source, depth, sourceWidth, sourceHeight,
                outputWidth, outputHeight, radius, depthValid, 0.0F, 0.0F);
    }

    /** Jittered variant mirroring {@code ShaderLibrary.drawLanczos} (MSR2 prepass). */
    private static void drawLanczosSingle(ShaderInstance shader, int source, int depth,
            int sourceWidth, int sourceHeight, int outputWidth, int outputHeight,
            float radius, boolean depthValid, float jitterU, float jitterV) {
        IndirectBatcher batcher = useIndirectDraws() ? indirectBatcher() : null;
        if (batcher == null || shader == null || shader.getId() == -1) {
            ShaderLibrary.drawLanczos(shader, source, depth, sourceWidth, sourceHeight,
                    outputWidth, outputHeight, radius, depthValid, jitterU, jitterV);
            return;
        }
        batcher.beginFrame();
        try {
            shader.setSampler("InputSampler", source);
            shader.setSampler("DepthSampler", depth);
            setUniform2f(shader, "InputSize", (float) sourceWidth, (float) sourceHeight);
            setUniform4f(shader, "Params", radius, 0.0F, (float) sourceWidth,
                    (float) sourceHeight);
            setUniform1f(shader, "DepthValid", depth != 0 && depthValid ? 1.0F : 0.0F);
            setUniform2f(shader, "Jitter", jitterU, jitterV);
            shader.apply();
            try {
                batcher.addFullscreenQuad(shader.getId());
                if (!batcher.flush()) {
                    throw new IllegalStateException("indirect flush failed");
                }
            } finally {
                shader.clear();
            }
            batcher.endFrame();
        } catch (Throwable throwable) {
            logIndirectFallback(throwable);
            try {
                batcher.endFrame();
            } catch (Throwable ignored) {
                // The direct fallback below redraws the same quad; nothing is lost.
            }
            ShaderLibrary.drawLanczos(shader, source, depth, sourceWidth, sourceHeight,
                    outputWidth, outputHeight, radius, depthValid, jitterU, jitterV);
        }
    }

    /**
     * Single-quad MSR2 spatial present, mirroring the manual uniform setup in
     * {@link #reconstructMsr2}. The SMAA 3-pass chain and frame generation stay on the
     * direct path.
     */
    private static void drawMsrSpatialSingle(ShaderInstance msrSpatial, int color,
            int depthTexture, int sourceWidth, int sourceHeight, float sharpness,
            boolean edgeAware, float depthThreshold) {
        IndirectBatcher batcher = useIndirectDraws() ? indirectBatcher() : null;
        if (batcher == null || msrSpatial == null || msrSpatial.getId() == -1) {
            msrSpatial.setSampler("TemporalColor", color);
            msrSpatial.setSampler("DepthTexture", depthTexture);
            setUniform2f(msrSpatial, "InputSize", (float) sourceWidth, (float) sourceHeight);
            setUniform1f(msrSpatial, "Sharpness", sharpness);
            setUniform1f(msrSpatial, "EdgeAwareStrength", edgeAware ? 1.0F : 0.0F);
            setUniform1f(msrSpatial, "DepthEdgeThreshold", depthThreshold);
            msrSpatial.apply();
            drawFullscreenQuad();
            msrSpatial.clear();
            return;
        }
        batcher.beginFrame();
        try {
            msrSpatial.setSampler("TemporalColor", color);
            msrSpatial.setSampler("DepthTexture", depthTexture);
            setUniform2f(msrSpatial, "InputSize", (float) sourceWidth, (float) sourceHeight);
            setUniform1f(msrSpatial, "Sharpness", sharpness);
            setUniform1f(msrSpatial, "EdgeAwareStrength", edgeAware ? 1.0F : 0.0F);
            setUniform1f(msrSpatial, "DepthEdgeThreshold", depthThreshold);
            msrSpatial.apply();
            try {
                batcher.addFullscreenQuad(msrSpatial.getId());
                if (!batcher.flush()) {
                    throw new IllegalStateException("indirect flush failed");
                }
            } finally {
                msrSpatial.clear();
            }
            batcher.endFrame();
        } catch (Throwable throwable) {
            logIndirectFallback(throwable);
            try {
                batcher.endFrame();
            } catch (Throwable ignored) {
                // The direct fallback below redraws the same quad; nothing is lost.
            }
            msrSpatial.setSampler("TemporalColor", color);
            msrSpatial.setSampler("DepthTexture", depthTexture);
            setUniform2f(msrSpatial, "InputSize", (float) sourceWidth, (float) sourceHeight);
            setUniform1f(msrSpatial, "Sharpness", sharpness);
            setUniform1f(msrSpatial, "EdgeAwareStrength", edgeAware ? 1.0F : 0.0F);
            setUniform1f(msrSpatial, "DepthEdgeThreshold", depthThreshold);
            msrSpatial.apply();
            drawFullscreenQuad();
            msrSpatial.clear();
        }
    }

    private static TextureTarget ensureIntermediates(int width, int height, boolean easuStage) {
        if (easuStage) {
            if (fsrTarget == null || fsrTarget.width != width || fsrTarget.height != height) {
                if (fsrTarget != null) {
                    fsrTarget.destroyBuffers();
                }
                fsrTarget = new TextureTarget(width, height, false, false);
            }
            return fsrTarget;
        }

        if (fxaaTarget == null || fxaaTarget.width != width || fxaaTarget.height != height) {
            if (fxaaTarget != null) {
                fxaaTarget.destroyBuffers();
            }
            fxaaTarget = new TextureTarget(width, height, false, false);
        }
        return fxaaTarget;
    }

    private static TextureTarget ensureSmaaTarget(TextureTarget target, int width, int height) {
        if (target == null || target.width != width || target.height != height) {
            if (target != null) {
                target.destroyBuffers();
            }
            target = new TextureTarget(width, height, false, false);
            target.setFilterMode(GL11C.GL_NEAREST);
        }
        return target;
    }

    /**
     * Runs the SMAA edge/blend/neighbourhood chain over the already reconstructed frame.
     * The colour is copied to a scratch target first, because the destination texture cannot be
     * sampled while it is also the framebuffer attachment.
     */
    private static void applySmaa(RenderTarget destination, RenderTarget depthSource) {
        if (!cachedSmaa || destination == null) {
            return;
        }
        ShaderLibrary library = shaders;
        if (library == null || !library.hasSmaa()) {
            if (!loggedSmaaFailure) {
                loggedSmaaFailure = true;
                ModernOPT.LOG.warn("[ModernOPT] SMAA shaders are unavailable; leaving the "
                        + "reconstructed image without post-AA");
            }
            return;
        }
        int width = destination.width;
        int height = destination.height;
        if (width <= 0 || height <= 0) {
            return;
        }
        int depthTexture = depthSource != null ? depthSource.getDepthTextureId() : 0;
        int depthWidth = depthSource != null ? depthSource.width : width;
        int depthHeight = depthSource != null ? depthSource.height : height;
        // Iris owns the scene depth while a pack is active. Its texture is single sampled and
        // lives at the internal resolution, which is still useful as an edge signal.
        if (IrisCompat.isShaderPackInUse()) {
            int irisDepth = IrisCompat.depthTextureId();
            if (irisDepth > 0) {
                depthTexture = irisDepth;
                depthWidth = depthSource != null ? depthSource.width : width;
                depthHeight = depthSource != null ? depthSource.height : height;
            }
        }
        boolean depthValid = depthTexture != 0
                && !(depthSource instanceof ScaledRenderTarget scaled && scaled.activeSamples() > 1);
        if (!loggedSmaaDepth && Boolean.getBoolean("modernopt.bench")) {
            loggedSmaaDepth = true;
            ModernOPT.LOG.info("[BENCH][SMAA] depth={} size={}x{} valid={} sourceSamples={}",
                    depthTexture, depthWidth, depthHeight, depthValid,
                    depthSource instanceof ScaledRenderTarget scaled ? scaled.activeSamples() : 1);
        }
        float depthThreshold = (float) ModernOptSettings.msr2DepthThreshold();

        smaaColorTarget = ensureSmaaTarget(smaaColorTarget, width, height);
        smaaEdgeTarget = ensureSmaaTarget(smaaEdgeTarget, width, height);
        smaaBlendTarget = ensureSmaaTarget(smaaBlendTarget, width, height);
        ShaderLibrary.beginPassState();
        try {
            // Copy the reconstructed colour out of the destination before sampling it.
            smaaColorTarget.bindWrite(true);
            ShaderLibrary.drawBlit(library.blit, destination.getColorTextureId(),
                    width, height, width, height);

            smaaEdgeTarget.bindWrite(true);
            library.smaaEdge.setSampler("InputSampler", smaaColorTarget.getColorTextureId());
            library.smaaEdge.setSampler("DepthSampler", depthTexture);
            setUniform2f(library.smaaEdge, "InputSize", width, height);
            setUniform2f(library.smaaEdge, "DepthSize", depthWidth, depthHeight);
            setUniform4f(library.smaaEdge, "Params", depthThreshold,
                    depthValid ? 1.0F : 0.0F, 0.05F, 0.0F);
            library.smaaEdge.apply();
            drawFullscreenQuad();
            library.smaaEdge.clear();

            smaaBlendTarget.bindWrite(true);
            library.smaaBlend.setSampler("InputSampler", smaaEdgeTarget.getColorTextureId());
            setUniform2f(library.smaaBlend, "InputSize", width, height);
            library.smaaBlend.apply();
            drawFullscreenQuad();
            library.smaaBlend.clear();

            destination.bindWrite(true);
            library.smaaNeighborhood.setSampler("InputSampler",
                    smaaColorTarget.getColorTextureId());
            library.smaaNeighborhood.setSampler("BlendSampler",
                    smaaBlendTarget.getColorTextureId());
            setUniform2f(library.smaaNeighborhood, "InputSize", width, height);
            library.smaaNeighborhood.apply();
            drawFullscreenQuad();
            library.smaaNeighborhood.clear();
        } catch (Throwable throwable) {
            if (!loggedSmaaFailure) {
                loggedSmaaFailure = true;
                ModernOPT.LOG.warn("[ModernOPT] SMAA pass failed; leaving the reconstructed image",
                        throwable);
            }
        } finally {
            ShaderLibrary.endPassState();
            destination.bindWrite(true);
        }
    }

    /** Resets the MSR2 jitter/pose state so the next frame starts a fresh sequence. */
    private static void resetHistory() {
        poseCaptured = false;
        // Audit-only phase offset: lets a benchmark average several R2 phases instead of
        // letting one screenshot's phase dominate the SSIM.
        jitterIndex = Integer.getInteger("modernopt.bench.jitterPhase", 0) & 63;
    }

    /** Drops every temporal history so the next frame starts from an unaccumulated image. */
    public static void resetTemporalHistory() {
        resetHistory();
        resetMsr2History();
        net.cr512.modernopt.framegen.FrameGenPipeline.invalidateHistory();
    }

    private static void rememberUpscalerSettings(UpscalerType requested) {
        lastUpscaler = requested;
        lastUpscalerPercent = ModernOptSettings.renderScalePercent();
        lastUpscalerSsaa = ModernOptSettings.ssaa();
    }

    private static boolean isUsableProjection(Matrix4f projection) {
        if (!projection.isFinite()) {
            return false;
        }
        float determinant = projection.determinant();
        return Float.isFinite(determinant) && Math.abs(determinant) > 1.0E-8F;
    }

    private static float halton(int index, int base) {
        float result = 0.0F;
        float fraction = 1.0F;
        int value = index;
        while (value > 0) {
            fraction /= base;
            result += fraction * (value % base);
            value /= base;
        }
        return result;
    }

    /**
     * Whole-window mode: the frame renders straight into the real main target, resized to the
     * internal resolution, and is presented to the window by {@link #endWholeWindowFrame()}.
     */
    private static boolean beginWholeWindowFrame(Minecraft minecraft) {
        int windowWidth = minecraft.getWindow().getWidth();
        int windowHeight = minecraft.getWindow().getHeight();
        if (windowWidth <= 0 || windowHeight <= 0) {
            return false;
        }
        RenderTarget main = minecraft.getMainRenderTarget();
        if (main == null) {
            return false;
        }
        int[] size = RenderScaleMath.targetSize(windowWidth, windowHeight, cachedRenderScale,
                cachedSsaa, RenderSystem.maxSupportedTextureSize());
        if (size[0] >= windowWidth || size[1] >= windowHeight) {
            restoreWindowSizedMainTarget(minecraft);
            return false;
        }
        boolean resized = main.width != size[0] || main.height != size[1];
        if (resized) {
            // Release the large MSR2 history targets before growing the main target. Otherwise
            // the driver allocates the new attachments next to the old history and can place
            // them in a slower heap; BILINEAR-75 after MSR2-50 stayed ~35% slower until restart.
            // This is the one path that must free (not just invalidate): the pre-warm below
            // reallocates at the new output size after the resize.
            resetHistory();
            destroyMSR2HistoryTargets();
            resetMsr2History();
            requestMsrWarmup();
            invalidateHiZ();
            main.resize(size[0], size[1], Minecraft.ON_OSX);
            ModernOPT.LOG.info("[ModernOPT] whole-window scaling: main target {}x{} -> {}x{}",
                    windowWidth, windowHeight, size[0], size[1]);
        }
        main.setFilterMode(org.lwjgl.opengl.GL11C.GL_LINEAR);
        realWindowWidth = windowWidth;
        realWindowHeight = windowHeight;
        windowScaled = true;
        wholeWindowActive = true;
        worldActive = true;
        frameWorldTarget = main;
        wholeWindowWorldTarget = main;
        lastFrameScaled = true;
        irisThisFrame = IrisCompat.isShaderPackInUse();
        if (!ensureShaders(minecraft)) {
            wholeWindowActive = false;
            frameWorldTarget = null;
            restoreWindowSizedMainTarget(minecraft);
            return false;
        }
        if (cachedMsrEnabled && computeAvailable && msrComputeProgram == null && !msrComputeFailed
                && minecraft.getResourceManager() instanceof ResourceProvider resources) {
            loadMsrCompute(resources);
        }
        if (cachedUpscaler != lastUpscaler || cachedRenderScale != lastUpscalerPercent
                || cachedSsaa != lastUpscalerSsaa) {
            ModernOPT.LOG.info("[ModernOPT] whole-window upscaler {} at {}% (Lanczos {})",
                    cachedUpscaler, cachedRenderScale,
                    ModernOptSettings.msr2Lanczos() ? "on" : "off");
            resetHistory();
            resetMsr2HistoryAndWarmup();
            invalidateHiZ();
            loggedWholeWindowMsr2 = false;
            loggedMsrInputs = false;
            rememberUpscalerSettings(cachedUpscaler);
        }
        wholeWindowTemporalSplit = cachedMsrEnabled && irisThisFrame && !cachedSsaa;
        // SMAA must run on the world before the HUD is composited; keep the HUD in the same
        // separate layer the MSR2+Iris path already uses.
        wholeWindowUiSplit = wholeWindowTemporalSplit || cachedSmaa;
        if (irisThisFrame != lastIris) {
            lastIris = irisThisFrame;
            resetHistory();
            resetMsr2HistoryAndWarmup();
            invalidateHiZ();
            loggedWholeWindowMsr2 = false;
            loggedMsrInputs = false;
        }
        msr2ThisFrame = wholeWindowTemporalSplit;
        // The split UI path selects MSR2, but the temporal compute only runs with a working
        // compute program and a real >1.11x upscale. Otherwise reconstructMsr2() takes the
        // spatial fallback and the R2 sub-pixel jitter would never be removed.
        boolean msr2Temporal = wholeWindowTemporalSplit && computeAvailable
                && msrComputeProgram != null
                && (float) windowWidth > main.width * 1.11F
                && (float) windowHeight > main.height * 1.11F;
        msr2JitterThisFrame = msr2Temporal;
        msr2ActiveThisFrame = false;
        wholeWindowUiReady = false;
        if (wholeWindowTemporalSplit) {
            if (msr2Temporal) {
                ensureMSR2HistoryTargets(windowWidth, windowHeight);
            }
            motionFrameIndex++;
            if (ModernOptSettings.msr2MotionVectors() && motionVectors != null) {
                motionVectors.beginFrame(motionFrameIndex, main.width, main.height);
            }
        }
        // With an Iris pack the world keeps the full MSR2 temporal path and the HUD gets its own
        // UI layer. Without a pack the old whole-frame spatial path is used: it is simpler and
        // avoids a second full-screen layer for a mode that has no pack post-processing.
        // Pre-warm window (same as the world-only path): eagerly allocate every MSR2 target at
        // the current output size so the first-use cost lands here, not in the sampled frames.
        primeMsrTargets(windowWidth, windowHeight, msr2Temporal);
        // The main target is smaller than the window. Bind it with setViewport=true here: when a
        // GUI screen is open, vanilla does not rebind it before drawing the world behind the menu,
        // leaving a window-sized viewport on a small framebuffer and cropping the world to a corner.
        main.bindWrite(true);
        // Iris cancels vanilla's hand pass and draws it inside the world pipeline. By default the
        // hand stays in that scaled image, so shader-pack lighting and post effects apply to it.
        // Native hand (config or !nativehand) redraws it at native resolution after the upscale.
        // Without a pack the hand is already part of the whole-window image, so deferring it as
        // well would submit the hand twice.
        deferredHandThisFrame = irisThisFrame && nativeHand();
        GpuProfiler.beginCpuWorld();
        GpuProfiler.begin(GpuProfiler.WORLD);
        return true;
    }

    /** Puts the main target back to the real window size when whole-window scaling is off. */
    private static void restoreWindowSizedMainTarget(Minecraft minecraft) {
        restoreMainTarget();
        boolean wasWholeWindow = wholeWindowActive;
        RenderTarget main = minecraft.getMainRenderTarget();
        int windowWidth = minecraft.getWindow().getWidth();
        int windowHeight = minecraft.getWindow().getHeight();
        if (main != null && windowWidth > 0 && windowHeight > 0
                && (main.width != windowWidth || main.height != windowHeight)) {
            main.resize(windowWidth, windowHeight, Minecraft.ON_OSX);
            main.setFilterMode(org.lwjgl.opengl.GL11C.GL_NEAREST);
            ModernOPT.LOG.info("[ModernOPT] restored the main target to {}x{}",
                    windowWidth, windowHeight);
        } else if (main != null && wasWholeWindow) {
            // Same size but the filter was switched to LINEAR for whole-window presentation.
            main.setFilterMode(org.lwjgl.opengl.GL11C.GL_NEAREST);
        }
        wholeWindowActive = false;
        wholeWindowUiSplit = false;
        windowScaled = false;
    }

    /**
     * Ends a whole-window frame and presents the complete small frame into the real window just
     * before the back buffer is swapped. The selected upscaler runs here, after the HUD has been
     * submitted, so whole-window mode is visually the same upscaler chain as the normal path
     * instead of a plain bilinear blit.
     */
    public static void endWholeWindowFrame() {
        Minecraft minecraft = Minecraft.getInstance();
        // Drop the overrides first so the window reports its real framebuffer size, even if it was
        // resized while a small main target was active.
        restoreMainTarget();
        frameWorldTarget = null;
        windowScaled = false;
        // Keep wholeWindowActive set while the reconstruction runs: the source is the small world
        // target and the UI layer is still pending composite.
        int windowWidth = realWindowWidth > 0 ? realWindowWidth : minecraft.getWindow().getWidth();
        int windowHeight = realWindowHeight > 0 ? realWindowHeight : minecraft.getWindow().getHeight();
        RenderTarget main = wholeWindowWorldTarget != null
                ? wholeWindowWorldTarget : minecraft.getMainRenderTarget();
        boolean smallMain = main != null && windowWidth > 0 && windowHeight > 0
                && (main.width != windowWidth || main.height != windowHeight);
        if (!smallMain) {
            wholeWindowActive = false;
            wholeWindowUiSplit = false;
            wholeWindowWorldTarget = null;
            msr2ThisFrame = false;
            msr2JitterThisFrame = false;
            poseCaptured = false;
            msr2ActiveThisFrame = false;
            return;
        }
        realWindowWidth = windowWidth;
        realWindowHeight = windowHeight;
        GpuProfiler.begin(GpuProfiler.UPSCALE);
        GpuProfiler.beginCpuUpscale();

        boolean presented = false;
        TextureTarget output = ensureWholeWindowOutput(windowWidth, windowHeight);
        if (output != null && ensureShaders(minecraft) && shaders != null && shaders.isValid()) {
            boolean reconstructed = false;
            try {
                if (msr2ThisFrame) {
                    reconstructMsr2(output, main);
                } else {
                    reconstructSpatial(output, main);
                }
                reconstructed = true;
            } catch (Throwable throwable) {
                ModernOPT.LOG.error("[ModernOPT] whole-window reconstruction failed, "
                        + "falling back to spatial", throwable);
                shaderFailure = true;
                // Mirror the normal-path recovery: detach the compute program, image units and
                // history FBO before the spatial pass writes into the output target.
                releaseMsrState(output);
                resetMsr2History();
                try {
                    reconstructSpatial(output, main);
                    reconstructed = true;
                } catch (Throwable fallbackFailure) {
                    ModernOPT.LOG.error("[ModernOPT] whole-window spatial fallback also failed",
                            fallbackFailure);
                }
            }
            if (reconstructed) {
                applySmaa(output, main);
                compositeWholeWindowUi(output);
                output.unbindWrite();
                presentWholeWindow(output,
                        windowWidth, windowHeight);
                presented = true;
                loggedWholeWindowFallback = false;
            }
        }
        if (!presented) {
            if (!loggedWholeWindowFallback) {
                loggedWholeWindowFallback = true;
                ModernOPT.LOG.warn("[ModernOPT] whole-window upscaler unavailable, using a plain "
                        + "bilinear blit (upscaler {} at {}%)", cachedUpscaler, cachedRenderScale);
            }
            main.unbindWrite();
            if (shaders != null && shaders.isValid()) {
                presentWholeWindow(main,
                        windowWidth, windowHeight);
            } else {
                main.blitToScreen(windowWidth, windowHeight, true);
            }
        }
        GpuProfiler.endCpuUpscale();
        GpuProfiler.end(GpuProfiler.UPSCALE);
        msr2ThisFrame = false;
        msr2JitterThisFrame = false;
        poseCaptured = false;
        msr2ActiveThisFrame = false;
        wholeWindowUiReady = false;
        wholeWindowUiSplit = false;
        wholeWindowWorldTarget = null;
        wholeWindowActive = false;
    }

    /**
     * Composites the small UI layer over the native-resolution world output. The UI target was
     * filled by beginHudFrame()/endHudFrame() and has a transparent background, so only HUD and
     * menu pixels affect the result.
     */
    private static void compositeWholeWindowUi(TextureTarget output) {
        if (!wholeWindowUiReady || hudTarget == null || shaders == null || !shaders.isValid()) {
            return;
        }
        output.bindWrite(true);
        ShaderLibrary.beginPassState();
        GlStateManager._enableBlend();
        GlStateManager._blendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA,
                GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        ShaderLibrary.drawBlit(shaders.blit, hudTarget.getColorTextureId(),
                hudTarget.width, hudTarget.height, output.width, output.height);
        GlStateManager._disableBlend();
        ShaderLibrary.endPassState();
    }

    /** Draws the finished native-resolution whole-window image into the default framebuffer. */
    private static void presentWholeWindow(com.mojang.blaze3d.pipeline.RenderTarget source,
            int windowWidth, int windowHeight) {
        // Fast present: the upscale already produced a native-size image, so this is a
        // 1:1 copy. A driver blit avoids a shader bind plus a fullscreen-quad upload.
        // No clear: the blit overwrites every pixel.
        int srcFbo;
        try {
            srcFbo = source.frameBufferId;
        } catch (Throwable ignored) {
            srcFbo = 0;
        }
        if (srcFbo != 0 && source.width == windowWidth && source.height == windowHeight) {
            org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_READ_FRAMEBUFFER, srcFbo);
            org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_DRAW_FRAMEBUFFER, 0);
            org.lwjgl.opengl.GL30C.glBlitFramebuffer(0, 0, source.width, source.height,
                    0, 0, windowWidth, windowHeight,
                    org.lwjgl.opengl.GL11C.GL_COLOR_BUFFER_BIT, org.lwjgl.opengl.GL11C.GL_LINEAR);
            org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER, 0);
            org.lwjgl.opengl.GL11C.glViewport(0, 0, windowWidth, windowHeight);
            return;
        }
        org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER, 0);
        org.lwjgl.opengl.GL11C.glViewport(0, 0, windowWidth, windowHeight);
        if (shaders != null && shaders.isValid()) {
            ShaderLibrary.beginPassState();
            ShaderLibrary.drawBlit(shaders.blit, source.getColorTextureId(),
                    source.width, source.height, windowWidth, windowHeight);
            ShaderLibrary.endPassState();
        }
    }

    private static TextureTarget ensureWholeWindowOutput(int width, int height) {
        try {
            if (wholeWindowOutput == null) {
                // Colour-only: the output is never sampled as depth, and a depth
                // attachment would waste bandwidth on every upscale write.
                wholeWindowOutput = new TextureTarget(width, height, false, Minecraft.ON_OSX);
                wholeWindowOutput.setFilterMode(org.lwjgl.opengl.GL11C.GL_LINEAR);
            } else if (wholeWindowOutput.width != width || wholeWindowOutput.height != height) {
                wholeWindowOutput.resize(width, height, Minecraft.ON_OSX);
                wholeWindowOutput.setFilterMode(org.lwjgl.opengl.GL11C.GL_LINEAR);
                resetHistory();
                resetMsr2History();
                invalidateHiZ();
            }
            return wholeWindowOutput;
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] cannot allocate the {}x{} whole-window output target",
                    width, height, throwable);
            if (wholeWindowOutput != null) {
                wholeWindowOutput.destroyBuffers();
                wholeWindowOutput = null;
            }
            return null;
        }
    }

    /** Points the viewport at the small main target before the GUI pass in whole-window mode. */
    public static void beginHudPass(Minecraft minecraft) {
        if (!wholeWindowActive) {
            return;
        }
        RenderTarget main = minecraft.getMainRenderTarget();
        if (main != null && main.width > 0 && main.height > 0) {
            GlStateManager._viewport(0, 0, main.width, main.height);
        }
    }

    private static void ensureFastTarget(int width, int height) {
        if (fastTarget != null && fastTarget.width == width && fastTarget.height == height) {
            return;
        }
        if (fastTarget != null) {
            fastTarget.destroyBuffers();
            fastTarget = null;
        }
        invalidateHiZ();
        try {
            fastTarget = new FastWorldTarget(width, height);
            ModernOPT.LOG.info("[ModernOPT] fast world target {}x{} (single colour+depth, no MSAA/FP16)",
                    width, height);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] cannot allocate the {}x{} fast target, using the advanced target",
                    width, height, throwable);
            fastTarget = null;
        }
    }

    /** Installs the world target in the real {@code Minecraft.mainRenderTarget} field. */
    private static void swapMainTarget(Minecraft minecraft, RenderTarget target) {        if (worldTargetSwapped || minecraft == null || target == null) {
            return;
        }
        net.cr512.modernopt.mixin.MinecraftAccessor accessor =
                (net.cr512.modernopt.mixin.MinecraftAccessor) minecraft;
        RenderTarget current = accessor.modernopt$getMainRenderTargetField();
        if (current == target) {
            return;
        }
        nativeMainTarget = current;
        accessor.modernopt$setMainRenderTarget(target);
        worldTargetSwapped = true;
    }

    /**
     * Returns the last completed native frame when a screenshot is requested during the world
     * pass. In fast mode the {@code mainRenderTarget} field points at the small world target for
     * the duration of that pass, and in advanced mode the getter redirects to it, so a naive
     * screenshot would capture a half-rendered, low-resolution image.
     */
    public static RenderTarget completedFrameTarget(RenderTarget requested) {
        if (wholeWindowActive && wholeWindowOutput != null) {
            // F2 and the benchmark must capture the upscaled frame that is actually presented,
            // not the small intermediate main target.
            return wholeWindowOutput;
        }
        if (!worldActive || requested == null || frameWorldTarget == null) {
            return requested;
        }
        if (requested != frameWorldTarget && requested != scaled) {
            return requested;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return requested;
        }
        RenderTarget real = nativeMainTarget;
        if (real == null) {
            real = ((net.cr512.modernopt.mixin.MinecraftAccessor) minecraft)
                    .modernopt$getMainRenderTargetField();
        }
        return real != null ? real : requested;
    }

    /** Restores the real {@code mainRenderTarget} captured by {@link #swapMainTarget}. */
    private static void restoreMainTarget() {        if (!worldTargetSwapped) {
            return;
        }
        worldTargetSwapped = false;
        RenderTarget nativeTarget = nativeMainTarget;
        nativeMainTarget = null;
        Minecraft minecraft = Minecraft.getInstance();
        if (nativeTarget != null && minecraft != null) {
            ((net.cr512.modernopt.mixin.MinecraftAccessor) minecraft)
                    .modernopt$setMainRenderTarget(nativeTarget);
        }
    }

    private static void ensureScaledTarget(int width, int height, int samples) {
        boolean fp16 = ModernOptSettings.fp16World();
        if (scaled != null && scaled.width == width && scaled.height == height
                && scaled.requestedSamples() == Math.max(1, samples)
                && scaled.isMultisampled() == (samples > 1) && scaled.isFp16() == fp16) {
            return;
        }
        if (scaled != null) {
            scaled.destroyBuffers();
            scaled = null;
        }
        resetHistory();
        invalidateHiZ();
        try {
            scaled = new ScaledRenderTarget(width, height, samples, fp16);
        } catch (Throwable throwable) {
            ModernOPT.LOG.error("[ModernOPT] cannot allocate a {}x{} render target, render scaling disabled until restart",
                    width, height, throwable);
            scaled = null;
        }
    }

    /**
     * Closes the cached shader programs so the next frame rebuilds them from the current resource
     * tree. Called when the options screen closes or the config is reloaded; the targets and
     * history are left alone, and the rebuild is lazy.
     */
    /**
     * Rebuilds programs only when they are missing/broken or when frame
     * generation was just enabled and its two passes were not compiled. Ordinary
     * option changes (scale, upscaler, Lanczos, MSAA, shadows) use uniforms or
     * target setup and do not need a synchronous shader rebuild.
     */
    public static void reloadShadersIfNeeded() {
        if (shaders != null && shaders.isValid()
                && (!ModernOptSettings.frameGenEnabled() || shaders.hasFrameGen())) {
            return;
        }
        reloadShaders();
    }

    public static void reloadShaders() {
        if (shaders != null) {
            try {
                shaders.close();
            } catch (Throwable throwable) {
                ModernOPT.LOG.warn("[ModernOPT] could not close the shader library for reload", throwable);
            }
            shaders = null;
        }
        destroyMsrCompute();
        msrComputeFailed = false;
        shaderFailure = false;
        msrShaderFailure = false;
        frameGenShaderFailed = false;
        loggedSmaaFailure = false;
        // A changed reconstruction kernel must not be blended with history produced by the old
        // one; both temporal histories restart on the next frame.
        resetHistory();
        resetMsr2History();
        invalidateHiZ();
        net.cr512.modernopt.framegen.FrameGenPipeline.invalidateHistory();
    }

    private static boolean ensureShaders(Minecraft minecraft) {
        if (shaderFailure) {
            return false;
        }
        if (shaders != null && shaders.isValid()) {
            if (!ModernOptSettings.frameGenEnabled() || shaders.hasFrameGen() || frameGenShaderFailed) {
                return true;
            }
            // Frame generation was enabled after the library was loaded without its
            // two optional passes. Rebuild once; if it still fails, do not retry
            // every frame.
            try {
                shaders.close();
            } catch (Throwable ignored) {
            }
            shaders = null;
        }
        if (shaders != null) {
            try {
                shaders.close();
            } catch (Throwable ignored) {
                // vanilla already closed the programs during a resource reload
            }
            shaders = null;
        }
        destroyMsrCompute();

        if (!(minecraft.getResourceManager() instanceof ResourceProvider resources)) {
            shaderFailure = true;
            ModernOPT.LOG.error("[ModernOPT] resource manager is not a ResourceProvider, render scaling disabled");
            return false;
        }

        try {
            shaders = ShaderLibrary.load(resources);
            if (ModernOptSettings.frameGenEnabled() && !shaders.hasFrameGen()) {
                frameGenShaderFailed = true;
                ModernOPT.LOG.warn("[ModernOPT] frame generation shaders are unavailable; "
                        + "frame generation stays off until a shader reload");
            }
            loadMsrCompute(resources);
            resetHistory();
            invalidateHiZ();
            hizLoggedNoShaders = false;
            hizDownsampleFailed = false;
            if (hizDownsample != null) {
                try { hizDownsample.delete(); } catch (Throwable ignored) {}
                hizDownsample = null;
            }
            ModernOPT.LOG.info("[ModernOPT] upscaler shaders compiled");
            return true;
        } catch (Throwable throwable) {
            shaderFailure = true;
            ModernOPT.LOG.error("[ModernOPT] upscaler shaders failed to compile, render scaling disabled", throwable);
            return false;
        }
    }

    /**
     * Compiles the GL 4.3 compute temporal program. Failure is not fatal: the fragment
     * temporal shader stays available as a fallback (and that fallback is also used when the
     * driver reports GL < 4.3).
     */
    private static void loadMsrCompute(ResourceProvider resources) {
        if (motionVectors != null) {
            motionVectors.destroy();
            motionVectors = null;
        }
        if (!computeAvailable) {
            msrComputeProgram = null;
            msrComputeFailed = false;
            return;
        }
        msrComputeFailed = false;
        try {
            msrComputeProgram = Msr2TemporalCompute.load(resources);
            ModernOPT.LOG.info("[ModernOPT] MSR2: GL 4.3 compute temporal shader compiled");
        } catch (Throwable throwable) {
            msrComputeProgram = null;
            msrComputeFailed = true;
            ModernOPT.LOG.warn("[ModernOPT] MSR2: compute temporal unavailable, using the spatial fallback",
                    throwable);
            return;
        }
        try {
            motionVectors = new MotionVectorRenderer();
            ModernOPT.LOG.info("[ModernOPT] MSR2: entity motion-vector pass compiled");
        } catch (Throwable throwable) {
            motionVectors = null;
            ModernOPT.LOG.warn("[ModernOPT] MSR2: entity motion-vector pass unavailable; "
                    + "using camera reprojection", throwable);
        }
    }

    private static void destroyMsrCompute() {
        if (motionVectors != null) {
            try {
                motionVectors.destroy();
            } catch (Throwable ignored) {
                // context may already be gone during shutdown
            }
            motionVectors = null;
        }
        if (msrComputeProgram != null) {
            try {
                msrComputeProgram.delete();
            } catch (Throwable ignored) {
                // context may already be gone during shutdown
            }
            msrComputeProgram = null;
        }
    }

    private static boolean isFabulous(Minecraft minecraft) {
        try {
            return "FABULOUS".equals(minecraft.options.graphicsMode().get().name());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void logIrisOnce(String what) {
        if (!loggedIrisSkip) {
            loggedIrisSkip = true;
            ModernOPT.LOG.info("[ModernOPT] Iris: {}", what);
        }
    }

    /**
     * Bench-only diagnostic: one-line snapshot of the GL viewport and the framebuffers involved in
     * the scaled path. Remove once the scaled-path slowdown is understood.
     */
    public static String debugGlState() {
        int drawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        int[] vp = new int[4];
        GL11C.glGetIntegerv(GL11C.GL_VIEWPORT, vp);
        int samples = GL11C.glGetInteger(GL13C.GL_SAMPLES);
        Minecraft minecraft = Minecraft.getInstance();
        String main = "?";
        String window = "?";
        if (minecraft != null) {
            main = minecraft.getMainRenderTarget().width + "x" + minecraft.getMainRenderTarget().height;
            if (minecraft.getWindow() != null) {
                window = minecraft.getWindow().getWidth() + "x" + minecraft.getWindow().getHeight();
            }
        }
        RenderTarget active = activeWorldTarget();
        return "window=" + window + " realWindow=" + realWindowWidth + "x" + realWindowHeight
                + " override=" + windowWidthOverride() + "x" + windowHeightOverride()
                + " main=" + main
                + " active=" + (active == null ? "null" : active.width + "x" + active.height)
                + " fast=" + fastWorldActive
                + " whole=" + wholeWindowActive
                + " windowScaled=" + windowScaled
                + " swapped=" + worldTargetSwapped
                + " drawFbo=" + drawFbo
                + " samples=" + samples
                + " viewport=" + vp[0] + "," + vp[1] + " " + vp[2] + "x" + vp[3]
                + " worldActive=" + worldActive;
    }


    /**
     * Keeps the GL viewport matched to the scaled target.
     *
     * <p>Vanilla passes occasionally bind a window sized render target in the middle of the world
     * pass and then return with {@code bindWrite(false)}, which deliberately leaves the viewport
     * untouched. The terrain still looks right because it was already drawn, but every later pass
     * (entities, hand, particles) is then rasterised for a target twice as large and is clipped
     * away outside a corner. Forcing the size back whenever the scaled target is bound fixes that
     * without touching any other framebuffer (Iris gbuffers, shadow maps, post chains).</p>
     *
     * <p>Only a viewport that matches the window size is stale. Other sizes belong to the pass
     * that is setting them up: Iris sets the shadow map viewport (for example 2048x2048) before
     * it binds the shadow framebuffer, while the scaled world target is still current. Clamping
     * that request to the scaled size made the shadow map render into a small corner and removed
     * the shadows at every scale below 100%.</p>
     *
     * @return {@code true} when this call already applied the corrected viewport
     */
    public static boolean clampViewport(int x, int y, int width, int height) {
        if (wholeWindowActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main == null || (width == main.width && height == main.height)) {
                return false;
            }
            if (width != realWindowWidth || height != realWindowHeight) {
                return false;
            }
            int current = org.lwjgl.opengl.GL11C.glGetInteger(
                    org.lwjgl.opengl.GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
            if (current != main.frameBufferId) {
                return false;
            }
            GlStateManager._viewport(0, 0, main.width, main.height);
            return true;
        }
        RenderTarget target = activeWorldTarget();
        if (!worldActive || target == null) {
            return false;
        }
        if (width == target.viewWidth && height == target.viewHeight) {
            return false;
        }
        net.cr512.modernopt.render.WorldCpuProfiler.noteClampGlQuery();
        if (!isCurrentDrawTarget(target)) {
            return false;
        }

        if (width != realWindowWidth || height != realWindowHeight) {
            return false;
        }

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.getWindow() == null) {
            return false;
        }
        if (width != minecraft.getWindow().getWidth() || height != minecraft.getWindow().getHeight()) {
            return false;
        }

        GlStateManager._viewport(0, 0, target.viewWidth, target.viewHeight);
        return true;
    }

    /** True when {@code target} (or its multisampled attachment) is the current draw buffer. */
    private static boolean isCurrentDrawTarget(RenderTarget target) {
        if (target == null || target.frameBufferId < 0) {
            return false;
        }
        int bound = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        if (bound == target.frameBufferId) {
            return true;
        }
        return target instanceof ScaledRenderTarget advanced
                && bound == advanced.activeFramebufferId();
    }

    /**
     * Repairs a window-sized viewport that leaked onto the world target through a
     * {@code bindWrite(false)}. Called from the target's own bind override, so the FBO is known to
     * be current and no GL framebuffer query is needed.
     */
    public static void repairWorldViewport(RenderTarget target, boolean setViewport) {
        if (setViewport || target == null) {
            return;
        }
        if (ScaledRenderTarget.viewportWidth() == target.viewWidth
                && ScaledRenderTarget.viewportHeight() == target.viewHeight) {
            return;
        }
        if (realWindowWidth <= 0 || realWindowHeight <= 0) {
            return;
        }
        if (ScaledRenderTarget.viewportWidth() != realWindowWidth
                || ScaledRenderTarget.viewportHeight() != realWindowHeight) {
            return;
        }
        GlStateManager._viewport(0, 0, target.viewWidth, target.viewHeight);
    }

    /** True when {@code framebuffer} belongs to {@code target}, including an MSAA attachment. */
    private static boolean isWorldFramebuffer(RenderTarget target, int framebuffer) {
        if (target == null) {
            return false;
        }
        if (framebuffer == target.frameBufferId) {
            return true;
        }
        return target instanceof ScaledRenderTarget advanced
                && framebuffer == advanced.activeFramebufferId();
    }

    /**
     * Called right after a framebuffer binding. When the scaled world target becomes the draw
     * buffer while OpenGL still carries a window sized viewport (left behind by a full resolution
     * helper target that was bound with {@code setViewport = false} afterwards), the viewport is
     * corrected to the scaled size.
     *
     * <p>Without this, entities, clouds and the sky are rasterised as if the framebuffer were the
     * full window: their screen centre maps to the target's corner, which is exactly the giant
     * player sliver in the top-right corner and the floating entity fragments in the sky.</p>
     */
    public static void onFramebufferBound(int target, int framebuffer) {
        RenderTarget activeTarget = activeWorldTarget();
        if (shadowPassActive()) {
            return;
        }
        if (!worldActive && !wholeWindowActive) {
            return;
        }
        if (target != org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER
                && target != org.lwjgl.opengl.GL30C.GL_DRAW_FRAMEBUFFER) {
            return;
        }
        int frameWidth;
        int frameHeight;
        if (wholeWindowActive) {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            if (main == null || framebuffer != main.frameBufferId) {
                return;
            }
            frameWidth = main.width;
            frameHeight = main.height;
        } else {
            if (activeTarget == null || !isWorldFramebuffer(activeTarget, framebuffer)) {
                return;
            }
            frameWidth = activeTarget.viewWidth;
            frameHeight = activeTarget.viewHeight;
        }
        if (realWindowWidth <= 0 || realWindowHeight <= 0) {
            return;
        }

        // Only the "window sized viewport leaked onto the small target" case needs repair, and
        // every viewport request made through GlStateManager is tracked, so no GL round trip is
        // needed here. This runs on every framebuffer bind (Sodium rebinds after each chunk layer
        // and Iris binds its own targets), where glGetIntegerv used to cost real milliseconds.
        if (ScaledRenderTarget.viewportWidth() != realWindowWidth
                || ScaledRenderTarget.viewportHeight() != realWindowHeight) {
            return;
        }
        GlStateManager._viewport(0, 0, frameWidth, frameHeight);
    }

    /**
     * Saves the texture unit that {@link Screenshot#takeScreenshot} is about to change.
     *
     * <p>Vanilla binds the main colour texture to the currently active unit and never restores
     * it. Render integrations cache which texture they last bound per unit, so leaving the
     * screen image there desynchronises that cache: the next world frame keeps sampling the
     * screen instead of the block atlas, and the HUD is smeared over every block. Saving and
     * restoring the exact unit and binding makes screenshots side-effect free.</p>
     *
     * <p>The previous implementation moved the read to unit 11 to avoid touching world units.
     * That is unsafe: {@code GlStateManager} caches bindings per unit, and other renderers may
     * bind textures outside that cache. The cached unit 11 binding can then disagree with the
     * real GL binding, and {@code takeScreenshot} downloads whatever texture is actually there
     * (the font atlas, visible as glyphs tiled over the saved image) instead of the world
     * colour. Reading on the current unit and restoring it keeps the cache and GL state in
     * sync.</p>
     */
    public static void saveTextureStateBeforeScreenshot() {
        if (!RenderSystem.isOnRenderThread()) {
            return;
        }
        screenshotTextureUnit = GlStateManager._getActiveTexture();
        screenshotTextureId = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
    }

    /** Restores the unit and binding saved by the method above. */
    public static void restoreTextureStateAfterScreenshot() {
        if (!RenderSystem.isOnRenderThread() || screenshotTextureUnit < 0) {
            return;
        }
        int unit = screenshotTextureUnit;
        int texture = screenshotTextureId;
        screenshotTextureUnit = -1;
        screenshotTextureId = 0;

        GlStateManager._activeTexture(unit);
        GlStateManager._bindTexture(texture);
    }

    /** Drops every GL object; called from the client stopping event so nothing leaks on world exit. */
    public static void shutdown() {
        net.cr512.modernopt.framegen.FrameGenPipeline.shutdown();
        destroyHiZ();
        restoreMainTarget();
        frameWorldTarget = null;
        fastWorldActive = false;
        worldActive = false;
        poseCaptured = false;
        if (fastTarget != null) {
            fastTarget.destroyBuffers();
            fastTarget = null;
        }
        if (scaled != null) {
            scaled.destroyBuffers();
            scaled = null;
        }
        if (fsrTarget != null) {
            fsrTarget.destroyBuffers();
            fsrTarget = null;
        }
        if (fxaaTarget != null) {
            fxaaTarget.destroyBuffers();
            fxaaTarget = null;
        }
        if (smaaColorTarget != null) {
            smaaColorTarget.destroyBuffers();
            smaaColorTarget = null;
        }
        if (smaaEdgeTarget != null) {
            smaaEdgeTarget.destroyBuffers();
            smaaEdgeTarget = null;
        }
        if (smaaBlendTarget != null) {
            smaaBlendTarget.destroyBuffers();
            smaaBlendTarget = null;
        }
        if (wholeWindowOutput != null) {
            wholeWindowOutput.destroyBuffers();
            wholeWindowOutput = null;
        }
        if (hudTarget != null) {
            hudTarget.destroyBuffers();
            hudTarget = null;
        }
        wholeWindowUiReady = false;
        wholeWindowUiSplit = false;
        if (shaders != null) {
            try {
                shaders.close();
            } catch (Throwable ignored) {
            }
            shaders = null;
        }
        shaderFailure = false;
        lastWidth = -1;
        lastHeight = -1;
        lastLevel = null;
        lastUpscaler = null;
        lastUpscalerPercent = -1;
        irisThisFrame = false;
        lastIris = false;
        lastUpscalerSsaa = false;
        jitterIndex = 0;

        // MSR2 cleanup
        msr2ThisFrame = false;
        msr2JitterThisFrame = false;
        msr2ActiveThisFrame = false;
        msrShaderFailure = false;
        msrHistoryValid = false;
        msrFrameIndex = 0;
        destroyMsrCompute();
        msrComputeFailed = false;
        if (lanczosTableTexture != 0) {
            GL11C.glDeleteTextures(lanczosTableTexture);
            lanczosTableTexture = 0;
        }
        if (msr2History != null) {
            msr2History.destroy();
            msr2History = null;
        }
        if (msr2CurrentColor != null) {
            msr2CurrentColor.destroyBuffers();
            msr2CurrentColor = null;
        }
    }

    // ==================== MSR2 METHODS ====================

    /**
     * Invalidates the temporal accumulation without freeing the output-sized history pair.
     * The allocation is reused when the next frames render at the same output size; only
     * {@link #ensureMSR2HistoryTargets} resizes, and only on a real size change. This keeps
     * a scale/upscaler toggle from paying a destroy/create hitch on the first sampled frame.
     */
    private static void resetMsr2History() {
        msrHistoryValid = false;
        msrFrameIndex = 0;
        if (computeAvailable) {
            // An invalidated history texture must not stay attached to image units.
            Msr2TemporalCompute.unbindImage(0, MSR2HistoryTarget.COLOR_FORMAT);
            Msr2TemporalCompute.unbindImage(1, GL30C.GL_R16UI);
        }
    }

    /** Same as {@link #resetMsr2History}, plus a short pre-warm window for the MSR2 targets. */
    private static void resetMsr2HistoryAndWarmup() {
        resetMsr2History();
        requestMsrWarmup();
    }

    /** Starts the MSR2 pre-warm window; the next frames eagerly allocate every MSR2 target. */
    private static void requestMsrWarmup() {
        msrWarmupRemaining = MSR_WARMUP_FRAMES;
    }

    /** True while the first frames after a scale/upscaler change still pre-warm MSR2 targets. */
    public static boolean isMsrWarmingUp() {
        return msrWarmupRemaining > 0;
    }

    /**
     * Eagerly allocates every target the temporal pass needs at the current output size
     * (history pair, current-colour buffer, Lanczos table). Runs at frame start while the
     * pre-warm window is open so the first-use cost never lands mid-sample. Never throws;
     * pixel math is untouched.
     *
     * @param temporalExpected whether this frame can actually dispatch the temporal pass
     *                         (the same &gt;1.11x + compute predicate the frame-start path
     *                         uses). Spatial-only frames only drain the window and allocate
     *                         nothing, so sub-1.11x scales never pay the history cost.
     */
    private static void primeMsrTargets(int outputWidth, int outputHeight, boolean temporalExpected) {
        if (msrWarmupRemaining <= 0) {
            return;
        }
        msrWarmupRemaining--;
        if (!temporalExpected || outputWidth <= 0 || outputHeight <= 0) {
            return;
        }
        // Only MSR2 pays the output-sized history cost; other upscalers just drain the window.
        if (!cachedMsrEnabled || cachedSsaa || !computeAvailable || msrComputeProgram == null) {
            return;
        }
        try {
            ensureMSR2HistoryTargets(outputWidth, outputHeight);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] MSR2 pre-warm: history allocation failed", throwable);
            return;
        }
        try {
            ensureMSR2CurrentColor(outputWidth, outputHeight);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] MSR2 pre-warm: current-colour allocation failed", throwable);
        }
        try {
            ensureLanczosTable();
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] MSR2 pre-warm: Lanczos table build failed", throwable);
        }
        ModernOPT.LOG.info("[BENCH][MSR] warmup {}/{} at {}x{} (history {}, current {}, table {})",
                MSR_WARMUP_FRAMES - msrWarmupRemaining, MSR_WARMUP_FRAMES,
                outputWidth, outputHeight,
                msr2History != null, msr2CurrentColor != null, lanczosTableTexture != 0);
    }

    private static void destroyMSR2HistoryTargets() {
        if (msr2History != null) {
            msr2History.destroy();
            msr2History = null;
        }
    }

    private static void ensureMSR2HistoryTargets(int width, int height) {
        if (msr2History != null && msr2History.getWidth() == width && msr2History.getHeight() == height) {
            return;
        }
        if (msr2History != null) {
            msr2History.destroy();
        }
        msr2History = MSR2HistoryTarget.create(width, height);
        msrHistoryValid = false;
        msrFrameIndex = 0;
        ModernOPT.LOG.info("[ModernOPT] allocated MSR2 history targets at {}x{}", width, height);
    }

    /** EASU-reconstructed current frame at output resolution, used when MSR2 Lanczos is off. */
    private static void ensureMSR2CurrentColor(int width, int height) {
        if (msr2CurrentColor != null && msr2CurrentColor.width == width
                && msr2CurrentColor.height == height) {
            return;
        }
        if (msr2CurrentColor != null) {
            msr2CurrentColor.destroyBuffers();
        }
        msr2CurrentColor = new HalfFloatTarget(width, height);
    }

    // ==================== HIZ TERRAIN CULLING (terrain sections only) ====================
    // 1-frame-lag: pre-render pose capture (GameRenderer path: every mode, Sodium or
    // vanilla) -> post-render build from that frame's depth -> next frame culls against it.
    // First frame after invalidate has hizValid=0 and culls nothing. No entities/BE/particles.
    // Shadow pass never culled (shadowPassActive checked inside every predicate).

    /** True when HiZ section culling may run this frame (config ON, GL 4.3, shaders OK). */
    public static boolean hizEnabled() {
        if (!ModernOptSettings.hizTerrain()) {
            return false;
        }
        try {
            if (!org.lwjgl.opengl.GL.getCapabilities().OpenGL43) {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
        return true;
    }

    /**
     * Whether Sodium is present. Informational only: HiZ no longer bypasses when Sodium is
     * installed. The Beam Sodium hook calls {@link #hizShouldSkipSection} / {@link #isHiZCullingActive},
     * so the pyramid must build with Sodium present. Kept for diagnostics.
     */
    private static boolean hizSodiumInstalled() {
        if (hizSodiumPresent != null) {
            return hizSodiumPresent;
        }
        try {
            Class.forName("net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer",
                    false, RenderPipeline.class.getClassLoader());
            hizSodiumPresent = Boolean.TRUE;
        } catch (Throwable ignored) {
            hizSodiumPresent = Boolean.FALSE;
        }
        return hizSodiumPresent;
    }

    /** Records why the current frame is not culling (bench log only, never throws). */
    private static void hizNoteBypass(String reason) {
        hizBypassReason = reason;
    }

    /** Resets the one-shot HiZ verbose trace budget so a new `!hiz` state re-logs first tests. */
    public static void resetHizTrace() {
        hizTraceDone = 0;
    }

    private static void ensureHizCompute(ResourceProvider resources) {
        if (!hizEnabled() || hizDownsample != null || hizDownsampleFailed) {
            return;
        }
        try {
            hizDownsample = HiZDownsampleCompute.load(resources);
            if (!hizSupportLogged) {
                hizSupportLogged = true;
                ModernOPT.LOG.info("[ModernOPT] HiZ: GL 4.3+ downsample compute available");
            }
        } catch (Throwable throwable) {
            hizDownsample = null;
            hizDownsampleFailed = true;
            ModernOPT.LOG.warn("[ModernOPT] HiZ downsample unavailable, HiZ stays disabled", throwable);
        }
    }

    private static void ensureHiZTargets(int width, int height) {
        if (!hizEnabled()) {
            return;
        }
        if (width <= 0 || height <= 0) {
            return;
        }
        if (hizPyramid != null && hizPyramid.getWidth() == width && hizPyramid.getHeight() == height) {
            return;
        }
        if (hizPyramid != null) {
            hizPyramid.destroy();
            hizPyramid = null;
        }
        try {
            hizPyramid = HiZTerrainPyramid.create(width, height);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] cannot allocate HiZ {}x{}, HiZ stays disabled",
                    width, height, throwable);
            hizPyramid = null;
            hizValid = false;
            return;
        }
        // First frame after (re)allocation: cull nothing (spec: hizValid=0).
        invalidateHiZ();
        if (Boolean.getBoolean("modernopt.bench")) {
            ModernOPT.LOG.info("[BENCH][HIZ] allocated {}x{} levels={}",
                    width, height, hizPyramid.getLevels());
        }
    }

    /** First frame after invalidate: hizValid=0, cull nothing. Mirrors resetMsr2History. */
    public static void invalidateHiZ() {
        hizValid = false;
        hizLayerActive = false;
        hizHasPrevViewProj = hizHasPrevViewProj && hizCpuPrev != null;
        hizNoteBypass("invalidated");
        // Keep the allocation and the previous CPU depth (if any); only new depth validates.
        // When size mismatches the next ensureHiZTargets reallocates and stays invalid.
    }

    private static void destroyHiZ() {
        if (hizDownsample != null) {
            try { hizDownsample.delete(); } catch (Throwable ignored) {}
            hizDownsample = null;
        }
        hizDownsampleFailed = false;
        if (hizPyramid != null) {
            hizPyramid.destroy();
            hizPyramid = null;
        }
        hizValid = false;
        hizLayerActive = false;
        hizHasPrevViewProj = false;
        hizCpuPrev = null;
        hizCpuW = 0;
        hizCpuH = 0;
        hizTested = 0;
        hizCulled = 0;
        hizRejShadow = 0;
        hizRejName = 0;
        hizRejDisabled = 0;
        hizRejInvalid = 0;
        hizRejNoCpu = 0;
        hizRejNoPrev = 0;
        hizRejNoPyramid = 0;
        hizRejNonFinite = 0;
        hizDrawnNear = 0;
        hizDrawnSkyfar = 0;
        hizDrawnVisible = 0;
        hizBuildNanos = 0;
        hizBuildFrames = 0;
        hizLastLogTested = 0;
        hizLastLogCulled = 0;
        hizPoseFresh = false;
        hizBypassReason = "destroyed";
    }

    /** Remembers the current section origin for the next draw check (vanilla path, same thread). */
    public static void hizNoteOrigin(net.minecraft.core.BlockPos pos) {
        hizPendingOrigin = pos;
    }

    /** Per-draw check used by the vanilla {@code renderSectionLayer} wrap (no locals needed). */
    public static boolean hizShouldDrawPending() {
        net.minecraft.core.BlockPos pos = hizPendingOrigin;
        if (pos == null) {
            return true;
        }
        return hizShouldDraw(pos);
    }

    /**
     * Whole-layer skip verdict for the cancellable HEAD hook. Always false in v1: there is
     * no valid whole-layer occlusion test (a per-section verdict cannot cancel a full layer
     * without blanking terrain), and the Sodium-merged method must never be cancelled.
     * Kept as the single place for any future layer-level test. Never throws.
     */
    public static boolean hizShouldSkipLayer(net.minecraft.client.renderer.RenderType renderType) {
        try {
            if (shadowPassActive()) {
                return false;
            }
            if (!isHizCullableLayer(renderType)) {
                return false;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isHizCullableLayer(net.minecraft.client.renderer.RenderType renderType) {
        // Opaque/cutout only. Never translucent/water, never tripwire/debug.
        return renderType == net.minecraft.client.renderer.RenderType.solid()
                || renderType == net.minecraft.client.renderer.RenderType.cutoutMipped()
                || renderType == net.minecraft.client.renderer.RenderType.cutout();
    }

    /**
     * Layer gate for the vanilla {@code renderSectionLayer} path. Decides whether vanilla
     * per-section tests may run. Never culls by itself; the per-section skip happens in
     * {@link #hizShouldDraw}. No Sodium gate: the Beam Sodium hook shares the same pyramid,
     * so the build must run with Sodium present.
     *
     * <p>Deliberately writes NO pose state: the pre-render {@code hizCapturePose} (GameRenderer
     * path, live camera + unjittered world projection) is the single source of truth for the
     * build commit. An earlier revision refreshed {@code hizCurViewProj} here from the layer
     * {@code modelView}; under Sodium the merged method's matrices are not the world view
     * (trace showed camera-height geometry landing on sky rows with a valid rect), which
     * poisoned every verdict. Vanilla values would be equivalent to the capture anyway.</p>
     */
    public static void hizBeginLayer(net.minecraft.client.renderer.RenderType renderType,
            double camX, double camY, double camZ,
            Matrix4f modelView, Matrix4f projection) {
        // The shadow pass uses its own sun matrices; never let it touch HiZ state.
        if (shadowPassActive()) {
            hizNoteBypass("shadow-pass");
            return;
        }
        hizLayerActive = false;
        if (!hizEnabled() || !hizValid || hizCpuPrev == null || !hizHasPrevViewProj) {
            hizNoteBypass(!hizValid ? "invalid" : "disabled-or-no-depth");
            return;
        }
        if (!isHizCullableLayer(renderType)) {
            hizNoteBypass("translucent-layer");
            return;
        }
        if (!hizCurViewProj.isFinite()) {
            hizNoteBypass("bad-matrices");
            return;
        }
        hizLayerActive = true;
    }

    /**
     * Clean API for the Beam Sodium hook: skip verdict for one 16x16x16 terrain section.
     *
     * @param originX section origin X (block coords, 16-aligned)
     * @param originY section origin Y (block coords, 16-aligned)
     * @param originZ section origin Z (block coords, 16-aligned)
     * @param renderTypeName render layer name (e.g. "solid", "cutout_mipped", "cutout",
     *                       "translucent"); opaque/cutout only, translucent rejected by name
     * @return true to SKIP (cull) the section, false to draw. Never throws; any failure
     *         draws. Shadow pass never culls (checked inside). No entity APIs.
     */
    public static boolean hizShouldSkipSection(int originX, int originY, int originZ,
            String renderTypeName) {
        try {
            // Shadow pass uses sun matrices: never cull, even if the caller forgets to check.
            if (shadowPassActive()) {
                hizNoteBypass("shadow-pass");
                hizRejShadow++;
                return false;
            }
            // Type check by caller + name safety here: only solid/cutout families cull.
            if (!isHizCullableName(renderTypeName)) {
                hizRejName++;
                return false;
            }
            // Split gates (same verdicts as the old combined check) so the bench line shows
            // which one eats sections. First failure wins.
            if (!hizEnabled()) {
                hizRejDisabled++;
                return false;
            }
            if (!hizValid) {
                hizRejInvalid++;
                return false;
            }
            if (hizCpuPrev == null) {
                hizRejNoCpu++;
                return false;
            }
            if (!hizHasPrevViewProj) {
                hizRejNoPrev++;
                return false;
            }
            if (hizPyramid == null) {
                hizRejNoPyramid++;
                return false;
            }
            // Reached the depth test: count it so [BENCH][HIZ] proves the hook fires.
            hizTested++;
            if (!hizCurViewProj.isFinite()) {
                hizRejNonFinite++;
                return false;
            }
            // One-shot verbose trace: eligibility only, budget is CLAIMED at emit time for
            // verdicts with a valid rect (or culled), so degenerate early-outs (near/behind/
            // off-screen/sky) can no longer eat the 8 lines. Only reachable when hizEnabled.
            boolean traceThis = hizTraceDone < 8;
            boolean draw = hizTestSection(originX, originY, originZ, traceThis, renderTypeName);
            return !draw;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * True when HiZ has valid previous-frame depth and per-section queries may cull.
     * Beam Sodium hook fast-path: check once per frame/chunk, then call
     * {@link #hizShouldSkipSection} per section. Shadow pass always reports inactive.
     * Same gates as the skip path (minus the per-call name check): no vanilla-layer
     * dependency, so it stays live when Sodium merges the vanilla section path away.
     */
    public static boolean isHiZCullingActive() {
        try {
            if (shadowPassActive()) {
                return false;
            }
            return hizEnabled() && hizValid && hizCpuPrev != null && hizHasPrevViewProj
                    && hizPyramid != null && hizCurViewProj.isFinite();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Name-safety guard for the Sodium hook: opaque/cutout only. The caller also checks the
     * RenderType, but a string check here keeps a future translucent/water/tripwire layer from
     * ever being culled even if the caller passes the wrong type.
     */
    private static boolean isHizCullableName(String renderTypeName) {
        if (renderTypeName == null) {
            return false;
        }
        String n = renderTypeName.toLowerCase(java.util.Locale.ROOT);
        if (n.contains("transluc")) {
            return false;
        }
        if (n.contains("tripwire")) {
            return false;
        }
        return n.contains("solid") || n.contains("cutout");
    }

    /**
     * Conservative per-section test against the previous frame's max-depth.
     *
     * @return true to draw, false to skip. Never skips unless every check passes.
     */
    public static boolean hizShouldDraw(net.minecraft.core.BlockPos origin) {
        if (!hizLayerActive || !hizValid || hizCpuPrev == null || !hizHasPrevViewProj) {
            return true;
        }
        if (shadowPassActive()) {
            hizNoteBypass("shadow-pass");
            return true;
        }
        hizTested++;
        try {
            // Vanilla path never traces (trace budget is reserved for the Sodium hook).
            return hizTestSection(origin.getX(), origin.getY(), origin.getZ(), false, null);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Shared conservative occlusion test for one 16x16x16 section origin. Projects the AABB
     * (origin + 16) with the PREVIOUS view-projection (matches hizCpuPrev), dilates by
     * camera-delta + margin, never culls within 8 blocks, sky/far never culled.
     * Counts culled in hizCulled. Never throws.
     *
     * <p>CODE ANSWER (wall-at-4-blocks diagnosis): this test reads ONLY the tiny CPU copy
     * {@code hizCpuPrev} (mip 2 of the GPU max-pyramid, e.g. 240x135 for a 960x540 source) —
     * never the GPU pyramid directly. The copy holds linearized depth 0..1 (0 = near plane,
     * 1 = far/sky), max-filtered over each 4x4 source block, NaN/Inf sanitized to 1.0. A dirt
     * wall 4 blocks out linearizes to ~0.004 (near 0.05, far ~1000: linear ~= dist/far), so
     * wall pixels ARE near-zero in the copy and sections fully behind the wall project onto
     * them with nearestLinear (~0.01-0.02 at 10-20 blocks) clearly above maxDepth + margin —
     * the depth data itself can prove occlusion. If such sections still draw, the eater is a
     * gate, not the data. Prime suspect for the wall run is {@code drawn-near}: sections are
     * 16^3, so anything whose nearest corner is within 8 blocks of the camera always draws,
     * and a wall starting 4 blocks out puts the whole first section row behind/around it
     * inside that shell. Runner-up is {@code drawn-visible}, which lumps behind-camera,
     * off-screen-in-previous-frame (1-frame lag + pan motion), degenerate rects, maxDepth
     * sky (rect straddles the wall silhouette so its max is 1.0) and genuinely visible.
     * The per-gate counters on the [BENCH][HIZ] line will say which one it is.</p>
     *
     * @return true to draw, false to skip (occluded).
     */
    private static boolean hizTestSection(int originX, int originY, int originZ,
            boolean trace, String traceName) {
        try {
            // 16x16x16 section AABB in world space.
            double minX = originX;
            double minY = originY;
            double minZ = originZ;
            double maxX = minX + 16.0;
            double maxY = minY + 16.0;
            double maxZ = minZ + 16.0;

            // Camera-delta dilation: the previous depth is 1 frame old. Expand the projected
            // bounds conservatively so camera motion can only shrink culling, never grow it.
            double dx = hizCurCamX - hizPrevCamX;
            double dy = hizCurCamY - hizPrevCamY;
            double dz = hizCurCamZ - hizPrevCamZ;
            double camDelta = Math.sqrt(dx * dx + dy * dy + dz * dz);
            // Base 1.5% NDC margin + 1% per block moved, capped at 8%. Depth margin 0.002 + delta.
            double uvMargin = Math.min(0.08, 0.015 + camDelta * 0.01);
            double depthMargin = Math.min(0.02, 0.002 + camDelta * 0.002);
            // Large nearby sections are never worth the risk in v1: always draw within 8 blocks.
            double nearestDistSq = nearestDistanceSq(minX, minY, minZ, maxX, maxY, maxZ,
                    hizCurCamX, hizCurCamY, hizCurCamZ);
            if (nearestDistSq < 64.0) {
                hizDrawnNear++;
                return true;
            }

            double minU = 1.0, maxU = -1.0, minV = 1.0, maxV = -1.0;
            double nearestLinear = 1.0;
            boolean anyBehind = false;
            // Project 8 corners with the PREVIOUS view-projection (matches hizCpuPrev).
            // Column-major JOML rows: clip.x = m00*x + m10*y + m20*z + m30,
            // clip.y = m01*x + m11*y + m21*z + m31, clip.z = m02*x + m12*y + m22*z + m32,
            // clip.w = m03*x + m13*y + m23*z + m33 (the perspective row, -z_view).
            // The w row must NOT use m30/m31/m32 (that is the translation column, which for
            // VP equals the projection's own column: 2*far*near/(near-far) * z_world, i.e.
            // w > 0 only for negative world z). That transposition made every rect degenerate
            // (behind-camera/off-screen) and culled stay 0 across all scenes.
            for (int i = 0; i < 8; i++) {
                double x = (i & 1) == 0 ? minX : maxX;
                double y = (i & 2) == 0 ? minY : maxY;
                double z = (i & 4) == 0 ? minZ : maxZ;
                double w = hizPrevViewProj.m03() * x + hizPrevViewProj.m13() * y
                        + hizPrevViewProj.m23() * z + hizPrevViewProj.m33();
                if (!(w > 1.0e-6)) {
                    anyBehind = true;
                    break;
                }
                double px = hizPrevViewProj.m00() * x + hizPrevViewProj.m10() * y
                        + hizPrevViewProj.m20() * z + hizPrevViewProj.m30();
                double py = hizPrevViewProj.m01() * x + hizPrevViewProj.m11() * y
                        + hizPrevViewProj.m21() * z + hizPrevViewProj.m31();
                double pz = hizPrevViewProj.m02() * x + hizPrevViewProj.m12() * y
                        + hizPrevViewProj.m22() * z + hizPrevViewProj.m32();
                double ndcX = px / w;
                double ndcY = py / w;
                double ndcZ = pz / w;
                double u = ndcX * 0.5 + 0.5;
                double v = ndcY * 0.5 + 0.5;
                if (u < minU) minU = u;
                if (u > maxU) maxU = u;
                if (v < minV) minV = v;
                if (v > maxV) maxV = v;
                // NDC z -1..1 -> non-linear 0..1, then reuse the copy-shader linearize approx.
                // The CPU copy already stores linear depth, so convert the test depth the same way
                // with the stored near/far is ideal; without them, compare conservatively in NDC:
                // use linear via inverse of the copy formula with last near/far.
                double nonLinear = ndcZ * 0.5 + 0.5;
                double linear = linearizeDepth(nonLinear, hizLastNear, hizLastFar);
                if (linear < nearestLinear) {
                    nearestLinear = linear;
                }
            }
            if (anyBehind) {
                // Corner behind the previous camera: cannot prove occlusion. Lumped into
                // drawn-visible (conservative draw, not a data rejection). No trace: no rect.
                hizDrawnVisible++;
                return true;
            }
            // Fully off-screen in the previous frame: frustum culling owns this, HiZ stays out.
            // No trace: no rect.
            if (maxU < 0.0 || minU > 1.0 || maxV < 0.0 || minV > 1.0) {
                hizDrawnVisible++;
                return true;
            }
            // Far plane / sky: linear ~1.0 can never be proven occluded. No trace: no rect.
            if (!(nearestLinear < 0.999)) {
                hizDrawnSkyfar++;
                return true;
            }
            minU = Math.max(0.0, minU - uvMargin);
            maxU = Math.min(1.0, maxU + uvMargin);
            minV = Math.max(0.0, minV - uvMargin);
            maxV = Math.min(1.0, maxV + uvMargin);
            if (minU >= maxU || minV >= maxV) {
                hizDrawnVisible++;
                return true;
            }
            // Rect space is hizCpuPrev texels = the small downloaded mip (mip 2, e.g.
            // 240x135 for a 960x540 source), NOT level-0 pixels. The GPU pyramid's level 0
            // stays full-res for the max-filter chain, but the CPU test only ever samples
            // the mip-2 copy, so u/v map onto cpuW/cpuH here. Orientation matches the copy:
            // blit.vsh writes texCoord = Position.xy with no flip, so buffer row 0 is NDC
            // y = -1 (screen bottom), exactly what row = v*H addresses. No (1-v) flip.
            int x0 = (int) Math.floor(minU * hizCpuW);
            int x1 = (int) Math.ceil(maxU * hizCpuW);
            int y0 = (int) Math.floor(minV * hizCpuH);
            int y1 = (int) Math.ceil(maxV * hizCpuH);
            x0 = Math.max(0, x0); x1 = Math.min(hizCpuW, x1);
            y0 = Math.max(0, y0); y1 = Math.min(hizCpuH, y1);
            if (x0 >= x1 || y0 >= y1) {
                hizDrawnVisible++;
                if (trace) {
                    hizTraceRect(traceName, originX, originY, originZ,
                            x0, y0, x1, y1, Double.NaN, nearestLinear, depthMargin,
                            "visible-depth");
                }
                return true;
            }
            // v1 sampling: test the 4 corners + centre of the projected rect (cheap, conservative
            // because the buffer holds max depth: missing the true max only shrinks culling).
            float maxDepth = 0.0f;
            maxDepth = Math.max(maxDepth, cpuDepthAt(x0, y0));
            maxDepth = Math.max(maxDepth, cpuDepthAt(x1 - 1, y0));
            maxDepth = Math.max(maxDepth, cpuDepthAt(x0, y1 - 1));
            maxDepth = Math.max(maxDepth, cpuDepthAt(x1 - 1, y1 - 1));
            maxDepth = Math.max(maxDepth, cpuDepthAt((x0 + x1) / 2, (y0 + y1) / 2));
            if (!(maxDepth > 0.0f) || maxDepth >= 1.0f) {
                // Rect sees only sky/far (e.g. straddles the wall silhouette): max is 1.0,
                // nothing can be proven behind it. Counted as visible (conservative draw).
                hizDrawnVisible++;
                if (trace) {
                    hizTraceRect(traceName, originX, originY, originZ,
                            x0, y0, x1, y1, maxDepth, nearestLinear, depthMargin,
                            "visible-depth");
                }
                return true;
            }
            // Occluded only when even the nearest corner is clearly behind the farthest occluder.
            if (nearestLinear > maxDepth + depthMargin) {
                hizCulled++;
                if (trace) {
                    hizTraceRect(traceName, originX, originY, originZ,
                            x0, y0, x1, y1, maxDepth, nearestLinear, depthMargin,
                            "culled");
                }
                return false;
            }
            hizDrawnVisible++;
            if (trace) {
                hizTraceRect(traceName, originX, originY, originZ,
                        x0, y0, x1, y1, maxDepth, nearestLinear, depthMargin,
                        "visible-depth");
            }
            return true;
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Claimed trace emit: only verdicts WITH a valid rect (or culled, which implies one)
     * reach here. Claims one of 8 budget slots and logs the line; degenerate early-outs
     * never call this, so they can no longer eat the budget. If the whole run produces no
     * line, zero sections ever reached a real depth comparison — itself the diagnosis.
     * Pure logging: never affects the verdict. Never throws.
     */
    private static void hizTraceRect(String traceName, int originX, int originY, int originZ,
            int x0, int y0, int x1, int y1, double maxDepth, double nearest,
            double margin, String verdict) {
        try {
            if (hizTraceDone >= 8) {
                return;
            }
            hizTraceDone++;
            hizEmitTrace(traceName, originX, originY, originZ, x0, y0, x1, y1,
                    maxDepth, nearest, margin, verdict);
        } catch (Throwable ignored) {
            // Logging must never break a culling verdict.
        }
    }

    /**
     * One-shot verbose trace for the wall-occlusion diagnosis. Each line
     * carries the section origin, layer name, projected CPU rect, sampled max depth, the
     * section's nearest linearized depth, the depth margin, the verdict and the camera.
     * Pure logging: never affects the verdict. Never throws.
     */
    private static void hizEmitTrace(String traceName, int originX, int originY, int originZ,
            int x0, int y0, int x1, int y1, double maxDepth, double nearest,
            double margin, String verdict) {
        try {
            ModernOPT.LOG.info("[BENCH][HIZ-TRACE] origin=({},{},{}) name={} rect=({},{},{},{})"
                            + " maxDepth={} nearest={} margin={} verdict={} cam=({},{},{})",
                    originX, originY, originZ, String.valueOf(traceName), x0, y0, x1, y1,
                    String.format(java.util.Locale.ROOT, "%.4f", maxDepth),
                    String.format(java.util.Locale.ROOT, "%.4f", nearest),
                    String.format(java.util.Locale.ROOT, "%.4f", margin), verdict,
                    String.format(java.util.Locale.ROOT, "%.2f", hizCurCamX),
                    String.format(java.util.Locale.ROOT, "%.2f", hizCurCamY),
                    String.format(java.util.Locale.ROOT, "%.2f", hizCurCamZ));
        } catch (Throwable ignored) {
            // Logging must never break a culling verdict.
        }
    }

    private static double nearestDistanceSq(double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ, double cx, double cy, double cz) {
        double dx = 0.0;
        if (cx < minX) dx = minX - cx;
        else if (cx > maxX) dx = cx - maxX;
        double dy = 0.0;
        if (cy < minY) dy = minY - cy;
        else if (cy > maxY) dy = cy - maxY;
        double dz = 0.0;
        if (cz < minZ) dz = minZ - cz;
        else if (cz > maxZ) dz = cz - maxZ;
        return dx * dx + dy * dy + dz * dz;
    }

    private static float cpuDepthAt(int x, int y) {
        try {
            int clampedX = Math.max(0, Math.min(hizCpuW - 1, x));
            int clampedY = Math.max(0, Math.min(hizCpuH - 1, y));
            float value = hizCpuPrev.get(clampedY * hizCpuW + clampedX);
            if (!(value >= 0.0f && value <= 1.0f)) {
                return 1.0f;
            }
            return value;
        } catch (Throwable ignored) {
            return 1.0f;
        }
    }

    private static float hizLastNear = 0.05f;
    private static float hizLastFar = 1000.0f;

    private static double linearizeDepth(double nonLinear, float near, float far) {
        if (!(nonLinear >= 0.0 && nonLinear <= 1.0)) {
            return 1.0;
        }
        if (nonLinear >= 1.0) {
            return 1.0;
        }
        double n = Math.max(0.001, near);
        double f = Math.max(n + 0.001, far);
        double linear = (2.0 * n) / (f + n - (2.0 * nonLinear - 1.0) * (f - n));
        if (!(linear >= 0.0 && linear <= 1.0)) {
            return 1.0;
        }
        return Math.min(1.0, Math.max(0.0, linear));
    }

    private static float[] extractNearFar(Matrix4f projection) {
        float m22 = projection.m22();
        float m32 = projection.m32();
        float denomPlus = m22 + 1.0f;
        float denomMinus = m22 - 1.0f;
        if (Math.abs(denomPlus) < 1.0e-6f || Math.abs(denomMinus) < 1.0e-6f || !projection.isFinite()) {
            return new float[]{0.05f, 1000.0f};
        }
        float far = m32 / denomPlus;
        float near = m32 / denomMinus;
        if (!(near > 0.0f) || !(far > near) || !Float.isFinite(near) || !Float.isFinite(far)) {
            return new float[]{0.05f, 1000.0f};
        }
        // Clamp absurd values from orthographic or custom projections.
        if (near < 0.01f || near > 10.0f || far < 10.0f || far > 100000.0f) {
            return new float[]{0.05f, 1000.0f};
        }
        return new float[]{near, far};
    }

    private static void hizBuildFromWorld(RenderTarget source) {
        if (!hizEnabled() || source == null || source.width <= 0 || source.height <= 0) {
            if (!hizEnabled()) {
                hizNoteBypass("disabled");
            }
            return;
        }
        // Never sample the multisampled depth: resolveTo() only resolves colour, so the
        // single-sampled depth texture is stale while MSAA is active. Cull nothing instead.
        // 2x SSAA depth is single-sampled and valid (source is the 2x scaled target).
        if (source instanceof ScaledRenderTarget scaledSrc && scaledSrc.activeSamples() > 1) {
            hizNoteBypass("msaa-depth");
            hizValid = false;
            return;
        }
        // No Sodium gate: the Beam Sodium hook shares this pyramid, so the build must run
        // with Sodium present. Depth source is the world-only scaled/fastTarget single-sample
        // depth (after resolveMsaa in finishWorldFrame); hand/HUD never touch it.
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || !(minecraft.getResourceManager() instanceof ResourceProvider resources)) {
            return;
        }
        if (!ensureShaders(minecraft) || shaders == null || !shaders.hasHiZ()) {
            if (!hizLoggedNoShaders) {
                hizLoggedNoShaders = true;
                ModernOPT.LOG.info("[BENCH][HIZ] copy shader unavailable, HiZ stays disabled");
            }
            hizNoteBypass("no-shaders");
            hizValid = false;
            return;
        }
        ensureHizCompute(resources);
        if (hizDownsampleFailed) {
            // Spec safe fallback: without the downsample compute, HiZ stays disabled.
            hizNoteBypass("no-compute");
            hizValid = false;
            return;
        }
        int depthTexture = source.getDepthTextureId();
        if (depthTexture <= 0) {
            hizNoteBypass("no-depth");
            hizValid = false;
            return;
        }
        ensureHiZTargets(source.width, source.height);
        if (hizPyramid == null) {
            hizNoteBypass("no-target");
            hizValid = false;
            return;
        }
        long start = System.nanoTime();
        try {
            // Commit the pre-render pose (GameRenderer path: every mode, Sodium or vanilla).
            // Without a fresh capture the depth below matches no known matrices: cull nothing
            // instead of testing stale data. First frame after invalidate has hizValid=0 and
            // returns before this point via the stale previous state.
            if (!hizPoseFresh) {
                hizNoteBypass("no-pose");
                hizValid = false;
                return;
            }
            // Near/far captured pre-render in hizCapturePose; falls back to defaults on frame one.
            float near = hizLastNear;
            float far = hizLastFar;
            hizCopySrcId = depthTexture;
            hizCopySrcW = source.width;
            hizCopySrcH = source.height;
            // World-only source is the scaled/fastTarget depth: always standard convention
            // (0 near, 1 far). Iris packs own only their own depth texture (whole-window
            // path below); reversed values never land in this target.
            hizCopyReversed = 0.0F;
            ShaderLibrary.beginPassState();
            try {
                hizPyramid.bindWriteLevel0();
                hizCopyFboStatus = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER);
                ShaderLibrary.drawHiZCopy(shaders.hizCopy, depthTexture,
                        source.width, source.height, near, far, 0.0F);
            } finally {
                ShaderLibrary.endPassState();
                source.bindWrite(true);
            }
            hizDownsampleLevels();
            hizDownloadToCpu();
            // The depth just built matches the pre-render matrices: publish as previous frame.
            hizPrevViewProj.set(hizCurViewProj);
            hizHasPrevViewProj = true;
            hizPrevCamX = hizCurCamX;
            hizPrevCamY = hizCurCamY;
            hizPrevCamZ = hizCurCamZ;
            hizPoseFresh = false;
            hizValid = true;
            hizNoteBypass(hizCulled > 0 ? "culling" : "no-occlusion");
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] HiZ build failed, culling nothing", throwable);
            hizNoteBypass("build-failed");
            hizValid = false;
        } finally {
            hizBuildNanos += System.nanoTime() - start;
            hizBuildFrames++;
            maybeLogHiz();
        }
    }

    private static void hizBuildFromWholeWindow(RenderTarget main) {
        if (!hizEnabled() || main == null || main.width <= 0 || main.height <= 0) {
            if (!hizEnabled()) {
                hizNoteBypass("disabled");
            }
            return;
        }
        // No Sodium gate: Beam Sodium hook shares this pyramid. Whole-window + Iris prefers
        // the pack depth, else the small main depth. Never MSAA depth: the whole-window main
        // is single-sampled.
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || !(minecraft.getResourceManager() instanceof ResourceProvider resources)) {
            return;
        }
        if (shaders == null || !shaders.hasHiZ()) {
            // ensureShaders was already checked in beginWholeWindowFrame; do not rebuild here.
            hizNoteBypass("no-shaders");
            hizValid = false;
            return;
        }
        ensureHizCompute(resources);
        if (hizDownsampleFailed) {
            hizNoteBypass("no-compute");
            hizValid = false;
            return;
        }
        // Whole-window + Iris: prefer the pack depth, fallback to the small main depth.
        // Never sample MSAA depth; the whole-window main is single-sampled.
        // Convention follows provenance, not guesswork: reversed (1 near, 0 far) exactly
        // when the id came from the Iris pipeline, standard otherwise. Vanilla no-pack
        // depth and the small main depth are always standard.
        int depthTexture = main.getDepthTextureId();
        float depthReversed = 0.0F;
        if (IrisCompat.isShaderPackInUse()) {
            int irisDepth = IrisCompat.depthTextureId();
            if (irisDepth > 0) {
                depthTexture = irisDepth;
                depthReversed = 1.0F;
            }
        }
        if (depthTexture <= 0) {
            hizNoteBypass("no-depth");
            hizValid = false;
            return;
        }
        ensureHiZTargets(main.width, main.height);
        if (hizPyramid == null) {
            hizNoteBypass("no-target");
            hizValid = false;
            return;
        }
        long start = System.nanoTime();
        try {
            // Same freshness gate as the world-only path: depth without a pre-render pose
            // from this frame must never validate.
            if (!hizPoseFresh) {
                hizNoteBypass("no-pose");
                hizValid = false;
                return;
            }
            float near = hizLastNear;
            float far = hizLastFar;
            hizCopySrcId = depthTexture;
            hizCopySrcW = main.width;
            hizCopySrcH = main.height;
            hizCopyReversed = depthReversed;
            ShaderLibrary.beginPassState();
            try {
                hizPyramid.bindWriteLevel0();
                hizCopyFboStatus = GL30C.glCheckFramebufferStatus(GL30C.GL_FRAMEBUFFER);
                ShaderLibrary.drawHiZCopy(shaders.hizCopy, depthTexture,
                        main.width, main.height, near, far, depthReversed);
            } finally {
                ShaderLibrary.endPassState();
                main.bindWrite(true);
            }
            hizDownsampleLevels();
            hizDownloadToCpu();
            hizPrevViewProj.set(hizCurViewProj);
            hizHasPrevViewProj = true;
            hizPrevCamX = hizCurCamX;
            hizPrevCamY = hizCurCamY;
            hizPrevCamZ = hizCurCamZ;
            hizPoseFresh = false;
            hizValid = true;
            hizNoteBypass(hizCulled > 0 ? "culling" : "no-occlusion");
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] HiZ whole-window build failed, culling nothing", throwable);
            hizNoteBypass("build-failed");
            hizValid = false;
        } finally {
            hizBuildNanos += System.nanoTime() - start;
            hizBuildFrames++;
            maybeLogHiz();
        }
    }

    private static void hizDownsampleLevels() {
        // Dispatch count is observed by the one-shot [BENCH][HIZ-COPY] line: it proves the
        // max-pyramid was actually built. The only silent-skip-yet-valid paths are the two
        // early-outs below (missing compute program or <2 levels); both leave dispatches=0
        // while the build still reports valid=true, which the log line then exposes.
        hizCopyDispatches = 0;
        if (hizPyramid == null || hizDownsample == null) {
            return;
        }
        int levels = hizPyramid.getLevels();
        if (levels < 2) {
            return;
        }
        hizDownsample.bind();
        try {
            for (int dstLevel = 1; dstLevel < levels; dstLevel++) {
                int srcLevel = dstLevel - 1;
                hizPyramid.bindImageLevel(srcLevel, 0, false);
                hizPyramid.bindImageLevel(dstLevel, 1, true);
                hizDownsample.setIVec2("SrcSize",
                        hizPyramid.mipWidth(srcLevel), hizPyramid.mipHeight(srcLevel));
                hizDownsample.setIVec2("DstSize",
                        hizPyramid.mipWidth(dstLevel), hizPyramid.mipHeight(dstLevel));
                int groupsX = (hizPyramid.mipWidth(dstLevel) + 7) / 8;
                int groupsY = (hizPyramid.mipHeight(dstLevel) + 7) / 8;
                GL43.glDispatchCompute(groupsX, groupsY, 1);
                hizCopyDispatches++;
                GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT
                        | GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
            }
        } finally {
            hizDownsample.unbind();
            HiZTerrainPyramid.unbindImage(0);
            HiZTerrainPyramid.unbindImage(1);
        }
    }

    private static void hizDownloadToCpu() {
        if (hizPyramid == null) {
            return;
        }
        // GPU-only hot path: the compute pyramid already holds the max filter, so read one
        // small mip directly instead of the full level 0 + a CPU 4x4 loop. Mip 2 (when it
        // exists) covers exactly the old 4x4 blocks at ~1/16th of the sync bytes. The buffer
        // is reused across frames so there is no per-frame allocateDirect.
        int levels = hizPyramid.getLevels();
        int readLevel = Math.min(2, Math.max(0, levels - 1));
        int cpuW = hizPyramid.mipWidth(readLevel);
        int cpuH = hizPyramid.mipHeight(readLevel);
        int tex = hizPyramid.getTexture();
        int prevActive = GlStateManager._getActiveTexture();
        int prevBinding = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        try {
            GlStateManager._bindTexture(tex);
            int count = cpuW * cpuH;
            java.nio.FloatBuffer target = hizCpuPrev;
            if (target == null || target.capacity() != count
                    || hizCpuW != cpuW || hizCpuH != cpuH) {
                target = java.nio.ByteBuffer.allocateDirect(count * 4)
                        .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
            } else {
                target.clear();
            }
            GL11C.glGetTexImage(GL11C.GL_TEXTURE_2D, readLevel,
                    GL11C.GL_RED, GL11C.GL_FLOAT, target);
            // Sanitize in place: NaN/Inf/out-of-range must read as far (1.0), never poison tests.
            // Min/max/mean/sky-fraction are gathered in this same pass (no extra loop) for the
            // one-shot [BENCH][HIZ-COPY] line: a blank copy (all 1.0) vs a sampling bug look
            // identical in per-section traces, but the mip stats tell them apart.
            float cMin = Float.POSITIVE_INFINITY;
            float cMax = Float.NEGATIVE_INFINITY;
            double cSum = 0.0;
            int cSky = 0;
            for (int i = 0; i < count; i++) {
                float v = target.get(i);
                if (!(v >= 0.0f && v <= 1.0f)) {
                    v = 1.0f;
                    target.put(i, v);
                }
                if (v < cMin) {
                    cMin = v;
                }
                if (v > cMax) {
                    cMax = v;
                }
                cSum += v;
                if (v >= 1.0f) {
                    cSky++;
                }
            }
            target.rewind();
            hizCpuPrev = target;
            hizCpuW = cpuW;
            hizCpuH = cpuH;
            hizMaybeLogCopy(count, cMin, cMax, cSum, cSky, readLevel, cpuW, cpuH);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[ModernOPT] HiZ readback failed, culling nothing", throwable);
            hizValid = false;
        } finally {
            try {
                GlStateManager._bindTexture(prevBinding);
                GlStateManager._activeTexture(prevActive);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * One-shot copy diagnostics, first valid build per process. Proves the linearize-copy quad
     * and the downsample dispatches actually executed: {@code dispatches} is the number of
     * compute levels dispatched this build (0 with a valid pyramid means the pyramid was
     * never max-filtered), {@code fbo} is the copy framebuffer status, and the min/max/mean/
     * sky-fraction describe the downloaded mip itself. A wall-filling view with min = max =
     * 1.0 means the copy is blank (quad never ran / wrong source id / FBO incomplete);
     * per-section traces alone cannot distinguish that from a sampling bug. Never throws.
     */
    private static void hizMaybeLogCopy(int count, float min, float max, double sum, int sky,
            int readLevel, int cpuW, int cpuH) {
        try {
            if (hizCopyLogged) {
                return;
            }
            hizCopyLogged = true;
            double mean = count == 0 ? Double.NaN : sum / count;
            double skyFrac = count == 0 ? Double.NaN : (double) sky / count;
            ModernOPT.LOG.info("[BENCH][HIZ-COPY] src={} srcSize={}x{} fbo=0x{} dispatches={}"
                            + " readMip={} cpu={}x{} rev={} min={} max={} mean={} skyFrac={}",
                    hizCopySrcId, hizCopySrcW, hizCopySrcH,
                    Integer.toHexString(hizCopyFboStatus), hizCopyDispatches,
                    readLevel, cpuW, cpuH, hizCopyReversed > 0.5F ? 1 : 0,
                    String.format(java.util.Locale.ROOT, "%.4f", min),
                    String.format(java.util.Locale.ROOT, "%.4f", max),
                    String.format(java.util.Locale.ROOT, "%.4f", mean),
                    String.format(java.util.Locale.ROOT, "%.4f", skyFrac));
        } catch (Throwable ignored) {
            // Logging must never break a build.
        }
    }

    private static void maybeLogHiz() {
        if (!Boolean.getBoolean("modernopt.bench")) {
            return;
        }
        // Functional log: tested/culled/buildMs + bypass reason. First build plus every 240th
        // (aligned with GL debug cadence). No GpuProfiler SECTIONS change.
        if (hizBuildFrames != 1 && hizBuildFrames % 240 != 0) {
            return;
        }
        double buildMs = hizBuildFrames == 0 ? 0.0 : (hizBuildNanos / 1_000_000.0) / hizBuildFrames;
        ModernOPT.LOG.info("[BENCH][HIZ] tested={} culled={} buildMs={} valid={} cpu={}x{} bypass={}"
                        + " rejShadow={} rejName={} rejDisabled={} rejInvalid={} rejNoCpu={} rejNoPrev={}"
                        + " rejNoPyramid={} rejNonFinite={} drawnNear={} drawnSkyfar={} drawnVisible={}",
                hizTested, hizCulled, String.format("%.3f", buildMs), hizValid, hizCpuW, hizCpuH,
                hizBypassReason,
                hizRejShadow, hizRejName, hizRejDisabled, hizRejInvalid, hizRejNoCpu, hizRejNoPrev,
                hizRejNoPyramid, hizRejNonFinite, hizDrawnNear, hizDrawnSkyfar, hizDrawnVisible);
        hizLastLogTested = hizTested;
        hizLastLogCulled = hizCulled;
    }

    private static void reconstructMsr2(RenderTarget main, RenderTarget source) {
        ShaderLibrary library = shaders;
        if (library == null || !library.hasMsr()) {
            throw new IllegalStateException("MSR2 shaders not available");
        }
        if (!computeAvailable || msrComputeProgram == null) {
            // GPUs without GL 4.3 (or a failed compute compile) use the spatial MSR2 shader.
            reconstructSpatial(main, source);
            return;
        }
        int outWidth = main.width;
        int outHeight = main.height;
        int sourceWidth = source.width;
        int sourceHeight = source.height;
        int sourceTexture = source.getColorTextureId();
        int depthTexture = source.getDepthTextureId();

        // MSR2 never runs the spatial-only reconstruction path, which is where the shared
        // inverse projection is normally built. Compute it here, otherwise reprojection uses a stale
        // matrix (identity on the first frame) and the history is sampled at wrong UVs.
        // On the very first world frame the projection may not have been captured yet; that
        // must not kill the whole MSR2 pass (it used to throw and fall back to FSR 1 forever).
        boolean projectionValid = true;
        currentProjection.invert(inverseProjection);
        if (!inverseProjection.isFinite()) {
            inverseProjection.identity();
            projectionValid = false;
            msrHistoryValid = false;
        }

        // Iris owns the scene depth buffer. In the normal path it is at source resolution (the
        // whole Iris pipeline is sized from the redirected main target), so it can be sampled
        // with input UVs. In whole-window mode the small main target already carries the correct
        // world depth; the pack's depth texture may still be window-sized, so use main instead.
        if (irisThisFrame) {
            int irisDepth = IrisCompat.depthTextureId();
            if (irisDepth > 0) {
                depthTexture = irisDepth;
            }
        }

        // Below ~1.11x the temporal pass costs more than it saves: a plain sharpened blit is
        // both faster and artefact-free. The first frame still runs temporal to initialise the
        // history because this decision depends only on the current scale, not on history.
        // Match the allocation/jitter predicate exactly (both dimensions) so a frame that never
        // received history targets can never fall into the temporal path.
        boolean temporalWorthIt = (float) outWidth > sourceWidth * 1.11F
                && (float) outHeight > sourceHeight * 1.11F;
        boolean useCompute = temporalWorthIt && computeAvailable
                && msrComputeProgram != null;
        if (wholeWindowActive && temporalWorthIt && useCompute && !loggedWholeWindowMsr2) {
            loggedWholeWindowMsr2 = true;
            ModernOPT.LOG.info("[ModernOPT] MSR2 temporal active in whole-window "
                            + "({}x{} -> {}x{}, Iris depth {}, motion vectors {})",
                    sourceWidth, sourceHeight, outWidth, outHeight,
                    irisThisFrame, ModernOptSettings.msr2MotionVectors());
        }
        if (!temporalWorthIt) {
            // 100 % with SMAA/FXAA, 90-99 %, or any scale where the temporal pass is not worth
            // it: use the spatial MSR2 present. History targets are deliberately not allocated
            // for these frames, so this path must return before the history-null check.
            ShaderLibrary.beginPassState();
            try {
                GlStateManager._colorMask(true, true, true, true);
                main.bindWrite(true);
                if (sourceWidth == outWidth && sourceHeight == outHeight) {
                    // Exact 1:1: MSR2's edge-aware CAS present is slightly closer to native
                    // than a plain copy and costs nothing extra.
                    drawMsrSpatialSingle(library.msrSpatial, sourceTexture, depthTexture,
                            sourceWidth, sourceHeight, cachedMsrSharpness / 100.0F,
                            cachedMsrEdgeAware, (float) cachedMsrDepthThreshold);
                } else {
                    // 90-99 %: the 5-tap MSR2 spatial shader averages source texels and loses
                    // ~28 % of native sharpness here. Use the same Lanczos-2 kernel as FSR1's
                    // small-upscale path (or a plain bilinear present when Lanczos is off);
                    // measured 95 %: sharpness ratio ~0.95 vs ~0.72 before.
                    if (ModernOptSettings.msr2Lanczos() && library.hasLanczos()) {
                        float radius = ModernOptSettings.msr2Lanczos3() ? 3.0F : 2.0F;
                        drawLanczosSingle(library.lanczos, sourceTexture,
                                source.getDepthTextureId(), sourceWidth, sourceHeight,
                                outWidth, outHeight, radius, true);
                    } else {
                        drawFilterSingle(library.bilinear, sourceTexture, sourceWidth, sourceHeight,
                                outWidth, outHeight, 0.0F, 0.0F);
                    }
                }
            } finally {
                ShaderLibrary.endPassState();
                main.bindWrite(true);
            }
            return;
        }

        // Temporal only from here on: the output-resolution history pair must exist.
        if (msr2History == null) {
            throw new IllegalStateException("MSR2 history targets not allocated");
        }
        if (msr2History.getWidth() != outWidth || msr2History.getHeight() != outHeight) {
            // A resize slipped through beginWorldFrame (Alt+Enter, F11, window drag): recreate
            // before anything samples a stale ping-pong pair.
            ensureMSR2HistoryTargets(outWidth, outHeight);
        }

        boolean useLanczos = ModernOptSettings.msr2Lanczos() && library.hasLanczos();
        int currentColorTexture = sourceTexture;
        int currentColorWidth = sourceWidth;
        int currentColorHeight = sourceHeight;
        if (temporalWorthIt && !useLanczos) {
            // EASU base for MSR2: reconstruct the jittered low-resolution frame once at output
            // resolution, then let the temporal pass reuse that image. This is cheaper than the
            // 6x6 Lanczos kernel and much sharper than a plain bilinear fetch.
            // Profile-only timings around the prepass; uniforms and draws are untouched.
            GpuProfiler.begin(GpuProfiler.MSR_DEJIT);
            GpuProfiler.beginCpuMsrDejit();
            try {
                ensureMSR2CurrentColor(outWidth, outHeight);
                ShaderLibrary.beginPassState();
                try {
                    msr2CurrentColor.bindWrite(true);
                    // The temporal history is unjittered, so the prepass must reconstruct the current
                    // frame at its unjittered positions: shift the source sampling by the jitter
                    // offset, exactly like the Lanczos kernel does inside the compute pass.
                    setUniform2f(library.easu, "Jitter", jitterX, jitterY);
                    drawFilterSingle(library.easu, sourceTexture, sourceWidth, sourceHeight,
                            outWidth, outHeight, 0.0F, 0.0F);
                } finally {
                    ShaderLibrary.endPassState();
                }
            } finally {
                GpuProfiler.endCpuMsrDejit();
                GpuProfiler.end(GpuProfiler.MSR_DEJIT);
            }
            currentColorTexture = msr2CurrentColor.getColorTextureId();
            currentColorWidth = outWidth;
            currentColorHeight = outHeight;
        }

        // Fused Lanczos reconstruction at every scale: the source frame is fed straight
        // into the compute shader, which reconstructs it with its own polyphase Lanczos
        // kernel (UseLanczos stays set). Same kernel radius, same anti-ringing budget and
        // bilinear chroma as the old output-resolution prepass (the table is the analytic
        // sinc kernel quantized to 1/128-pixel phases), but without a fullscreen
        // intermediate write/read of the output-resolution target. The EASU prepass
        // (Lanczos off) is kept: it has no in-compute equivalent.
        // The <=50 % low-scale gate still lives in runComputeTemporal and still only affects
        // the variance/history uniforms there; reconstruction is now fused at every scale.
        // currentColorTexture/Width/Height already point at the source frame, and useLanczos
        // is passed through to runComputeTemporal unchanged.

        if (temporalWorthIt) {
            int motionTexture = 0;
            if (ModernOptSettings.msr2MotionVectors() && motionVectors != null) {
                // The entity boxes were collected during the world pass; rasterise them now that
                // the scene depth buffer is complete.
                motionTexture = motionVectors.render(depthTexture, sourceWidth, sourceHeight);
                frameGenMotionTexture = motionTexture;
                frameGenMotionWidth = sourceWidth;
                frameGenMotionHeight = sourceHeight;
            }
            if (!loggedMsrInputs) {
                loggedMsrInputs = true;
                ModernOPT.LOG.info(
                        "[BENCH][MSR2INPUT] iris={} irisDepth={} depth={} motion={} mvOn={} src={}x{} out={}x{} pack='{}' paired={} nativeHand={}",
                        irisThisFrame,
                        irisThisFrame ? IrisCompat.depthTextureId() : -2,
                        depthTexture, motionTexture,
                        ModernOptSettings.msr2MotionVectors(), sourceWidth, sourceHeight,
                        outWidth, outHeight,
                        irisThisFrame ? IrisCompat.currentPackName() : "-",
                        irisThisFrame && IrisCompat.isPairedPackActive(),
                        nativeHand());
            }
            runComputeTemporalTimed(sourceWidth, sourceHeight, outWidth, outHeight,
                    currentColorTexture, currentColorWidth, currentColorHeight,
                    depthTexture, useLanczos, motionTexture);
            // The just-written ping-pong side becomes the read side for the sharpen pass.
            msr2History.swap();
        }

        int temporalColor = temporalWorthIt ? msr2History.getReadColorTexture() : sourceTexture;

        // ===== SHARPEN / PRESENT =====
        // History is already at output resolution, so this is an RCAS pass (or a plain copy
        // when sharpening is off), not an EASU upsample. Keeping EASU here would blur the
        // detail that the output-resolution history just preserved.
        // Profile-only timings around the temporal RCAS present; the draws are untouched.
        // The spatial fallback below shares this block but is deliberately untimed so the
        // MSR_RCAS section always means "temporal sharpen present".
        boolean msrRcasTimed = temporalWorthIt;
        if (msrRcasTimed) {
            GpuProfiler.begin(GpuProfiler.MSR_RCAS);
            GpuProfiler.beginCpuMsrRcas();
        }
        ShaderLibrary.beginPassState();
        try {
            GlStateManager._colorMask(true, true, true, true);
            main.bindWrite(true);
            if (temporalWorthIt) {
                int outW = outWidth;
                int outH = outHeight;
                if (cachedMsrSharpness > 0) {
                    drawFilterSingle(library.rcas, temporalColor, outW, outH, outW, outH,
                            cachedMsrSharpness / 100.0F,
                            Boolean.getBoolean("modernopt.bench.rcasLuma") ? 1.0F : 0.0F);
                } else {
                    drawFilterSingle(library.bilinear, temporalColor, outW, outH, outW, outH,
                            0.0F, 0.0F);
                }
            } else {
                drawMsrSpatialSingle(library.msrSpatial, temporalColor, depthTexture,
                        sourceWidth, sourceHeight, cachedMsrSharpness / 100.0F,
                        cachedMsrEdgeAware, (float) cachedMsrDepthThreshold);
            }
        } finally {
            ShaderLibrary.endPassState();
            main.bindWrite(true);
            if (msrRcasTimed) {
                GpuProfiler.endCpuMsrRcas();
                GpuProfiler.end(GpuProfiler.MSR_RCAS);
            }
        }

        if (temporalWorthIt) {
            // A degenerate projection must not validate the history it just skipped. Keep the
            // current frame as the first valid sample instead.
            msrHistoryValid = projectionValid;
            msrFrameIndex++;
            // Save the current camera pose for the next frame's reprojection.
            previousProjection.set(currentProjection);
            previousView.set(currentView);
            previousCameraX = currentCameraX;
            previousCameraY = currentCameraY;
            previousCameraZ = currentCameraZ;
        }
    }

    /**
     * Profile-only timing wrapper around {@link #runComputeTemporal}: the dispatch, the
     * uniforms and the barrier inside are untouched, this only brackets them with the
     * MSR_COMPUTE GPU/CPU sections nested inside UPSCALE.
     */
    private static void runComputeTemporalTimed(int sourceWidth, int sourceHeight,
            int outWidth, int outHeight, int currentColorTexture,
            int currentColorWidth, int currentColorHeight, int depthTexture,
            boolean useLanczos, int motionTexture) {
        GpuProfiler.begin(GpuProfiler.MSR_COMPUTE);
        GpuProfiler.beginCpuMsrCompute();
        try {
            runComputeTemporal(sourceWidth, sourceHeight, outWidth, outHeight,
                    currentColorTexture, currentColorWidth, currentColorHeight,
                    depthTexture, useLanczos, motionTexture);
        } finally {
            GpuProfiler.endCpuMsrCompute();
            GpuProfiler.end(GpuProfiler.MSR_COMPUTE);
        }
    }

    /**
     * GL 4.3 compute temporal pass.
     *
     * <p>Order is mandatory: upload/bind the SSBO, bind every input texture to an explicit
     * unit and pass that unit to the program, bind the write FBO and the two image units, then
     * dispatch an 8x8 workgroup grid and issue a memory barrier before anyone samples the
     * result.</p>
     */
    private static void runComputeTemporal(int sourceWidth, int sourceHeight,
            int outWidth, int outHeight, int currentColorTexture,
            int currentColorWidth, int currentColorHeight, int depthTexture,
            boolean useLanczos, int motionTexture) {
        Msr2TemporalCompute compute = msrComputeProgram;
        if (compute == null) {
            throw new IllegalStateException("MSR2 compute program is not loaded");
        }

        int historyColorRead = msr2History.getReadColorTexture();
        int historyDepthRead = msr2History.getReadDepthTexture();
        int historyColorWrite = msr2History.getWriteColorTexture();
        int historyDepthWrite = msr2History.getWriteDepthTexture();

        int previousActive = GlStateManager._getActiveTexture();
        // The compute pass uses explicit units 4-9. Save every binding so the next upscaler and
        // the shader pack see exactly the state they left behind, not six cleared units.
        int[] previousTextures = new int[6];
        for (int i = 0; i < previousTextures.length; i++) {
            GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + 4 + i);
            previousTextures[i] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        }
        GlStateManager._activeTexture(previousActive);
        try {
            // Explicit texture units: the compute program's sampler uniforms are set to these
            // exact indices below, so it can never read a default/unbound unit.
            bindTextureUnit(GL13C.GL_TEXTURE0 + 4, currentColorTexture);
            bindTextureUnit(GL13C.GL_TEXTURE0 + 5, depthTexture);
            bindTextureUnit(GL13C.GL_TEXTURE0 + 6, historyColorRead);
            bindTextureUnit(GL13C.GL_TEXTURE0 + 7, historyDepthRead);
            bindTextureUnit(GL13C.GL_TEXTURE0 + 8, ensureLanczosTable());
            bindTextureUnit(GL13C.GL_TEXTURE0 + 9, motionTexture);

            compute.bind();
            compute.setInt("CurrentColor", 4);
            compute.setInt("CurrentDepth", 5);
            compute.setInt("HistoryColor", 6);
            compute.setInt("HistoryDepth", 7);
            compute.setInt("LanczosTable", 8);
            compute.setInt("MotionVectors", 9);

            compute.setVec2("InputSize", (float) sourceWidth, (float) sourceHeight);
            compute.setVec2("ColorSize", (float) currentColorWidth, (float) currentColorHeight);
            compute.setVec2("OutputSize", (float) outWidth, (float) outHeight);
            compute.setVec2("Jitter", jitterX, jitterY);
            compute.setInt("UseLanczos", useLanczos ? 1 : 0);
            compute.setInt("LanczosRadius", ModernOptSettings.msr2Lanczos3() ? 3 : 2);
            // Low-scale tuning (same <=50 % gate as reconstructMsr2): at a 2x+ ratio each
            // source texel covers four output pixels, so camera motion is subpixel-small
            // in source space and the history stays valid longer. Accumulate more
            // strongly (+0.10, still under the shader's 0.95 clamp) and keep the
            // acceptance box tighter (x0.75): the source-res variance footprint already
            // spans twice as many output pixels, so the box must shrink to stay tight.
            // Above 50 % both uniforms are exactly as before. The bench noHistory audit
            // flag keeps forcing zero history.
            boolean lowScale = (float) outWidth > (float) sourceWidth * 1.99F
                    && (float) outHeight > (float) sourceHeight * 1.99F;
            float varianceScale = (float) cachedMsrVarianceScale;
            if (lowScale) {
                varianceScale *= 0.75F;
            }
            compute.setFloat("VarianceScale", varianceScale);
            compute.setFloat("DepthThreshold", (float) cachedMsrDepthThreshold);
            // Audit-only zero-history run: the temporal pass then outputs the reconstructed
            // current frame, which isolates spatial quality from the history blend.
            float historyWeight = Boolean.getBoolean("modernopt.bench.noHistory")
                    ? 0.0F : (float) cachedMsrHistoryWeight;
            if (lowScale && historyWeight > 0.0F) {
                historyWeight = Math.min(0.95F, historyWeight + 0.10F);
            }
            compute.setFloat("HistoryWeight", historyWeight);

            tempVec3.set((float) (currentCameraX - previousCameraX),
                    (float) (currentCameraY - previousCameraY),
                    (float) (currentCameraZ - previousCameraZ));
            compute.setVec3("CameraDelta", tempVec3.x, tempVec3.y, tempVec3.z);
            compute.setMatrix4("ViewRotation", currentView);
            compute.setMatrix4("PrevViewRotation", previousView);
            compute.setMatrix4("InvProjection", inverseProjection);
            compute.setMatrix4("PrevProjection", previousProjection);
            compute.setFloat("HistoryValid", msrHistoryValid ? 1.0F : 0.0F);
            compute.setFloat("DepthValid", depthTexture != 0 ? 1.0F : 0.0F);
            compute.setFloat("MotionValid", motionTexture != 0 ? 1.0F : 0.0F);
            // Quality-agent uniforms (bench-gated, default 0 = legacy behaviour bit-for-bit).
            compute.setFloat("ReactiveThreshold",
                    Float.parseFloat(System.getProperty("modernopt.bench.reactiveThreshold", "0")));
            compute.setFloat("ReactiveStrength",
                    Float.parseFloat(System.getProperty("modernopt.bench.reactiveStrength", "0")));
            compute.setFloat("MotionDilate",
                    Boolean.getBoolean("modernopt.bench.motionDilate") ? 1.0F : 0.0F);
            compute.setFloat("ChromaClamp",
                    Boolean.getBoolean("modernopt.bench.chromaClamp") ? 1.0F : 0.0F);

            msr2History.bindWriteForCompute();
            compute.bindImage(0, historyColorWrite, MSR2HistoryTarget.COLOR_FORMAT);
            compute.bindImage(1, historyDepthWrite, GL30C.GL_R16UI);

            // Workgroup size in msr_temporal.comp is 8x8; the history and the dispatch are at the
            // output resolution now.
            int groupsX = (outWidth + 7) / 8;
            int groupsY = (outHeight + 7) / 8;
            GL43.glDispatchCompute(groupsX, groupsY, 1);

            // Without this the spatial pass can sample the history before imageStore lands.
            GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT
                    | GL42.GL_TEXTURE_FETCH_BARRIER_BIT
                    | GL43.GL_SHADER_STORAGE_BARRIER_BIT);

            Msr2TemporalCompute.unbindImage(0, MSR2HistoryTarget.COLOR_FORMAT);
            Msr2TemporalCompute.unbindImage(1, GL30C.GL_R16UI);
            compute.unbind();
        } finally {
            // Restore units 4-9. Leaving the large MSR2 history/current/motion textures there
            // poisons the texture cache for the next upscaler (switching from MSR2 to
            // Bilinear/Nearest made the whole-window frame about 35% slower until the textures
            // were rebound).
            for (int i = 0; i < previousTextures.length; i++) {
                GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + 4 + i);
                GlStateManager._bindTexture(previousTextures[i]);
            }
            GlStateManager._activeTexture(previousActive);
        }
    }

    /**
     * Emergency cleanup when the MSR2 pass throws: detach compute state, unbind the history
     * framebuffer and put the real main target back before the FSR 1 fallback runs.
     */
    private static void releaseMsrState(RenderTarget main) {
        if (msrComputeProgram != null) {
            msrComputeProgram.unbind();
        }
        if (computeAvailable) {
            Msr2TemporalCompute.unbindImage(0, MSR2HistoryTarget.COLOR_FORMAT);
            Msr2TemporalCompute.unbindImage(1, GL30C.GL_R16UI);
        }
        if (msr2History != null) {
            msr2History.unbind();
        }
        // GlStateManager now tracks the default FBO; binding main afterwards is guaranteed to
        // issue a real glBindFramebuffer and restore the native viewport.
        main.bindWrite(true);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0);
    }

    private static void bindTextureUnit(int glTextureUnit, int texture) {
        GlStateManager._activeTexture(glTextureUnit);
        GlStateManager._bindTexture(texture);
    }

    /**
     * Builds the polyphase Lanczos table: one row per 1/128-pixel phase, six taps at offsets
     * -2..+3. This is the CPU twin of the table sampling in {@code msr_temporal.comp}; both use
     * the same 129 entries, and the shader round-trips the fractional phase to the nearest one.
     */
    private static float[] buildLanczosWeights(int radius) {
        float[] table = new float[LANCZOS_PHASES * LANCZOS_TAPS];
        for (int phase = 0; phase < LANCZOS_PHASES; phase++) {
            double fraction = phase / (double) (LANCZOS_PHASES - 1);
            for (int tap = 0; tap < LANCZOS_TAPS; tap++) {
                double x = (tap - 2) - fraction;
                // Texture layout is width = phase (x, fastest), height = tap (y). Uploading a
                // phase-major array would transpose the table and turn the kernel into a
                // horizontal smear at low render scales.
                table[tap * LANCZOS_PHASES + phase] = (float) lanczosKernel(x, radius);
            }
        }
        return table;
    }

    private static double lanczosKernel(double x, int radius) {
        x = Math.abs(x);
        if (x < 1.0e-5) {
            return 1.0;
        }
        if (x >= radius) {
            return 0.0;
        }
        double px = Math.PI * x;
        return radius * Math.sin(px) * Math.sin(px / radius) / (px * px);
    }

    /**
     * Lazily creates the 129x12 R32F polyphase texture (six taps for radius 2 on rows 0..5, six
     * for radius 3 on rows 6..11). A texture is used rather than a uniform array because
     * dynamically indexed uniform arrays made the NVIDIA compiler lower the whole table onto the
     * local stack and fail with "invalid local parameter number".
     */
    static int ensureLanczosTable() {
        if (lanczosTableTexture != 0) {
            return lanczosTableTexture;
        }
        int previousActive = GlStateManager._getActiveTexture();
        int previousTexture = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        int texture = GL11C.glGenTextures();
        try {
            GlStateManager._bindTexture(texture);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_S, org.lwjgl.opengl.GL12C.GL_CLAMP_TO_EDGE);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_WRAP_T, org.lwjgl.opengl.GL12C.GL_CLAMP_TO_EDGE);
            java.nio.FloatBuffer data = org.lwjgl.system.MemoryUtil.memAllocFloat(
                    LANCZOS_PHASES * LANCZOS_TAPS * 2);
            try {
                data.put(LANCZOS_WEIGHTS_2);
                data.put(LANCZOS_WEIGHTS_3);
                data.flip();
                GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_R32F,
                        LANCZOS_PHASES, LANCZOS_TAPS * 2, 0,
                        GL11C.GL_RED, GL11C.GL_FLOAT, data);
            } finally {
                org.lwjgl.system.MemoryUtil.memFree(data);
            }
            lanczosTableTexture = texture;
            return texture;
        } finally {
            GlStateManager._bindTexture(previousTexture);
            GlStateManager._activeTexture(previousActive);
        }
    }

    private static void drawFullscreenQuad() {
        com.mojang.blaze3d.vertex.BufferBuilder buffer = RenderSystem.renderThreadTesselator()
                .begin(com.mojang.blaze3d.vertex.VertexFormat.Mode.QUADS, com.mojang.blaze3d.vertex.DefaultVertexFormat.BLIT_SCREEN);
        buffer.addVertex(0.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 0.0F, 0.0F);
        buffer.addVertex(1.0F, 1.0F, 0.0F);
        buffer.addVertex(0.0F, 1.0F, 0.0F);
        com.mojang.blaze3d.vertex.BufferUploader.draw(buffer.buildOrThrow());
    }

    /**
     * Fast blit using glBlitFramebuffer for TBDR-friendly final output.
     * Avoids fragment shader overhead for simple copies.
     */
    private static void blitFramebuffer(int sourceTexture, int targetFramebuffer,
                                        int sourceWidth, int sourceHeight, int targetWidth, int targetHeight) {
        RenderSystem.assertOnRenderThread();
        org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_READ_FRAMEBUFFER, 0);
        org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_DRAW_FRAMEBUFFER, targetFramebuffer);
        org.lwjgl.opengl.GL11C.glReadBuffer(org.lwjgl.opengl.GL30C.GL_COLOR_ATTACHMENT0);
        org.lwjgl.opengl.GL30C.glBlitFramebuffer(
                0, 0, sourceWidth, sourceHeight,
                0, 0, targetWidth, targetHeight,
                org.lwjgl.opengl.GL11C.GL_COLOR_BUFFER_BIT,
                org.lwjgl.opengl.GL11C.GL_LINEAR
        );
        org.lwjgl.opengl.GL30C.glBindFramebuffer(org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER, 0);
    }

    // ===== Safe Uniform Setters (null-checked, like ShaderLibrary.draw) =====

    private static void setUniform2f(ShaderInstance shader, String name, float x, float y) {
        Uniform u = shader.getUniform(name);
        if (u != null) u.set(x, y);
    }

    private static void setUniform1f(ShaderInstance shader, String name, float x) {
        Uniform u = shader.getUniform(name);
        if (u != null) u.set(x);
    }

    private static void setUniform3f(ShaderInstance shader, String name, float x, float y, float z) {
        Uniform u = shader.getUniform(name);
        if (u != null) u.set(x, y, z);
    }

    private static void setUniform4f(ShaderInstance shader, String name, float x, float y,
            float z, float w) {
        Uniform u = shader.getUniform(name);
        if (u != null) u.set(x, y, z, w);
    }

    private static void setUniformMatrix4f(ShaderInstance shader, String name, Matrix4f mat) {
        Uniform u = shader.getUniform(name);
        if (u != null) u.set(mat);
    }
}







