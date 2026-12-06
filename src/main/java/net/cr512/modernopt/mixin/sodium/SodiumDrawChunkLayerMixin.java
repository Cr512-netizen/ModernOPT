// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin.sodium;

import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.cr512.modernopt.render.RenderPipeline;
import net.minecraft.client.renderer.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sodium-side HiZ whole-layer gate, mirroring {@code LevelRendererHiZMixin} for vanilla.
 *
 * <p>Sodium 0.8.13 merges {@code LevelRenderer.renderSectionLayer} into its own path and
 * forwards every chunk layer through {@code SodiumWorldRenderer.drawChunkLayer}, so the
 * vanilla {@code HEAD} hook can never skip there. This hook re-applies the core whole-layer
 * verdict ({@link RenderPipeline#hizShouldSkipLayer(RenderType)}) on the Sodium side with
 * the same cancellable-{@code HEAD}, priority-900 shape: no {@code INVOKE} target, no way to
 * break the merge.</p>
 *
 * <p>v1 behavior is intentionally no-cull: the core layer verdict is always false (cancelling
 * a whole opaque/cutout layer would blank terrain), so this hook only records the wiring for
 * a future layer-level test. Per-section culling lives in
 * {@code SodiumSectionCollectorMixin}. The shadow pass is never cancelled. Never throws.</p>
 *
 * <p>{@code @Pseudo} with string targets: silently skipped when Sodium is absent instead of
 * crashing startup.</p>
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer",
        priority = 900, remap = false)
public abstract class SodiumDrawChunkLayerMixin {

    @Inject(method = "drawChunkLayer(Lnet/minecraft/client/renderer/RenderType;"
            + "Lnet/caffeinemc/mods/sodium/client/render/chunk/ChunkRenderMatrices;DDD)V",
            at = @At("HEAD"), cancellable = true)
    private void hiz$layerGate(RenderType renderType, ChunkRenderMatrices matrices,
            double x, double y, double z, CallbackInfo callbackInfo) {
        try {
            // Never touch the shadow pass; the MSR2/shadow logic owns that path.
            if (RenderPipeline.shadowPassActive()) {
                return;
            }
            // Whole-layer skip verdict lives in the core so vanilla and Sodium agree.
            // Always false in v1: kept as the single place for any future layer-level test.
            if (RenderPipeline.hizShouldSkipLayer(renderType)) {
                callbackInfo.cancel();
            }
        } catch (Throwable ignored) {
            // Never crash startup/frame on HiZ: default to no-cull.
        }
    }
}
