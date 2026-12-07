// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import net.cr512.modernopt.ModernOPT;
import org.lwjgl.opengl.GL33C;

/**
 * Lightweight GPU timer for the phases of a ModernOPT frame: the Iris/vanilla world render at
 * the internal resolution, the shader pack's shadow and composite chains, and ModernOPT's own
 * upscale passes.
 *
 * <p>Uses {@code GL_TIMESTAMP} counters rather than a single {@code GL_TIME_ELAPSED} query
 * because OpenGL only allows one elapsed-time query of each target at a time, while these
 * sections nest (shadow and composite render inside the world pass). Counters just record a
 * point on the GPU timeline, so they can overlap freely.</p>
 *
 * <p>Diagnostic only; costs a few query objects and no synchronisation. The log prints the
 * measured stages as a tree and checks that the children of the world pass cannot add up to more
 * than the world pass itself, which catches double counting and hook misplacement.</p>
 */
public final class GpuProfiler {

    public static final int WORLD = 0;
    public static final int UPSCALE = 1;
    public static final int SHADOW = 2;
    public static final int COMPOSITE = 3;
    public static final int FINAL = 4;
    public static final int TERRAIN = 5;
    public static final int SKY = 6;
    public static final int HUD = 7;
    public static final int PRESENT = 8;
    public static final int FRAME = 9;
    /**
     * MSR2 temporal sub-passes, nested inside {@link #UPSCALE}. Appended after the
     * original ten so every existing index (and every existing JSON key) is unchanged;
     * the benchmark report only gains new optional keys.
     */
    public static final int MSR_DEJIT = 10;
    public static final int MSR_COMPUTE = 11;
    public static final int MSR_RCAS = 12;
    private static final int SECTIONS = 13;
    private static final int RING = 3;

    /**
     * Timers are a development aid: they cost GL queries every frame, so they are only created
     * when the benchmark harness is enabled with {@code -Dmodernopt.bench=true}.
     */
    /** Profile mode is requested independently of the GPU-timer opt-out. */
    private static final boolean PROFILE = Boolean.getBoolean("modernopt.bench")
            && Boolean.getBoolean("modernopt.bench.profile");
    private static final boolean ENABLED = PROFILE
            && !Boolean.getBoolean("modernopt.bench.nogpu");

    /** Whether the GPU stage timers are active; throughput runs disable them. */
    public static boolean isEnabled() {
        return ENABLED;
    }

    /** Whether CPU/GPU stage instrumentation was requested at all. */
    public static boolean isProfileMode() {
        return PROFILE;
    }

    private static final int[][] beginQueries = new int[SECTIONS][RING];
    private static final int[][] endQueries = new int[SECTIONS][RING];
    private static final int[] pending = new int[SECTIONS];
    private static final double[] accumMs = new double[SECTIONS];
    private static final int[] samples = new int[SECTIONS];
    /** State-wide totals for the benchmark JSON; only {@link #reset()} clears them. */
    private static final double[] totalMs = new double[SECTIONS];
    private static final int[] totalSamples = new int[SECTIONS];
    private static final int[] depth = new int[SECTIONS];
    private static boolean active;
    private static long lastLogNanos = System.nanoTime();

    /** Shadow counters at the previous log, so every line covers exactly one reporting window. */
    private static int lastShadowDrawn;
    private static int lastShadowHeld;
    private static int lastForcedCamera;
    private static int lastForcedTime;
    private static int lastForcedCaster;
    private static boolean nestedWarningLogged;

    /** Bench-only diagnostic: CPU time spent submitting the world section. */
    private static long cpuWorldStart;
    private static double cpuWorldAccumMs;
    private static int cpuWorldSamples;

