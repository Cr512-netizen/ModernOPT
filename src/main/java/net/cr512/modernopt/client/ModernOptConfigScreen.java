// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import net.cr512.modernopt.compat.ShadowMapResolution;
import net.cr512.modernopt.config.MsaaLevel;
import net.cr512.modernopt.config.ModernOptConfig;
import net.cr512.modernopt.config.ModernOptSettings;
import net.cr512.modernopt.config.UpscalerType;
import net.cr512.modernopt.render.RenderPipeline;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * ModernOPT options screen, reachable from the keybind and from the Sodium options page.
 *
 * <p>The screen is split into four tabs: upscaling, anti-aliasing, frame generation and
 * shadows. Each tab uses
 * the same two-column layout and scrolls when it does not fit, so the controls stay reachable on
 * small GUI scales. Values are read from the live config after a refresh, so changes made from
 * the Sodium page are reflected here and vice versa.</p>
 */
public class ModernOptConfigScreen extends Screen {

    private static final int COLUMN_WIDTH = 172;
    private static final int COLUMN_GAP = 8;
    private static final int ROW_HEIGHT = 24;
    private static final int TAB_GAP = 4;

    private enum Tab {
        UPSCALING("modernopt.tab.upscaling"),
        ANTIALIASING("modernopt.tab.antialiasing"),
        FRAMEGEN("modernopt.tab.framegen"),
        SHADOWS("modernopt.tab.shadows");

        private final String key;

        Tab(String key) {
            this.key = key;
        }

        private Component label() {
            return Component.translatable(this.key);
        }
    }

    private final Screen parent;
    private final List<AbstractWidget> leftColumn = new ArrayList<>();
    private final List<AbstractWidget> rightColumn = new ArrayList<>();
    /** Widgets disabled by their setting, remembered separately from scroll visibility. */
    private final Set<AbstractWidget> disabledWidgets =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private Tab tab = Tab.UPSCALING;
    private int scroll;
    private int contentHeight;
    private int viewportTop;
    private int viewportBottom;
    private Button disableButton;

    public ModernOptConfigScreen(Screen parent) {
        super(Component.translatable("modernopt.config.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        this.clearWidgets();
        this.leftColumn.clear();
        this.rightColumn.clear();
        this.disabledWidgets.clear();
        ModernOptSettings.refresh();

        int totalWidth = COLUMN_WIDTH * 2 + COLUMN_GAP;
        int leftX = this.width / 2 - totalWidth / 2;

        this.viewportTop = 84;
        this.viewportBottom = this.height - 34;

        // Master switch, always visible: one click fully disables the mod.
        this.disableButton = this.addRenderableWidget(Button.builder(disableLabel(),
                        button -> {
                            boolean enabled = !ModernOptSettings.enabled();
                            ModernOptConfig.ENABLED.set(enabled);
                            ModernOptSettings.refresh();
                            ShadowMapResolution.requestReload();
                            // Rebuild so every control reflects the new state immediately.
                            this.rebuildWidgets();
                        })
                .bounds(leftX, 30, totalWidth, 20)
                .build());

        addTabButtons(leftX, 54, totalWidth);

        switch (this.tab) {
            case UPSCALING -> buildUpscalingTab();
            case ANTIALIASING -> buildAntialiasingTab();
            case FRAMEGEN -> buildFrameGenTab();
            case SHADOWS -> buildShadowsTab();
        }

        this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> this.onClose())
                .bounds(leftX, this.height - 28, totalWidth, 20)
                .build());

        this.scroll = 0;
        layoutColumns();
    }

    private void addTabButtons(int leftX, int y, int totalWidth) {
        Tab[] tabs = Tab.values();
        int tabWidth = (totalWidth - TAB_GAP * (tabs.length - 1)) / tabs.length;
        for (int i = 0; i < tabs.length; i++) {
            Tab candidate = tabs[i];
            Button button = Button.builder(candidate.label(), pressed -> {
                        if (this.tab != candidate) {
                            this.tab = candidate;
                            this.rebuildWidgets();
                        }
                    })
                    .bounds(leftX + i * (tabWidth + TAB_GAP), y, tabWidth, 20)
                    .build();
            // The selected tab is disabled: it still shows its label, but cannot be clicked again.
            button.active = this.tab != candidate;
            this.addRenderableWidget(button);
        }
    }

