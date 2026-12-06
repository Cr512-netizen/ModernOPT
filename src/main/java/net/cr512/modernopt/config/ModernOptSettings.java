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
    private static volatile boolean smaa;
    private static volatile boolean overlay;
    private static volatile boolean logFps = false;
    private static volatile int renderScalePercent = 75;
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
    private static volatile boolean nativeHand;
    private static boolean benchmarkInitialScaleApplied;

    // Frame generation
    private static volatile boolean frameGenEnabled = false;
    private static volatile int frameGenMultiplier = 2;
    private static volatile int frameGenMinBaseFps = 40;
    private static volatile boolean frameGenDebugOverlay = false;
    private static volatile boolean frameGenReportFps = true;

    // Particles
    private static volatile int particleRenderDistance = 64;

    // HiZ terrain culling (terrain sections only, default OFF)
    private static volatile boolean hizTerrain = false;

    // Multi-draw-indirect batching (ModernOPT-owned passes only, default OFF)
    private static volatile boolean multiDi = false;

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
        // Benchmark-only: start the first state at its own render scale instead of the config
        // default. Changing scale after world load can leave Iris/Complementary in a slow
        // terrain state (75->50 measured ~130 FPS instead of ~216), so the benchmark must not
        // take that path when measuring 50%. Later states still change scale; run those in
        // separate processes when accurate FPS matters.
        if (Boolean.getBoolean("modernopt.bench") && !benchmarkInitialScaleApplied) {
            benchmarkInitialScaleApplied = true;
            String initial = System.getProperty("modernopt.bench.initialScale");
            if (initial == null) {
                String states = System.getProperty("modernopt.bench.states");
                if (states != null && !states.isBlank()) {
                    String first = states.split(",")[0].trim();
                    int dash = first.indexOf('-');
                    if (dash >= 0) {
                        int end = dash + 1;
                        while (end < first.length() && Character.isDigit(first.charAt(end))) {
                            end++;
                        }
                        if (end > dash + 1) {
                            initial = first.substring(dash + 1, end);
                        }
                    }
                }
            }
            if (initial != null) {
                try {
                    renderScalePercent = Math.max(25, Math.min(100,
                            Integer.parseInt(initial.trim())));
                } catch (NumberFormatException ignored) {
                    // Keep the configured value.
                }
            }
        }
        upscaler = ModernOptConfig.UPSCALER.get();
        fsrEasuSharpness = ModernOptConfig.FSR_EASU_SHARPNESS.get();
        fsrRcasSharpness = ModernOptConfig.FSR_RCAS_SHARPNESS.get();
        msaa = ModernOptConfig.MSAA.get();
        ssaa = ModernOptConfig.SSAA.get();
        fxaa = ModernOptConfig.FXAA.get();
        smaa = ModernOptConfig.SMAA.get();
        shadowMapResolution = ModernOptConfig.SHADOW_MAP_RESOLUTION.get();
        shadowUpdateInterval = ModernOptConfig.SHADOW_UPDATE_INTERVAL.get();
        shadowDynamicSkip = ModernOptConfig.SHADOW_DYNAMIC_SKIP.get();
        shadowTargetUpdates = ModernOptConfig.SHADOW_TARGET_UPDATES.get();
        fp16World = ModernOptConfig.FP16_WORLD.get();
        hudScalePercent = ModernOptConfig.HUD_SCALE_PERCENT.get();
        scaleWholeWindow = ModernOptConfig.SCALE_WHOLE_WINDOW.get();
        nativeHand = ModernOptConfig.NATIVE_HAND.get();

        frameGenEnabled = ModernOptConfig.FRAMEGEN_ENABLED.get();
        frameGenMultiplier = ModernOptConfig.FRAMEGEN_MULTIPLIER.get();
        frameGenMinBaseFps = ModernOptConfig.FRAMEGEN_MIN_BASE_FPS.get();
        frameGenDebugOverlay = ModernOptConfig.FRAMEGEN_DEBUG_OVERLAY.get();
        frameGenReportFps = ModernOptConfig.FRAMEGEN_REPORT_FPS.get();
        particleRenderDistance = ModernOptConfig.PARTICLE_RENDER_DISTANCE.get();
        hizTerrain = ModernOptConfig.HIZ_TERRAIN.get();
        multiDi = ModernOptConfig.MULTI_DI.get();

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

    public static boolean smaa() {
        return smaa;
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

    public static boolean nativeHand() {
        return nativeHand;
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

    /** HiZ terrain section culling (terrain sections only, default OFF). */
    public static boolean hizTerrain() {
        return hizTerrain;
    }

    /** Multi-draw-indirect batching for ModernOPT-owned passes (default OFF). */
    public static boolean multiDiEnabled() {
        return multiDi;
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
}