    /** CPU wall time spent inside {@code Window#updateDisplay}, dominated by the buffer swap. */
    private static long presentStartNanos;
    private static double presentCpuAccumMs;
    private static int presentCpuSamples;
    /** CPU wall time spent reconstructing and presenting the world image. */
    private static long cpuUpscaleStart;
    private static double cpuUpscaleAccumMs;
    private static int cpuUpscaleSamples;
    private static double totalCpuUpscaleMs;
    private static int totalCpuUpscaleSamples;
    /** CPU wall time spent submitting and compositing the HUD. */
    private static long cpuHudStart;
    private static double cpuHudAccumMs;
    private static int cpuHudSamples;
    private static double totalCpuHudMs;
    private static int totalCpuHudSamples;
    private static double totalCpuWorldMs;
    private static int totalCpuWorldSamples;
    private static double totalPresentCpuMs;
    private static int totalPresentCpuSamples;
    /** CPU wall time for the MSR2 sub-passes (profile mode only, never in the base schema). */
    private static long cpuMsrDejitStart;
    private static double cpuMsrDejitAccumMs;
    private static int cpuMsrDejitSamples;
    private static double totalCpuMsrDejitMs;
    private static int totalCpuMsrDejitSamples;
    private static long cpuMsrComputeStart;
    private static double cpuMsrComputeAccumMs;
    private static int cpuMsrComputeSamples;
    private static double totalCpuMsrComputeMs;
    private static int totalCpuMsrComputeSamples;
    private static long cpuMsrRcasStart;
    private static double cpuMsrRcasAccumMs;
    private static int cpuMsrRcasSamples;
    private static double totalCpuMsrRcasMs;
    private static int totalCpuMsrRcasSamples;

    private GpuProfiler() {
    }

    private static void ensureQueries() {
        if (active) {
            return;
        }
        for (int section = 0; section < SECTIONS; section++) {
            for (int i = 0; i < RING; i++) {
                beginQueries[section][i] = GL33C.glGenQueries();
                endQueries[section][i] = GL33C.glGenQueries();
            }
        }
        active = true;
    }

    /** Records the start of a section on the GPU timeline. Nested calls only start one counter. */
    public static void begin(int section) {
        if (!ENABLED) {
            return;
        }
        if (depth[section]++ != 0) {
            return;
        }
        ensureQueries();
        GL33C.glQueryCounter(beginQueries[section][pending[section] % RING], GL33C.GL_TIMESTAMP);
    }

    /** Records the end of a section and folds a finished frame into the running average. */
    public static void end(int section) {
        if (!ENABLED || depth[section] == 0) {
            return;
        }
        if (--depth[section] != 0) {
            return;
        }
        if (!active) {
            return;
        }
        int slot = pending[section] % RING;
        GL33C.glQueryCounter(endQueries[section][slot], GL33C.GL_TIMESTAMP);

        if (pending[section] >= RING - 1) {
            // Two events of latency. Timestamp counters are normally resolved by then; if the
            // driver is behind, this read synchronises once instead of returning no data at all.
            // Profile mode is diagnostic, so a rare stall is preferable to an empty report.
            int poll = (pending[section] - (RING - 1) + RING) % RING;
            long start = GL33C.glGetQueryObjectui64(beginQueries[section][poll],
                    GL33C.GL_QUERY_RESULT);
            long stop = GL33C.glGetQueryObjectui64(endQueries[section][poll],
                    GL33C.GL_QUERY_RESULT);
            if (stop > start) {
                double elapsed = (stop - start) / 1_000_000.0;
                accumMs[section] += elapsed;
                samples[section]++;
                totalMs[section] += elapsed;
                totalSamples[section]++;
            }
        }
        pending[section]++;
    }

    /** Bench-only diagnostic: marks the start of the world section on the CPU timeline. */
    public static void beginCpuWorld() {
        if (PROFILE) {
            cpuWorldStart = System.nanoTime();
        }
    }

    /** Bench-only diagnostic: accumulates the CPU time spent submitting the world section. */
    public static void endCpuWorld() {
        if (PROFILE && cpuWorldStart != 0) {
            double elapsed = (System.nanoTime() - cpuWorldStart) / 1_000_000.0;
            cpuWorldAccumMs += elapsed;
            cpuWorldSamples++;
            totalCpuWorldMs += elapsed;
            totalCpuWorldSamples++;
            cpuWorldStart = 0L;
        }
    }

    /** Marks the start of reconstruction/presentation CPU work. */
    public static void beginCpuUpscale() {
        if (PROFILE) {
            cpuUpscaleStart = System.nanoTime();
        }
    }

    public static void endCpuUpscale() {
        if (!PROFILE || cpuUpscaleStart == 0L) {
            return;
        }
        double elapsed = (System.nanoTime() - cpuUpscaleStart) / 1_000_000.0;
        cpuUpscaleAccumMs += elapsed;
        cpuUpscaleSamples++;
        totalCpuUpscaleMs += elapsed;
        totalCpuUpscaleSamples++;
        cpuUpscaleStart = 0L;
    }

