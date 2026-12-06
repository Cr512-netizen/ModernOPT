// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * HiZ terrain section culling hook for the vanilla chunk path (v1, no-cull safe mode).
 *
 * <p>Startup-crash fix: the previous {@code WrapWithCondition(VertexBuffer.draw)} hook
 * cannot inject into {@code renderSectionLayer} once Sodium's
 * {@code sodium.mixin.core.render.world.LevelRendererMixin} merges it (same priority
 * 1000, target no longer exists). This mixin therefore uses only a cancellable HEAD
 * {@code @Inject} with no {@code INVOKE} target, the same pattern as
 * {@link LevelRendererTimingMixin}, so the Sodium merge can never break injection.</p>
 *
 * <p>v1 behavior is intentionally no-cull: the HEAD hook only records layer matrices
 * for the HiZ pyramid build and never cancels whole layers (cancelling a whole
 * opaque/cutout layer from a per-section test would cause holes). Per-section skipping
 * stays disabled until a Sodium-safe section hook exists. First frame after invalidate
 * has {@code hizValid=0} and culls nothing. Shadow pass, translucent/water, entities,
 * hand and HUD are never culled.</p>
 */
@Mixin(value = LevelRenderer.class, priority = 900)
public abstract class LevelRendererHiZMixin {

    @Inject(method = "renderSectionLayer", at = @At("HEAD"), cancellable = true)
    private void hiz$beginLayer(RenderType renderType, double x, double y, double z,
            Matrix4f modelView, Matrix4f projection, CallbackInfo callbackInfo) {
        try {
            // Never touch the shadow pass; the MSR2/shadow logic owns that path.
            if (net.cr512.modernopt.render.RenderPipeline.shadowPassActive()) {
                return;
            }
            net.cr512.modernopt.render.RenderPipeline.hizBeginLayer(
                    renderType, x, y, z, modelView, projection);
            // Whole-layer cancel is disabled in v1: no per-section verdict exists at HEAD,
            // and cancelling a full opaque/cutout layer would blank terrain. Kept as an
            // explicit no-op so a future layer-level test has a single place to hook.
            if (net.cr512.modernopt.render.RenderPipeline.hizShouldSkipLayer(renderType)) {
                callbackInfo.cancel();
            }
        } catch (Throwable ignored) {
            // Never crash startup/frame on HiZ: default to no-cull.
        }
    }
}
