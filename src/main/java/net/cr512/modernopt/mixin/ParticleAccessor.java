// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.mixin;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Allocation-free access to a particle's position for distance culling. */
@Mixin(Particle.class)
public interface ParticleAccessor {

    @Accessor("x")
    double modernopt$getX();

    @Accessor("y")
    double modernopt$getY();

    @Accessor("z")
    double modernopt$getZ();
}
