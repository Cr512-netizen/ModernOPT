// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.config;

/**
 * Per-frame snapshot of the client config. Reading {@code ModConfigSpec} values allocates and
 * validates on every call, so the render thread only ever sees these plain fields.
 */
public final class ModernOptSettings {

    private static volatile boolean enabled = true;
    private static volatile boolean ssaa;
    private static volatile boolean fxaa;
    private static volatile boolean overlay;
    private static volatile boolean logFps = false;
    private static volatile int renderScalePercent = 75;
    private static volatile boolean dynamicMovingResolution;
    private static volatile int softness = 35;
    private static volatile int fsrEasuSharpness = 0;
    private static volatile int fsrRcasSharpness = 25;
    private static volatile UpscalerType upscaler = UpscalerType.FSR1;
    private static volatile MsaaLevel msaa = MsaaLevel.OFF;
    private static volatile int shadowMapResolution = 2048;
    private static volatile double shadowUpdateInterval = 2.0;
    private static volatile boolean shadowDynamicSkip = false;
    private static volatile int shadowTargetUpdates = 60;
    private static volatile boolean fp16World = false;
    private static volatile int hudScalePercent = 100;
    private static volatile boolean scaleWholeWindow;

    // Frame generation
    private static volatile boolean frameGenEnabled = false;
    private static volatile int frameGenMultiplier = 2;
    private static volatile int frameGenMinBaseFps = 40;
    private static volatile boolean frameGenDebugOverlay = false;
    private static volatile boolean frameGenReportFps = true;

    // Client lighting
    private static volatile int lightUpdateInterval = 2;
    private static volatile int lightmapUpdateInterval = 2;

    // Particles
    private static volatile int particleRenderDistance = 64;

    // MSR2 settings
    private static volatile boolean msr2Enabled = false;
    private static volatile boolean msr2Lanczos = true;
    private static volatile boolean msr2Lanczos3 = false;
    private static volatile boolean msr2MotionVectors = true;
    private static volatile boolean msr2PackTaa = true;
    private static volatile double msr2VarianceScale = 2.0;
    private static volatile boolean msr2EdgeAware = true;
    private static volatile int msr2Sharpness = 50;
    private static volatile double msr2DepthThreshold = 0.02;
    private static volatile double msr2HistoryWeight = 0.70;

    // DRS settings
    private static volatile boolean msr2DynamicRes = true;
    private static volatile int msr2TemporalMinFps = 40;
    private static volatile int msr2ScaleStep = 5;
    private static volatile int msr2MinScale = 50;

    private ModernOptSettings() {
    }

    public static void refresh() {
        if (!ModernOptConfig.SPEC.isLoaded()) {
            return;
        }
        enabled = ModernOptConfig.ENABLED.get();
        overlay = ModernOptConfig.SHOW_OVERLAY.get();
        logFps = ModernOptConfig.LOG_FPS.get();
        renderScalePercent = ModernOptConfig.RENDER_SCALE_PERCENT.get();
        dynamicMovingResolution = ModernOptConfig.DYNAMIC_MOVING_RESOLUTION.get();
        upscaler = ModernOptConfig.UPSCALER.get();
        softness = ModernOptConfig.SOFTNESS.get();
        fsrEasuSharpness = ModernOptConfig.FSR_EASU_SHARPNESS.get();
        fsrRcasSharpness = ModernOptConfig.FSR_RCAS_SHARPNESS.get();
        msaa = ModernOptConfig.MSAA.get();
        ssaa = ModernOptConfig.SSAA.get();
        fxaa = ModernOptConfig.FXAA.get();
        shadowMapResolution = ModernOptConfig.SHADOW_MAP_RESOLUTION.get();
        shadowUpdateInterval = ModernOptConfig.SHADOW_UPDATE_INTERVAL.get();
        shadowDynamicSkip = ModernOptConfig.SHADOW_DYNAMIC_SKIP.get();
        shadowTargetUpdates = ModernOptConfig.SHADOW_TARGET_UPDATES.get();
        fp16World = ModernOptConfig.FP16_WORLD.get();
        hudScalePercent = ModernOptConfig.HUD_SCALE_PERCENT.get();
        scaleWholeWindow = ModernOptConfig.SCALE_WHOLE_WINDOW.get();

        frameGenEnabled = ModernOptConfig.FRAMEGEN_ENABLED.get();
        frameGenMultiplier = ModernOptConfig.FRAMEGEN_MULTIPLIER.get();
        frameGenMinBaseFps = ModernOptConfig.FRAMEGEN_MIN_BASE_FPS.get();
        frameGenDebugOverlay = ModernOptConfig.FRAMEGEN_DEBUG_OVERLAY.get();
        frameGenReportFps = ModernOptConfig.FRAMEGEN_REPORT_FPS.get();
        lightUpdateInterval = ModernOptConfig.LIGHT_UPDATE_INTERVAL.get();
        lightmapUpdateInterval = ModernOptConfig.LIGHTMAP_UPDATE_INTERVAL.get();
        particleRenderDistance = ModernOptConfig.PARTICLE_RENDER_DISTANCE.get();

        // MSR2 is selected by the upscaler dropdown; the old boolean is kept only so existing
        // config files do not fail validation. It no longer overrides another upscaler.
        msr2Enabled = upscaler == UpscalerType.MSR2;
        msr2Lanczos = ModernOptConfig.MSR2_LANCZOS.get();
        msr2Lanczos3 = ModernOptConfig.MSR2_LANCZOS3.get();
        msr2MotionVectors = ModernOptConfig.MSR2_MOTION_VECTORS.get();
        msr2PackTaa = ModernOptConfig.MSR2_PACK_TAA.get();
        msr2VarianceScale = ModernOptConfig.MSR2_VARIANCE_SCALE.get();
        msr2EdgeAware = ModernOptConfig.MSR2_EDGE_AWARE.get();
        msr2Sharpness = ModernOptConfig.MSR2_SHARPNESS.get();
        msr2DepthThreshold = ModernOptConfig.MSR2_DEPTH_THRESHOLD.get();
        msr2HistoryWeight = ModernOptConfig.MSR2_HISTORY_WEIGHT.get();

        // DRS
        msr2DynamicRes = ModernOptConfig.MSR2_DYNAMIC_RES.get();
        msr2TemporalMinFps = ModernOptConfig.MSR2_TEMPORAL_MIN_FPS.get();
        msr2ScaleStep = ModernOptConfig.MSR2_SCALE_STEP.get();
        msr2MinScale = ModernOptConfig.MSR2_MIN_SCALE.get();
    }