    /** Marks the start of HUD/menu submission CPU work. */
    public static void beginCpuHud() {
        if (PROFILE) {
            cpuHudStart = System.nanoTime();
        }
    }

    public static void endCpuHud() {
        if (!PROFILE || cpuHudStart == 0L) {
            return;
        }
        double elapsed = (System.nanoTime() - cpuHudStart) / 1_000_000.0;
        cpuHudAccumMs += elapsed;
        cpuHudSamples++;
        totalCpuHudMs += elapsed;
        totalCpuHudSamples++;
        cpuHudStart = 0L;
    }

    /** Wraps {@code Window#updateDisplay}: the swap blocks on vsync and is not a GPU query. */
    public static void beginPresent() {
        if (PROFILE) {
            presentStartNanos = System.nanoTime();
        }
    }

    public static void endPresent() {
        if (!PROFILE || presentStartNanos == 0L) {
            return;
        }
        double elapsed = (System.nanoTime() - presentStartNanos) / 1_000_000.0;
        presentCpuAccumMs += elapsed;
        presentCpuSamples++;
        totalPresentCpuMs += elapsed;
        totalPresentCpuSamples++;
        presentStartNanos = 0L;
    }

    /** Marks the start of the MSR2 de-jitter prepass CPU work (profile mode only). */
    public static void beginCpuMsrDejit() {
        if (PROFILE) {
            cpuMsrDejitStart = System.nanoTime();
        }
    }

    public static void endCpuMsrDejit() {
        if (!PROFILE || cpuMsrDejitStart == 0L) {
            return;
        }
        double elapsed = (System.nanoTime() - cpuMsrDejitStart) / 1_000_000.0;
        cpuMsrDejitAccumMs += elapsed;
        cpuMsrDejitSamples++;
        totalCpuMsrDejitMs += elapsed;
        totalCpuMsrDejitSamples++;
        cpuMsrDejitStart = 0L;
    }

    /** Marks the start of the MSR2 temporal compute dispatch CPU work (profile mode only). */
    public static void beginCpuMsrCompute() {
        if (PROFILE) {
            cpuMsrComputeStart = System.nanoTime();
        }
    }

    public static void endCpuMsrCompute() {
        if (!PROFILE || cpuMsrComputeStart == 0L) {
            return;
        }
        double elapsed = (System.nanoTime() - cpuMsrComputeStart) / 1_000_000.0;
        cpuMsrComputeAccumMs += elapsed;
        cpuMsrComputeSamples++;
        totalCpuMsrComputeMs += elapsed;
        totalCpuMsrComputeSamples++;
        cpuMsrComputeStart = 0L;
    }

    /** Marks the start of the MSR2 RCAS present CPU work (profile mode only). */
    public static void beginCpuMsrRcas() {
        if (PROFILE) {
            cpuMsrRcasStart = System.nanoTime();
        }
    }

    public static void endCpuMsrRcas() {
        if (!PROFILE || cpuMsrRcasStart == 0L) {
            return;
        }
        double elapsed = (System.nanoTime() - cpuMsrRcasStart) / 1_000_000.0;
        cpuMsrRcasAccumMs += elapsed;
        cpuMsrRcasSamples++;
        totalCpuMsrRcasMs += elapsed;
        totalCpuMsrRcasSamples++;
        cpuMsrRcasStart = 0L;
    }

    /** Logs averaged phase timings roughly every 2 seconds. */
    public static void maybeLog() {
        if (!ENABLED) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastLogNanos < 2_000_000_000L) {
            return;
        }
        lastLogNanos = now;
        if (!active) {
            return;
        }

