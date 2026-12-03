// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.client;

import net.cr512.modernopt.config.ModernOptSettings;
import net.cr512.modernopt.render.RenderPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;

/** One-line status readout drawn on top of the vanilla HUD. */
public final class PerformanceOverlay {

    private PerformanceOverlay() {
    }

    public static void render(GuiGraphics graphics) {
        ModernOptSettings.refresh();
        if (!ModernOptSettings.enabled() || !ModernOptSettings.overlay()) {
            return;
        }

        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.options.hideGui || minecraft.font == null) {
            return;
        }
        // The F3 debug screen owns the top-left corner and is not shadowed. Do not cover its
        // first line with the status line; F3 already reports the frame rate.
        if (minecraft.getDebugOverlay().showDebugScreen()) {
            return;
        }

        int internalWidth = RenderPipeline.internalWidth();
        int internalHeight = RenderPipeline.internalHeight();
        boolean wholeWindow = RenderPipeline.wholeWindowActive();
        // GUI coordinates are still the internal frame; only the displayed numbers should name
        // the real window when whole-window is active.
        int layoutWidth = minecraft.getWindow().getWidth();
        int layoutHeight = minecraft.getWindow().getHeight();
        int windowWidth = wholeWindow
                ? Math.max(RenderPipeline.realWindowWidth(), 1)
                : layoutWidth;
        int windowHeight = wholeWindow
                ? Math.max(RenderPipeline.realWindowHeight(), 1)
                : layoutHeight;
        int samples = RenderPipeline.activeSamples();

        StringBuilder builder = new StringBuilder(96);
        builder.append("ModernOPT ")
                .append(minecraft.getFps()).append(" fps | ")
                .append(RenderPipeline.activeUpscalerLabel()).append(" | ");
        if (internalWidth > 0) {
            builder.append(internalWidth).append('x').append(internalHeight);
        } else {
            builder.append("native");
        }
        builder.append(" -> ").append(windowWidth).append('x').append(windowHeight);
        if (wholeWindow) {
            builder.append(" WW");
        }
        builder.append(" | MSAA ").append(samples > 1 ? samples + "x" : "off");
        if (ModernOptSettings.ssaa()) {
            builder.append(" | SSAA");
        }
        if (ModernOptSettings.smaa()) {
            builder.append(" | SMAA");
        } else if (ModernOptSettings.fxaa()) {
            builder.append(" | FXAA");
        }
        net.cr512.modernopt.render.ShadowHoldStats shadows =
                RenderPipeline.shadowHoldStats();
        builder.append(" | shadows held ")
                .append(shadows.held())
                .append('/')
                .append(shadows.total())
                .append(" (")
                .append(Math.round(shadows.heldShare() * 100.0))
                .append("%) i=")
                .append(shadows.interval());
        if (ModernOptSettings.frameGenEnabled()) {
            double multiplier =
                    net.cr512.modernopt.framegen.FrameGenPipeline.effectiveMultiplierAverage();
            builder.append(" | FG ");
            if (multiplier < 1.01D) {
                builder.append("idle (no refresh headroom)");
            } else {
                builder.append(String.format(java.util.Locale.ROOT, "%.1f", multiplier)).append('x');
            }
            if (ModernOptSettings.frameGenDebugOverlay()) {
                builder.append(" (")
                        .append(net.cr512.modernopt.framegen.FrameGenPipeline.generatedFramesLastPresent())
                        .append(" gen, real ")
                        .append(Math.round(net.cr512.modernopt.framegen.FrameGenPipeline.realFps()))
                        .append(", ")
                        .append(String.format(java.util.Locale.ROOT, "%.1f", 
                                net.cr512.modernopt.framegen.FrameGenPipeline.generatedCostMs()))
                        .append(" ms present)");
            }
        }

        // The caller runs after the HUD has been submitted, so a flush here is cheap and makes
        // the line independent of whatever the HUD left in the shared buffer source.
        String text = builder.toString();
        int maxWidth = Math.max(16, layoutWidth - 8);
        if (minecraft.font.width(text) > maxWidth) {
            text = minecraft.font.plainSubstrByWidth(text, maxWidth - minecraft.font.width("...")) + "...";
        }
        int right = Math.min(6 + minecraft.font.width(text), layoutWidth - 2);
        graphics.flush();
        graphics.fill(2, 2, right, 16, 0x8F000000);
        graphics.drawString(minecraft.font, text, 4, 4, 0xFFFFFFFF, true);
        graphics.flush();
    }
}
