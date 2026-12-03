// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt;

import com.mojang.logging.LogUtils;
import net.cr512.modernopt.client.ModernOptConfigScreen;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.cr512.modernopt.config.ModernOptConfig;
import org.slf4j.Logger;

/**
 * ModernOPT - render scale, upscalers, anti-aliasing for Minecraft 1.21.1.
 *
 * <p>The mod is client only: every entry point returns early on a dedicated server and the
 * mixins are registered in the {@code client} section of {@code modernopt.mixins.json}.</p>
 */
@Mod(ModernOPT.MOD_ID)
public final class ModernOPT {

    public static final String MOD_ID = "modernopt";
    public static final Logger LOG = LogUtils.getLogger();

    /** Logs a frame generation failure once per process without taking the renderer down. */
    public static void logFrameGenFailure(String what, Throwable throwable) {
        LOG.error("[ModernOPT] frame generation {}; the feature is disabled until the next shader reload",
                what, throwable);
    }

    public ModernOPT(IEventBus modBus, ModContainer container) {
        if (!FMLEnvironment.dist.isClient()) {
            LOG.info("[ModernOPT] dedicated server detected, nothing to do");
            return;
        }

        // Migrate before the spec is registered/parsed: a removed enum value would otherwise
        // fail enum validation and be reset to the default upscaler.
        migrateLegacyUpscalerNames();
        container.registerConfig(ModConfig.Type.CLIENT, ModernOptConfig.SPEC);
        container.registerExtensionPoint(IConfigScreenFactory.class,
                (minecraft, parent) -> new ModernOptConfigScreen(parent));
        modBus.addListener(net.cr512.modernopt.client.ClientModInit::onRegisterKeyMappings);
    }

    /**
     * Migrates upscaler values that no longer exist. {@code FSR2} and the old first-generation
     * {@code MSR} both map to MSR2; the removed SoftScale mode maps to Bilinear. The scan is
     * idempotent and runs on every launch, so a value written back by an older build or by hand
     * is repaired too. The marker only prevents duplicate comment lines.
     */
    private static void migrateLegacyUpscalerNames() {
        try {
            java.nio.file.Path path = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get()
                    .resolve("modernopt-client.toml");
            if (!java.nio.file.Files.isReadable(path)) {
                return;
            }
            String content = java.nio.file.Files.readString(path,
                    java.nio.charset.StandardCharsets.UTF_8);
            String separator = content.contains("\r\n") ? "\r\n" : "\n";
            java.util.List<String> lines = new java.util.ArrayList<>(
                    java.util.Arrays.asList(content.split("\\R", -1)));
            boolean hasMarker = lines.stream()
                    .anyMatch(line -> line.contains("modernopt-remove-soft-msr"));
            boolean hasMsr2 = lines.stream()
                    .anyMatch(line -> line.trim().equals("[msr2]"));
            boolean migrated = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                String rewritten = migrateUpscalerLine(line);
                if (!rewritten.equals(line)) {
                    lines.set(i, rewritten);
                    migrated = true;
                }
                // Renaming [msr] when [msr2] already exists would produce a duplicate TOML
                // table. In that case leave the old section alone; NeoForge removes undeclared
                // keys when it corrects the file.
                if (!hasMsr2 && line.trim().equals("[msr]")) {
                    lines.set(i, line.replace("[msr]", "[msr2]"));
                    migrated = true;
                }
            }
            if (!migrated) {
                return;
            }
            if (!hasMarker) {
                lines.add("# modernopt-remove-soft-msr");
            }
            java.nio.file.Path temp = path.resolveSibling(path.getFileName() + ".tmp");
            try {
                java.nio.file.Files.writeString(temp, String.join(separator, lines),
                        java.nio.charset.StandardCharsets.UTF_8);
                try {
                    java.nio.file.Files.move(temp, path,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                    java.nio.file.Files.move(temp, path,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                java.nio.file.Files.deleteIfExists(temp);
            }
            LOG.info("[ModernOPT] migrated removed upscaler values in the config file");
        } catch (Throwable throwable) {
            LOG.warn("[ModernOPT] could not migrate the config file", throwable);
        }
    }

    /** Rewrites one {@code upscaler = ...} line, preserving quotes, spacing and comments. */
    private static String migrateUpscalerLine(String line) {
        int equals = line.indexOf('=');
        if (equals < 0 || !line.substring(0, equals).trim().equals("upscaler")) {
            return line;
        }
        String rest = line.substring(equals + 1);
        int valueStart = 0;
        while (valueStart < rest.length() && Character.isWhitespace(rest.charAt(valueStart))) {
            valueStart++;
        }
        if (valueStart >= rest.length()) {
            return line;
        }
        char quote = rest.charAt(valueStart);
        if (quote != '"' && quote != '\'') {
            return line;
        }
        int valueEnd = rest.indexOf(quote, valueStart + 1);
        if (valueEnd < 0) {
            return line;
        }
        String value = rest.substring(valueStart + 1, valueEnd).trim()
                .toUpperCase(java.util.Locale.ROOT);
        String replacement = switch (value) {
            case "FSR2", "MSR" -> "MSR2";
            case "SOFT" -> "BILINEAR";
            default -> null;
        };
        if (replacement == null) {
            return line;
        }
        return line.substring(0, equals + 1) + rest.substring(0, valueStart + 1)
                + replacement + rest.substring(valueEnd);
    }
}