        ShadowHoldStats stats = RenderPipeline.shadowHoldStats();
        int windowDrawn = stats.drawn() - lastShadowDrawn;
        int windowHeld = stats.held() - lastShadowHeld;
        int windowForcedCamera = stats.forcedCamera() - lastForcedCamera;
        int windowForcedTime = stats.forcedTime() - lastForcedTime;
        int windowForcedCaster = stats.forcedCaster() - lastForcedCaster;
        if (windowDrawn < 0 || windowHeld < 0) {
            // The counters were reset between logs (new world, interval change): this window is
            // just the part accumulated since the reset.
            windowDrawn = stats.drawn();
            windowHeld = stats.held();
            windowForcedCamera = stats.forcedCamera();
            windowForcedTime = stats.forcedTime();
            windowForcedCaster = stats.forcedCaster();
        }
        lastShadowDrawn = stats.drawn();
        lastShadowHeld = stats.held();
        lastForcedCamera = stats.forcedCamera();
        lastForcedTime = stats.forcedTime();
        lastForcedCaster = stats.forcedCaster();
        int windowTotal = windowDrawn + windowHeld;
        double shadowDrawnMs = value(SHADOW);
        // Same window as the rest of the tree: shadow samples are drawn frames, so dividing by
        // world samples gives exactly the per-frame amortized shadow cost.
        double shadowAmortizedMs = samples[WORLD] == 0 ? 0
                : accumMs[SHADOW] / samples[WORLD];

        StringBuilder tree = new StringBuilder(512);
        tree.append("[BENCH][GPU] renderGpu ").append(average(FRAME)).append(" ms (")
                .append(samples[FRAME]).append(")\n");
        tree.append("[BENCH][GPU]   world ").append(average(WORLD)).append(" ms (")
                .append(samples[WORLD]).append(")\n");
        tree.append("[BENCH][GPU]     terrain ").append(average(TERRAIN)).append(" ms (")
                .append(samples[TERRAIN]).append(")\n");
        tree.append("[BENCH][GPU]     sky ").append(average(SKY)).append(" ms (")
                .append(samples[SKY]).append(")\n");
        tree.append("[BENCH][GPU]     shadow ").append(format(shadowDrawnMs))
                .append(" ms drawn, ").append(format(shadowAmortizedMs)).append(" ms amortized @")
                .append(net.cr512.modernopt.compat.ShadowMapResolution.describe()).append('\n');
        tree.append("[BENCH][GPU]     composite ").append(average(COMPOSITE)).append(" ms (")
                .append(samples[COMPOSITE]).append(")\n");
        tree.append("[BENCH][GPU]     final ").append(average(FINAL)).append(" ms (")
                .append(samples[FINAL]).append(")\n");
        tree.append("[BENCH][GPU]   upscale ").append(average(UPSCALE)).append(" ms (")
                .append(samples[UPSCALE]).append(")\n");
        tree.append("[BENCH][GPU]     msrDejit ").append(average(MSR_DEJIT)).append(" ms (")
                .append(samples[MSR_DEJIT]).append(")\n");
        tree.append("[BENCH][GPU]     msrCompute ").append(average(MSR_COMPUTE)).append(" ms (")
                .append(samples[MSR_COMPUTE]).append(")\n");
        tree.append("[BENCH][GPU]     msrRcas ").append(average(MSR_RCAS)).append(" ms (")
                .append(samples[MSR_RCAS]).append(")\n");
        tree.append("[BENCH][GPU]   hud ").append(average(HUD)).append(" ms (")
                .append(samples[HUD]).append(")\n");
        tree.append("[BENCH][GPU]   presentGpu ").append(average(PRESENT)).append(" ms (")
                .append(samples[PRESENT]).append(")\n");
        tree.append("[BENCH][GPU] presentCpu ").append(averagePresentCpu()).append(" ms (")
                .append(presentCpuSamples).append(")\n");
        tree.append("[BENCH][GPU] shadow held ").append(windowHeld).append('/')
                .append(windowTotal).append(" (")
                .append(windowTotal == 0 ? 0 : Math.round(windowHeld * 100.0 / windowTotal))
                .append("%) interval=").append(stats.interval())
                .append(" forced camera=").append(windowForcedCamera)
                .append(" time=").append(windowForcedTime)
                .append(" caster=").append(windowForcedCaster);
        ModernOPT.LOG.info(tree.toString());

