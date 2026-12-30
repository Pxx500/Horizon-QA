package com.gtnewhorizons.horizonqa.live.agent;

import java.io.File;
import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** Captures the bytes handed to the JVM after LaunchWrapper has transformed them. */
public final class LiveAgent {

    // The instrumentation handle and captured baseline live for the lifetime of the JVM
    private static final Set<String> WATCHED = ConcurrentHashMap.newKeySet();
    private static final Map<String, byte[]> DEFINED = new ConcurrentHashMap<>();
    private static volatile Instrumentation instrumentation;

    private LiveAgent() {}

    public static void premain(String args, Instrumentation inst) throws IOException {
        if (args != null && !args.isEmpty()) {
            Path root = Paths.get(args);
            index(root.resolve("mod"));
            index(root.resolve("test"));
        }

        inst.addTransformer(new ClassFileTransformer() {

            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> classBeingRedefined,
                ProtectionDomain domain, byte[] classfileBuffer) {
                if (classBeingRedefined == null && name != null && WATCHED.contains(name)) {
                    DEFINED.putIfAbsent(name, classfileBuffer.clone());
                }
                return null;
            }
        });
        instrumentation = inst;
    }

    private static void index(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(Files::isRegularFile)
                .map(path -> root.relativize(path).toString())
                .filter(name -> name.endsWith(".class"))
                .forEach(name -> WATCHED.add(name.substring(0, name.length() - ".class".length())
                    .replace(File.separatorChar, '/')));
        }
    }

    public static void watch(String name) {
        if (name != null) {
            WATCHED.add(name.replace('.', '/'));
        }
    }

    public static boolean isAttached() {
        return instrumentation != null;
    }

    public static boolean isRedefineClassesSupported() {
        return isAttached() && instrumentation.isRedefineClassesSupported();
    }

    public static byte[] definedBytes(String name) {
        byte[] bytes = DEFINED.get(name.replace('.', '/'));
        return bytes == null ? null : bytes.clone();
    }

    public static void redefine(Class<?>[] classes, byte[][] bytecodes)
        throws ClassNotFoundException, UnmodifiableClassException {
        if (classes.length != bytecodes.length) {
            throw new IllegalArgumentException("Expected one definition per class");
        }
        ClassDefinition[] definitions = new ClassDefinition[classes.length];
        for (int i = 0; i < classes.length; i++) {
            definitions[i] = new ClassDefinition(classes[i], bytecodes[i]);
        }
        instrumentation.redefineClasses(definitions);
    }
}