    private void buildUpscalingTab() {
        // --- left column: resolution and reconstruction ---
        // Paired-pack shortcut: one click opts MSR2 into supplying its own
        // jitter (the paired pack ships no TAA). Visible only while the active
        // Iris pack declares `modernopt.paired=true` in its shaders.properties.
        if (net.cr512.modernopt.compat.IrisCompat.isPairedPackActive()) {
            addLeft(Button.builder(Component.translatable("modernopt.option.pairedSync"), button -> {
                        ModernOptConfig.MSR2_PACK_TAA.set(false);
                        ModernOptSettings.refresh();
                        this.rebuildWidgets();
                    })
                    .tooltip(Tooltip.create(Component.translatable("modernopt.option.pairedSync.tooltip")))
                    .build());
        }
        addLeft(CycleButton.onOffBuilder(ModernOptSettings.enabled())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.enabled"),
                        (button, value) -> {
                            ModernOptConfig.ENABLED.set(value);
                            ModernOptSettings.refresh();
                            ShadowMapResolution.requestReload();
                            disableButton.setMessage(disableLabel());
                        }));

        addLeft(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.renderScale"), 25, 100,
                ModernOptSettings.renderScalePercent(),
                value -> {
                    ModernOptConfig.RENDER_SCALE_PERCENT.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + "%"));

