// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.config;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Client configuration. Values are cached so the render thread never touches
 * {@link ModConfigSpec.ConfigValue#get()} on a hot path.
 */
public final class ModernOptConfig {

    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue ENABLED;
    public static final ModConfigSpec.IntValue RENDER_SCALE_PERCENT;
    public static final ModConfigSpec.BooleanValue DYNAMIC_MOVING_RESOLUTION;
    public static final ModConfigSpec.EnumValue<UpscalerType> UPSCALER;
    public static final ModConfigSpec.IntValue SOFTNESS;
    public static final ModConfigSpec.IntValue FSR_EASU_SHARPNESS;
    public static final ModConfigSpec.IntValue FSR_RCAS_SHARPNESS;
    public static final ModConfigSpec.EnumValue<MsaaLevel> MSAA;
    public static final ModConfigSpec.BooleanValue SSAA;
    public static final ModConfigSpec.BooleanValue FXAA;
    public static final ModConfigSpec.BooleanValue FP16_WORLD;
    public static final ModConfigSpec.BooleanValue SHOW_OVERLAY;
    public static final ModConfigSpec.BooleanValue LOG_FPS;

    // Shader pack shadow map
    public static final ModConfigSpec.IntValue SHADOW_MAP_RESOLUTION;
    public static final ModConfigSpec.DoubleValue SHADOW_UPDATE_INTERVAL;
    public static final ModConfigSpec.BooleanValue SHADOW_DYNAMIC_SKIP;
    public static final ModConfigSpec.IntValue SHADOW_TARGET_UPDATES;
    public static final ModConfigSpec.IntValue HUD_SCALE_PERCENT;
    public static final ModConfigSpec.BooleanValue SCALE_WHOLE_WINDOW;

    // Frame generation
    public static final ModConfigSpec.BooleanValue FRAMEGEN_ENABLED;
    public static final ModConfigSpec.IntValue FRAMEGEN_MULTIPLIER;
    public static final ModConfigSpec.IntValue FRAMEGEN_MIN_BASE_FPS;
    public static final ModConfigSpec.BooleanValue FRAMEGEN_DEBUG_OVERLAY;
    public static final ModConfigSpec.BooleanValue FRAMEGEN_REPORT_FPS;

    // Client lighting
    public static final ModConfigSpec.IntValue LIGHT_UPDATE_INTERVAL;
    public static final ModConfigSpec.IntValue LIGHTMAP_UPDATE_INTERVAL;

    // Particles
    public static final ModConfigSpec.IntValue PARTICLE_RENDER_DISTANCE;

    // MSR2 config
    public static final ModConfigSpec.BooleanValue MSR2_ENABLED;
    public static final ModConfigSpec.BooleanValue MSR2_LANCZOS;
    public static final ModConfigSpec.BooleanValue MSR2_LANCZOS3;
    public static final ModConfigSpec.BooleanValue MSR2_MOTION_VECTORS;
    public static final ModConfigSpec.BooleanValue MSR2_PACK_TAA;
    public static final ModConfigSpec.DoubleValue MSR2_VARIANCE_SCALE;
    public static final ModConfigSpec.BooleanValue MSR2_EDGE_AWARE;
    public static final ModConfigSpec.IntValue MSR2_SHARPNESS;
    public static final ModConfigSpec.DoubleValue MSR2_DEPTH_THRESHOLD;
    public static final ModConfigSpec.DoubleValue MSR2_HISTORY_WEIGHT;
    public static final ModConfigSpec.BooleanValue MSR2_DYNAMIC_RES;
    public static final ModConfigSpec.IntValue MSR2_TEMPORAL_MIN_FPS;
    public static final ModConfigSpec.IntValue MSR2_SCALE_STEP;
    public static final ModConfigSpec.IntValue MSR2_MIN_SCALE;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();

        b.comment("Master switch. When disabled the mod touches nothing.").push("general");
        ENABLED = b.comment("Enable ModernOPT render modifications.").define("enabled", true);
        SHOW_OVERLAY = b.comment("Show the FPS / resolution overlay.").define("showOverlay", false);
        LOG_FPS = b.comment("Log FPS statistics to file every second (avg FPS, ms/frame, worst frame, 1% low, 0.1% low, mod settings).")
                .define("logFps", false);
        b.pop();

        b.comment("Internal world render resolution.").push("renderScale");
        RENDER_SCALE_PERCENT = b.comment("Internal world resolution as a percentage of the window (25-100).")
                .defineInRange("percent", 75, 25, 100);
        DYNAMIC_MOVING_RESOLUTION = b.comment(
                        "Lower the internal resolution by 15% while the camera moves or looks around.",
                        "The configured resolution is multiplied by 0.85 and rounded to the nearest percent",
                        "(70% -> 60%). It is restored after the camera has been still for a short moment.")
                .define("dynamicMovingResolution", false);
        UPSCALER = b.comment("Reconstruction filter used to scale back up.")
                .defineEnum("upscaler", UpscalerType.FSR1);
        SOFTNESS = b.comment("SoftScale blur strength, 0 = neutral, 100 = very soft.")
                .defineInRange("softness", 35, 0, 100);
        FSR_EASU_SHARPNESS = b.comment("FSR 1 / MSR EASU sharpening, 0 = off, 100 = strong.")
                .defineInRange("fsrEasuSharpness", 0, 0, 100);
        FSR_RCAS_SHARPNESS = b.comment("FSR 1 / MSR RCAS sharpening, 0 = off, 100 = strong.")
                .defineInRange("fsrRcasSharpness", 25, 0, 100);
        HUD_SCALE_PERCENT = b.comment(
                        "Resolution the HUD and other GUI elements are rendered at in world-only mode,",
                        "as a percentage of the window. 100 keeps the interface pixel sharp. Lower values",
                        "render the HUD at a reduced resolution and composite it over the native world",
                        "output. Ignored while scaleWholeWindow is on: whole-window mode renders the HUD",
                        "at the internal world resolution.")
                .defineInRange("hudScalePercent", 100, 50, 100);
        SCALE_WHOLE_WINDOW = b.comment(
                        "Whole-window presentation (default on): the world, hand, HUD, chat and",
                        "menus render at the internal resolution and the selected upscaler presents",
                        "the finished frame. Turn off for world-only scaling: the HUD stays native",
                        "and MSR2 keeps its temporal history/motion-vector path, which is sharper",
                        "on block edges but does not scale the interface.")
                .define("scaleWholeWindow", true);
        b.pop();

        b.comment("Shader pack shadow map.").push("shadows");
        SHADOW_MAP_RESOLUTION = b.comment(
                        "Absolute shadow map resolution used by Iris shader packs: 512, 1024, 2048 or 4096.",
                        "The shadow map is independent of the render scale: 50% scale with a 2048 map is valid.",
                        "Lower values cost noticeably less GPU time and VRAM and produce softer, blockier",
                        "shadow edges. Values between the steps are snapped to the nearest one.",
                        "Applied when a world loads or when this value changes (the shader pack is reloaded).")
                .defineInRange("shadowMapResolution", 2048, 512, 4096);
        SHADOW_UPDATE_INTERVAL = b.comment(
                        "Rebuild the shadow map every N frames instead of every frame.",
                        "1 keeps the pack's normal behaviour. Values above 1 skip the whole",
                        "world-from-the-sun pass on the frames in between and keep sampling the previous",
                        "map. Fractional values are supported in 0.5 steps: 1.5 alternates two draws",
                        "and one skip (draw, draw, skip), 2.5 alternates three frames in a 2/1 pattern,",
                        "and so on. The held matrix is anchored to the drawn frame and translated with",
                        "the camera, so shadows stay attached to the world.")
                .defineInRange("updateInterval", 2.0, 1.0, 8.0);
        SHADOW_DYNAMIC_SKIP = b.comment(
                        "Choose the shadow update interval automatically from the current frame rate.",
                        "The target below is the desired number of shadow-map rebuilds per second.",
                        "While this is on, the manual updateInterval slider is ignored.")
                .define("dynamicSkip", false);
        SHADOW_TARGET_UPDATES = b.comment(
                        "Desired shadow-map rebuilds per second when dynamicSkip is on (30-144).",
                        "The mod computes the skip interval from the measured FPS; the actual rate",
                        "cannot exceed the frame rate. The effective interval is rounded to 0.25 frames",
                        "and capped at 20 frames so a very high FPS can still reach the target.",
                        "A 0.25 step is adopted only when the current rate is more than 12% off target,",
                        "so small FPS noise does not flap the cadence.")
                .defineInRange("targetUpdates", 60, 30, 144);
        b.pop();

        b.comment("Client light engine.").push("lighting");
        LIGHT_UPDATE_INTERVAL = b.comment(
                        "Poll and run the client light engine every N frames.",
                        "1 updates every frame (vanilla). 2-8 batches queued block-light and",
                        "sky-light work; new light can appear a few frames later, but large block",
                        "changes touch the light engine less often. This is not the 16x16 lightmap",
                        "texture, which vanilla already rebuilds at about 20 Hz.")
                .defineInRange("updateInterval", 2, 1, 8);
        LIGHTMAP_UPDATE_INTERVAL = b.comment(
                        "Rebuild the 16x16 lightmap texture every N frames.",
                        "Vanilla rebuilds it only when the light state is dirty (about 20 times a",
                        "second). This adds a frame budget on top of that; 1 lets every dirty update",
                        "through. Higher values coalesce gamma, weather and effect changes and upload",
                        "the texture less often. New lightmap changes appear up to N frames later.")
                .defineInRange("lightmapInterval", 2, 1, 16);
        b.pop();

        b.comment("Particle rendering.").push("particles");
        PARTICLE_RENDER_DISTANCE = b.comment(
                        "Maximum distance in blocks at which particles are rendered.",
                        "Particles farther from the camera are skipped during the particle pass.",
                        "This does not change server-side particle spawning or simulation; it only",
                        "removes distant visual particles and reduces the particle vertex load.",
                        "Vanilla has no client-side distance cap, so busy scenes can spend a lot of",
                        "time drawing particles that are barely visible. Default 64 blocks.")
                .defineInRange("renderDistance", 64, 8, 256);
        b.pop();

        b.comment("Anti-aliasing.").push("antialiasing");
        MSAA = b.comment("Multisample anti-aliasing for the world pass.",
                        "Requires the world to be rendered off-screen; ignored in Fabulous mode.")
                .defineEnum("msaa", MsaaLevel.OFF);
        SSAA = b.comment("Render the world at 2x width and height, then downsample.",
                        "Takes priority over render scale and MSAA.",
                        "Ignored while an Iris shader pack is active (the pack owns the post chain).")
                .define("ssaa", false);
        FXAA = b.comment("Post-process edge smoothing on the final image.").define("fxaa", false);
        FP16_WORLD = b.comment(
                        "Render the internal (before-upscale) world image into a 16-bit float (RGBA16F) buffer.",
                        "Shader packs produce HDR colours, so this avoids quantising the image before the upscaler",
                        "sees it (less banding in gradients). It doubles the bandwidth of that buffer; measure",
                        "the cost in your scene. Off by default.")
                .define("fp16ColorTarget", false);
        b.pop();

        b.comment("Frame generation.").push("framegen");
        FRAMEGEN_ENABLED = b.comment(
                        "Generate up to four displayed frames per real frame.",
                        "The world is rendered normally at the configured render scale; intermediate",
                        "frames are reconstructed from the previous and current colour, depth and",
                        "motion vectors. The HUD and the first-person hand are composited as separate",
                        "native-resolution layers, so they never warp.",
                        "Frame generation follows the active presentation path. Whole-window keeps",
                        "the scaled main target and rebuilds generated frames at the internal world",
                        "resolution; the HUD and hand stay stable at that scale. Turning whole-window",
                        "off uses the native world-only path for a native HUD and hand, at extra cost.",
                        "Requires an off-screen world target (render scale below 100% or FXAA/MSAA).")
                .define("enabled", false);
        FRAMEGEN_MULTIPLIER = b.comment(
                        "Frames displayed per real frame: 2x, 3x or 4x.",
                        "The effective multiplier is capped by the monitor refresh rate and the",
                        "measured real frame rate. 2x is the quality sweet spot; 3x and 4x ask for",
                        "more GPU headroom and make reconstruction artefacts more visible.")
                .defineInRange("multiplier", 2, 2, 4);
        FRAMEGEN_MIN_BASE_FPS = b.comment(
                        "Do not generate frames below this real frame rate.",
                        "Frame generation is forced off below 40 real FPS: reconstruction",
                        "artefacts and latency grow faster than smoothness. The value can be",
                        "raised above 40, but never lowered below it.")
                .defineInRange("minBaseFps", 40, 40, 120);
        FRAMEGEN_DEBUG_OVERLAY = b.comment(
                        "Show real and generated frame counts, the effective multiplier and the",
                        "last generated-frame cost in the status line.")
                .define("debugOverlay", false);
        FRAMEGEN_REPORT_FPS = b.comment(
                        "Report the presented (generated) frame rate through Minecraft's FPS",
                        "counter while frame generation is active.",
                        "Sodium Extra, the F3 screen and ModernOPT's own overlay read that counter,",
                        "so they show the doubled/tripled number instead of the real game frame rate.",
                        "Turn this off to keep every FPS display on the real game frame rate.")
                .define("reportDisplayedFps", true);
        b.pop();

        b.comment("MSR2 - experimental temporal upscaler.").push("msr2");
        // Legacy key kept for config compatibility; the upscaler dropdown selects MSR2 now.
        MSR2_ENABLED = b.comment("Legacy switch. MSR2 is selected through renderScale.upscaler; this value no longer overrides another upscaler.")
                .define("enabled", false);
        MSR2_LANCZOS = b.comment(
                        "Use Lanczos-2 instead of EASU for FSR 1 and MSR, and inside MSR2's temporal",
                        "reconstruction. Bilinear, Nearest and Soft keep their own kernel.",
                        "Sharper than EASU on grass, foliage and block edges, but can ring on high-contrast edges.")
                .define("lanczos", true);
        MSR2_LANCZOS3 = b.comment(
                        "Use the wider Lanczos-3 kernel instead of Lanczos-2 for FSR 1, MSR and MSR2.",
                        "More detail and sharper texture response, at the cost of 36 taps instead of 16 and more ringing.",
                        "Only used when msr2.lanczos is on.")
                .define("lanczos3", false);
        MSR2_MOTION_VECTORS = b.comment(
                        "Use per-entity screen-space motion vectors for MSR2 temporal reprojection.",
                        "Moving mobs are then reprojected instead of relying only on the reactive mask;",
                        "the rest of the scene still uses the camera reconstruction. Disable to compare",
                        "with the camera-only path; the image may be slightly softer at entity edges.")
                .define("motionVectors", true);
        MSR2_PACK_TAA = b.comment(
                        "Assume the Iris shader pack runs TAA and let it own sub-pixel jitter.",
                        "On: MSR2 does not add its own R2 jitter with an Iris pack (recommended for",
                        "TAA packs). Off: MSR2 adds its own jitter; use when TAA is disabled in the pack.")
                .define("packTaa", true);
        MSR2_VARIANCE_SCALE = b.comment(
                "Variance clipping threshold multiplier. Higher = wider acceptance box = more history",
                "and less flicker, but more ghosting. Both the Lanczos and EASU temporal paths use a",
                "tight 3x3 YCoCg neighbourhood; this multiplier controls how far outside it history",
                "is accepted.")
                .defineInRange("varianceScale", 2.0, 0.5, 4.0);
        MSR2_EDGE_AWARE = b.comment("Enable edge-aware interpolation in spatial pass (preserves geometry edges).")
                .define("edgeAware", true);
        MSR2_SHARPNESS = b.comment("MSR2 temporal sharpening strength (RCAS), 0 = off, 100 = strong.",
                        "The spatial fallback uses a CAS kernel instead.")
                .defineInRange("sharpness", 50, 0, 100);
        MSR2_DEPTH_THRESHOLD = b.comment("Depth difference threshold for temporal disocclusion detection.")
                .defineInRange("depthThreshold", 0.02, 0.005, 0.1);
        MSR2_HISTORY_WEIGHT = b.comment("Base history blend weight for temporal accumulation (0.0-1.0).",
                        "Lower values keep more current-frame detail; higher values are steadier.")
                .defineInRange("historyWeight", 0.70, 0.5, 0.95);
        b.pop();

        b.comment("Dynamic Resolution Scaling (DRS) - auto-adjusts render scale based on FPS.").push("dynamicResolution");
        MSR2_DYNAMIC_RES = b.comment("Enable dynamic resolution scaling for MSR2. Automatically lowers render scale when FPS drops.")
                .define("enabled", true);
        // Historical key name; this is the DRS target, not a temporal-pass cutoff.
        MSR2_TEMPORAL_MIN_FPS = b.comment("Target FPS for dynamic resolution scaling. Below this, DRS lowers the render scale.")
                .defineInRange("temporalMinFps", 40, 20, 60);
        MSR2_SCALE_STEP = b.comment("Step size for auto-scaling (percentage points per adjustment).")
                .defineInRange("scaleStep", 5, 1, 20);
        MSR2_MIN_SCALE = b.comment("Minimum render scale percentage (floor for dynamic scaling).")
                .defineInRange("minScale", 50, 25, 75);
        b.pop();

        SPEC = b.build();
    }

    private ModernOptConfig() {
    }
}

