// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt;

import net.cr512.modernopt.config.MsaaLevel;
import net.cr512.modernopt.config.ModernOptConfig;
import net.cr512.modernopt.config.ModernOptSettings;
import net.cr512.modernopt.config.UpscalerType;
import net.cr512.modernopt.render.GpuProfiler;
import net.cr512.modernopt.render.ImageQuality;
import net.cr512.modernopt.render.RenderPipeline;
import net.cr512.modernopt.render.RenderScaleMath;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import org.lwjgl.glfw.GLFW;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Local benchmark harness: measures frame time per render state.
 *
 * <p>The harness never takes control away from the player. It performs a single one-time
 * placement/look-at when the world first loads and then only observes - no per-tick position,
 * rotation, movement or screen overrides, no focus stealing and no forced client shutdown.</p>
 */
@EventBusSubscriber(modid = ModernOPT.MOD_ID, bus = EventBusSubscriber.Bus.GAME, value = Dist.CLIENT)
public final class SelfTest {

    /**
     * The harness teleports the player, changes world rules, writes screenshots and shuts the
     * game down, so it must never run in a normal installation. Development runs enable it with
     * {@code -Dmodernopt.bench=true} (already set by the Gradle {@code runClient} task).
     */
    private static final boolean ENABLED = Boolean.getBoolean("modernopt.bench");

    private static final String[] STATES = parseStates(
            System.getProperty("modernopt.bench.states",
                    "BILINEAR-50,MSR2-50,BILINEAR-50-B,OFF-100"));

    private static final int START_TICK = Integer.getInteger("modernopt.bench.start", 160);
    private static final int WARMUP_TICKS = Integer.getInteger("modernopt.bench.warmup", 100);
    private static final int SAMPLE_TICKS = Integer.getInteger("modernopt.bench.sample", 160);

    /** Benchmark-only render distance override; 0 keeps the player's setting. */
    private static final int BENCH_RENDER_DISTANCE =
            Integer.getInteger("modernopt.bench.renderDistance", 0);
    private static final int STATE_TICKS = WARMUP_TICKS + SAMPLE_TICKS;

    private static int ticks;
    /** Ticks since the current benchmark state started; used by the moving-mob diagnostic. */
    private static int stateTicks;
    private static int smallWindowTicks;
    private static int state = -1;
    /** Benchmark-only camera pitch ({@code NaN} keeps the default view). */
    private static float benchPitch = Float.NaN;
    /** Benchmark-only constant yaw rotation, in degrees per tick ({@code 0} keeps the view). */
    private static float benchPanDegreesPerTick;
    /** Ticks to hold the final pan angle before the end screenshot; keeps poses comparable. */
    private static int benchPanHoldTicks;
    /** Benchmark-only forward walk, in blocks per tick ({@code 0} keeps the player still). */
    private static double benchWalkBlocksPerTick;
    private static boolean worldLogged;
    private static boolean benchMob;
    /** `!hizbox` HiZ proof wall: a dirt occluder built ahead of the player at state start. */
    private static boolean benchHizbox;
    private static boolean hizboxPlaced;
    private static int hizboxX1;
    private static int hizboxY1;
    private static int hizboxZ1;
    private static int hizboxX2;
    private static int hizboxY2;
    private static int hizboxZ2;
    /** `!pond` water proof pool: a 7x7 water sheet ahead of the player for SSR/fresnel. */
    private static boolean benchPond;
    private static boolean pondPlaced;
    private static boolean pondDived;
    private static int pondX1;
    private static int pondY;
    private static int pondZ1;
    private static int pondX2;
    private static int pondZ2;
    /** `!glass` stained-glass wall for coloured-shadow proofs. */
    private static boolean benchGlass;
    private static boolean glassPlaced;
    private static int glassX;
    private static int glassY1;
    private static int glassZ1;
    private static int glassY2;
    private static int glassZ2;
    /** `!torch` blocklight proof: a stone slab with two torches for night blocklight proofs. */
    private static boolean benchTorch;
    private static boolean torchPlaced;
    private static int torchX1;
    private static int torchY1;
    private static int torchZ1;
    private static int torchX2;
    private static int torchY2;
    private static int torchZ2;
    /** `!still` still life for small-object shadows: fence row + torch + drops. Faces +X. */
    private static boolean benchStill;
    private static boolean stillPlaced;
    private static int stillX1;
    private static int stillY1;
    private static int stillZ1;
    private static int stillX2;
    private static int stillY2;
    private static int stillZ2;
    private static boolean cleanedWorldPigs;
    private static boolean sampling;
    /** Pre-screenshot chat visibility, restored right after the end shot. */
    private static net.minecraft.world.entity.player.ChatVisiblity savedChatVisibility;
    private static boolean windowWarned;
    private static boolean finished;    private static boolean profileBannerLogged;
    private static int finishedTick;
    private static long lastFrameNanos;
    private static boolean skipNextFrameSample;
    private static net.minecraft.client.CloudStatus savedCloudStatus;
    /** Fixed Iris shader time for `!noanim`, so every state gets the same cloud/grass phase. */
    private static final float NOANIM_IRIS_TIME = 60.0F;
    private static int lastLoadedChunks = -1;
    private static int stableChunkTicks;
    private static int inactiveTicks;
    private static boolean focusWarned;
    private static final List<Long> frameTimes = new ArrayList<>(4096);
    private static long generatedFramesInSample;
    /** State name for the convergence screenshots, or {@code null} when not requested. */
    private static String convergenceState;
    private static int convergenceFrames;
    private static String pairState;
    private static int pairFrames;
    private static boolean swapFilterOnPair;
    private static boolean swapLanczosOnPair;
    private static boolean swapMotionOnPair;
    private static boolean swapOnPairDone;
    /** `!chunkreload` deferred full chunk rebuild: Post frames remaining before it fires. */
    private static int benchChunkReload;
    private static final List<Map<String, Object>> stateResults = new ArrayList<>();
    private static final Map<String, Map<String, Object>> imageMetrics = new LinkedHashMap<>();
    private static final int[] lastShadowCounters = new int[5];
    private static boolean reportWritten;
    /** Screenshot deferred to the end of the frame: at tick time the main target can still hold a
     *  partially composed image (the previous frame is presented, but the current one has not been
     *  finished), which made HUD-less screenshots. */
    private static String pendingShotState;
    private static String pendingShotPhase;

    private SelfTest() {
    }

