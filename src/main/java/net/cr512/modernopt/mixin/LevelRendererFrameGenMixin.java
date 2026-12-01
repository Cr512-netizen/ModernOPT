// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin;

import net.cr512.modernopt.framegen.FrameGenPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Cancels the world render on a frame-generation frame and paints the
 * extrapolated world instead. The hand and HUD are separate native layers and
 * are drawn by the normal GameRenderer pass after this returns.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererFrameGenMixin {

    @Inject(
            method = "renderLevel(Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/Camera;"
                    + "Lnet/minecraft/client/renderer/GameRenderer;"
                    + "Lnet/minecraft/client/renderer/LightTexture;"
                    + "Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void modernopt$generatedWorld(CallbackInfo callbackInfo) {
        if (FrameGenPipeline.drawGeneratedWorld(Minecraft.getInstance())) {
            callbackInfo.cancel();
        } else if (FrameGenPipeline.isGeneratedFrame()) {
            // The generated pass failed after RenderPipeline had already decided
            // to skip the normal world. Let the normal hand draw into the world
            // target instead of double-drawing it into the viewmodel layer.
            net.cr512.modernopt.render.RenderPipeline.cancelDeferredHand();
        }
    }
}
