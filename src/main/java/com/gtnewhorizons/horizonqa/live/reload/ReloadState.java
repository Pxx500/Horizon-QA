package com.gtnewhorizons.horizonqa.live.reload;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import net.minecraft.launchwrapper.Launch;
import net.minecraft.launchwrapper.LaunchClassLoader;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import com.google.common.hash.Hashing;
import com.google.common.io.ByteStreams;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.report.AtomicReportWriter;

/** The launch snapshot, dynamically added classes, and the raw class versions last applied in this JVM. */
public final class ReloadState {

    private static final String HOLDER_DESCRIPTOR = Type.getDescriptor(GameTestHolder.class);

    private final Set<String> unloadable = new HashSet<>();
    private final Set<String> baselineHolders = new HashSet<>();
    private final Map<String, Path> baselineFiles = new HashMap<>();
    private final Map<String, byte[]> definedDynamic = new HashMap<>();
    private final Map<String, String> baselineShas = new HashMap<>();
    private final Map<String, String> currentShas;
    private final Set<String> redefinedClasses = new LinkedHashSet<>();
    private final Map<String, byte[]> stagedDynamic = new HashMap<>();

    public ReloadState(Path baselineDir) throws IOException {
        index(baselineDir.resolve("mod"));
        index(baselineDir.resolve("test"));
        currentShas = new HashMap<>(baselineShas);
    }

