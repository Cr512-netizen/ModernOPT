// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin;

import net.cr512.modernopt.render.LightUpdateScheduler;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Batches vanilla's per-frame client light updates into a configurable frame interval. */
@Mixin(LevelRenderer.class)
public abstract class LightUpdateMixin {

    private static final String RENDER_LEVEL =
            "renderLevel(Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/Camera;"
                    + "Lnet/minecraft/client/renderer/GameRenderer;"
                    + "Lnet/minecraft/client/renderer/LightTexture;"
                    + "Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V";

    @Inject(method = RENDER_LEVEL, at = @At("HEAD"))
    private void modernopt$beginLightFrame(DeltaTracker deltaTracker, boolean renderBlockOutline,
            Camera camera, GameRenderer gameRenderer, LightTexture lightTexture,
            Matrix4f projection, Matrix4f frustum, CallbackInfo callbackInfo) {
        LightUpdateScheduler.beginFrame();
    }

    @Redirect(
            method = RENDER_LEVEL,
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;pollLightUpdates()V"
            )
    )
    private void modernopt$throttlePollLightUpdates(ClientLevel level) {
        if (LightUpdateScheduler.shouldRun()) {
            level.pollLightUpdates();
        }
    }

    @Redirect(
            method = RENDER_LEVEL,
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;"
                            + "runLightUpdates()I"
            )
    )
    private int modernopt$throttleRunLightUpdates(LevelLightEngine engine) {
        return LightUpdateScheduler.shouldRun() ? engine.runLightUpdates() : 0;
    }
}
