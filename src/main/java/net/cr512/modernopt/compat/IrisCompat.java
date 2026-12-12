// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Cr512-netizen

package net.cr512.modernopt.compat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Optional Iris bridge. Iris is never a compile dependency: everything here is reflective, so
 * the mod loads the same way with or without it.
 *
 * <p>With a shader pack active the world is still rendered into ModernOPT's scaled target
 * (Iris sizes its gbuffers from {@code Minecraft#getMainRenderTarget()}), but Iris owns the
 * scene depth buffer. MSR2 must reproject against that depth, not against the scaled target's
 * own attachment, which the final fullscreen pass never writes. The accessors below reach the
 * pipeline's {@code RenderTargets} reflectively and return {@code -1} when the Iris version does
 * not expose the expected shape.</p>
 *
 * <p>The paired first-party pack opts in by shipping {@code modernopt.paired=true} in its
 * {@code shaders.properties} (folder packs: {@code shaders/shaders.properties}, zip packs: the
 * same entry anywhere inside the archive). The marker lives inside the pack, so it survives
 * renaming the file or the folder; no filename is matched. Detection is best-effort and
 * fail-closed: if the active pack cannot be reached or its properties cannot be read, the pack
 * is treated as unpaired.</p>
 */
public final class IrisCompat {

    private static boolean probed;
    private static Method isShaderPackInUse;

    private static boolean configProbed;
    private static Object irisConfig;
    private static Field allowUnknownShadersField;

    private static boolean handRendererProbed;
    private static Object handRenderer;
    private static Field renderingSolidField;

    private static boolean managerProbed;
    private static Object pipelineManager;
    private static Method getPipelineNullable;
    private static Field renderTargetsField;
    private static Method getDepthTexture;

    /**
     * Contract key inside the pack's {@code shaders.properties}. The paired first-party pack
     * ships {@code modernopt.paired=true}; the value is compared case-insensitively after
     * trimming. No filename fragment is used any more.
     */
    private static final String PAIRED_KEY = "modernopt.paired";

    private static final long PACK_PROBE_INTERVAL_NANOS = 2_000_000_000L;
    /** Guard against a hostile/huge properties file on the render thread. */
    private static final long MAX_PROPERTIES_BYTES = 4L * 1024 * 1024;

    private static String cachedPackName;
    private static long packProbeNanos;

    private static boolean shaderpacksDirectoryProbed;
    private static Method shaderpacksDirectoryMethod;

    private static boolean pairedCacheValid;
    private static boolean cachedPaired;
    private static long pairedProbeNanos;
    private static boolean loggedNameDetectionRemoved;
    private static boolean loggedPackPathMissing;

    private IrisCompat() {
    }

    public static boolean isLoaded() {
        try {
            Class.forName("net.irisshaders.iris.Iris", false, IrisCompat.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when Iris is installed and a shader pack is currently enabled. */
    public static boolean isShaderPackInUse() {
        if (!probed) {
            probed = true;
            try {
                Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                // Iris renamed this method over time: 1.8.x exposes isPackInUseQuick(),
                // older builds used isShaderPackInUse(). Accept either.
                for (String name : new String[] {"isShaderPackInUse", "isPackInUseQuick"}) {
                    try {
                        Method method = iris.getMethod(name);
                        method.setAccessible(true);
                        isShaderPackInUse = method;
                        break;
                    } catch (NoSuchMethodException ignored) {
                        // try the next name
                    }
                }
            } catch (Throwable ignored) {
                isShaderPackInUse = null;
            }
        }
        if (isShaderPackInUse == null) {
            return false;
        }
        try {
            Object result = isShaderPackInUse.invoke(null);
            return result instanceof Boolean value && value;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * File name of the currently selected Iris shader pack (e.g.
     * {@code "MyPack.zip"}), or an empty string when Iris is absent,
     * no pack is selected, or the name cannot be reached reflectively.
     *
     * <p>This is diagnostic only: the paired-pack contract is never inferred from the name.
     * The name is just the input used to locate the pack folder/archive so its
     * {@code shaders.properties} can be read. Cached briefly; pack switches apply within a
     * couple of seconds.</p>
     */
    public static String currentPackName() {
        long now = System.nanoTime();
        if (cachedPackName != null && now - packProbeNanos < PACK_PROBE_INTERVAL_NANOS) {
            return cachedPackName;
        }
        packProbeNanos = now;
        String name = "";
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            // Iris 1.8.x: IrisConfig#getShaderPackName() -> Optional<String> (older builds
            // returned a plain String).
            try {
                Method getConfig = iris.getMethod("getIrisConfig");
                getConfig.setAccessible(true);
                Object config = getConfig.invoke(null);
                if (config != null) {
                    Method getPackName = config.getClass().getMethod("getShaderPackName");
                    getPackName.setAccessible(true);
                    Object value = getPackName.invoke(config);
                    if (value instanceof String text) {
                        name = text;
                    } else if (value instanceof java.util.Optional<?> optional
                            && optional.orElse(null) instanceof String text) {
                        name = text;
                    }
                }
            } catch (NoSuchMethodException ignored) {
                // Fall through to the static accessor below.
            }
            // Some Iris builds expose the loaded name only as Iris#getCurrentPackName().
            if (name.isEmpty()) {
                try {
                    Method getCurrentPackName = iris.getMethod("getCurrentPackName");
                    getCurrentPackName.setAccessible(true);
                    Object value = getCurrentPackName.invoke(null);
                    if (value instanceof String text) {
                        name = text;
                    }
                } catch (NoSuchMethodException ignored) {
                    // Unknown Iris shape: stay empty.
                }
            }
        } catch (Throwable ignored) {
            // Unknown Iris shape: stay empty, never throw on the render thread.
        }
        cachedPackName = name;
        return cachedPackName;
    }

    /**
     * True when the active Iris pack declares {@code modernopt.paired=true} in its
     * {@code shaders.properties}.
     *
     * <p>Used to pick pack-aware defaults (the paired pack ships no temporal AA of its own,
     * so MSR2 must supply the sub-pixel jitter itself, and its hand is redrawn natively).
     * The marker is read from the pack itself, never from its file name. Best-effort and
     * fail-closed: when Iris or the pack path is unavailable, or the properties file cannot
     * be read, the result is {@code false}.</p>
     */
    public static boolean isPairedPackActive() {
        logNameDetectionRemovedOnce();
        if (!isShaderPackInUse()) {
            pairedCacheValid = false;
            return false;
        }
        long now = System.nanoTime();
        if (pairedCacheValid && now - pairedProbeNanos < PACK_PROBE_INTERVAL_NANOS) {
            return cachedPaired;
        }
        pairedProbeNanos = now;
        pairedCacheValid = true;
        cachedPaired = false;
        try {
            String name = currentPackName();
            Boolean marker = readPairedMarker(activePackRoot(name));
            if (marker != null) {
                cachedPaired = marker;
            } else if (!loggedPackPathMissing) {
                loggedPackPathMissing = true;
                net.cr512.modernopt.ModernOPT.LOG.debug(
                        "[ModernOPT] paired-pack probe could not read shaders.properties for pack '{}';"
                                + " treating it as unpaired", name);
            }
        } catch (Throwable ignored) {
            // Fail closed: an unreadable pack is simply not paired.
            cachedPaired = false;
        }
        return cachedPaired;
    }

    /** One-shot notice that the old name-fragment contract is gone, as requested by the audit. */
    private static void logNameDetectionRemovedOnce() {
        if (loggedNameDetectionRemoved) {
            return;
        }
        loggedNameDetectionRemoved = true;
        net.cr512.modernopt.ModernOPT.LOG.info(
                "[ModernOPT] paired-pack detection reads '{}' from the active pack's shaders.properties;"
                        + " filename matching was removed", PAIRED_KEY);
    }

    /** Resolves the active pack folder/archive from the shaderpacks directory plus the pack name. */
    private static Path activePackRoot(String packName) {
        if (packName == null || packName.isEmpty()) {
            return null;
        }
        try {
            Path directory = shaderpacksDirectory();
            if (directory != null) {
                Path candidate = directory.resolve(packName);
                if (Files.isDirectory(candidate) || Files.isRegularFile(candidate)) {
                    return candidate;
                }
                // Some Iris versions report the stem without the .zip suffix.
                if (!packName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    Path archive = directory.resolve(packName + ".zip");
                    if (Files.isRegularFile(archive)) {
                        return archive;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall through to the pipeline route.
        }
        return packRootFromPipeline();
    }

    /**
     * Iris' shaderpacks folder. Probes the method names used across 1.8.x builds and falls back
     * to the NeoForge game directory, which is where Iris puts the folder by default.
     */
    private static Path shaderpacksDirectory() {
        if (!shaderpacksDirectoryProbed) {
            shaderpacksDirectoryProbed = true;
            try {
                Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                for (String name : new String[] {
                        "getShaderpacksDirectory", "getShaderPackDirectory", "getShaderPackDir"}) {
                    try {
                        Method method = iris.getMethod(name);
                        method.setAccessible(true);
                        if (method.invoke(null) instanceof Path) {
                            shaderpacksDirectoryMethod = method;
                            break;
                        }
                    } catch (NoSuchMethodException ignored) {
                        // try the next name
                    }
                }
            } catch (Throwable ignored) {
                shaderpacksDirectoryMethod = null;
            }
        }
        try {
            if (shaderpacksDirectoryMethod != null) {
                Object value = shaderpacksDirectoryMethod.invoke(null);
                if (value instanceof Path path) {
                    return path;
                }
            }
            return net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve("shaderpacks");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Last-resort route: ask the live Iris pipeline for its pack and try to read the pack's root
     * path from it. Recent Iris builds do not retain the path on {@code ShaderPack}, so this is
     * only a bonus for forks that expose it; callers still fail closed.
     */
    private static Path packRootFromPipeline() {
        try {
            probePipeline();
            if (pipelineManager == null || getPipelineNullable == null) {
                return null;
            }
            Object pipeline = getPipelineNullable.invoke(pipelineManager);
            if (pipeline == null) {
                return null;
            }
            Object pack = readMember(pipeline, "getPack", "getShaderPack", "pack");
            if (pack == null) {
                return null;
            }
            // Pipeline#getPack() returns a ProgramSet; its getPack() is the ShaderPack.
            Object programSet = readMember(pack, "getPack", "getProgramSet");
            Object shaderPack = programSet != null ? programSet : pack;
            Object path = readMember(shaderPack,
                    "getRootPath", "getPath", "getShaderPackPath", "rootPath", "path");
            return path instanceof Path directory ? directory : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Method-then-field lookup, used only for optional Iris shapes. */
    private static Object readMember(Object target, String... names) {
        if (target == null) {
            return null;
        }
        for (String name : names) {
            try {
                Method method = target.getClass().getMethod(name);
                method.setAccessible(true);
                Object value = method.invoke(target);
                if (value != null) {
                    return value;
                }
            } catch (Throwable ignored) {
                // try the field
            }
            try {
                Field field = target.getClass().getDeclaredField(name);
                field.setAccessible(true);
                Object value = field.get(target);
                if (value != null) {
                    return value;
                }
            } catch (Throwable ignored) {
                // try the next name
            }
        }
        return null;
    }

    /**
     * @return {@code TRUE}/{@code FALSE} when a {@code shaders.properties} was found and parsed,
     *         {@code null} when no properties file could be reached at all.
     */
    private static Boolean readPairedMarker(Path packRoot) {
        if (packRoot == null) {
            return null;
        }
        try {
            if (Files.isDirectory(packRoot)) {
                Boolean marker = readPropertiesFile(packRoot.resolve("shaders").resolve("shaders.properties"));
                if (marker != null) {
                    return marker;
                }
                // Pipeline route may hand us the "shaders" directory itself.
                return readPropertiesFile(packRoot.resolve("shaders.properties"));
            }
            if (Files.isRegularFile(packRoot)) {
                return readPairedFromZip(packRoot);
            }
        } catch (Throwable ignored) {
            // Fail closed.
        }
        return null;
    }

    private static Boolean readPropertiesFile(Path file) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_PROPERTIES_BYTES) {
                return null;
            }
            return hasPairedKey(Files.readAllBytes(file));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Reads {@code shaders.properties} from a zip pack (entry may sit under one wrapper folder). */
    private static Boolean readPairedFromZip(Path archive) {
        try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
            ZipEntry bestShadersDir = null;
            ZipEntry bestRoot = null;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().replace('\\', '/');
                boolean shadersDir = name.equals("shaders/shaders.properties")
                        || name.endsWith("/shaders/shaders.properties");
                boolean packRoot = name.equals("shaders.properties")
                        || name.endsWith("/shaders.properties");
                if (!shadersDir && !packRoot) {
                    continue;
                }
                // Prefer the pack's own shaders/shaders.properties (what Iris reads), shallowest
                // first; a stray root-level properties file is only a fallback.
                if (shadersDir) {
                    if (bestShadersDir == null || name.length() < bestShadersDir.getName().length()) {
                        bestShadersDir = entry;
                    }
                } else if (bestRoot == null || name.length() < bestRoot.getName().length()) {
                    bestRoot = entry;
                }
            }
            ZipEntry best = bestShadersDir != null ? bestShadersDir : bestRoot;
            if (best == null || best.getSize() > MAX_PROPERTIES_BYTES) {
                return null;
            }
            try (InputStream in = zip.getInputStream(best)) {
                return hasPairedKey(readAllBytes(in));
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > MAX_PROPERTIES_BYTES) {
                throw new IOException("shaders.properties is too large");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    /** Minimal properties scan: trimmed key match, case-insensitive {@code true} value. */
    private static boolean hasPairedKey(byte[] data) {
        String text = new String(data, StandardCharsets.ISO_8859_1);
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) {
                continue;
            }
            int split = -1;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == '=' || c == ':') {
                    split = i;
                    break;
                }
            }
            if (split < 0 || !line.substring(0, split).trim().equalsIgnoreCase(PAIRED_KEY)) {
                continue;
            }
            String value = line.substring(split + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1).trim();
            }
            return value.equalsIgnoreCase("true");
        }
        return false;
    }

    /**
     * GL texture id of the depth buffer Iris rendered the current world frame into, or
     * {@code -1} when it cannot be reached. The texture is single sampled and lives at the
     * scaled render resolution, which is exactly what the temporal pass needs.
     */
    public static int depthTextureId() {
        probePipeline();
        try {
            Object pipeline = getPipelineNullable.invoke(pipelineManager);
            if (pipeline == null) {
                return -1;
            }
            Object targets = renderTargetsField.get(pipeline);
            if (targets == null) {
                return -1;
            }
            Object result = getDepthTexture.invoke(targets);
            return result instanceof Integer id && id > 0 ? id : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }


    /**
     * Iris skips every vanilla shader while a pack is active. The first-person hand is the one
     * piece of vanilla rendering ModernOPT needs back after upscaling, so this toggles Iris'
     * "allow unknown shaders" switch for the duration of that single draw and returns the previous
     * value ({@code null} when Iris is not reachable).
     */
    public static Boolean setAllowUnknownShaders(boolean value) {
        try {
            if (!configProbed) {
                configProbed = true;
                Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                Method getConfig = iris.getMethod("getIrisConfig");
                getConfig.setAccessible(true);
                irisConfig = getConfig.invoke(null);
                if (irisConfig != null) {
                    allowUnknownShadersField = irisConfig.getClass().getDeclaredField("allowUnknownShaders");
                    allowUnknownShadersField.setAccessible(true);
                }
            }
            if (allowUnknownShadersField == null) {
                return null;
            }
            boolean previous = allowUnknownShadersField.getBoolean(irisConfig);
            allowUnknownShadersField.setBoolean(irisConfig, value);
            return previous;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Marks Iris' hand renderer as being in its solid pass.
     *
     * <p>Iris' {@code MixinItemInHandRenderer} cancels every {@code renderArmWithItem} call when
     * {@code HandRenderer.renderingSolid == HandRenderer.isHandTranslucent(item)}. Outside of Iris'
     * own hand pass that expression is {@code false == false} for an empty hand, so Iris silently
     * discards the whole hand. ModernOPT draws the hand after the upscale, so it has to claim the
     * hand pass itself for the duration of that one draw.</p>
     *
     * @return the previous value, or {@code null} when Iris is not reachable
     */
    public static Boolean setRenderingHandSolid(boolean value) {
        try {
            if (!handRendererProbed) {
                handRendererProbed = true;
                Class<?> handClass = Class.forName("net.irisshaders.iris.pathways.HandRenderer");
                handRenderer = handClass.getField("INSTANCE").get(null);
                if (handRenderer != null) {
                    renderingSolidField = handClass.getDeclaredField("renderingSolid");
                    renderingSolidField.setAccessible(true);
                }
            }
            if (renderingSolidField == null) {
                return null;
            }
            boolean previous = renderingSolidField.getBoolean(handRenderer);
            renderingSolidField.setBoolean(handRenderer, value);
            return previous;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void probePipeline() {
        try {
            if (!managerProbed) {
                managerProbed = true;
                Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                Method getPipelineManager = iris.getMethod("getPipelineManager");
                getPipelineManager.setAccessible(true);
                pipelineManager = getPipelineManager.invoke(null);
            }
            if (pipelineManager == null) {
                return;
            }
            if (getPipelineNullable == null) {
                getPipelineNullable = pipelineManager.getClass().getMethod("getPipelineNullable");
                getPipelineNullable.setAccessible(true);
            }
            if (renderTargetsField != null && getDepthTexture != null) {
                return;
            }

            Object pipeline = getPipelineNullable.invoke(pipelineManager);
            if (pipeline == null) {
                // The pack may still be compiling. Try again on the next frame.
                return;
            }
            Field field;
            try {
                field = pipeline.getClass().getDeclaredField("renderTargets");
            } catch (NoSuchFieldException missing) {
                field = pipeline.getClass().getField("renderTargets");
            }
            field.setAccessible(true);
            Object targets = field.get(pipeline);
            if (targets == null) {
                return;
            }
            renderTargetsField = field;
            getDepthTexture = targets.getClass().getMethod("getDepthTexture");
            getDepthTexture.setAccessible(true);
        } catch (Throwable ignored) {
            pipelineManager = null;
            getPipelineNullable = null;
            renderTargetsField = null;
            getDepthTexture = null;
        }
    }
}
