// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import net.cr512.modernopt.ModernOPT;
import net.cr512.modernopt.config.ModernOptSettings;

/**
 * Frame budget for the 16x16 lightmap texture.
 *
 * <p>Vanilla rebuilds the lightmap only when {@code LightTexture#tick} marks it
 * dirty, so it normally changes at the 20 Hz client tick rate. This scheduler
 * adds an upper bound: the generated 256-pixel texture and its upload are only
 * refreshed on one frame out of every N. Skipped dirty updates stay pending, so
 * the next due frame picks them up instead of losing them.</p>
 */
public final class LightmapUpdateScheduler {

    private static int frame;
    private static boolean dueThisFrame = true;
    private static boolean loggedInterval;

    private LightmapUpdateScheduler() {
    }

    /** Called once per rendered frame from {@code RenderPipeline.beginWorldFrame}. */
    public static void beginFrame() {
        int interval = Math.max(1, Math.min(16, ModernOptSettings.lightmapUpdateInterval()));
        if (!ModernOptSettings.enabled() || interval <= 1) {
            frame = 0;
            dueThisFrame = true;
            return;
        }
        if (!loggedInterval) {
            loggedInterval = true;
            ModernOPT.LOG.info("[ModernOPT] lightmap updates every {} frames", interval);
        }
        if (frame >= interval) {
            frame = 0;
        }
        frame++;
        if (frame >= interval) {
            frame = 0;
            dueThisFrame = true;
        } else {
            dueThisFrame = false;
        }
    }

    /**
     * @param dirty vanilla's pending-update flag; a clean lightmap needs no work
     *              and is left to the vanilla early-out.
     */
    public static boolean shouldUpdate(boolean dirty) {
        return dueThisFrame || !dirty;
    }

    public static void reset() {
        frame = 0;
        dueThisFrame = true;
    }
}