    public static boolean enabled() {
        return enabled;
    }

    public static boolean ssaa() {
        return ssaa;
    }

    public static boolean fxaa() {
        return fxaa;
    }

    public static boolean overlay() {
        return overlay;
    }

    public static boolean logFps() {
        return logFps;
    }

    public static int renderScalePercent() {
        return renderScalePercent;
    }

    /** Lower the internal resolution while the camera is moving. */
    public static boolean dynamicMovingResolution() {
        return dynamicMovingResolution;
    }

    public static int softness() {
        return softness;
    }

    public static int fsrEasuSharpness() {
        return fsrEasuSharpness;
    }

    public static int fsrRcasSharpness() {
        return fsrRcasSharpness;
    }

    // Deprecated alias for compatibility
    @Deprecated
    public static int fsrSharpness() {
        return fsrRcasSharpness;
    }

    public static UpscalerType upscaler() {
        return upscaler;
    }

    public static MsaaLevel msaa() {
        return msaa;
    }

    /** Requested shadow map resolution in pixels (512, 1024, 2048 or 4096). */
    public static int shadowMapResolution() {
        return shadowMapResolution;
    }

    /** Average number of frames per shadow rebuild (1 = every frame, 1.5 = two draws then a skip). */
    public static double shadowUpdateInterval() {
        return shadowUpdateInterval;
    }

    /** Derive the shadow interval from the measured FPS instead of using the manual value. */
    public static boolean shadowDynamicSkip() {
        return shadowDynamicSkip;
    }

    /** Desired shadow-map rebuilds per second when dynamic skip is enabled (30-144). */
    public static int shadowTargetUpdates() {
        return shadowTargetUpdates;
    }
    /** Render the pre-upscale image into an RGBA16F buffer instead of RGBA8. */
    public static boolean fp16World() {
        return fp16World;
    }

    /** Resolution the HUD is rendered at, in percent of the window (50-100). */
    public static int hudScalePercent() {
        return hudScalePercent;
    }

    /** Scale the whole frame (world + HUD + presentation) instead of only the world target. */
    public static boolean scaleWholeWindow() {
        return scaleWholeWindow;
    }

    // Frame generation getters
    public static boolean frameGenEnabled() {
        return frameGenEnabled;
    }

    /** Frames displayed per real frame (2-4). */
    public static int frameGenMultiplier() {
        return frameGenMultiplier;
    }

    /** Do not generate frames below this real frame rate. */
    public static int frameGenMinBaseFps() {
        return frameGenMinBaseFps;
    }

    public static boolean frameGenDebugOverlay() {
        return frameGenDebugOverlay;
    }

    public static boolean frameGenReportFps() {
        return frameGenReportFps;
    }

    /** Maximum distance in blocks at which particles are submitted for rendering. */
    public static int particleRenderDistance() {
        return particleRenderDistance;
    }

    /** Run the client light engine every N frames; 1 is vanilla. */
    public static int lightUpdateInterval() {
        return lightUpdateInterval;
    }

    /** Rebuild the 16x16 lightmap texture at most every N frames; 1 is vanilla. */
    public static int lightmapUpdateInterval() {
        return lightmapUpdateInterval;
    }

    // MSR2 getters
    public static boolean msr2Enabled() {
        return msr2Enabled;
    }

    public static boolean msr2Lanczos() {
        return msr2Lanczos;
    }

    public static boolean msr2Lanczos3() {
        return msr2Lanczos3;
    }

    public static boolean msr2MotionVectors() {
        return msr2MotionVectors;
    }

    /** True when the Iris pack's TAA owns sub-pixel jitter and MSR2 must not add R2 on top. */
    public static boolean msr2PackTaa() {
        return msr2PackTaa;
    }

    public static double msr2VarianceScale() {
        return msr2VarianceScale;
    }

    public static boolean msr2EdgeAware() {
        return msr2EdgeAware;
    }

    public static int msr2Sharpness() {
        return msr2Sharpness;
    }

    public static double msr2DepthThreshold() {
        return msr2DepthThreshold;
    }

    public static double msr2HistoryWeight() {
        return msr2HistoryWeight;
    }

    // DRS getters
    public static boolean msr2DynamicRes() {
        return msr2DynamicRes;
    }

    public static int msr2TemporalMinFps() {
        return msr2TemporalMinFps;
    }

    public static int msr2ScaleStep() {
        return msr2ScaleStep;
    }

    public static int msr2MinScale() {
        return msr2MinScale;
    }
}
