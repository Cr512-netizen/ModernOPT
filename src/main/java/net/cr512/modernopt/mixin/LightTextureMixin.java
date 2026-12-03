// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin;

import net.cr512.modernopt.render.LightmapUpdateScheduler;
import net.minecraft.client.renderer.LightTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds a frame budget to the 16x16 lightmap rebuild without dropping pending updates. */
@Mixin(LightTexture.class)
public abstract class LightTextureMixin {

    @Shadow
    private boolean updateLightTexture;

    @Inject(method = "updateLightTexture(F)V", at = @At("HEAD"), cancellable = true)
    private void modernopt$limitLightmapUpdate(float partialTick, CallbackInfo callbackInfo) {
        if (!LightmapUpdateScheduler.shouldUpdate(this.updateLightTexture)) {
            callbackInfo.cancel();
        }
    }
}