        addLeft(CycleButton.<UpscalerType>builder(type -> Component.literal(type.label()))
                .withValues(UpscalerType.values())
                .withInitialValue(ModernOptSettings.upscaler())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.upscaler"),
                        (button, value) -> {
                            ModernOptConfig.UPSCALER.set(value);
                            ModernOptSettings.refresh();
                        }));

        // Measured preset: Ultra Quality.
        // MSR2-85, whole-window: 140.1 FPS / SSIM 0.87759 (Iris Complementary, 1920x1080).
        addLeft(Button.builder(Component.translatable("modernopt.option.preset.ultraQuality"), button -> {
                    ModernOptConfig.RENDER_SCALE_PERCENT.set(85);
                    ModernOptConfig.UPSCALER.set(UpscalerType.MSR2);
                    ModernOptConfig.SMAA.set(false);
                    ModernOptConfig.FXAA.set(false);
                    ModernOptConfig.MSAA.set(MsaaLevel.OFF);
                    ModernOptConfig.SSAA.set(false);
                    ModernOptConfig.SCALE_WHOLE_WINDOW.set(true);
                    ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(2.0);
                    ModernOptConfig.FRAMEGEN_ENABLED.set(false);
                    ModernOptSettings.refresh();
                    this.rebuildWidgets();
                })
                .tooltip(Tooltip.create(Component.translatable("modernopt.option.preset.ultraQuality.tooltip")))
                .bounds(0, 0, COLUMN_WIDTH, 20)
                .build());

        // Measured preset: Quality.
        // MSR2-75, whole-window: 155.6 FPS / SSIM 0.86559 (Iris Complementary, 1920x1080).
        addLeft(Button.builder(Component.translatable("modernopt.option.preset.quality"), button -> {
                    ModernOptConfig.RENDER_SCALE_PERCENT.set(75);
                    ModernOptConfig.UPSCALER.set(UpscalerType.MSR2);
                    ModernOptConfig.SMAA.set(false);
                    ModernOptConfig.FXAA.set(false);
                    ModernOptConfig.MSAA.set(MsaaLevel.OFF);
                    ModernOptConfig.SSAA.set(false);
                    ModernOptConfig.SCALE_WHOLE_WINDOW.set(true);
                    ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(2.0);
                    ModernOptConfig.FRAMEGEN_ENABLED.set(false);
                    ModernOptSettings.refresh();
                    this.rebuildWidgets();
                })
                .tooltip(Tooltip.create(Component.translatable("modernopt.option.preset.quality.tooltip")))
                .bounds(0, 0, COLUMN_WIDTH, 20)
                .build());

        // Measured preset: Balanced.
        // MSR2-67, whole-window: 178.5 FPS / SSIM 0.85305 (Iris Complementary, 1920x1080).
        addLeft(Button.builder(Component.translatable("modernopt.option.preset.balanced"), button -> {
                    ModernOptConfig.RENDER_SCALE_PERCENT.set(67);
                    ModernOptConfig.UPSCALER.set(UpscalerType.MSR2);
                    ModernOptConfig.SMAA.set(false);
                    ModernOptConfig.FXAA.set(false);
                    ModernOptConfig.MSAA.set(MsaaLevel.OFF);
                    ModernOptConfig.SSAA.set(false);
                    ModernOptConfig.SCALE_WHOLE_WINDOW.set(true);
                    ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(2.0);
                    ModernOptConfig.FRAMEGEN_ENABLED.set(false);
                    ModernOptSettings.refresh();
                    this.rebuildWidgets();
                })
                .tooltip(Tooltip.create(Component.translatable("modernopt.option.preset.balanced.tooltip")))
                .bounds(0, 0, COLUMN_WIDTH, 20)
                .build());

        // Measured preset: Performance.
        // MSR2-50, whole-window: 205.9 FPS / SSIM 0.80991 (Iris Complementary, 1920x1080).
        addLeft(Button.builder(Component.translatable("modernopt.option.preset.performance"), button -> {
                    ModernOptConfig.RENDER_SCALE_PERCENT.set(50);
                    ModernOptConfig.UPSCALER.set(UpscalerType.MSR2);
                    ModernOptConfig.SMAA.set(false);
                    ModernOptConfig.FXAA.set(false);
                    ModernOptConfig.MSAA.set(MsaaLevel.OFF);
                    ModernOptConfig.SSAA.set(false);
                    ModernOptConfig.SCALE_WHOLE_WINDOW.set(true);
                    ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(4.0);
                    ModernOptConfig.FRAMEGEN_ENABLED.set(false);
                    ModernOptSettings.refresh();
                    this.rebuildWidgets();
                })
                .tooltip(Tooltip.create(Component.translatable("modernopt.option.preset.performance.tooltip")))
                .bounds(0, 0, COLUMN_WIDTH, 20)
                .build());

        // Measured preset: Ultra Performance (world-only MSR2-75 was only 99.7 FPS: native-HUD tax).
        // BILINEAR-42, whole-window: 237.7 FPS / SSIM 0.77573 (Iris Complementary, 1920x1080).
        addLeft(Button.builder(Component.translatable("modernopt.option.preset.ultraPerformance"), button -> {
                    ModernOptConfig.RENDER_SCALE_PERCENT.set(42);
                    ModernOptConfig.UPSCALER.set(UpscalerType.BILINEAR);
                    ModernOptConfig.SMAA.set(false);
                    ModernOptConfig.FXAA.set(false);
                    ModernOptConfig.MSAA.set(MsaaLevel.OFF);
                    ModernOptConfig.SSAA.set(false);
                    ModernOptConfig.SCALE_WHOLE_WINDOW.set(true);
                    ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(4.0);
                    ModernOptConfig.PARTICLE_RENDER_DISTANCE.set(32);
                    ModernOptConfig.FRAMEGEN_ENABLED.set(false);
                    ModernOptSettings.refresh();
                    this.rebuildWidgets();
                })
                .tooltip(Tooltip.create(Component.translatable("modernopt.option.preset.ultraPerformance.tooltip")))
                .bounds(0, 0, COLUMN_WIDTH, 20)
                .build());

        IntSlider hudScale = new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.hudScale"), 50, 100,
                ModernOptSettings.hudScalePercent(),
                value -> {
                    ModernOptConfig.HUD_SCALE_PERCENT.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + "%");
        // Whole-window mode renders the HUD at the internal world resolution; the separate HUD
        // scale only applies to the world-only layout.
        setEnabled(hudScale, !ModernOptSettings.scaleWholeWindow());
        hudScale.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.hudScale.tooltip")));
        addLeft(hudScale);

        IntSlider particleDistance = new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.particleDistance"), 8, 256,
                ModernOptSettings.particleRenderDistance(),
                value -> {
                    ModernOptConfig.PARTICLE_RENDER_DISTANCE.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + " blocks");
        particleDistance.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.particleDistance.tooltip")));
        addLeft(particleDistance);

        CycleButton<Boolean> wholeWindow =
                CycleButton.onOffBuilder(ModernOptSettings.scaleWholeWindow())
                        .create(0, 0, COLUMN_WIDTH, 20,
                                Component.translatable("modernopt.option.scaleWholeWindow"),
                                (button, value) -> {
                                    ModernOptConfig.SCALE_WHOLE_WINDOW.set(value);
                                    ModernOptSettings.refresh();
                                    this.rebuildWidgets();
                                });
        wholeWindow.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.scaleWholeWindow.tooltip")));
        addLeft(wholeWindow);

        CycleButton<Boolean> nativeHand = CycleButton.onOffBuilder(ModernOptSettings.nativeHand())
                .create(0, 0, COLUMN_WIDTH, 20,
                        Component.translatable("modernopt.option.nativeHand"),
                        (button, value) -> {
                            ModernOptConfig.NATIVE_HAND.set(value);
                            ModernOptSettings.refresh();
                        });
        nativeHand.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.nativeHand.tooltip")));
        setEnabled(nativeHand, ModernOptSettings.scaleWholeWindow());
        addLeft(nativeHand);

        addLeft(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.fsrEasuSharpness"), 0, 100,
                ModernOptSettings.fsrEasuSharpness(),
                value -> {
                    ModernOptConfig.FSR_EASU_SHARPNESS.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + "%"));

        addLeft(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.fsrRcasSharpness"), 0, 100,
                ModernOptSettings.fsrRcasSharpness(),
                value -> {
                    ModernOptConfig.FSR_RCAS_SHARPNESS.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + "%"));

        // --- right column: temporal upscaler and diagnostics ---
        addRight(CycleButton.onOffBuilder(ModernOptSettings.msr2Lanczos())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.msrLanczos"),
                        (button, value) -> {
                            ModernOptConfig.MSR2_LANCZOS.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.msr2Lanczos3())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.msrLanczos3"),
                        (button, value) -> {
                            ModernOptConfig.MSR2_LANCZOS3.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.msr2MotionVectors())
                .create(0, 0, COLUMN_WIDTH, 20,
                        Component.translatable("modernopt.option.msrMotionVectors"),
                        (button, value) -> {
                            ModernOptConfig.MSR2_MOTION_VECTORS.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.msr2PackTaa())
                .create(0, 0, COLUMN_WIDTH, 20,
                        Component.translatable("modernopt.option.msrPackTaa"),
                        (button, value) -> {
                            ModernOptConfig.MSR2_PACK_TAA.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.msrVarianceScale"), 5, 40,
                (int) (ModernOptSettings.msr2VarianceScale() * 10),
                value -> {
                    ModernOptConfig.MSR2_VARIANCE_SCALE.set(value / 10.0);
                    ModernOptSettings.refresh();
                },
                value -> (value / 10.0) + "x"));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.msr2EdgeAware())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.msrEdgeAware"),
                        (button, value) -> {
                            ModernOptConfig.MSR2_EDGE_AWARE.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.msrSharpness"), 0, 100,
                ModernOptSettings.msr2Sharpness(),
                value -> {
                    ModernOptConfig.MSR2_SHARPNESS.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + "%"));

        addRight(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.msrDepthThreshold"), 5, 100,
                (int) (ModernOptSettings.msr2DepthThreshold() * 1000),
                value -> {
                    ModernOptConfig.MSR2_DEPTH_THRESHOLD.set(value / 1000.0);
                    ModernOptSettings.refresh();
                },
                value -> (value / 1000.0) + ""));

        addRight(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.msrHistoryWeight"), 50, 95,
                (int) (ModernOptSettings.msr2HistoryWeight() * 100),
                value -> {
                    ModernOptConfig.MSR2_HISTORY_WEIGHT.set(value / 100.0);
                    ModernOptSettings.refresh();
                },
                value -> (value / 100.0) + ""));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.overlay())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.overlay"),
                        (button, value) -> {
                            ModernOptConfig.SHOW_OVERLAY.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(CycleButton.onOffBuilder(ModernOptConfig.LOG_FPS.get())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.logFps"),
                        (button, value) -> {
                            ModernOptConfig.LOG_FPS.set(value);
                            ModernOptSettings.refresh();
                        }));
    }

    private void buildAntialiasingTab() {
        addLeft(CycleButton.<MsaaLevel>builder(level -> Component.literal(level.label()))
                .withValues(MsaaLevel.values())
                .withInitialValue(ModernOptSettings.msaa())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.msaa"),
                        (button, value) -> {
                            ModernOptConfig.MSAA.set(value);
                            ModernOptSettings.refresh();
                        }));

        addLeft(CycleButton.onOffBuilder(ModernOptSettings.ssaa())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.ssaa"),
                        (button, value) -> {
                            ModernOptConfig.SSAA.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.fxaa())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.fxaa"),
                        (button, value) -> {
                            ModernOptConfig.FXAA.set(value);
                            if (value) {
                                ModernOptConfig.SMAA.set(false);
                            }
                            ModernOptSettings.refresh();
                            this.rebuildWidgets();
                        }));

        CycleButton<Boolean> smaaButton = CycleButton.onOffBuilder(ModernOptSettings.smaa())
                .create(0, 0, COLUMN_WIDTH, 20, Component.translatable("modernopt.option.smaa"),
                        (button, value) -> {
                            ModernOptConfig.SMAA.set(value);
                            if (value) {
                                ModernOptConfig.FXAA.set(false);
                            }
                            ModernOptSettings.refresh();
                            this.rebuildWidgets();
                        });
        smaaButton.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.smaa.tooltip")));
        addRight(smaaButton);

        addRight(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.fp16"), 0, 1,
                ModernOptSettings.fp16World() ? 1 : 0,
                value -> {
                    ModernOptConfig.FP16_WORLD.set(value == 1);
                    ModernOptSettings.refresh();
                },
                value -> value == 1 ? "on" : "off"));
    }

    private void buildFrameGenTab() {
        addLeft(CycleButton.onOffBuilder(ModernOptSettings.frameGenEnabled())
                .create(0, 0, COLUMN_WIDTH, 20,
                        Component.translatable("modernopt.option.frameGenEnabled"),
                        (button, value) -> {
                            ModernOptConfig.FRAMEGEN_ENABLED.set(value);
                            ModernOptSettings.refresh();
                            this.rebuildWidgets();
                        }));

        addLeft(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.frameGenMultiplier"), 2, 4,
                ModernOptSettings.frameGenMultiplier(),
                value -> {
                    ModernOptConfig.FRAMEGEN_MULTIPLIER.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + "x"));

        addRight(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.frameGenMinFps"), 35, 120,
                ModernOptSettings.frameGenMinBaseFps(),
                value -> {
                    ModernOptConfig.FRAMEGEN_MIN_BASE_FPS.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + " fps"));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.frameGenDebugOverlay())
                .create(0, 0, COLUMN_WIDTH, 20,
                        Component.translatable("modernopt.option.frameGenDebug"),
                        (button, value) -> {
                            ModernOptConfig.FRAMEGEN_DEBUG_OVERLAY.set(value);
                            ModernOptSettings.refresh();
                        }));

        addRight(CycleButton.onOffBuilder(ModernOptSettings.frameGenReportFps())
                .create(0, 0, COLUMN_WIDTH, 20,
                        Component.translatable("modernopt.option.frameGenReportFps"),
                        (button, value) -> {
                            ModernOptConfig.FRAMEGEN_REPORT_FPS.set(value);
                            ModernOptSettings.refresh();
                        }));
    }

    private void buildShadowsTab() {
        int[] shadowSizes = ShadowMapResolution.allowedValues();
        addLeft(new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.shadowMapResolution"), 0, shadowSizes.length - 1,
                shadowResolutionIndex(shadowSizes, ShadowMapResolution.desired()),
                value -> {
                    ModernOptConfig.SHADOW_MAP_RESOLUTION.set(shadowSizes[value]);
                    ModernOptSettings.refresh();
                },
                value -> shadowSizes[value] + " x " + shadowSizes[value]));

        CycleButton<Boolean> dynamicSkip = CycleButton.onOffBuilder(ModernOptSettings.shadowDynamicSkip())
                .create(0, 0, COLUMN_WIDTH, 20,
                        Component.translatable("modernopt.option.shadowDynamicSkip"),
                        (button, value) -> {
                            ModernOptConfig.SHADOW_DYNAMIC_SKIP.set(value);
                            ModernOptSettings.refresh();
                            this.rebuildWidgets();
                        });
        dynamicSkip.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.shadowDynamicSkip.tooltip")));
        addLeft(dynamicSkip);

        IntSlider targetUpdates = new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.shadowTargetUpdates"), 30, 144,
                ModernOptSettings.shadowTargetUpdates(),
                value -> {
                    ModernOptConfig.SHADOW_TARGET_UPDATES.set(value);
                    ModernOptSettings.refresh();
                },
                value -> value + "/s");
        setEnabled(targetUpdates, ModernOptSettings.shadowDynamicSkip());
        targetUpdates.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.shadowTargetUpdates.tooltip")));
        addLeft(targetUpdates);

        IntSlider manualInterval = new IntSlider(0, 0, COLUMN_WIDTH, 20,
                Component.translatable("modernopt.option.shadowUpdateInterval"), 0, 14,
                (int) Math.round((ModernOptSettings.shadowUpdateInterval() - 1.0) * 2.0),
                step -> {
                    ModernOptConfig.SHADOW_UPDATE_INTERVAL.set(1.0 + step * 0.5);
                    ModernOptSettings.refresh();
                },
                ModernOptConfigScreen::shadowIntervalLabel);
        setEnabled(manualInterval, !ModernOptSettings.shadowDynamicSkip());
        manualInterval.setTooltip(Tooltip.create(
                Component.translatable("modernopt.option.shadowUpdateInterval.tooltip")));
        addRight(manualInterval);
    }

    /** One slider step is half a frame. Integer values are shown without a trailing ".0". */
    private static String shadowIntervalLabel(int step) {
        double value = 1.0 + step * 0.5;
        if (value <= 1.0) {
            return "every frame";
        }
        String text = value == Math.rint(value)
                ? Integer.toString((int) value)
                : String.format(java.util.Locale.ROOT, "%.1f", value);
        return "every " + text + " frames";
    }

    private static int shadowResolutionIndex(int[] sizes, int value) {
        for (int i = 0; i < sizes.length; i++) {
            if (sizes[i] == value) {
                return i;
            }
        }
        return 0;
    }

    private Component disableLabel() {
        return Component.translatable(ModernOptSettings.enabled()
                ? "modernopt.option.disable" : "modernopt.option.enable");
    }

    /**
     * Applies an enabled state that survives the scroll layout. Setting {@code active} directly
     * before {@link #position} is not enough: position only knows whether the row is on screen.
     */
    private void setEnabled(AbstractWidget widget, boolean enabled) {
        if (enabled) {
            this.disabledWidgets.remove(widget);
        } else {
            this.disabledWidgets.add(widget);
        }
        widget.active = enabled;
    }

    private void addLeft(AbstractWidget widget) {
        this.leftColumn.add(this.addRenderableWidget(widget));
    }

    private void addRight(AbstractWidget widget) {
        this.rightColumn.add(this.addRenderableWidget(widget));
    }

    private void layoutColumns() {
        int rows = Math.max(this.leftColumn.size(), this.rightColumn.size());
        this.contentHeight = rows * ROW_HEIGHT;
        int visible = Math.max(0, this.viewportBottom - this.viewportTop);
        int maxScroll = Math.max(0, this.contentHeight - visible);
        this.scroll = Math.max(0, Math.min(this.scroll, maxScroll));

        int totalWidth = COLUMN_WIDTH * 2 + COLUMN_GAP;
        int leftX = this.width / 2 - totalWidth / 2;
        int rightX = leftX + COLUMN_WIDTH + COLUMN_GAP;

        for (int i = 0; i < this.leftColumn.size(); i++) {
            position(this.leftColumn.get(i), leftX, this.viewportTop + i * ROW_HEIGHT - this.scroll);
        }
        for (int i = 0; i < this.rightColumn.size(); i++) {
            position(this.rightColumn.get(i), rightX, this.viewportTop + i * ROW_HEIGHT - this.scroll);
        }
    }

    private void position(AbstractWidget widget, int x, int y) {
        widget.setX(x);
        widget.setY(y);
        widget.visible = y >= this.viewportTop - 1 && y + widget.getHeight() <= this.viewportBottom + 1;
        widget.active = widget.visible && !this.disabledWidgets.contains(widget);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (this.contentHeight > this.viewportBottom - this.viewportTop) {
            this.scroll -= (int) Math.round(scrollY * ROW_HEIGHT);
            layoutColumns();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(this.font, this.title, this.width / 2, 12, 0xFFFFFF);

        int visible = this.viewportBottom - this.viewportTop;
        if (this.contentHeight > visible) {
            int barX = this.width / 2 + COLUMN_WIDTH + COLUMN_GAP / 2 + 3;
            int barHeight = Math.max(16, visible * visible / this.contentHeight);
            int barY = this.viewportTop + (visible - barHeight) * this.scroll
                    / Math.max(1, this.contentHeight - visible);
            graphics.fill(barX, this.viewportTop, barX + 3, this.viewportBottom, 0x40000000);
            graphics.fill(barX, barY, barX + 3, barY + barHeight, 0xFF9E9E9E);
        }
    }

    @Override
    public void onClose() {
        ModernOptConfig.SPEC.save();
        ModernOptSettings.refresh();
        // Defer the pack reload until the screen closes: a slider drag changes the value many
        // times and must not recompile the pack on every step.
        if (ShadowMapResolution.needsReload()) {
            ShadowMapResolution.requestReload();
        }
        // Rebuild the mod's own programs from the current resource tree. This is what makes a
        // changed upscaler/Lanczos setting take effect without pressing F3+T.
        RenderPipeline.reloadShadersIfNeeded();
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }
}