    private void index(Path root) throws IOException {
        if (!Files.isDirectory(root)) return;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                String path = root.relativize(file)
                    .toString()
                    .replace('\\', '/');
                if (!path.endsWith(".class")) continue;
                String name = binaryName(path);
                if (baselineFiles.put(name, file) != null) {
                    throw new IOException("Duplicate class in live baseline: " + name);
                }
                byte[] bytes = Files.readAllBytes(file);
                baselineShas.put(name, sha256(bytes));
                if (isHolder(bytes)) {
                    baselineHolders.add(name);
                }
            }
        }
    }

    static boolean isHolder(byte[] bytes) {
        final boolean[] found = { false };
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM5) {

            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                if (HOLDER_DESCRIPTOR.equals(descriptor)) found[0] = true;
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return found[0];
    }

    static String binaryName(String path) {
        return path.substring(0, path.length() - ".class".length())
            .replace('/', '.');
    }

    static String sha256(byte[] bytes) {
        return Hashing.sha256()
            .hashBytes(bytes)
            .toString();
    }

    boolean wasHolder(String name) {
        return baselineHolders.contains(name);
    }

    boolean containsBaselineFile(String name, Path file) {
        return file.equals(baselineFiles.get(name));
    }

    boolean isBaseline(String name) {
        return baselineFiles.containsKey(name);
    }

    boolean isKnown(String name) {
        return isBaseline(name) || definedDynamic.containsKey(name);
    }

    Set<String> definedDynamicNames() {
        return Collections.unmodifiableSet(definedDynamic.keySet());
    }

    public void markUnloadable(String name) {
        unloadable.add(name);
    }

    public boolean isUnloadable(String name) {
        return unloadable.contains(name);
    }

    public byte[] baselineBytes(String binaryName) throws IOException {
        byte[] dynamic = definedDynamic.get(binaryName);
        if (dynamic != null) return dynamic.clone();
        Path file = baselineFiles.get(binaryName);
        if (file == null) throw new IOException("Class absent from live baseline: " + binaryName);
        return Files.readAllBytes(file);
    }

    public String baselineSha(String binaryName) {
        return baselineShas.get(binaryName);
    }

    public String currentSha(String binaryName) {
        return currentShas.get(binaryName);
    }

    public Set<String> redefinedClasses() {
        return Collections.unmodifiableSet(redefinedClasses);
    }

    public int dynamicClassCount() {
        return stagedDynamic.size() + definedDynamic.size();
    }

    public boolean isDefinedDynamic(String name) {
        return definedDynamic.containsKey(name);
    }

    Set<String> stagedNames() {
        return Collections.unmodifiableSet(stagedDynamic.keySet());
    }

    byte[] stagedBytes(String name) {
        return stagedDynamic.get(name);
    }

    /** Publishes dynamic dependencies under the loader lock and restores them if the JVM rejects the batch. */
    public Optional<String> apply(Path directory, ClassPlan plan, Map<Class<?>, byte[]> replacements)
        throws IOException {
        Set<String> changed = new LinkedHashSet<>(
            plan.dynamicClasses()
                .keySet());
        changed.addAll(plan.removedDynamicClasses());
        if (changed.isEmpty()) {
            if (!replacements.isEmpty()) AgentBridge.redefine(replacements);
            return Optional.empty();
        }
        changed.forEach(AgentBridge::watch);
        URL url = Files.createDirectories(directory)
            .toUri()
            .toURL();
        LaunchClassLoader loader = Launch.classLoader;
        synchronized (loader) {
            for (String name : changed) {
                if (AgentBridge.definedBytes(name) != null) return Optional.of(name);
            }
            if (!Arrays.asList(loader.getURLs())
                .contains(url)) loader.addURL(url);
            Set<String> published = new LinkedHashSet<>();
            try {
                for (String name : changed) {
                    published.add(name);
                    publish(
                        directory,
                        loader,
                        name,
                        plan.dynamicClasses()
                            .get(name));
                }
                if (!replacements.isEmpty()) AgentBridge.redefine(replacements);
            } catch (IOException | RuntimeException | LinkageError failure) {
                for (String name : published) {
                    try {
                        publish(directory, loader, name, stagedDynamic.get(name));
                    } catch (IOException | RuntimeException rollback) {
                        failure.addSuppressed(rollback);
                    }
                }
                throw failure;
            }
            for (String name : changed) recordPublished(
                name,
                plan.dynamicClasses()
                    .get(name));
        }
        return Optional.empty();
    }

    /** Whether an older class on the runtime classpath would load in place of this dynamic class. */
    public static boolean isShadowed(ClassLoader loader, String name, byte[] bytes, Path directory) throws IOException {
        String resource = name.replace('.', '/') + ".class";
        URL existing = loader == null ? null : loader.getResource(resource);
        // Path URIs start with file:/// but class loader URLs with file:/, so compare URLs
        if (existing == null || existing.toExternalForm()
            .equals(
                directory.resolve(resource)
                    .toUri()
                    .toURL()
                    .toExternalForm()))
            return false;
        try (InputStream input = existing.openStream()) {
            return !Arrays.equals(bytes, ByteStreams.toByteArray(input));
        }
    }

    private static void publish(Path directory, LaunchClassLoader loader, String name, byte[] bytes)
        throws IOException {
        Path file = directory.resolve(name.replace('.', '/') + ".class");
        if (bytes == null) Files.deleteIfExists(file);
        else AtomicReportWriter.writeBytes(file, bytes);
        invalidateClassCaches(loader, name);
    }

    void recordPublished(String name, byte[] bytes) {
        if (bytes == null) stagedDynamic.remove(name);
        else stagedDynamic.put(name, bytes.clone());
    }

    private static void invalidateClassCaches(LaunchClassLoader loader, String binaryName) throws IOException {
        String resource = binaryName.replace('.', '/') + ".class";
        for (String fieldName : new String[] { "invalidClasses", "negativeResourceCache", "resourceCache" }) {
            try {
                Field field = LaunchClassLoader.class.getDeclaredField(fieldName);
                field.setAccessible(true);
                Object value = field.get(loader);
                Set<?> keys = value instanceof Map<?, ?>map ? map.keySet() : (Set<?>) value;
                keys.remove(binaryName);
                keys.remove(resource);
            } catch (ReflectiveOperationException failure) {
                throw new IOException("Cannot invalidate LaunchClassLoader." + fieldName, failure);
            }
        }
    }

    /** Freezes the raw version that the launch loader used for its first definition. */
    public void reconcileDynamic(Predicate<String> defined) {
        stagedDynamic.entrySet()
            .removeIf(entry -> {
                String name = entry.getKey();
                if (!defined.test(name)) return false;
                byte[] raw = entry.getValue();
                definedDynamic.put(name, raw);
                if (isHolder(raw)) baselineHolders.add(name);
                String sha = sha256(raw);
                baselineShas.put(name, sha);
                currentShas.put(name, sha);
                return true;
            });
    }

    /** Call only after the JVM accepts the entire batch, excluding any skipped classes. */
    public void commitApplied(Map<String, String> appliedShas) {
        currentShas.putAll(appliedShas);
        redefinedClasses.addAll(appliedShas.keySet());
    }
}
