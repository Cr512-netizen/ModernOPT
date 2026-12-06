// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin.sodium;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.cr512.modernopt.ModernOPT;
import net.cr512.modernopt.compat.sodium.SodiumHiZCull;
import net.cr512.modernopt.config.ModernOptSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sodium-side HiZ per-section cull for the terrain list build.
 *
 * <p>Every section entering Sodium's render lists funnels through the private
 * {@code SectionCollector.visit(RenderSection, int)} choke point (both public
 * {@code visit} overloads and the tree/occlusion graph walk delegate to it), so one
 * cancellable {@code HEAD} hook covers the whole build with no {@code INVOKE} target that a
 * Sodium update could merge away. Priority 900 runs below Sodium's own mixins.</p>
 *
 * <p>A proven-occluded section is re-added with only its terrain-geometry bit stripped
 * ({@code flags & ~1}); entity, sprite and size bookkeeping keep their exact Sodium behavior,
 * so entities, block entities, particles, the hand and the HUD are never affected. Sections
 * carrying translucent geometry (water, glass) are never stripped. Cancelling the original
 * call after the single stripped re-add keeps pending-update queueing exactly-once. First
 * frame after invalidate, teleports, the shadow pass and a missing/disabled HiZ path all
 * default to no-cull via {@link SodiumHiZCull}.</p>
 *
 * <p>{@code @Pseudo} with string targets: silently skipped when Sodium is absent instead of
 * crashing startup. Everything is wrapped in try/catch with a no-cull default.</p>
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.lists.SectionCollector",
        priority = 900, remap = false)
public abstract class SodiumSectionCollectorMixin {

    @Shadow
    public abstract void visitWithFlags(RenderSection section, int flags);

    /** One-shot wiring probe: proves the hook fires without spamming hiz-ON bench runs. */
    @Unique
    private static boolean hiz$visitLogged;
    @Unique
    private static int hiz$visitCount;

    @Inject(method = "visit(Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;I)V",
            at = @At("HEAD"), cancellable = true)
    private void hiz$filterOccludedSection(RenderSection section, int flags, CallbackInfo callbackInfo) {
        hiz$visitCount++;
        // Probe ONLY when HiZ culling is OFF so bench (hiz ON) numbers stay log-free.
        // A single line in a non-hiz run proves this injector is live on 0.8.13.
        try {
            if (!ModernOptSettings.hizTerrain() && !hiz$visitLogged) {
                hiz$visitLogged = true;
                ModernOPT.LOG.info("[BENCH][HIZ] SodiumSectionCollector.visit hook live "
                        + "(private visit(RenderSection,I)V, seen={} calls)", hiz$visitCount);
            }
        } catch (Throwable ignored) {
            // Probe must never affect culling.
        }
        try {
            if (section == null || (flags & 1) == 0) {
                return;
            }
            // Never touch sections that carry translucent geometry (water, glass, ...).
            // Unknown content defaults to no-cull.
            try {
                if (section.getTranslucentData() != null) {
                    return;
                }
            } catch (Throwable ignored) {
                return;
            }
            if (!SodiumHiZCull.shouldSkipSection(
                    section.getOriginX(), section.getOriginY(), section.getOriginZ(), false)) {
                return;
            }
            visitWithFlags(section, flags & ~1);
            callbackInfo.cancel();
        } catch (Throwable ignored) {
            // Never crash startup/frame on HiZ: default to no-cull.
        }
    }
}
