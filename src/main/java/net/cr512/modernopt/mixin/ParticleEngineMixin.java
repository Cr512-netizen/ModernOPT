// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.cr512.modernopt.config.ModernOptSettings;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Culls distant particles before their vertex data is built.
 *
 * <p>Vanilla renders every particle that survives the frustum test; there is no
 * client-side distance cap. Busy scenes can therefore spend a lot of time in the
 * particle pass for particles that are too far away to be useful. The check uses
 * the particle's raw position through {@link ParticleAccessor}, so it does not
 * allocate a Vec3 per particle.</p>
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineMixin {

    /** `!noanim` AA tests need a truly static scene: do not tick/advance particles. */
    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void modernopt$freezeParticles(CallbackInfo callbackInfo) {
        if (Boolean.getBoolean("modernopt.bench.noAnimation")) {
            callbackInfo.cancel();
        }
    }

    @WrapOperation(
            method = "render*",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/particle/Particle;"
                            + "render(Lcom/mojang/blaze3d/vertex/VertexConsumer;"
                            + "Lnet/minecraft/client/Camera;F)V"
            )
    )
    private void modernopt$limitParticleDistance(Particle particle, VertexConsumer buffer,
            Camera camera, float partialTick, Operation<Void> original) {
        if (ModernOptSettings.enabled()) {
            int limit = ModernOptSettings.particleRenderDistance();
            if (limit > 0) {
                ParticleAccessor position = (ParticleAccessor) particle;
                Vec3 cameraPosition = camera.getPosition();
                double dx = position.modernopt$getX() - cameraPosition.x;
                double dy = position.modernopt$getY() - cameraPosition.y;
                double dz = position.modernopt$getZ() - cameraPosition.z;
                if (dx * dx + dy * dy + dz * dz > (double) limit * limit) {
                    return;
                }
            }
        }
        original.call(particle, buffer, camera, partialTick);
    }
}
