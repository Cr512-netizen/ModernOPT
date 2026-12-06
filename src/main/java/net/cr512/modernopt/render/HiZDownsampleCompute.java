// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.render;

import net.cr512.modernopt.ModernOPT;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceProvider;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL43C;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Raw GL 4.3 compute program for the HiZ max-depth downsample.
 * Mirrors {@link Msr2TemporalCompute}: Minecraft's {@code ShaderInstance} cannot run
 * {@code glDispatchCompute}, so the {@code hiz_downsample.comp} source is compiled
 * directly. Failure is not fatal: HiZ stays disabled and nothing is culled.
 */
public final class HiZDownsampleCompute {

    private final int program;
    private final Map<String, Integer> uniformLocations = new HashMap<>();

    private HiZDownsampleCompute(int program) {
        this.program = program;
    }

    public static HiZDownsampleCompute load(ResourceProvider resources) throws IOException {
        ResourceLocation location = ResourceLocation.fromNamespaceAndPath(
                ModernOPT.MOD_ID, "shaders/core/hiz_downsample.comp");
        Resource resource = resources.getResource(location).orElseThrow(
                () -> new IOException("missing HiZ downsample compute shader " + location));
        String source;
        try (InputStream input = resource.open()) {
            source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        return compile(source);
    }

    private static HiZDownsampleCompute compile(String source) throws IOException {
        int shader = GL20C.glCreateShader(GL43C.GL_COMPUTE_SHADER);
        GL20C.glShaderSource(shader, source);
        GL20C.glCompileShader(shader);
        if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == GL11C.GL_FALSE) {
            String log = GL20C.glGetShaderInfoLog(shader);
            GL20C.glDeleteShader(shader);
            throw new IOException("HiZ downsample compute shader failed to compile:\n" + log);
        }
        int program = GL20C.glCreateProgram();
        GL20C.glAttachShader(program, shader);
        GL20C.glLinkProgram(program);
        GL20C.glDeleteShader(shader);
        if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == GL11C.GL_FALSE) {
            String log = GL20C.glGetProgramInfoLog(program);
            GL20C.glDeleteProgram(program);
            throw new IOException("HiZ downsample compute program failed to link:\n" + log);
        }
        return new HiZDownsampleCompute(program);
    }

    public void bind() {
        GL20C.glUseProgram(program);
    }

    public void unbind() {
        GL20C.glUseProgram(0);
    }

    public void delete() {
        GL20C.glDeleteProgram(program);
    }

    private int location(String name) {
        return uniformLocations.computeIfAbsent(name, n -> GL20C.glGetUniformLocation(program, n));
    }

    public void setIVec2(String name, int x, int y) {
        int location = location(name);
        if (location >= 0) {
            GL20C.glUniform2i(location, x, y);
        }
    }
}
