// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import net.cr512.modernopt.ModernOPT;
import net.cr512.modernopt.config.ModernOptSettings;

/**
 * Frame budget for the client light engine.
 *
 * <p>Vanilla drains the block-light and sky-light queues on every frame. Heavy
 * block changes can therefore spread a large amount of light propagation over
 * consecutive frames. This scheduler runs the queues on one frame out of every
 * N, which keeps the same work but batches it instead of touching the light
 * engine every frame. The 16x16 lightmap texture is separate and is still
 * rebuilt at the vanilla rate.</p>
 */
public final class LightUpdateScheduler {

    private static int frame;
    private static boolean runThisFrame = true;
    private static boolean loggedInterval;

    private LightUpdateScheduler() {
    }

    /** Called once at the start of the world render, before the vanilla light calls. */
    public static void beginFrame() {
        int interval = Math.max(1, Math.min(8, ModernOptSettings.lightUpdateInterval()));
        if (!ModernOptSettings.enabled() || interval <= 1) {
            frame = 0;
            runThisFrame = true;
            return;
        }
        if (!loggedInterval) {
            loggedInterval = true;
            ModernOPT.LOG.info("[ModernOPT] light updates every {} frames", interval);
        }
        if (frame >= interval) {
            frame = 0;
        }
        runThisFrame = frame == 0;
        frame++;
        if (frame >= interval) {
            frame = 0;
        }
    }

    /** True when this frame should poll and run the light engine. */
    public static boolean shouldRun() {
        return runThisFrame;
    }

    /** Starts the next world with an immediate light pass. */
    public static void reset() {
        frame = 0;
        runThisFrame = true;
    }
}