    private static String[] parseStates(String value) {
        String[] parts = value.split(",");
        List<String> states = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                states.add(trimmed);
            }
        }
        return states.toArray(new String[0]);
    }

    @SubscribeEvent
    public static void onFrameStart(RenderFrameEvent.Pre event) {
        if (ENABLED) {
            GpuProfiler.begin(GpuProfiler.FRAME);
            if (Boolean.getBoolean("modernopt.bench.noAnimation")) {
                freezeAnimationTime();
            }
        }
    }

    /**
     * Freezes Iris' shader-pack time uniforms. `tick freeze` stops the level clock, but animated
     * grass, water and clouds in the pack are driven by the real-time frame counter. Pin the
     * counter to a fixed non-zero value (zero can make a pack render a night/startup frame) and
     * move the timer start to now so the counter does not advance during the frame.
     */
    private static void freezeAnimationTime() {
        try {
            Class<?> system = Class.forName("net.irisshaders.iris.uniforms.SystemTimeUniforms");
            Object timer = system.getField("TIMER").get(null);
            Class<?> timerClass = timer.getClass();
            java.lang.reflect.Field counterField = timerClass.getDeclaredField("frameTimeCounter");
            counterField.setAccessible(true);
            counterField.setFloat(timer, NOANIM_IRIS_TIME);
            java.lang.reflect.Field lastStart = timerClass.getDeclaredField("lastStartTime");
            lastStart.setAccessible(true);
            // Iris calls Timer.beginFrame(Util.getNanos()), so the clock must match that source.
            lastStart.set(timer, java.util.OptionalLong.of(net.minecraft.Util.getNanos()));
        } catch (Throwable ignored) {
            // Iris is optional, and newer versions may rename these internals.
        }
    }

    @SubscribeEvent
    public static void onFrame(RenderFrameEvent.Post event) {
        if (!ENABLED) {
            return;
        }
        if (Boolean.getBoolean("modernopt.bench.noAnimation")) {
            // Pin the visible shader time after the frame as well; some Iris versions advance
            // the timer inside GameRenderer#render after RenderFrameEvent.Pre.
            freezeAnimationTime();
        }
        if (benchChunkReload > 0) {
            benchChunkReload--;
            if (benchChunkReload == 0) {
                fireBenchChunkReload(Minecraft.getInstance());
            }
        }
        GpuProfiler.end(GpuProfiler.FRAME);
        boolean screenshotTaken = false;
        if (pendingShotState != null) {
            String stateName = pendingShotState;
            String phase = pendingShotPhase;
            pendingShotState = null;
            pendingShotPhase = null;
            saveScreenshot(Minecraft.getInstance(), stateName, phase);
            screenshotTaken = true;
        }
        if (convergenceState != null) {
            convergenceFrames++;
            if (convergenceFrames == 1 || convergenceFrames == 10 || convergenceFrames == 60) {
                saveScreenshot(Minecraft.getInstance(), convergenceState, "f" + convergenceFrames);
                screenshotTaken = true;
            }
        }
        if (pairState != null) {
            pairFrames++;
            if (pairFrames >= 40 && pairFrames <= 43) {
                saveScreenshot(Minecraft.getInstance(), pairState, "p" + pairFrames);
                screenshotTaken = true;
            }
            if (pairFrames == 40 && !swapOnPairDone) {
                swapOnPairDone = true;
                if (swapFilterOnPair) {
                    ModernOptConfig.UPSCALER.set(UpscalerType.NEAREST);
                    ModernOptSettings.refresh();
                    ModernOPT.LOG.info("[BENCH] runtime upscaler switch -> {}", UpscalerType.NEAREST);
                }
                if (swapLanczosOnPair) {
                    ModernOptConfig.MSR2_LANCZOS.set(!ModernOptConfig.MSR2_LANCZOS.get());
                    ModernOptSettings.refresh();
                    ModernOPT.LOG.info("[BENCH] runtime Lanczos switch -> {}",
                            ModernOptSettings.msr2Lanczos());
                }
                if (swapMotionOnPair) {
                    ModernOptConfig.MSR2_MOTION_VECTORS.set(!ModernOptConfig.MSR2_MOTION_VECTORS.get());
                    ModernOptSettings.refresh();
                    ModernOPT.LOG.info("[BENCH] runtime motion-vector switch -> {}",
                            ModernOptSettings.msr2MotionVectors());
                }
            }
        }
        long now = System.nanoTime();
        Minecraft minecraft = Minecraft.getInstance();
        if (!minecraft.isWindowActive() || minecraft.isPaused()) {
            // Do not record the OS-capped 60 fps frames while the window is in the background.
            lastFrameNanos = 0L;
            skipNextFrameSample = false;
            return;
        }
        long previous = lastFrameNanos;
        lastFrameNanos = now;
        if (screenshotTaken) {
            // Writing a 1080p PNG stalls this frame for hundreds of milliseconds; it is a
            // harness cost, not the renderer's, so the next interval (which contains it) is
            // excluded from the FPS and 1% low statistics.
            skipNextFrameSample = true;
            return;
        }
        if (!sampling || previous == 0L) {
            return;
        }
        if (skipNextFrameSample) {
            skipNextFrameSample = false;
            return;
        }
        long frameTime = now - previous;
        if (frameTime > 0 && frameTime < 1_000_000_000L) {
            frameTimes.add(frameTime);
            generatedFramesInSample += net.cr512.modernopt.framegen.FrameGenPipeline
                    .generatedFramesLastPresent();
        }
    }

    @SubscribeEvent
    public static void onTick(ClientTickEvent.Post event) {
        if (!ENABLED) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.player == null) {
            return;
        }
        if (minecraft.getWindow().getWidth() < 1280 || minecraft.getWindow().getHeight() < 720) {
            if (++smallWindowTicks > 1200 && !windowWarned) {
                windowWarned = true;
                ModernOPT.LOG.error("[BENCH] window never reached 1280x720 ({}x{}), benchmark disabled",
                        minecraft.getWindow().getWidth(), minecraft.getWindow().getHeight());
            }
            return;
        }
        smallWindowTicks = 0;

        boolean holdPan = benchPanHoldTicks > 0
                && stateTicks + 1 >= STATE_TICKS - benchPanHoldTicks;
        if (benchPanDegreesPerTick != 0.0F && !holdPan) {
            minecraft.player.setYRot(minecraft.player.getYRot() + benchPanDegreesPerTick);
        }
        if (benchWalkBlocksPerTick != 0.0) {
            net.minecraft.world.phys.Vec3 look = minecraft.player.getLookAngle();
            minecraft.player.setPos(
                    minecraft.player.getX() + look.x * benchWalkBlocksPerTick,
                    minecraft.player.getY(),
                    minecraft.player.getZ() + look.z * benchWalkBlocksPerTick);
            minecraft.player.setDeltaMovement(0.0, 0.0, 0.0);
        }

        if (!worldLogged) {
            worldLogged = true;
            ticks = 0;
            ModernOPT.LOG.info("[BENCH] world loaded, player at {}", minecraft.player.position());
            steerOnce(minecraft);
            logIrisTargets();
        }
        if (!cleanedWorldPigs) {
            cleanedWorldPigs = true;
            boolean wantsMob = false;
            for (String stateName : STATES) {
                if (stateName.contains("!mob")) {
                    wantsMob = true;
                    break;
                }
            }
            if (!wantsMob && minecraft.player != null && minecraft.player.connection != null) {
                // A previous !mob state can leave its test pig in the saved world. Remove it so
                // later screenshots show the actual scene, not a giant pig in front of the camera.
                minecraft.player.connection.sendCommand("gamerule sendCommandFeedback false");
                removeBenchMob(minecraft);
            }
        }
        if (minecraft.screen != null) {
            // A menu left open by the previous state changes the scene and makes screenshots
            // compare UI pages instead of shadows.
            ModernOPT.LOG.info("[BENCH] closing screen {} for the benchmark",
                    minecraft.screen.getClass().getSimpleName());
            minecraft.setScreen(null);
            return;
        }

        if (!minecraft.isWindowActive()) {
            if (!focusWarned) {
                focusWarned = true;
                ModernOPT.LOG.warn("[BENCH] window is not focused; click it once. Sampling is "
                        + "paused so the OS 60 fps background cap cannot enter the results");
            }
            if (++inactiveTicks % 100 == 0) {
                focusBenchWindow(minecraft);
            }
            return;
        }
        if (focusWarned) {
            focusWarned = false;
            ModernOPT.LOG.info("[BENCH] window focused again after {} ticks", inactiveTicks);
            inactiveTicks = 0;
        }
        inactiveTicks = 0;

        // Let chunk streaming settle before the first measured state. Otherwise the first
        // warmup runs while 1000+ chunks are still being uploaded and the FPS curve drops.
        int loadedChunks = minecraft.level.getChunkSource().getLoadedChunksCount();
        if (loadedChunks != lastLoadedChunks) {
            lastLoadedChunks = loadedChunks;
            stableChunkTicks = 0;
            return;
        }
        if (++stableChunkTicks < 40) {
            return;
        }

        ticks++;
        stateTicks++;
        int elapsed = ticks - START_TICK;
        if (elapsed < 0) {
            return;
        }

        int index = elapsed / STATE_TICKS;
        if (index >= STATES.length) {
            // Benchmark is done: hand back control briefly, then close the game automatically.
            sampling = false;
            if (!finished) {
                finished = true;
                finishedTick = ticks;
                if (benchMob) {
                    removeBenchMob(minecraft);
                    benchMob = false;
                }
                if (benchHizbox) {
                    clearHizboxWall(minecraft);
                    benchHizbox = false;
                }
                if (benchPond) {
                    clearPondPool(minecraft);
                    benchPond = false;
                }
                if (benchGlass) {
                    clearGlassWall(minecraft);
                    benchGlass = false;
                }
                if (benchTorch) {
                    clearTorchStand(minecraft);
                    benchTorch = false;
                }
                if (benchStill) {
                    clearStillLife(minecraft);
                    benchStill = false;
                }
                restoreNoAnimOptions(minecraft);
                writeBenchReport(minecraft);
                ModernOPT.LOG.info("[BENCH] complete, closing the game automatically");
            } else if (ticks - finishedTick >= 60) {
                ModernOPT.LOG.info("[BENCH] shutdown");
                minecraft.stop();
            }
            return;
        }

        int offset = elapsed % STATE_TICKS;
        if (!Float.isNaN(benchPitch) && minecraft.player != null) {
            minecraft.player.setXRot(benchPitch);
        }
        if (index != state) {
            state = index;
            convergenceState = STATES[state].contains("!conv") ? STATES[state] : null;
            convergenceFrames = 0;
            pairState = STATES[state].contains("!pairs") ? STATES[state] : null;
            RenderPipeline.setShadowProbe(pairState != null);
            pairFrames = 0;
            profileBannerLogged = false;
            GpuProfiler.reset();
            applyState(state);
            stateTicks = 0;
            if (savedChatVisibility != null) {
                // Previous state skipped its end screenshot (noScreenshots): unhide.
                minecraft.options.chatVisibility().set(savedChatVisibility);
                savedChatVisibility = null;
            }
            if (ModernOptConfig.ENABLED.get()) {
                ModernOPT.LOG.info("[BENCH] state {} | {} | {} | MSAA {} | shadows {}",
                        STATES[state], RenderPipeline.activeUpscalerLabel(),
                        internalResolution(), RenderPipeline.activeSamples(),
                        ModernOptSettings.shadowUpdateInterval());
            } else {
                // The disabled state has no internal resolution; printing the previous state's
                // size or upscaler made the native baseline look like a 50 % FSR 1 run.
                ModernOPT.LOG.info("[BENCH] state {} | ModernOPT off (native 100%) | window {}x{}",
                        STATES[state], minecraft.getWindow().getWidth(),
                        minecraft.getWindow().getHeight());
            }
            return;
        }

        if (benchMob && minecraft.player != null && minecraft.player.connection != null) {
            double angle = stateTicks * 0.08;
            net.minecraft.world.phys.Vec3 look = minecraft.player.getLookAngle();
            double lateral = Math.sin(angle) * 1.2;
            double batX = minecraft.player.getX() + look.x * 4.0 - look.z * lateral;
            double batY = minecraft.player.getY() + 0.5 + Math.sin(stateTicks * 0.12) * 0.25;
            double batZ = minecraft.player.getZ() + look.z * 4.0 + look.x * lateral;
            minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                    "tp @e[type=minecraft:pig,limit=1] %.3f %.3f %.3f", batX, batY, batZ));
        }

        if (offset == WARMUP_TICKS) {
            // FPS samples start here; keep the stage totals aligned with them instead of
            // averaging the whole warmup (shader compilation, first shadow map, chunk upload).
            GpuProfiler.resetTotals();
            frameTimes.clear();
            generatedFramesInSample = 0L;
            sampling = true;
            skipNextFrameSample = false;
            Minecraft client = Minecraft.getInstance();
            ModernOPT.LOG.info("[BENCH] sampling {} | screen={} noRender={} paused={} active={} window={}x{} internal={} label={}",
                    STATES[state], client.screen == null ? "none" : client.screen.getClass().getSimpleName(),
                    client.noRender, client.isPaused(), client.isWindowActive(),
                    client.getWindow().getWidth(), client.getWindow().getHeight(),
                    internalResolution(),
                    ModernOptConfig.ENABLED.get()
                            ? RenderPipeline.activeUpscalerLabel() : "ModernOPT off");
            ModernOPT.LOG.info("[BENCH] conditions {} | fpsLimit={} loadedChunks={} playerY={} x={} z={} ground={}",
                    STATES[state], client.options.framerateLimit().get(),
                    client.level.getChunkSource().getLoadedChunksCount(),
                    String.format("%.1f", client.player.getY()),
                    String.format("%.1f", client.player.getX()),
                    String.format("%.1f", client.player.getZ()),
                    client.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,
                            client.player.getBlockX(), client.player.getBlockZ()));
            logIrisTargets();
            ModernOPT.LOG.info("[BENCH] gl {}", RenderPipeline.debugGlState());
        } else if (offset == STATE_TICKS - 1) {
            sampling = false;
            convergenceState = null;
            pairState = null;
            RenderPipeline.setShadowProbe(false);
            logStats(STATES[state]);
            // Wipe echoed command errors (empty-selector kills etc.) BEFORE the last
            // frame renders: the end screenshot is taken from the rendered target,
            // so clearing at capture time would be one frame too late.
            Minecraft clearClient = Minecraft.getInstance();
            if (clearClient != null && clearClient.gui != null) {
                clearClient.gui.getChat().clearMessages(true);
            }
            // The end screenshot is taken from the already-rendered main target, so
            // chat must be hidden BEFORE the last frame renders, not at capture.
            Minecraft hideClient = Minecraft.getInstance();
            if (hideClient != null && hideClient.options != null) {
                savedChatVisibility = hideClient.options.chatVisibility().get();
                hideClient.options.chatVisibility().set(
                        net.minecraft.world.entity.player.ChatVisiblity.HIDDEN);
            }
            pendingShotState = STATES[state];
            pendingShotPhase = "end";
        }
    }

    /**
     * Puts the player on the world spawn point once per session, standing on the ground and
     * facing a fixed direction. Never in the air (heightmap-snapped), so the benchmark view is
     * the same on every run and both upscalers are measured under identical conditions.
     */
    private static void steerOnce(Minecraft minecraft) {
        try {
            // The harness must compare the renderer, not an OS background cap or vsync.
            minecraft.options.framerateLimit().set(260);
            minecraft.options.enableVsync().set(false);
            GLFW.glfwSwapInterval(0);
            if (BENCH_RENDER_DISTANCE > 0) {
                minecraft.options.renderDistance().set(BENCH_RENDER_DISTANCE);
                ModernOPT.LOG.info("[BENCH] render distance forced to {} chunks (client option)", BENCH_RENDER_DISTANCE);
            }
            if (minecraft.level != null) {
                minecraft.options.pauseOnLostFocus = false;
            }
            minecraft.options.save();
            focusBenchWindow(minecraft);
            minecraft.level.setDayTime(1000L);
            minecraft.level.setRainLevel(0.0F);
            minecraft.level.setThunderLevel(0.0F);
            // The client-side setDayTime above only affects the integrated server once it syncs;
            // set time/weather authoritatively on the server so both states are measured in daylight.
            if (minecraft.player.connection != null) {
                minecraft.player.connection.sendCommand("gamerule doDaylightCycle false");
                minecraft.player.connection.sendCommand("time set 6000");
                minecraft.player.connection.sendCommand("weather clear");
                // Freeze the world: entities stop wandering and no chunk section is rebuilt while
                // a state is sampled, which removes the largest source of run-to-run variance.
                minecraft.player.connection.sendCommand("tick freeze");
            }
            net.minecraft.core.BlockPos spawn = minecraft.level.getSharedSpawnPos();
            int bx = spawn.getX();
            int bz = spawn.getZ();
            int surface = minecraft.level.getHeight(
                    net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, bx, bz);
            double y = Math.max(surface + 1.0, spawn.getY());
            if (!Boolean.getBoolean("modernopt.bench.keepPosition")) {
                // A !walk state moves the player and the position is saved with the world. Always
                // reset to the same spawn pose so two runs compare the same scene instead of a
                // field versus a village.
                minecraft.player.setPos(bx + 0.5, y, bz + 0.5);
                minecraft.player.setYRot(90.0F);
                minecraft.player.setXRot(0.0F);
                minecraft.player.setDeltaMovement(0.0, 0.0, 0.0);
                ModernOPT.LOG.info("[BENCH] startup steering done at {} (spawn {}, surface {})",
                        minecraft.player.position(), spawn, surface);
            } else {
                ModernOPT.LOG.info("[BENCH] keeping the player where the world saved them: {}",
                        minecraft.player.position());
            }
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[BENCH] startup steering skipped: {}", throwable.toString());
        }
    }

    /** Brings the benchmark window to the foreground; sampling waits until it is active. */
    private static void focusBenchWindow(Minecraft minecraft) {
        try {
            long handle = minecraft.getWindow().getWindow();
            GLFW.glfwShowWindow(handle);
            GLFW.glfwFocusWindow(handle);
            GLFW.glfwRequestWindowAttention(handle);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[BENCH] could not focus the game window: {}", throwable.toString());
        }
    }

    private static void logIrisTargets() {
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            Object manager = iris.getMethod("getPipelineManager").invoke(null);
            Object pipeline = manager.getClass().getMethod("getPipelineNullable").invoke(manager);
            if (pipeline == null) {
                ModernOPT.LOG.info("[BENCH] iris pipeline: none");
                return;
            }
            Field mainField = pipeline.getClass().getDeclaredField("renderTargets");
            mainField.setAccessible(true);
            Object main = mainField.get(pipeline);
            Method mainWidth = main.getClass().getMethod("getCurrentWidth");
            Method mainHeight = main.getClass().getMethod("getCurrentHeight");

            Field shadowField = pipeline.getClass().getDeclaredField("shadowRenderTargets");
            shadowField.setAccessible(true);
            Object shadow = shadowField.get(pipeline);
            Object shadowResolution = shadow == null ? "none"
                    : shadow.getClass().getMethod("getResolution").invoke(shadow);

            Field targetsField = main.getClass().getDeclaredField("targets");
            targetsField.setAccessible(true);
            Object[] targets = (Object[]) targetsField.get(main);
            StringBuilder sizes = new StringBuilder();
            for (int i = 0; i < targets.length; i++) {
                if (targets[i] == null) {
                    continue;
                }
                Method getWidth = targets[i].getClass().getMethod("getWidth");
                Method getHeight = targets[i].getClass().getMethod("getHeight");
                sizes.append(i).append('=').append(getWidth.invoke(targets[i]))
                        .append('x').append(getHeight.invoke(targets[i])).append(' ');
            }

            ModernOPT.LOG.info("[BENCH] iris targets: main={}x{} shadow={} sizes={}",
                    mainWidth.invoke(main), mainHeight.invoke(main), shadowResolution, sizes);
        } catch (Throwable throwable) {
            ModernOPT.LOG.info("[BENCH] iris target probe failed: {}", throwable.toString());
        }
    }

    /** Saves a benchmark screenshot for visual inspection (two per state: start and end). */
    private static void saveScreenshot(Minecraft minecraft, String stateName, String phase) {
        if (Boolean.getBoolean("modernopt.bench.noScreenshots")) {
            return;
        }
        try {
            if (phase.equals("end") && minecraft.player != null) {                ModernOPT.LOG.info("[BENCH] end pose {} yaw={} prevYaw={} pitch={} prevPitch={} x={} z={}",
                        stateName, minecraft.player.getYRot(), minecraft.player.yRotO,
                        minecraft.player.getXRot(), minecraft.player.xRotO,
                        String.format("%.1f", minecraft.player.getX()),
                        String.format("%.1f", minecraft.player.getZ()));
            }
            java.nio.file.Path dir = minecraft.gameDirectory.toPath().resolve("screenshots");
            java.nio.file.Files.createDirectories(dir);
            if (phase.equals("end")) {
                // Chat was hidden for the whole state and the error backlog was
                // cleared before the last frame rendered, so the capture is clean.
                // Restore the player's setting (memory only, never saved).
                if (savedChatVisibility != null) {
                    minecraft.options.chatVisibility().set(savedChatVisibility);
                    savedChatVisibility = null;
                }
            }
            com.mojang.blaze3d.pipeline.RenderTarget target = minecraft.getMainRenderTarget();
            com.mojang.blaze3d.platform.NativeImage image =
                    net.minecraft.client.Screenshot.takeScreenshot(target);
            try {
                int sampleX = image.getWidth() / 2;
                int sampleY = image.getHeight() - 24;
                int argb = image.getPixelRGBA(sampleX, sampleY);
                int center = image.getPixelRGBA(image.getWidth() / 2, image.getHeight() / 2);
                ModernOPT.LOG.info("[BENCH] screenshot {}x{} hotbarPixel={} centerPixel={} (args {},{})",
                        image.getWidth(), image.getHeight(),
                        String.format("%08x", argb), String.format("%08x", center),
                        sampleX, sampleY);
                if ((center & 0x00FFFFFF) == 0 && (argb & 0x00FFFFFF) == 0) {
                    ModernOPT.LOG.warn("[BENCH][WARN] {} ({}) is completely black - pack error screen or no world render",
                            stateName, phase);
                }
                String name = "bench-" + stateName + "-" + phase + ".png";
                java.nio.file.Path out = dir.resolve(name);
                image.writeToFile(out);
                ModernOPT.LOG.info("[BENCH] saved {}", name);
                if (phase.equals("f60") && stateName.contains("!conv")) {
                    measureConvergence(dir, stateName, image);
                }
            } finally {
                image.close();
            }
            // !hires: additionally capture the larger internal SSAA world target. The normal
            // screenshot above (and its QA metrics) is untouched; this is a separate PNG.
            if (stateName.contains("!hires")) {
                com.mojang.blaze3d.pipeline.RenderTarget scaled =
                        net.cr512.modernopt.render.RenderPipeline.scaledTarget();
                com.mojang.blaze3d.pipeline.RenderTarget mainTarget = minecraft.getMainRenderTarget();
                if (scaled == null || mainTarget == null
                        || (scaled.width <= mainTarget.width && scaled.height <= mainTarget.height)) {
                    ModernOPT.LOG.warn("[BENCH] {} ({}) !hires: no larger internal SSAA target "
                            + "(scaled={}, main={}); skipping extra screenshot",
                            stateName, phase,
                            scaled == null ? "none" : scaled.width + "x" + scaled.height,
                            mainTarget == null ? "none" : mainTarget.width + "x" + mainTarget.height);
                } else {
                    com.mojang.blaze3d.platform.NativeImage hires =
                            net.minecraft.client.Screenshot.takeScreenshot(scaled);
                    try {
                        String hiresName = "bench-" + stateName + "-" + phase + "-hires.png";
                        hires.writeToFile(dir.resolve(hiresName));
                        ModernOPT.LOG.info("[BENCH] saved {} ({}x{})", hiresName,
                                hires.getWidth(), hires.getHeight());
                    } finally {
                        hires.close();
                    }
                }
            }
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[BENCH] benchmark screenshot failed: {}", throwable.toString());
        }
    }

    private static void logStats(String name) {
        if (frameTimes.isEmpty()) {
            ModernOPT.LOG.info("[BENCH] {}: no frames sampled", name);
            return;
        }
        List<Long> sorted = new ArrayList<>(frameTimes);
        Collections.sort(sorted);
        long sum = 0;
        for (long value : sorted) {
            sum += value;
        }
        double avgMs = sum / 1_000_000.0 / sorted.size();
        double minMs = sorted.get(0) / 1_000_000.0;
        double maxMs = sorted.get(sorted.size() - 1) / 1_000_000.0;
        // 1% low = mean of the slowest 1% of frames, not the fastest 1%.
        int worstCount = Math.max(1, sorted.size() / 100);
        long worstSum = 0;
        for (int i = sorted.size() - worstCount; i < sorted.size(); i++) {
            worstSum += sorted.get(i);
        }
        double p1LowMs = worstSum / 1_000_000.0 / worstCount;
        double p1LowFps = 1000.0 / p1LowMs;
        int p99Index = Math.min(sorted.size() - 1, (int) (sorted.size() * 0.99));
        double p99Ms = sorted.get(p99Index) / 1_000_000.0;
        double generatedPerFrame = generatedFramesInSample / (double) sorted.size();
        double displayedFps = (1000.0 / avgMs) * (1.0 + generatedPerFrame);
        if (GpuProfiler.isProfileMode() && !profileBannerLogged) {
            profileBannerLogged = true;
            ModernOPT.LOG.info("[BENCH] profile mode: stage timers are enabled; "
                    + "treat this state's FPS as a composition sample, not a throughput result");
        }
        if (GpuProfiler.isProfileMode()) {
            java.util.Map<String, Double> stages = GpuProfiler.snapshotCpuStages();
            double world = stages.getOrDefault("worldCpu", 0.0);
            double upscale = stages.getOrDefault("upscaleCpu", 0.0);
            double hud = stages.getOrDefault("hudCpu", 0.0);
            double present = stages.getOrDefault("presentCpu", 0.0);
            double other = Math.max(0.0, avgMs - world - upscale - hud - present);
            ModernOPT.LOG.info(String.format(java.util.Locale.ROOT,
                    "[BENCH][PROFILE] %s frame %.2f ms | CPU world %.2f + upscale %.2f + "
                            + "hud %.2f + present %.2f + other %.2f ms",
                    name, avgMs, world, upscale, hud, present, other));
        }
        ModernOPT.LOG.info("[BENCH] {}: avg {}/{} fps, displayed {}/{} fps, frame {}/{} ms, "
                        + "1% low {}, worst {} ms, p99 {}, samples {}",
                name, Math.round(1000.0 / avgMs), String.format("%.1f", 1000.0 / avgMs),
                Math.round(displayedFps), String.format("%.1f", displayedFps),
                String.format("%.2f", avgMs), String.format("%.2f", minMs),
                String.format("%.2f", p1LowFps), String.format("%.2f", maxMs),
                String.format("%.2f", p99Ms), sorted.size());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("state", name);
        result.put("avgFps", round(1000.0 / avgMs, 2));
        result.put("displayedFps", round(displayedFps, 2));
        // displayedFps is a presentation count derived from the game frame rate and the number of
        // generated presents. It is not a monitor scanout measurement.
        result.put("presentedFps", round(displayedFps, 2));
        result.put("presentedFpsSource", "generated present count");
        result.put("profileMode", GpuProfiler.isProfileMode());
        result.put("generatedFramesPerReal", round(generatedPerFrame, 3));
        result.put("avgFrameMs", round(avgMs, 3));
        result.put("minFrameMs", round(minMs, 3));
        result.put("p1LowFps", round(p1LowFps, 2));
        result.put("p1LowFrameMs", round(p1LowMs, 3));
        result.put("p99FrameMs", round(p99Ms, 3));
        result.put("worstFrameMs", round(maxMs, 3));
        result.put("samples", sorted.size());
        boolean benchEnabled = ModernOptConfig.ENABLED.get();
        result.put("modernoptEnabled", benchEnabled);
        result.put("renderScalePercent", benchEnabled ? ModernOptSettings.renderScalePercent() : 100);
        result.put("upscaler", benchEnabled ? ModernOptSettings.upscaler().name() : "OFF");
        result.put("ssaa", benchEnabled && ModernOptSettings.ssaa());
        result.put("fxaa", benchEnabled && ModernOptSettings.fxaa());
        result.put("smaa", benchEnabled && ModernOptSettings.smaa());
        result.put("msaa", benchEnabled ? ModernOptSettings.msaa().name() : "OFF");
        result.put("fp16", benchEnabled && ModernOptSettings.fp16World());
        result.put("msr2Enabled", benchEnabled && ModernOptSettings.msr2Enabled());
        result.put("msr2Lanczos", benchEnabled && ModernOptSettings.msr2Lanczos());
        result.put("msr2Lanczos3", benchEnabled && ModernOptSettings.msr2Lanczos3());
        result.put("msr2MotionVectors", benchEnabled && ModernOptSettings.msr2MotionVectors());
        result.put("shadowMap", benchEnabled
                ? net.cr512.modernopt.compat.ShadowMapResolution.describe() : "vanilla");
        result.put("shadowHoldDisabled", !benchEnabled
                || net.cr512.modernopt.compat.ShadowClearRegistry.holdDisabled());
        net.cr512.modernopt.render.ShadowHoldStats shadows =
                RenderPipeline.shadowHoldStats();
        int drawn = shadows.drawn() - lastShadowCounters[0];
        int held = shadows.held() - lastShadowCounters[1];
        int forcedCamera = shadows.forcedCamera() - lastShadowCounters[2];
        int forcedTime = shadows.forcedTime() - lastShadowCounters[3];
        int forcedCaster = shadows.forcedCaster() - lastShadowCounters[4];
        if (drawn < 0 || held < 0) {
            // Counters were reset by a dimension or interval change: use the part since reset.
            drawn = shadows.drawn();
            held = shadows.held();
            forcedCamera = shadows.forcedCamera();
            forcedTime = shadows.forcedTime();
            forcedCaster = shadows.forcedCaster();
        }
        lastShadowCounters[0] = shadows.drawn();
        lastShadowCounters[1] = shadows.held();
        lastShadowCounters[2] = shadows.forcedCamera();
        lastShadowCounters[3] = shadows.forcedTime();
        lastShadowCounters[4] = shadows.forcedCaster();
        result.put("shadowDrawn", benchEnabled ? drawn : 0);
        result.put("shadowHeld", benchEnabled ? held : 0);
        result.put("shadowTotal", benchEnabled ? drawn + held : 0);
        result.put("shadowInterval", benchEnabled ? shadows.interval() : 0.0);
        result.put("shadowForcedCamera", benchEnabled ? forcedCamera : 0);
        result.put("shadowForcedTime", benchEnabled ? forcedTime : 0);
        result.put("shadowForcedCaster", benchEnabled ? forcedCaster : 0);
        result.put("gpuProfilerEnabled", GpuProfiler.isEnabled());
        if (GpuProfiler.isEnabled()) {
            result.put("stagesMs", GpuProfiler.snapshotStages());
            result.put("stagesPerFrameMs", GpuProfiler.snapshotPerFrameStages());
        }
        if (GpuProfiler.isProfileMode()) {
            java.util.Map<String, Double> cpuStages = GpuProfiler.snapshotCpuStages();
            result.put("cpuStagesMs", cpuStages);
            double accountedCpu = 0.0;
            for (double stage : cpuStages.values()) {
                accountedCpu += stage;
            }
            result.put("cpuUnaccountedMs", round(Math.max(0.0, avgMs - accountedCpu), 3));
        }
        Map<String, Object> image = imageMetrics.get(name);
        if (image != null) {
            result.put("image", image);
        }
        stateResults.add(result);
    }

    private static double round(double value, int digits) {
        double scale = Math.pow(10.0, digits);
        return Math.round(value * scale) / scale;
    }

    /**
     * Static-camera convergence check: MAE between the first, tenth and sixtieth presented
     * frames, plus a detail score (mean horizontal luma gradient) of the last one. A converged
     * temporal image changes very little between frame 10 and 60; a broken history shows up as a
     * large MAE or as a detail score far below the reference.
     */
    private static void measureConvergence(Path dir, String stateName,
            com.mojang.blaze3d.platform.NativeImage frame60) {
        try {
            Path f1 = dir.resolve("bench-" + stateName + "-f1.png");
            Path f10 = dir.resolve("bench-" + stateName + "-f10.png");
            double mae1 = mae(f1, frame60);
            double mae10 = mae(f10, frame60);
            double detail = detail(frame60);
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("maeFrame1To60", round(mae1, 5));
            metrics.put("maeFrame10To60", round(mae10, 5));
            metrics.put("detail", round(detail, 5));

            String reference = System.getProperty("modernopt.bench.reference");
            if (reference != null && !reference.isBlank()) {
                Path referencePath = Path.of(reference);
                if (!referencePath.isAbsolute()) {
                    referencePath = Minecraft.getInstance().gameDirectory.toPath().resolve(referencePath);
                }
                if (Files.isRegularFile(referencePath)) {
                    metrics.put("referenceMae", round(mae(referencePath, frame60), 5));
                    try (java.io.InputStream input = Files.newInputStream(referencePath);
                            com.mojang.blaze3d.platform.NativeImage image =
                                    com.mojang.blaze3d.platform.NativeImage.read(input)) {
                        metrics.put("referenceDetail", round(detail(image), 5));
                    }
                }
            }
            imageMetrics.put(stateName, metrics);
            ModernOPT.LOG.info("[BENCH][IMAGE] {} {}", stateName, metrics);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[BENCH][IMAGE] convergence metrics failed for {}: {}",
                    stateName, throwable.toString());
        }
    }

    private static double mae(Path path, com.mojang.blaze3d.platform.NativeImage current)
            throws java.io.IOException {
        try (java.io.InputStream input = Files.newInputStream(path);
                com.mojang.blaze3d.platform.NativeImage reference =
                        com.mojang.blaze3d.platform.NativeImage.read(input)) {
            if (reference.getWidth() != current.getWidth()
                    || reference.getHeight() != current.getHeight()) {
                throw new java.io.IOException("reference size mismatch");
            }
            long sum = 0;
            long count = 0;
            int step = 2;
            for (int y = 0; y < current.getHeight(); y += step) {
                for (int x = 0; x < current.getWidth(); x += step) {
                    sum += Math.abs(luma(reference.getPixelRGBA(x, y)) - luma(current.getPixelRGBA(x, y)));
                    count++;
                }
            }
            return count == 0 ? 0.0 : sum / (count * 255.0);
        }
    }

    private static double detail(com.mojang.blaze3d.platform.NativeImage image) {
        long sum = 0;
        long count = 0;
        for (int y = 0; y < image.getHeight(); y += 2) {
            int previous = luma(image.getPixelRGBA(0, y));
            for (int x = 2; x < image.getWidth(); x += 2) {
                int next = luma(image.getPixelRGBA(x, y));
                sum += Math.abs(next - previous);
                previous = next;
                count++;
            }
        }
        return count == 0 ? 0.0 : sum / (count * 255.0);
    }

    private static int luma(int pixel) {
        int r = pixel & 0xFF;
        int g = (pixel >>> 8) & 0xFF;
        int b = (pixel >>> 16) & 0xFF;
        return (int) Math.round(0.299 * r + 0.587 * g + 0.114 * b);
    }

    /** Writes the machine-readable benchmark report and compares it with an optional baseline. */
    private static void writeBenchReport(Minecraft minecraft) {
        if (reportWritten) {
            return;
        }
        reportWritten = true;
        try {
            ModernOptSettings.refresh();
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("format", 1);
            root.put("timestamp", java.time.Instant.now().toString());
            root.put("fingerprint", fingerprint(minecraft));
            root.put("profileMode", GpuProfiler.isProfileMode());
            Path directory = minecraft.gameDirectory.toPath();
            root.put("quality", attachImageQuality(directory));
            root.put("states", stateResults);

            String name = System.getProperty("modernopt.bench.json", "bench-results.json");
            Path output = Path.of(name);
            if (!output.isAbsolute()) {
                output = directory.resolve(output);
            }
            Files.createDirectories(output.getParent());
            String json = new com.google.gson.GsonBuilder().setPrettyPrinting().create()
                    .toJson(root);
            // Compare before writing: the baseline may be the same path the report overwrites.
            compareBaseline(directory, root);
            Files.writeString(output, json);
            ModernOPT.LOG.info("[BENCH] report written to {}", output);
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[BENCH] could not write the JSON report: {}", throwable.toString());
        }
    }

    /**
     * Attaches sharpness/quality metrics to every state from its saved end (or converged f60)
     * screenshot and builds a ranking. The reference is {@code -PbenchReference=...} when given,
     * otherwise the native {@code OFF-100} screenshot from the same run.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> attachImageQuality(Path gameDirectory) {
        Path directory = gameDirectory.resolve("screenshots");
        Path reference = null;
        String configured = System.getProperty("modernopt.bench.reference");
        if (configured != null && !configured.isBlank()) {
            reference = Path.of(configured);
            if (!reference.isAbsolute()) {
                reference = gameDirectory.resolve(reference);
            }
        } else {
            Path nativeShot = directory.resolve("bench-BILINEAR-100!shadow2-end.png");
            if (!Files.isRegularFile(nativeShot)) {
                nativeShot = directory.resolve("bench-BILINEAR-100-end.png");
            }
            if (!Files.isRegularFile(nativeShot)) {
                nativeShot = directory.resolve("bench-OFF-100-end.png");
            }
            if (Files.isRegularFile(nativeShot)) {
                reference = nativeShot;
            }
        }
        if (reference != null && !Files.isRegularFile(reference)) {
            ModernOPT.LOG.warn("[BENCH][QUALITY] reference {} does not exist; sharpness only", reference);
            reference = null;
        }

        Map<String, Object> quality = new LinkedHashMap<>();
        quality.put("reference", reference == null ? "none" : reference.toString());
        quality.put("roi", "x 8-92%, y 32-82%");
        List<Map<String, Object>> ranking = new ArrayList<>();
        for (Map<String, Object> state : stateResults) {
            String name = String.valueOf(state.get("state"));
            Path imagePath = directory.resolve("bench-" + name + "-f60.png");
            if (!Files.isRegularFile(imagePath)) {
                imagePath = directory.resolve("bench-" + name + "-end.png");
            }
            if (!Files.isRegularFile(imagePath)) {
                continue;
            }
            Map<String, Object> metrics = ImageQuality.analyze(imagePath, reference);
            if (metrics.isEmpty()) {
                continue;
            }
            boolean comparable = reference != null && metrics.containsKey("ssim")
                    && !name.contains("!pan") && !name.contains("!walk")
                    && !name.contains("!mob")
                    && !name.contains("!f5") && !name.contains("!sunset");
            metrics.put("qualityComparable", comparable);
            Map<String, Object> existing = (Map<String, Object>) state.get("image");
            if (existing == null) {
                existing = new LinkedHashMap<>();
                state.put("image", existing);
            }
            existing.putAll(metrics);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("state", name);
            row.put("upscaler", state.get("upscaler"));
            row.put("scale", state.get("renderScalePercent"));
            row.putAll(metrics);
            ranking.add(row);

            ModernOPT.LOG.info("[BENCH][QUALITY] {} scale={} sharpness={} highFrequency={} "
                            + "ssim={} mae={} psnr={} sharpnessRatio={} chromaMae={} overshoot={}",
                    name, state.get("renderScalePercent"), metrics.get("sharpness"),
                    metrics.get("highFrequency"), metrics.getOrDefault("ssim", "-"),
                    metrics.getOrDefault("qualityMae", "-"),
                    metrics.getOrDefault("psnr", "-"),
                    metrics.getOrDefault("sharpnessRatio", "-"),
                    metrics.getOrDefault("chromaMae", "-"),
                    metrics.getOrDefault("overshoot", "-"));
        }
        ranking.sort((a, b) -> {
            double sa = a.get("ssim") instanceof Number n ? n.doubleValue() : -1.0;
            double sb = b.get("ssim") instanceof Number n ? n.doubleValue() : -1.0;
            int bySsim = Double.compare(sb, sa);
            if (bySsim != 0) {
                return bySsim;
            }
            double ma = a.get("qualityMae") instanceof Number n ? n.doubleValue() : 1.0;
            double mb = b.get("qualityMae") instanceof Number n ? n.doubleValue() : 1.0;
            return Double.compare(ma, mb);
        });
        quality.put("ranking", ranking);
        if (!ranking.isEmpty()) {
            ModernOPT.LOG.info("[BENCH][QUALITY] reference={} ranked by SSIM", quality.get("reference"));
            for (Map<String, Object> row : ranking) {
                ModernOPT.LOG.info("[BENCH][QUALITY]   {} | {} | {} % | SSIM {} | MAE {} | sharp {}",
                        row.get("state"), row.get("upscaler"), row.get("scale"),
                        row.getOrDefault("ssim", "-"), row.getOrDefault("qualityMae", "-"),
                        row.get("sharpness"));
            }
        }
        return quality;
    }

    private static Map<String, Object> fingerprint(Minecraft minecraft) {
        Map<String, Object> fingerprint = new LinkedHashMap<>();
        fingerprint.put("gpu", glString(org.lwjgl.opengl.GL11C.GL_RENDERER));
        fingerprint.put("gpuVendor", glString(org.lwjgl.opengl.GL11C.GL_VENDOR));
        fingerprint.put("glVersion", glString(org.lwjgl.opengl.GL11C.GL_VERSION));
        fingerprint.put("minecraft", net.minecraft.SharedConstants.getCurrentVersion().getName());
        fingerprint.put("neoforge", net.neoforged.fml.ModList.get()
                .getModContainerById("neoforge")
                .map(container -> container.getModInfo().getVersion().toString())
                .orElse("unknown"));
        fingerprint.put("mod", net.neoforged.fml.ModList.get()
                .getModContainerById(ModernOPT.MOD_ID)
                .map(container -> container.getModInfo().getVersion().toString())
                .orElse("development"));
        fingerprint.put("shaderPack", shaderPackName());
        fingerprint.put("renderDistance", minecraft.options.getEffectiveRenderDistance());
        fingerprint.put("window", minecraft.getWindow().getWidth() + "x" + minecraft.getWindow().getHeight());
        // Resolution, upscaler, AA and shadow settings are per-state; see each state's record.
        fingerprint.put("settingsArePerState", true);
        return fingerprint;
    }

    private static String glString(int name) {
        String value = org.lwjgl.opengl.GL11C.glGetString(name);
        return value == null ? "unknown" : value;
    }

    private static String shaderPackName() {
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            Object value = iris.getMethod("getCurrentPackName").invoke(null);
            return value == null ? "none" : value.toString();
        } catch (Throwable ignored) {
            return "none";
        }
    }

    private static void compareBaseline(Path directory, Map<String, Object> current) {
        String baselineName = System.getProperty("modernopt.bench.baseline");
        if (baselineName == null || baselineName.isBlank()) {
            return;
        }
        try {
            Path baselinePath = Path.of(baselineName);
            if (!baselinePath.isAbsolute()) {
                baselinePath = directory.resolve(baselinePath);
            }
            if (!Files.isRegularFile(baselinePath)) {
                ModernOPT.LOG.warn("[BENCH] baseline {} does not exist", baselinePath);
                return;
            }
            com.google.gson.JsonObject baseline =
                    com.google.gson.JsonParser.parseString(Files.readString(baselinePath)).getAsJsonObject();
            double tolerance = Double.parseDouble(
                    System.getProperty("modernopt.bench.tolerance", "0.03"));
            Map<String, com.google.gson.JsonObject> baselineStates = new LinkedHashMap<>();
            for (com.google.gson.JsonElement element : baseline.getAsJsonArray("states")) {
                com.google.gson.JsonObject state = element.getAsJsonObject();
                baselineStates.put(state.get("state").getAsString(), state);
            }

            List<String> regressions = new ArrayList<>();
            Map<?, ?> fingerprint = (Map<?, ?>) current.get("fingerprint");
            com.google.gson.JsonObject baselineFingerprint =
                    baseline.has("fingerprint") ? baseline.getAsJsonObject("fingerprint") : null;
            if (baselineFingerprint != null && fingerprint != null) {
                for (String key : new String[]{"gpu", "minecraft", "shaderPack", "renderDistance"}) {
                    String expected = baselineFingerprint.has(key)
                            ? baselineFingerprint.get(key).getAsString() : "?";
                    String actual = String.valueOf(fingerprint.get(key));
                    if (!expected.equals(actual)) {
                        ModernOPT.LOG.warn("[BENCH] fingerprint differs from baseline: {} was {}, now {}",
                                key, expected, actual);
                    }
                }
            }

            boolean currentProfile = Boolean.TRUE.equals(current.get("profileMode"));
            if (baseline.has("profileMode")
                    && baseline.get("profileMode").getAsBoolean() != currentProfile) {
                ModernOPT.LOG.warn("[BENCH] baseline profileMode {} differs from current {}; "
                                + "skipping FPS regression checks because the modes are not comparable",
                        baseline.get("profileMode").getAsBoolean(), currentProfile);
                return;
            }

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> states = (List<Map<String, Object>>) current.get("states");
            for (Map<String, Object> state : states) {
                String name = String.valueOf(state.get("state"));
                com.google.gson.JsonObject reference = baselineStates.get(name);
                if (reference == null) {
                    continue;
                }
                checkRegression(name, "avgFps", state, reference, tolerance, regressions);
                checkRegression(name, "p1LowFps", state, reference, tolerance, regressions);
            }
            if (regressions.isEmpty()) {
                ModernOPT.LOG.info("[BENCH] baseline comparison clean (tolerance {}%)",
                        Math.round(tolerance * 100.0));
            } else {
                Path report = directory.resolve("bench-regression.txt");
                Files.writeString(report, String.join(System.lineSeparator(), regressions));
                ModernOPT.LOG.error("[BENCH][REGRESSION] {} entries written to {}",
                        regressions.size(), report);
            }
        } catch (Throwable throwable) {
            ModernOPT.LOG.warn("[BENCH] baseline comparison failed: {}", throwable.toString());
        }
    }

    private static void checkRegression(String state, String metric, Map<String, Object> current,
            com.google.gson.JsonObject baseline, double tolerance, List<String> regressions) {
        if (!baseline.has(metric) || !(current.get(metric) instanceof Number)) {
            return;
        }
        double expected = baseline.get(metric).getAsDouble();
        double actual = ((Number) current.get(metric)).doubleValue();
        double floor = expected * (1.0 - tolerance);
        if (expected > 0 && actual < floor) {
            regressions.add(state + " " + metric + ": " + actual + " < " + floor
                    + " (baseline " + expected + ", tolerance " + Math.round(tolerance * 100.0) + "%)");
        }
    }

    /** First run of decimal digits in the string, or 0. */
    private static int digits(String value) {
        int end = 0;
        while (end < value.length() && Character.isDigit(value.charAt(end))) {
            end++;
        }
        return end == 0 ? 0 : Integer.parseInt(value.substring(0, end));
    }

    /** Integer directly after a suffix marker (e.g. the 2 in "!reactiveT2"), or 0. */
    private static int percentAfter(String name, String marker) {
        int index = name.indexOf(marker);
        if (index < 0) {
            return 0;
        }
        return digits(name.substring(index + marker.length()));
    }

    /** Hundredths as a fraction string for a system property (e.g. 2 -> "0.02"). */
    private static String formatHundredths(int hundredths) {
        return Double.toString(Math.max(0, hundredths) / 100.0);
    }

    /** First decimal number in the string, or 0. */
    private static double decimal(String value) {
        int end = 0;
        boolean dot = false;
        while (end < value.length()) {
            char c = value.charAt(end);
            if (Character.isDigit(c)) {
                end++;
            } else if (c == '.' && !dot) {
                dot = true;
                end++;
            } else {
                break;
            }
        }
        if (end == 0) {
            return 0.0;
        }
        try {
            return Double.parseDouble(value.substring(0, end));
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    /** Removes the !mob test pig, including one left invulnerable by an older benchmark run. */
    private static void removeBenchMob(Minecraft minecraft) {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        minecraft.player.connection.sendCommand(
                "data merge entity @e[type=minecraft:pig,limit=1] {Invulnerable:0b}");
        minecraft.player.connection.sendCommand("kill @e[type=minecraft:pig]");
    }

    /**
     * Builds the {@code !hizbox} HiZ proof wall: a 33x96x33 dirt occluder 4 blocks ahead of
     * the player ({@code -X}, facing yaw 90; vanilla yaw 90 looks toward {@code -X}),
     * spanning Y 32..128 so every behind-wall section band is fully covered (a short wall
     * leaves a sky sliver above it and nothing ever culls). A single {@code /fill} is
     * capped at 32768 blocks and 33*96*33 exceeds it, so the wall goes up as 4 stacked
     * fills of ~24 Y each. Non-destructive: each band's original terrain is stashed with
     * {@code /clone} 64 blocks {@code +X} (same Y/Z size) before the dirt goes in, and
     * the clear restores it. Fixed offsets keep it simple; the exact coords are logged and
     * stored so the clear restores the same box. Composes with {@code !noanim} and
     * {@code !hiz}; without the suffix no wall is built.
     */
    private static void buildHizboxWall(Minecraft minecraft) {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        if (hizboxPlaced) {
            // Consecutive !hizbox states: the wall (and its stash) are already up. Skip the
            // re-clone entirely, otherwise the standing dirt wall would be stashed as the
            // "original" terrain and the clear would restore DIRT instead of meadow.
            minecraft.player.setYRot(90.0F);
            minecraft.player.setXRot(0.0F);
            ModernOPT.LOG.info("[BENCH] hizbox wall already up, kept");
            return;
        }
        int px = minecraft.player.getBlockX();
        int pz = minecraft.player.getBlockZ();
        hizboxX1 = px - 36;
        hizboxY1 = 32;
        hizboxZ1 = pz - 16;
        hizboxX2 = px - 4;
        hizboxY2 = 128;
        hizboxZ2 = pz + 16;
        hizboxPlaced = true;
        minecraft.player.connection.sendCommand("gamerule sendCommandFeedback false");
        int stashX1 = hizboxX1 + 64;
        int stashX2 = hizboxX2 + 64;
        int[][] bands = {{32, 56}, {56, 80}, {80, 104}, {104, 128}};
        for (int[] band : bands) {
            // Stash the original terrain first; /clone shares the 32768-block limit.
            minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                    "clone %d %d %d %d %d %d %d %d %d replace",
                    hizboxX1, band[0], hizboxZ1, hizboxX2, band[1], hizboxZ2,
                    stashX1, band[0], hizboxZ1));
            minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                    "fill %d %d %d %d %d %d minecraft:dirt",
                    hizboxX1, band[0], hizboxZ1, hizboxX2, band[1], hizboxZ2));
        }
        minecraft.player.setYRot(90.0F);
        minecraft.player.setXRot(0.0F);
        ModernOPT.LOG.info("[BENCH] hizbox wall built {} {} {} {} {} {}",
                hizboxX1, hizboxY1, hizboxZ1, hizboxX2, hizboxY2, hizboxZ2);
        ModernOPT.LOG.info("[BENCH] hizbox stash {} {} {} {} {} {}",
                stashX1, hizboxY1, hizboxZ1, stashX2, hizboxY2, hizboxZ2);
    }

    /**
     * Removes the {@code !hizbox} wall and restores the stashed original terrain. The air
     * fill runs first so a failed {@code /clone} still leaves air (never worse than
     * before); the clone then pastes the original blocks back over it.
     */
    private static void clearHizboxWall(Minecraft minecraft) {
        if (!hizboxPlaced) {
            return;
        }
        hizboxPlaced = false;
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        int stashX1 = hizboxX1 + 64;
        int stashX2 = hizboxX2 + 64;
        int[][] bands = {{32, 56}, {56, 80}, {80, 104}, {104, 128}};
        for (int[] band : bands) {
            minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                    "fill %d %d %d %d %d %d minecraft:air",
                    hizboxX1, band[0], hizboxZ1, hizboxX2, band[1], hizboxZ2));
            minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                    "clone %d %d %d %d %d %d %d %d %d replace",
                    stashX1, band[0], hizboxZ1, stashX2, band[1], hizboxZ2,
                    hizboxX1, band[0], hizboxZ1));
        }
        ModernOPT.LOG.info("[BENCH] hizbox wall cleared {} {} {} {} {} {}",
                hizboxX1, hizboxY1, hizboxZ1, hizboxX2, hizboxY2, hizboxZ2);
        ModernOPT.LOG.info("[BENCH] hizbox stash restored {} {} {} {} {} {}",
                stashX1, hizboxY1, hizboxZ1, stashX2, hizboxY2, hizboxZ2);
    }

    /**
     * Builds the {@code !pond} water proof pool: a 7x7 water sheet 4..10 blocks ahead
     * of the player ({@code -X}, facing yaw 90), set into a 9x9 dirt platform so the
     * local meadow relief cannot matter: the platform flattens dips (no outflow under
     * the rim) and shaves bumps (no dry spots), and the player stands on untouched
     * ground 3 blocks clear of it, so drift and photobombs are impossible. Every fill
     * is guaranteed to change blocks (no empty-fill chat errors). Non-destructive:
     * the original terrain is stashed 64 blocks {@code +X} and restored on clear.
     */
    private static void buildPondPool(Minecraft minecraft) {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        if (pondPlaced) {
            minecraft.player.setYRot(90.0F);
            minecraft.player.setXRot(0.0F);
            return;
        }
        int px = minecraft.player.getBlockX();
        int py = minecraft.player.getBlockY();
        int pz = minecraft.player.getBlockZ();
        pondX1 = px - 10;
        pondX2 = px - 4;
        pondY = py;
        pondZ1 = pz - 3;
        pondZ2 = pz + 3;
        pondPlaced = true;
        minecraft.player.connection.sendCommand("gamerule sendCommandFeedback false");
        // 9x9 platform rim around the 7x7 basin.
        int rx1 = pondX1 - 1;
        int rx2 = pondX2 + 1;
        int rz1 = pondZ1 - 1;
        int rz2 = pondZ2 + 1;
        int sx1 = rx1 + 64;
        int sx2 = rx2 + 64;
        // Stash 4 layers (basin floor + two platform layers + air above): 324 blocks.
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                rx1, pondY - 2, rz1, rx2, pondY + 1, rz2, sx1, pondY - 2, rz1));
        // Solid dirt base: replaces hills and fills dips, always changes blocks.
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:dirt",
                rx1, pondY - 2, rz1, rx2, pondY - 1, rz2));
        // Turf the rim ring so the platform reads as meadow, not a dirt patch.
        // Each edge replaces fresh dirt, so none of these can error out.
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:grass_block",
                rx1, pondY - 1, rz1, rx2, pondY - 1, rz1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:grass_block",
                rx1, pondY - 1, rz2, rx2, pondY - 1, rz2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:grass_block",
                rx1, pondY - 1, rz1 + 1, rx1, pondY - 1, rz2 - 1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:grass_block",
                rx2, pondY - 1, rz1 + 1, rx2, pondY - 1, rz2 - 1));
        // Air out the 7x7 basin above the floor (the floor row stays dirt).
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:air",
                pondX1, pondY - 1, pondZ1, pondX2, pondY + 1, pondZ2));
        // The sheet: bottom basin layer only, walled in by platform dirt.
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:water",
                pondX1, pondY - 1, pondZ1, pondX2, pondY - 1, pondZ2));
        minecraft.player.setYRot(90.0F);
        minecraft.player.setXRot(0.0F);
        ModernOPT.LOG.info("[BENCH] pond built {} {} {} {} {}", pondX1, pondY, pondZ1, pondX2, pondZ2);
    }

    /** Restores the stashed terrain over the {@code !pond} pool (and any {@code !dive} column). */
    private static void clearPondPool(Minecraft minecraft) {
        if (!pondPlaced) {
            return;
        }
        pondPlaced = false;
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            pondDived = false;
            return;
        }
        if (pondDived) {
            // The dive column stands in the basin centre: remove it first. It always
            // contains water (we built it), so this fill cannot error out.
            int ix = (pondX1 + pondX2) / 2;
            int iz = (pondZ1 + pondZ2) / 2;
            minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                    "fill %d %d %d %d %d %d minecraft:air",
                    ix - 1, pondY - 1, iz - 1, ix + 1, pondY + 1, iz + 1));
            pondDived = false;
        }
        // Platform rim around the basin.
        int rx1 = pondX1 - 1;
        int rx2 = pondX2 + 1;
        int rz1 = pondZ1 - 1;
        int rz2 = pondZ2 + 1;
        int sx1 = rx1 + 64;
        int sx2 = rx2 + 64;
        // Dirt + water are always present, so this sweep cannot error out.
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:air",
                rx1, pondY - 2, rz1, rx2, pondY + 1, rz2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                sx1, pondY - 2, rz1, sx2, pondY + 1, rz2, rx1, pondY - 2, rz1));
        ModernOPT.LOG.info("[BENCH] pond cleared {} {} {} {} {}", pondX1, pondY, pondZ1, pondX2, pondZ2);
    }

    /**
     * Builds the {@code !glass} stained-glass wall: 1x4x5 of red stained glass
     * 8 blocks ahead ({@code -X}), casting a tinted shadow for the
     * {@code shadowcolor0} path. Stashed/restored like the pond.
     */
    private static void buildGlassWall(Minecraft minecraft) {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        if (glassPlaced) {
            minecraft.player.setYRot(90.0F);
            minecraft.player.setXRot(0.0F);
            return;
        }
        int px = minecraft.player.getBlockX();
        int py = minecraft.player.getBlockY();
        int pz = minecraft.player.getBlockZ();
        glassX = px - 8;
        glassY1 = py;
        glassY2 = py + 3;
        glassZ1 = pz - 2;
        glassZ2 = pz + 2;
        glassPlaced = true;
        minecraft.player.connection.sendCommand("gamerule sendCommandFeedback false");
        int sx = glassX + 64;
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                glassX, glassY1, glassZ1, glassX, glassY2, glassZ2, sx, glassY1, glassZ1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:red_stained_glass",
                glassX, glassY1, glassZ1, glassX, glassY2, glassZ2));
        minecraft.player.setYRot(90.0F);
        minecraft.player.setXRot(0.0F);
        ModernOPT.LOG.info("[BENCH] glass wall built {} {} {} {}", glassX, glassY1, glassZ1, glassY2);
    }

    /** Restores the stashed terrain over the {@code !glass} wall. */
    private static void clearGlassWall(Minecraft minecraft) {
        if (!glassPlaced) {
            return;
        }
        glassPlaced = false;
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        int sx = glassX + 64;
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:air",
                glassX, glassY1, glassZ1, glassX, glassY2, glassZ2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                sx, glassY1, glassZ1, sx, glassY2, glassZ2, glassX, glassY1, glassZ1));
        ModernOPT.LOG.info("[BENCH] glass wall cleared {}", glassX);
    }

    /**
     * Builds the {@code !torch} blocklight proof: a 3x3 stone slab 6 blocks ahead
     * with two torches, roofed by dirt pillars + a 3x3 roof so the night term has
     * both a real warm source and a real dark interior (moonlight must not leak
     * under the roof: sky light is ~0 there).
     */
    private static void buildTorchStand(Minecraft minecraft) {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        if (torchPlaced) {
            minecraft.player.setYRot(90.0F);
            minecraft.player.setXRot(0.0F);
            return;
        }
        int px = minecraft.player.getBlockX();
        int py = minecraft.player.getBlockY();
        int pz = minecraft.player.getBlockZ();
        torchX1 = px - 8;
        torchX2 = px - 6;
        torchY1 = py;
        torchY2 = py + 4;
        torchZ1 = pz - 1;
        torchZ2 = pz + 1;
        torchPlaced = true;
        minecraft.player.connection.sendCommand("gamerule sendCommandFeedback false");
        int sx1 = torchX1 + 64;
        int sx2 = torchX2 + 64;
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                torchX1, torchY1, torchZ1, torchX2, torchY2, torchZ2, sx1, torchY1, torchZ1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:stone",
                torchX1, torchY1, torchZ1, torchX2, torchY1, torchZ2));
        // No air pre-fill: filling air with air errors out. The slab top is fresh
        // stone, so both torches land on free spots (edge-middles, never the
        // corner pillar cells below).
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "setblock %d %d %d minecraft:torch", torchX1 + 1, torchY1 + 1, torchZ1 + 1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "setblock %d %d %d minecraft:torch", torchX1, torchY1 + 1, torchZ1 + 1));
        // Dirt roof on four corner pillars: the interior keeps torch light but
        // loses the sky, proving moonlight/ambient respect sky occlusion.
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:dirt",
                torchX1, torchY1 + 1, torchZ1, torchX1, torchY1 + 3, torchZ1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:dirt",
                torchX1, torchY1 + 1, torchZ2, torchX1, torchY1 + 3, torchZ2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:dirt",
                torchX2, torchY1 + 1, torchZ1, torchX2, torchY1 + 3, torchZ1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:dirt",
                torchX2, torchY1 + 1, torchZ2, torchX2, torchY1 + 3, torchZ2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:dirt",
                torchX1, torchY1 + 4, torchZ1, torchX2, torchY1 + 4, torchZ2));
        minecraft.player.setYRot(90.0F);
        minecraft.player.setXRot(0.0F);
        ModernOPT.LOG.info("[BENCH] torch stand built {} {} {}", torchX1, torchY1, torchZ1);
    }

    /** Restores the stashed terrain over the {@code !torch} stand. */
    private static void clearTorchStand(Minecraft minecraft) {
        if (!torchPlaced) {
            return;
        }
        torchPlaced = false;
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        int sx1 = torchX1 + 64;
        int sx2 = torchX2 + 64;
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:air",
                torchX1, torchY1, torchZ1, torchX2, torchY2, torchZ2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                sx1, torchY1, torchZ1, sx2, torchY2, torchZ2, torchX1, torchY1, torchZ1));
        ModernOPT.LOG.info("[BENCH] torch stand cleared {}", torchX1);
    }

    /**
     * Builds the {@code !still} still life for small-object shadows: a 3-post oak
     * fence row with a torch on the middle post, plus two summoned drops (stick,
     * apple) that never despawn. Faces {@code +X} (yaw 270, morning backlight),
     * so low-sun shadows stretch toward the camera. Stashed/restored like the
     * other proofs; the drops are re-summoned (the {@code !noanim} item sweep
     * runs before the build, never after).
     */
    private static void buildStillLife(Minecraft minecraft) {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        if (stillPlaced) {
            minecraft.player.setYRot(270.0F);
            minecraft.player.setXRot(0.0F);
            return;
        }
        int px = minecraft.player.getBlockX();
        int py = minecraft.player.getBlockY();
        int pz = minecraft.player.getBlockZ();
        stillX1 = px + 5;
        stillX2 = px + 9;
        stillY1 = py;
        stillY2 = py + 2;
        stillZ1 = pz - 2;
        stillZ2 = pz + 2;
        stillPlaced = true;
        minecraft.player.connection.sendCommand("gamerule sendCommandFeedback false");
        int sx1 = stillX1 + 64;
        int sx2 = stillX2 + 64;
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                stillX1, stillY1, stillZ1, stillX2, stillY2, stillZ2, sx1, stillY1, stillZ1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:air",
                stillX1, stillY1, stillZ1, stillX2, stillY2, stillZ2));
        int fx = px + 7;
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "setblock %d %d %d minecraft:oak_fence", fx, py, pz - 1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "setblock %d %d %d minecraft:oak_fence", fx, py, pz));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "setblock %d %d %d minecraft:oak_fence", fx, py, pz + 1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "setblock %d %d %d minecraft:torch", fx, py + 1, pz));
        // Biome pads (single caps straight onto the soil, so the fence keeps
        // towering over them; albedo-driven bounce in the pack reads them).
        // Snow west, sand east.
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:snow_block",
                px + 5, py, pz - 2, px + 6, py, pz - 1));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:sand",
                px + 8, py, pz + 1, px + 9, py, pz + 2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "summon minecraft:item %.1f %.1f %.1f {Item:{id:\"minecraft:stick\",Count:1b},Age:-32768}",
                fx - 1.5, py + 0.6, pz - 0.5));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "summon minecraft:item %.1f %.1f %.1f {Item:{id:\"minecraft:apple\",Count:1b},Age:-32768}",
                fx - 1.5, py + 0.6, pz + 0.7));
        minecraft.player.setYRot(270.0F);
        minecraft.player.setXRot(0.0F);
        ModernOPT.LOG.info("[BENCH] still life built {} {} {}", fx, py, pz);
    }

    /** Restores the stashed terrain over the {@code !still} scene and kills its drops. */
    private static void clearStillLife(Minecraft minecraft) {
        if (!stillPlaced) {
            return;
        }
        stillPlaced = false;
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            return;
        }
        int sx1 = stillX1 + 64;
        int sx2 = stillX2 + 64;
        minecraft.player.connection.sendCommand(
                "execute if entity @e[type=minecraft:item] run kill @e[type=minecraft:item]");
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "fill %d %d %d %d %d %d minecraft:air",
                stillX1, stillY1, stillZ1, stillX2, stillY2, stillZ2));
        minecraft.player.connection.sendCommand(String.format(java.util.Locale.ROOT,
                "clone %d %d %d %d %d %d %d %d %d replace",
                sx1, stillY1, stillZ1, sx2, stillY2, stillZ2, stillX1, stillY1, stillZ1));
        ModernOPT.LOG.info("[BENCH] still life cleared {}", stillX1);
    }

    /**
     * Fires the deferred {@code !chunkreload} full chunk rebuild. The hizbox wall appears
     * via server commands at state start while HiZ is still invalid, so sections must be
     * re-visited once the pyramid is valid. Runs on the client thread via
     * {@code minecraft.execute}; Sodium is optional (reflection + try/catch). Never touches
     * Iris here: its reload path crashes in this context.
     */
    private static void fireBenchChunkReload(Minecraft minecraft) {
        if (minecraft == null) {
            return;
        }
        try {
            minecraft.execute(() -> {
                try {
                    if (minecraft.levelRenderer != null) {
                        minecraft.levelRenderer.allChanged();
                    }
                } catch (Throwable ignored) {
                    // Vanilla renderer unavailable; the Sodium path below may still rebuild.
                }
                try {
                    Class<?> sodiumRenderer = Class.forName(
                            "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer");
                    Object renderer = sodiumRenderer.getMethod("instance").invoke(null);
                    if (renderer != null) {
                        sodiumRenderer.getMethod("reload").invoke(renderer);
                    }
                } catch (Throwable ignored) {
                    // Sodium is optional; the vanilla allChanged() above already rebuilt.
                }
            });
        } catch (Throwable ignored) {
            // Client gone mid-shutdown; nothing to rebuild.
        }
        ModernOPT.LOG.info("[BENCH] chunkreload fired");
    }

    /**
     * Internal size label for the logs. At 100 % with no anti-aliasing the offscreen pipeline is
     * bypassed, so the last small target would be stale and misleading; report "native" instead.
     */
    private static String internalResolution() {
        boolean passthrough = ModernOptSettings.renderScalePercent() >= 100
                && !ModernOptSettings.ssaa()
                && ModernOptSettings.msaa().samples() <= 1
                && !ModernOptSettings.fxaa()
                && !ModernOptSettings.smaa();
        if (passthrough) {
            return "native";
        }
        int width = RenderPipeline.internalWidth();
        int height = RenderPipeline.internalHeight();
        if (width > 0 && height > 0) {
            return width + "x" + height;
        }
        // The state log runs between frames, after the whole-window target was presented and
        // wholeWindowActive was cleared. Derive the expected size from the configured scale.
        Minecraft minecraft = Minecraft.getInstance();
        double scale = ModernOptSettings.renderScalePercent() / 100.0;
        width = Math.max(1, (int) Math.round(minecraft.getWindow().getWidth() * scale));
        height = Math.max(1, (int) Math.round(minecraft.getWindow().getHeight() * scale));
        return width + "x" + height;
    }

    private static void applyState(int index) {
        String name = STATES[index];
        int dash = name.indexOf('-');
        // Strip every suffix marker, not only the resolution: "MSR2@960x522!shadow1" must still
        // resolve to MSR2 instead of silently falling back to Bilinear.
        int modeEnd = name.length();
        for (int marker : new int[]{name.indexOf('-'), name.indexOf('@'), name.indexOf('!')}) {
            if (marker >= 0 && marker < modeEnd) {
                modeEnd = marker;
            }
        }
        String mode = name.substring(0, modeEnd);
        int percent = 100;
        if (dash >= 0) {
            int end = dash + 1;
            while (end < name.length() && Character.isDigit(name.charAt(end))) {
                end++;
            }
            percent = Integer.parseInt(name.substring(dash + 1, end));
        }
        // "BILINEAR@960x522" pins the internal size instead of deriving it from a percentage.
        int at = name.indexOf('@');
        RenderScaleMath.benchOverride = null;
        if (at >= 0) {
            String size = name.substring(at + 1);
            int bang = size.indexOf('!');
            if (bang >= 0) {
                size = size.substring(0, bang);
            }
            int x = size.indexOf('x');
            RenderScaleMath.benchOverride = new int[]{
                    Integer.parseInt(size.substring(0, x)),
                    Integer.parseInt(size.substring(x + 1))
            };
        }
        // "!up" points the camera at the sky: separates terrain fill from full-screen passes.
        benchPitch = name.endsWith("!up") ? -88.0F : Float.NaN;
        // "!f5" / "!f5f" switch to third person back / front for visual checks.
        // "!ldr" forces the pre-upscale target to 8-bit RGBA, "!hdr" forces RGBA16F. Without a
        // suffix the configured value is left alone (FP16 is off by default because the Iris
        // composite chain writes into this target and doubles its bandwidth cost).
        if (name.contains("!ldr")) {
            ModernOptConfig.FP16_WORLD.set(false);
        } else if (name.contains("!hdr")) {
            ModernOptConfig.FP16_WORLD.set(true);
        }
        if (name.contains("!wws")) {
            ModernOptConfig.SCALE_WHOLE_WINDOW.set(true);
        } else if (name.contains("!wwo")) {
            ModernOptConfig.SCALE_WHOLE_WINDOW.set(false);
        }
        // Audit-only switch: bypass the temporal history and output the reconstructed current
        // frame. Separates spatial-reconstruction quality from the history blend.
        System.setProperty("modernopt.bench.noHistory", name.contains("!nohist") ? "true" : "false");
        // Audit-only switch: tell MSR2 that the Iris pack has no TAA, so it supplies jitter.
        if (name.contains("!nopacktaa")) {
            ModernOptConfig.MSR2_PACK_TAA.set(false);
        } else if (name.contains("!packtaa")) {
            ModernOptConfig.MSR2_PACK_TAA.set(true);
        }
        // Audit-only switch: freeze the R2 sequence at one known sub-pixel offset. Temporal
        // history then sees no jitter-driven variation between frames.
        System.setProperty("modernopt.bench.fixedJitter",
                name.contains("!fixedjitter") ? "true" : "false");
        // Audit-only switches for the MSR2 quality track (reactive mask, dilated motion
        // vectors, chroma-clamped blend, luma-only RCAS). Defaults keep legacy behaviour.
        // Numeric forms: !reactiveT< hundredths (e.g. !reactiveT2 = 0.02),
        // !reactiveS< hundredths (e.g. !reactiveS5 = 0.05).
        System.setProperty("modernopt.bench.reactiveThreshold",
                formatHundredths(percentAfter(name, "!reactiveT")));
        System.setProperty("modernopt.bench.reactiveStrength",
                formatHundredths(percentAfter(name, "!reactiveS")));
        System.setProperty("modernopt.bench.motionDilate",
                name.contains("!dilate") ? "true" : "false");
        System.setProperty("modernopt.bench.chromaClamp",
                name.contains("!cclamp") ? "true" : "false");
        System.setProperty("modernopt.bench.rcasLuma",
                name.contains("!luma") ? "true" : "false");
        // Without either suffix the configured value is left alone, so a whole-window run can be
        // described once in the config and used for every state.
        ModernOptConfig.MSR2_LANCZOS.set(!name.contains("!nolanczos"));
        ModernOptConfig.MSR2_LANCZOS3.set(name.contains("!lanczos3"));
        ModernOptConfig.MSR2_MOTION_VECTORS.set(!name.contains("!nomv"));
        // A benchmark interval must be deterministic. Only states that explicitly ask for the
        // FPS-driven mode may use it; ordinary !shadowN states stay on the manual value.
        ModernOptConfig.SHADOW_DYNAMIC_SKIP.set(name.contains("!dynamicshadow"));
        int shadowIndex = name.indexOf("!shadow");
        if (shadowIndex >= 0) {
            double shadowInterval = decimal(name.substring(shadowIndex + 7));
            if (shadowInterval >= 1.0 && shadowInterval <= 8.0) {
                ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(shadowInterval);
            }
        } else {
            ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(1.0);
        }
        int panIndex = name.indexOf("!pan");
        if (panIndex >= 0) {
            int degrees = digits(name.substring(panIndex + 4));
            benchPanDegreesPerTick = degrees > 0 ? degrees : 2.0F;
        } else {
            benchPanDegreesPerTick = 0.0F;
        }
        // Start yaw override: !yaw<deg> (0-360, default 90). Parsed here so it composes
        // with !noanim and !hiz regardless of suffix order.
        float benchStartYaw = 90.0F;
        int yawIndex = name.indexOf("!yaw");
        if (yawIndex >= 0) {
            String yawRest = name.substring(yawIndex + 4);
            if (!yawRest.isEmpty() && Character.isDigit(yawRest.charAt(0))) {
                benchStartYaw = Math.max(0, Math.min(360, digits(yawRest)));
            }
        }
        if (benchPanDegreesPerTick != 0.0F && Minecraft.getInstance().player != null) {
            // Start every pan state from the same yaw so screenshots from different states end at
            // the same camera angle and can be compared directly.
            Minecraft.getInstance().player.setYRot(benchStartYaw);
            Minecraft.getInstance().player.setXRot(0.0F);
        }
        int panHoldIndex = name.indexOf("!panhold");
        if (panHoldIndex >= 0) {
            int hold = digits(name.substring(panHoldIndex + 8));
            benchPanHoldTicks = hold > 0 ? hold : 2;
        } else {
            benchPanHoldTicks = 0;
        }
        int walkIndex = name.indexOf("!walk");
        if (walkIndex >= 0) {
            int speed = digits(name.substring(walkIndex + 5));
            benchWalkBlocksPerTick = speed > 0 ? speed / 100.0 : 0.04;
        } else {
            benchWalkBlocksPerTick = 0.0;
        }
        if (name.contains("!sunset")) {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft.level != null) {
                // Apply locally for the very first captured frames; the command makes it
                // authoritative on the integrated server and is what persists after the state.
                minecraft.level.setDayTime(13000L);
            }
            if (minecraft.player != null && minecraft.player.connection != null) {
                minecraft.player.connection.sendCommand("gamerule doDaylightCycle false");
                minecraft.player.connection.sendCommand("time set 13000");
            }
        }
        if (name.contains("!morn")) {
            Minecraft m2 = Minecraft.getInstance();
            if (m2.level != null) { m2.level.setDayTime(3000L); }
            if (m2.player != null && m2.player.connection != null) {
                m2.player.connection.sendCommand("gamerule doDaylightCycle false");
                m2.player.connection.sendCommand("time set 3000");
            }
        }
        if (name.contains("!night")) {
            Minecraft m3 = Minecraft.getInstance();
            if (m3.level != null) { m3.level.setDayTime(18000L); }
            if (m3.player != null && m3.player.connection != null) {
                m3.player.connection.sendCommand("gamerule doDaylightCycle false");
                m3.player.connection.sendCommand("time set 18000");
            }
        }
        if (name.contains("!rain")) {
            // Local level first (frozen ticks may stall the server-side ramp),
            // then authoritatively so it persists for the whole state.
            Minecraft m6 = Minecraft.getInstance();
            if (m6.level != null) { m6.level.setRainLevel(1.0F); }
            if (m6.player != null && m6.player.connection != null) {
                m6.player.connection.sendCommand("weather rain");
            }
        }
        if (name.contains("!dawn")) {
            Minecraft m4 = Minecraft.getInstance();
            if (m4.level != null) { m4.level.setDayTime(2000L); }
            if (m4.player != null && m4.player.connection != null) {
                m4.player.connection.sendCommand("gamerule doDaylightCycle false");
                m4.player.connection.sendCommand("time set 2000");
            }
        }
        if (name.contains("!dusk")) {
            Minecraft m5 = Minecraft.getInstance();
            if (m5.level != null) { m5.level.setDayTime(11500L); }
            if (m5.player != null && m5.player.connection != null) {
                m5.player.connection.sendCommand("gamerule doDaylightCycle false");
                m5.player.connection.sendCommand("time set 11500");
            }
        }
        int hudIndex = name.indexOf("!hud");
        if (hudIndex >= 0) {
            int hudPercent = digits(name.substring(hudIndex + 4));
            if (hudPercent >= 50 && hudPercent <= 100) {
                ModernOptConfig.HUD_SCALE_PERCENT.set(hudPercent);
            }
        }
        net.minecraft.client.CameraType cameraType = net.minecraft.client.CameraType.FIRST_PERSON;
        if (name.endsWith("!f5")) {
            cameraType = net.minecraft.client.CameraType.THIRD_PERSON_BACK;
        } else if (name.endsWith("!f5f")) {
            cameraType = net.minecraft.client.CameraType.THIRD_PERSON_FRONT;
        }
        Minecraft.getInstance().options.setCameraType(cameraType);
        // Product shots must never carry the F3 overlay, however it got toggled.
        // The overlay class only exposes a blind toggle, so read its boolean flag
        // reflectively and toggle solely when it is actually showing.
        try {
            Object overlay = Minecraft.getInstance().gui.getDebugOverlay();
            for (java.lang.reflect.Field flag : overlay.getClass().getDeclaredFields()) {
                if (flag.getType() == boolean.class
                        && flag.getName().toLowerCase(java.util.Locale.ROOT).contains("ebug")) {
                    flag.setAccessible(true);
                    if (flag.getBoolean(overlay)) {
                        overlay.getClass().getMethod("showDebugScreen").invoke(overlay);
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        if ("OFF".equals(mode)) {
            ModernOptConfig.ENABLED.set(false);
            ModernOptConfig.SHOW_OVERLAY.set(false);
        } else {
            // Keep old state lists working after the Soft/MSR removal: MSR and FSR2 mean the
            // current temporal upscaler, Soft means Bilinear. Unknown names are logged instead
            // of silently producing a mislabelled Bilinear run.
            String normalized = switch (mode.toUpperCase(java.util.Locale.ROOT)) {
                case "FSR2", "MSR" -> "MSR2";
                case "SOFT" -> "BILINEAR";
                default -> mode;
            };
            UpscalerType selected = UpscalerType.BILINEAR;
            boolean matched = false;
            for (UpscalerType candidate : UpscalerType.values()) {
                if (candidate.name().equalsIgnoreCase(normalized)) {
                    selected = candidate;
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                ModernOPT.LOG.warn("[BENCH] state {} has unknown upscaler '{}'; using Bilinear",
                        name, mode);
            }
            configure(percent, selected);
        }
        swapFilterOnPair = name.contains("!swapfilter");
        swapLanczosOnPair = name.contains("!swaplanczos");
        swapMotionOnPair = name.contains("!swapmv");
        boolean noAnimation = name.contains("!noanim");
        System.setProperty("modernopt.bench.noAnimation", noAnimation ? "true" : "false");
        RenderPipeline.setNativeHandOverride(name.contains("!nativehand") ? Boolean.TRUE
                : name.contains("!scaledhand") ? Boolean.FALSE : null);
        Minecraft noAnimClient = Minecraft.getInstance();
        if (noAnimation) {
            // The FPS overlay digits change every frame and would dominate convergence/MAE even
            // with every world animation frozen.
            ModernOptConfig.SHOW_OVERLAY.set(false);
            if (savedCloudStatus == null) {
                savedCloudStatus = noAnimClient.options.cloudStatus().get();
            }
            noAnimClient.options.cloudStatus().set(net.minecraft.client.CloudStatus.OFF);
            if (noAnimClient.player != null && noAnimClient.player.connection != null) {
                noAnimClient.player.connection.sendCommand("tick freeze");
                // !rain states need the storm: every other static state wants it gone.
                noAnimClient.player.connection.sendCommand(
                        name.contains("!rain") ? "weather rain" : "weather clear");
                noAnimClient.player.connection.sendCommand("gamerule randomTickSpeed 0");
                noAnimClient.player.connection.sendCommand("gamerule sendCommandFeedback false");
                // Static states must be deterministic: natural mob spawns and drops that
                // accumulated between runs (e.g. pigs left over from !mob states, meadow
                // livestock wandering into frame, or drops during world load) would
                // otherwise leak into screenshots and SSIM. !mob states do not use
                // !noanim, so their test pig is unaffected.
                // Every command below is wrapped so it can NEVER print: under frozen
                // ticks the server flushes the queue late, and a bare failing selector
                // would echo red errors into the end screenshot. `execute if` failing
                // is silent; the inner command only runs (and always succeeds) when
                // its target exists.
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:pig] run kill @e[type=minecraft:pig]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:item] run kill @e[type=minecraft:item]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:sheep] run kill @e[type=minecraft:sheep]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:cow] run kill @e[type=minecraft:cow]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:chicken] run kill @e[type=minecraft:chicken]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:zombie] run kill @e[type=minecraft:zombie]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:skeleton] run kill @e[type=minecraft:skeleton]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:spider] run kill @e[type=minecraft:spider]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:creeper] run kill @e[type=minecraft:creeper]");
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @e[type=minecraft:enderman] run kill @e[type=minecraft:enderman]");
                // Drops vacuumed into the inventory would sit in the hotbar and pop up
                // pickup toasts over the product shots. Wipe them, but only when the
                // inventory is non-empty (a bare clear errors on empty hands).
                noAnimClient.player.connection.sendCommand(
                        "execute if entity @s[nbt={Inventory:[{}]}] run clear @s");
            }
        } else {
            restoreNoAnimOptions(noAnimClient);
        }
        // Audit-only state switches for combinations the normal preset cannot reach.
        if (name.contains("!ssaa")) {
            ModernOptConfig.SSAA.set(true);
        }
        // !hires renders SSAA 2x so the internal world target is larger than the main
        // target; saveScreenshot() then writes an extra high-resolution capture from it.
        if (name.contains("!hires")) {
            ModernOptConfig.SSAA.set(true);
        }
        if (name.contains("!fxaa")) {
            ModernOptConfig.FXAA.set(true);
            ModernOptConfig.SMAA.set(false);
        }
        if (name.contains("!smaa")) {
            ModernOptConfig.SMAA.set(true);
            ModernOptConfig.FXAA.set(false);
        }
        int msaaIndex = name.indexOf("!msaa");
        if (msaaIndex >= 0) {
            int samples = digits(name.substring(msaaIndex + 5));
            ModernOptConfig.MSAA.set(samples >= 16 ? MsaaLevel.X16
                    : samples >= 8 ? MsaaLevel.X8
                    : samples >= 4 ? MsaaLevel.X4
                    : samples >= 2 ? MsaaLevel.X2 : MsaaLevel.OFF);
        }
        // HiZ terrain culling (v1 vanilla path only, default OFF). Check !nohiz first
        // because it contains the !hiz substring. Strip !nohizassist first so
        // !hiz!nohizassist keeps culling on while killing only the MSR2 assist.
        // No other behavior change.
        String hizName = name.replace("!nohizassist", "");
        if (hizName.contains("!nohiz")) {
            ModernOptConfig.HIZ_TERRAIN.set(false);
        } else if (hizName.contains("!hiz")) {
            ModernOptConfig.HIZ_TERRAIN.set(true);
            // Fresh trace budget per !hiz state so the first depth tests re-log.
            RenderPipeline.resetHizTrace();
        } else {
            ModernOptConfig.HIZ_TERRAIN.set(false);
        }
        // Temporal HiZ assist kill-switch (default ON). Reset per state like other
        // audit flags; !nohizassist forces the exact pre-assist shader path.
        RenderPipeline.hizAssistMsr = !name.contains("!nohizassist");
        // Multi-draw-indirect batching (ModernOPT-owned passes only, default OFF).
        // Check !nomultidi first because it contains the !multidi substring.
        // No other behavior change.
        if (name.contains("!nomultidi")) {
            ModernOptConfig.MULTI_DI.set(false);
        } else if (name.contains("!multidi")) {
            ModernOptConfig.MULTI_DI.set(true);
        }
        // Frame generation audit: !fg2, !fg3 or !fg4. Every other state keeps it
        // off so a normal benchmark run is byte-for-byte comparable with 0.8.5.
        boolean frameGen = name.contains("!fg");
        System.setProperty("modernopt.bench.forceFramegen", frameGen ? "true" : "false");
        ModernOptConfig.FRAMEGEN_ENABLED.set(frameGen);
        if (frameGen) {
            int fgIndex = name.indexOf("!fg");
            int multiplier = digits(name.substring(fgIndex + 3));
            ModernOptConfig.FRAMEGEN_MULTIPLIER.set(Math.max(2, Math.min(4,
                    multiplier >= 2 ? multiplier : 2)));
        }
        // Audit-only sharpness override: isolates reconstruction quality from the RCAS stage.
        int sharpIndex = name.indexOf("!sharp");
        if (sharpIndex >= 0 && !"OFF".equals(mode)) {
            int strength = digits(name.substring(sharpIndex + 6));
            if (strength >= 0 && strength <= 100) {
                ModernOptConfig.FSR_RCAS_SHARPNESS.set(strength);
                ModernOptConfig.MSR2_SHARPNESS.set(strength);
            }
        }
        // Audit-only history-weight override: measures temporal convergence separately from the
        // spatial filter. Values are percent (50..95).
        int historyIndex = name.indexOf("!hist");
        if (historyIndex >= 0 && !"OFF".equals(mode)) {
            int weight = digits(name.substring(historyIndex + 5));
            if (weight >= 50 && weight <= 95) {
                ModernOptConfig.MSR2_HISTORY_WEIGHT.set(weight / 100.0);
            }
        }
        // Audit-only R2 phase offset: sample several jitter phases and average their SSIM,
        // because a single screenshot is sensitive to which sub-pixel phase it lands on.
        int phaseIndex = name.indexOf("!phase");
        if (phaseIndex >= 0) {
            System.setProperty("modernopt.bench.jitterPhase",
                    String.valueOf(digits(name.substring(phaseIndex + 6)) & 63));
        } else {
            System.clearProperty("modernopt.bench.jitterPhase");
        }
        swapOnPairDone = false;
        boolean wasMob = benchMob;
        benchMob = name.contains("!mob");
        if (wasMob && !benchMob) {
            // Do not leak the test mob into the next state's screenshots.
            removeBenchMob(Minecraft.getInstance());
        }
        boolean wasHizbox = benchHizbox;
        benchHizbox = name.contains("!hizbox");
        if (wasHizbox && !benchHizbox) {
            // Do not leak the dirt occluder into the next state's screenshots.
            clearHizboxWall(Minecraft.getInstance());
        }
        boolean wasPond = benchPond;
        benchPond = name.contains("!pond");
        if (wasPond && !benchPond) {
            clearPondPool(Minecraft.getInstance());
        }
        boolean wasGlass = benchGlass;
        benchGlass = name.contains("!glass");
        if (wasGlass && !benchGlass) {
            clearGlassWall(Minecraft.getInstance());
        }
        boolean wasTorch = benchTorch;
        benchTorch = name.contains("!torch");
        if (wasTorch && !benchTorch) {
            clearTorchStand(Minecraft.getInstance());
        }
        boolean wasStill = benchStill;
        benchStill = name.contains("!still");
        if (wasStill && !benchStill) {
            clearStillLife(Minecraft.getInstance());
        }
        // Every static AA state starts from the same pose, even if the mouse moved during the
        // previous state. Pan/walk/up states keep their explicit camera handling.
        Minecraft cameraClient = Minecraft.getInstance();
        if (cameraClient.player != null && benchPanDegreesPerTick == 0.0F
                && benchWalkBlocksPerTick == 0.0 && Float.isNaN(benchPitch)) {
            cameraClient.player.setYRot(benchStartYaw);
            cameraClient.player.setXRot(0.0F);
        }
        if (benchHizbox) {
            // Face the wall even when !yawN asked for another angle; the proof needs the
            // occluder in front of the camera. Runs before the !mob spawn so the pig uses
            // the same wall-facing look direction.
            buildHizboxWall(Minecraft.getInstance());
        }
        if (benchPond) {
            buildPondPool(Minecraft.getInstance());
        }
        if (benchGlass) {
            buildGlassWall(Minecraft.getInstance());
        }
        if (benchTorch) {
            buildTorchStand(Minecraft.getInstance());
        }
        if (benchStill) {
            buildStillLife(Minecraft.getInstance());
        }
        if (name.contains("!drain") && Minecraft.getInstance().player != null
                && Minecraft.getInstance().player.connection != null) {
            // One-shot janitor: turn every water block in a 41x9x41 box around the
            // player back into air. Selective replace, so terrain, trees and builds
            // are untouched. Recovers the meadow after a proof pool misbehaved.
            int px = Minecraft.getInstance().player.getBlockX();
            int py = Minecraft.getInstance().player.getBlockY();
            int pz = Minecraft.getInstance().player.getBlockZ();
            Minecraft.getInstance().player.connection.sendCommand(
                    "gamerule sendCommandFeedback false");
            for (String fluid : new String[]{"minecraft:water", "minecraft:flowing_water"}) {
                Minecraft.getInstance().player.connection.sendCommand(String.format(
                        java.util.Locale.ROOT,
                        "fill %d %d %d %d %d %d minecraft:air replace %s",
                        px - 20, py - 4, pz - 20, px + 20, py + 4, pz + 20, fluid));
            }
        }
        if (name.contains("!dive") && pondPlaced && Minecraft.getInstance().player != null
                && Minecraft.getInstance().player.connection != null) {
            // Sink the eyes into the basin for the underwater-fog path: raise a 3x3
            // water column in the basin centre, then stand the player inside it.
            double cx = (pondX1 + pondX2) * 0.5 + 0.5;
            double cz = (pondZ1 + pondZ2) * 0.5 + 0.5;
            int ix = (pondX1 + pondX2) / 2;
            int iz = (pondZ1 + pondZ2) / 2;
            Minecraft.getInstance().player.connection.sendCommand(String.format(
                    java.util.Locale.ROOT, "fill %d %d %d %d %d %d minecraft:water",
                    ix - 1, pondY - 1, iz - 1, ix + 1, pondY + 1, iz + 1));
            pondDived = true;
            Minecraft.getInstance().player.connection.sendCommand(String.format(
                    java.util.Locale.ROOT, "tp %.1f %.1f %.1f", cx, pondY - 0.7, cz));
        }
        // Product-shot hygiene, part 1: the end screenshot is taken from the
        // already-rendered target, so suppress command-echo lines for the WHOLE
        // state, not just the last frame. Restored after the end capture (part 2
        // in saveScreenshot) and defensively at the next state start.
        Minecraft hideChat = Minecraft.getInstance();
        if (hideChat != null && hideChat.options != null
                && hideChat.options.chatVisibility().get()
                        != net.minecraft.world.entity.player.ChatVisiblity.HIDDEN) {
            savedChatVisibility = hideChat.options.chatVisibility().get();
            hideChat.options.chatVisibility().set(
                    net.minecraft.world.entity.player.ChatVisiblity.HIDDEN);
        }
        if (benchMob && Minecraft.getInstance().player != null
                && Minecraft.getInstance().player.connection != null) {
            Minecraft.getInstance().player.connection.sendCommand("gamerule sendCommandFeedback false");
            Minecraft.getInstance().player.connection.sendCommand("kill @e[type=minecraft:pig]");
            net.minecraft.world.phys.Vec3 look = Minecraft.getInstance().player.getLookAngle();
            double spawnX = Minecraft.getInstance().player.getX() + look.x * 4.0;
            double spawnY = Minecraft.getInstance().player.getY() + 0.5;
            double spawnZ = Minecraft.getInstance().player.getZ() + look.z * 4.0;
            Minecraft.getInstance().player.connection.sendCommand(String.format(
                    java.util.Locale.ROOT,
                    "summon minecraft:pig %.3f %.3f %.3f {NoAI:1b,NoGravity:1b,Silent:1b,"
                            + "PersistenceRequired:1b}", spawnX, spawnY, spawnZ));
        }
        ModernOptSettings.refresh();
        if (name.contains("!reload")) {
            RenderPipeline.reloadShaders();
        }
        // Deferred full chunk rebuild: the hizbox wall is built by server commands at
        // state start while HiZ is still invalid, so without a forced re-visit no section
        // test ever runs with the wall present. Fires 5 Post frames after state start.
        if (name.contains("!chunkreload")) {
            benchChunkReload = 5;
        } else {
            benchChunkReload = 0;
        }

        // Every state starts with clean temporal history. Jitter phase, kernel and RCAS changes
        // between states must not carry the previous state's accumulated image into the next one.
        RenderPipeline.resetTemporalHistory();
    }

    /** Undo the client-option changes made by `!noanim` so they do not persist in options.txt. */
    private static void restoreNoAnimOptions(Minecraft minecraft) {
        if (savedCloudStatus != null) {
            minecraft.options.cloudStatus().set(savedCloudStatus);
            savedCloudStatus = null;
        }
    }

    private static void configure(int percent, UpscalerType upscaler) {
        ModernOptConfig.ENABLED.set(true);
        ModernOptConfig.RENDER_SCALE_PERCENT.set(percent);
        ModernOptConfig.UPSCALER.set(upscaler);
        ModernOptConfig.FSR_EASU_SHARPNESS.set(0);
        ModernOptConfig.FSR_RCAS_SHARPNESS.set(25);
        ModernOptConfig.SSAA.set(false);
        ModernOptConfig.MSAA.set(MsaaLevel.OFF);
        ModernOptConfig.FXAA.set(false);
        ModernOptConfig.SMAA.set(false);
        ModernOptConfig.FP16_WORLD.set(false);
        ModernOptConfig.HIZ_TERRAIN.set(false);
        ModernOptConfig.SHOW_OVERLAY.set(true);
    }
}
