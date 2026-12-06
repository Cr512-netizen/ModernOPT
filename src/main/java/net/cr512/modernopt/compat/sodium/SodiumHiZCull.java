// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.compat.sodium;

import net.cr512.modernopt.config.ModernOptSettings;
import net.cr512.modernopt.render.RenderPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

/**
 * Sodium-side HiZ section-culling gate (terrain sections only).
 *
 * <p>Decides per section origin whether Sodium may drop the section's terrain geometry from its
 * render lists. Never touches entities, block entities, particles, the hand or the HUD: the
 * caller only strips the geometry bit and keeps every other list flag intact. The depth test
 * itself stays read-only inside {@link RenderPipeline#hizShouldSkipSection(int, int, int, String)};
 * this class only adds the Sodium-side preconditions. Never throws: any doubt defaults to no-cull.</p>
 *
 * <p>Sodium-free by design: only vanilla and ModernOPT types appear here, so this class loads
 * fine whether or not Sodium is installed. All Sodium API access lives in the mixin.</p>
 */
public final class SodiumHiZCull {

    private SodiumHiZCull() {
    }

    /** Squared camera travel per frame above which culling disables (teleport / dimension hop). */
    private static final double MAX_STABLE_TRAVEL_SQ = 64.0; // 8 blocks

    private static double lastCamX;
    private static double lastCamY;
    private static double lastCamZ;
    private static boolean haveLastCam;

    /**
     * Per-section skip verdict for Sodium's section-list build.
     *
     * @param originX block X of the section min corner (section coord {@code << 4})
     * @param originY block Y of the section min corner
     * @param originZ block Z of the section min corner
     * @param hasTranslucentGeometry true when the section carries translucent content
     *        (water, glass, ...); such sections are never culled
     * @return true only when every gate passes and the core depth test proves occlusion
     */
    public static boolean shouldSkipSection(int originX, int originY, int originZ,
            boolean hasTranslucentGeometry) {
        try {
            // Opaque/cutout content only: never translucent, water or sky-like sections.
            if (hasTranslucentGeometry) {
                return false;
            }
            // Default OFF: unchanged behavior unless the user enables HiZ terrain culling.
            if (!ModernOptSettings.hizTerrain()) {
                return false;
            }
            // Never the shadow pass; its sun matrices must see every caster.
            if (RenderPipeline.shadowPassActive()) {
                return false;
            }
            // Config ON plus GL 4.3 downsample path available.
            if (!RenderPipeline.hizEnabled()) {
                return false;
            }
            // First observed frame and teleports cull nothing (stale previous-frame depth).
            if (!cameraStable()) {
                return false;
            }
            // Counter path: the core per-section verdict increments hizTested/hizCulled for
            // [BENCH][HIZ] observability. Must be hizShouldSkipSection (name-gated, no
            // hizLayerActive requirement) — NOT hizShouldDraw, which needs the vanilla
            // hizBeginLayer path and would early-out (tested=0) under Sodium.
            // Opaque content only here (translucent pre-filtered by the caller); "solid"
            // satisfies the core name guard for the solid/cutout family.
            return RenderPipeline.hizShouldSkipSection(originX, originY, originZ, "solid");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Tracks the main camera across list builds. Large single-frame jumps mean the previous
     * frame's depth no longer matches this frame's view, so culling disables until the camera
     * is stable again. Always resynchronises, even on the disabling frame.
     */
    private static boolean cameraStable() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.gameRenderer == null
                    || minecraft.gameRenderer.getMainCamera() == null) {
                return false;
            }
            Vec3 pos = minecraft.gameRenderer.getMainCamera().getPosition();
            double x = pos.x;
            double y = pos.y;
            double z = pos.z;
            if (!haveLastCam) {
                lastCamX = x;
                lastCamY = y;
                lastCamZ = z;
                haveLastCam = true;
                return false;
            }
            double dx = x - lastCamX;
            double dy = y - lastCamY;
            double dz = z - lastCamZ;
            lastCamX = x;
            lastCamY = y;
            lastCamZ = z;
            return dx * dx + dy * dy + dz * dz <= MAX_STABLE_TRAVEL_SQ;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