        double worldChildren = samples[WORLD] == 0 ? 0
                : (accumMs[TERRAIN] + accumMs[SKY] + accumMs[SHADOW]
                        + accumMs[COMPOSITE] + accumMs[FINAL]) / samples[WORLD];
        if (samples[WORLD] > 0
                && worldChildren > value(WORLD) + 0.05) {
            if (!nestedWarningLogged) {
                nestedWarningLogged = true;
                ModernOPT.LOG.warn("[BENCH][GPU] nested stages exceed world: {} ms in children "
                                + "vs {} ms in world; a hook is double-counting or placed outside "
                                + "the world pass", format(worldChildren), average(WORLD));
            }
        }

        ModernOPT.LOG.info("[BENCH][CPU] worldCpu {} ms ({}), upscaleCpu {} ms ({}), "
                        + "hudCpu {} ms ({}), presentCpu {} ms ({})",
                format(cpuWorldSamples == 0 ? 0 : cpuWorldAccumMs / cpuWorldSamples),
                cpuWorldSamples,
                format(cpuUpscaleSamples == 0 ? 0 : cpuUpscaleAccumMs / cpuUpscaleSamples),
                cpuUpscaleSamples,
                format(cpuHudSamples == 0 ? 0 : cpuHudAccumMs / cpuHudSamples),
                cpuHudSamples, averagePresentCpu(), presentCpuSamples);
        // MSR2 temporal sub-passes: separate line so existing parsers never break.
        ModernOPT.LOG.info("[BENCH][MSR] gpu dejit {} ms ({}), compute {} ms ({}), rcas {} ms ({}); "
                        + "cpu dejit {} ms ({}), compute {} ms ({}), rcas {} ms ({})",
                average(MSR_DEJIT), samples[MSR_DEJIT],
                average(MSR_COMPUTE), samples[MSR_COMPUTE],
                average(MSR_RCAS), samples[MSR_RCAS],
                format(cpuMsrDejitSamples == 0 ? 0 : cpuMsrDejitAccumMs / cpuMsrDejitSamples),
                cpuMsrDejitSamples,
                format(cpuMsrComputeSamples == 0 ? 0 : cpuMsrComputeAccumMs / cpuMsrComputeSamples),
                cpuMsrComputeSamples,
                format(cpuMsrRcasSamples == 0 ? 0 : cpuMsrRcasAccumMs / cpuMsrRcasSamples),
                cpuMsrRcasSamples);
        cpuWorldAccumMs = 0;
        cpuWorldSamples = 0;
        cpuUpscaleAccumMs = 0;
        cpuUpscaleSamples = 0;
        cpuHudAccumMs = 0;
        cpuHudSamples = 0;
        presentCpuAccumMs = 0;
        presentCpuSamples = 0;
        cpuMsrDejitAccumMs = 0;
        cpuMsrDejitSamples = 0;
        cpuMsrComputeAccumMs = 0;
        cpuMsrComputeSamples = 0;
        cpuMsrRcasAccumMs = 0;
        cpuMsrRcasSamples = 0;
        for (int section = 0; section < SECTIONS; section++) {
            accumMs[section] = 0;
            samples[section] = 0;
        }
    }

    private static String average(int section) {
        return format(value(section));
    }

    private static String averagePresentCpu() {
        return format(presentCpuSamples == 0 ? 0 : presentCpuAccumMs / presentCpuSamples);
    }

    private static double value(int section) {
        return samples[section] == 0 ? 0 : accumMs[section] / samples[section];
    }

    private static String format(double value) {
        return String.format("%.2f", value);
    }

    public static void reset() {
        for (int section = 0; section < SECTIONS; section++) {
            accumMs[section] = 0;
            samples[section] = 0;
        }
        presentCpuAccumMs = 0;
        presentCpuSamples = 0;
        cpuWorldAccumMs = 0;
        cpuWorldSamples = 0;
        cpuUpscaleAccumMs = 0;
        cpuUpscaleSamples = 0;
        cpuHudAccumMs = 0;
        cpuHudSamples = 0;
        cpuMsrDejitAccumMs = 0;
        cpuMsrDejitSamples = 0;
        cpuMsrComputeAccumMs = 0;
        cpuMsrComputeSamples = 0;
        cpuMsrRcasAccumMs = 0;
        cpuMsrRcasSamples = 0;
        resetTotals();
        lastLogNanos = System.nanoTime();
    }

    /**
     * Starts a fresh state-wide accounting window. Unresolved queries and any stale section depth
     * are discarded too, so warmup frames cannot leak into the measured sample.
     */
    public static void resetTotals() {
        for (int section = 0; section < SECTIONS; section++) {
            totalMs[section] = 0;
            totalSamples[section] = 0;
            pending[section] = 0;
            depth[section] = 0;
        }
        totalCpuWorldMs = 0.0;
        totalCpuWorldSamples = 0;
        totalCpuUpscaleMs = 0.0;
        totalCpuUpscaleSamples = 0;
        totalCpuHudMs = 0.0;
        totalCpuHudSamples = 0;
        totalPresentCpuMs = 0.0;
        totalPresentCpuSamples = 0;
        totalCpuMsrDejitMs = 0.0;
        totalCpuMsrDejitSamples = 0;
        totalCpuMsrComputeMs = 0.0;
        totalCpuMsrComputeSamples = 0;
        totalCpuMsrRcasMs = 0.0;
        totalCpuMsrRcasSamples = 0;
    }

    /** Deletes the GL query objects on shutdown. */
    public static void shutdown() {
        if (!active) {
            return;
        }
        for (int section = 0; section < SECTIONS; section++) {
            for (int i = 0; i < RING; i++) {
                GL33C.glDeleteQueries(beginQueries[section][i]);
                GL33C.glDeleteQueries(endQueries[section][i]);
                beginQueries[section][i] = 0;
                endQueries[section][i] = 0;
            }
            pending[section] = 0;
            depth[section] = 0;
        }
        active = false;
    }

    /** State-wide CPU stage averages for the benchmark JSON. */
    public static java.util.Map<String, Double> snapshotCpuStages() {
        java.util.Map<String, Double> result = new java.util.LinkedHashMap<>();
        result.put("worldCpu", averageTotal(totalCpuWorldMs, totalCpuWorldSamples));
        result.put("upscaleCpu", averageTotal(totalCpuUpscaleMs, totalCpuUpscaleSamples));
        result.put("hudCpu", averageTotal(totalCpuHudMs, totalCpuHudSamples));
        result.put("presentCpu", averageTotal(totalPresentCpuMs, totalPresentCpuSamples));
        // New optional keys only: existing parsers keep working, profile runs gain the split.
        result.put("msrDejitCpu", averageTotal(totalCpuMsrDejitMs, totalCpuMsrDejitSamples));
        result.put("msrComputeCpu", averageTotal(totalCpuMsrComputeMs, totalCpuMsrComputeSamples));
        result.put("msrRcasCpu", averageTotal(totalCpuMsrRcasMs, totalCpuMsrRcasSamples));
        return result;
    }

    private static double averageTotal(double total, int samples) {
        return samples == 0 ? 0.0 : total / samples;
    }

    /** State-wide GPU stage averages for the benchmark JSON. */
    public static java.util.Map<String, Double> snapshotStages() {
        java.util.Map<String, Double> result = new java.util.LinkedHashMap<>();
        String[] names = {"renderGpu", "world", "upscale", "shadowDrawn", "composite",
                "final", "terrain", "sky", "hud", "presentGpu",
                "msrDejitGpu", "msrComputeGpu", "msrRcasGpu"};
        int[] order = {FRAME, WORLD, UPSCALE, SHADOW, COMPOSITE, FINAL, TERRAIN, SKY, HUD, PRESENT,
                MSR_DEJIT, MSR_COMPUTE, MSR_RCAS};
        for (int i = 0; i < order.length; i++) {
            int section = order[i];
            result.put(names[i], totalSamples[section] == 0
                    ? 0.0 : totalMs[section] / totalSamples[section]);
        }
        return result;
    }

    /**
     * Nested stage cost per world frame. Several of these sections are recorded more than once
     * per frame (terrain layers, composite passes), so their event average cannot be compared
     * with the world total directly.
     */
    public static java.util.Map<String, Double> snapshotPerFrameStages() {
        java.util.Map<String, Double> result = new java.util.LinkedHashMap<>();
        int frames = totalSamples[WORLD];
        String[] names = {"terrain", "sky", "shadow", "composite", "final"};
        int[] order = {TERRAIN, SKY, SHADOW, COMPOSITE, FINAL};
        for (int i = 0; i < order.length; i++) {
            result.put(names[i], frames == 0 ? 0.0 : totalMs[order[i]] / frames);
        }
        return result;
    }
}
