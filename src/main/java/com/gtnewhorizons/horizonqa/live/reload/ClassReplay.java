package com.gtnewhorizons.horizonqa.live.reload;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.JarURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Manifest;

import net.minecraft.launchwrapper.IClassTransformer;
import net.minecraft.launchwrapper.LaunchClassLoader;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import com.github.bsideup.jabel.Desugar;

/** Caches replay decisions for a single immutable baseline and launch loader. */
public class ClassReplay {

    private final Map<String, FidelityVerdict> verdicts = new HashMap<>();

    @Desugar
    public record FidelityVerdict(boolean redefinable, String reason, byte[] replayedBaseline) {

        public byte[] replayedBaseline() {
            return replayedBaseline == null ? null : replayedBaseline.clone();
        }
    }

    public FidelityVerdict checkFidelity(String binaryName, byte[] baselineRaw, byte[] definedBytes,
        LaunchClassLoader loader) {
        return verdicts.computeIfAbsent(binaryName, name -> {
            if (definedBytes == null || definedBytes.length == 0) {
                return new FidelityVerdict(false, "No captured definition for " + name, null);
            }
            byte[] baseline = replay(name, baselineRaw, loader);
            if (!Arrays.equals(canonical(baseline), canonical(definedBytes))) {
                return new FidelityVerdict(false, "Replay differs from the loaded definition of " + name, baseline);
            }
            return new FidelityVerdict(true, null, baseline);
        });
    }

    /** Replays both passes while the caller holds the launch loader lock. */
    public static byte[] replay(String binaryName, byte[] rawBytes, LaunchClassLoader loader) {
        try {
            Field exceptions = LaunchClassLoader.class.getDeclaredField("transformerExceptions");
            exceptions.setAccessible(true);
            boolean transform = !excluded(binaryName, exceptions.get(loader));
            byte[] bytes = transform ? replay(binaryName, rawBytes, loader.getTransformers()) : rawBytes.clone();

            Field parentField;
            try {
                parentField = LaunchClassLoader.class.getDeclaredField("rfb$parent");
            } catch (NoSuchFieldException vanillaLaunchWrapper) {
                return bytes;
            }
            parentField.setAccessible(true);
            Object parent = parentField.get(loader);
            if (parent == null || excluded(
                binaryName,
                parent.getClass()
                    .getField("childDelegations")
                    .get(parent))) {
                return bytes;
            }
            ClassLoader bootstrap = parent.getClass()
                .getClassLoader();
            String pkg = "com.gtnewhorizons.retrofuturabootstrap.";
            return runRfbTransformers(
                loader,
                bootstrap.loadClass(pkg + "Main"),
                bootstrap.loadClass(pkg + "api.RfbClassTransformer$Context"),
                transform,
                binaryName,
                bytes);
        } catch (ReflectiveOperationException | IOException failure) {
            throw new IllegalStateException("Cannot replay launch transformers for " + binaryName, failure);
        }
    }

    private static boolean excluded(String name, Object prefixes) {
        for (Object prefix : (Collection<?>) prefixes) {
            if (name.startsWith((String) prefix)) return true;
        }
        return false;
    }

    static byte[] runRfbTransformers(LaunchClassLoader loader, Class<?> main, Class<?> contextType, boolean transform,
        String name, byte[] bytes) throws ReflectiveOperationException, IOException {
        URL resource = loader.findResource(name.replace('.', '/') + ".class");
        Manifest manifest = resource != null && resource.openConnection() instanceof JarURLConnection jar
            ? jar.getManifest()
            : null;
        Object context = contextType.getField(transform ? "LCL_WITH_TRANSFORMS" : "LCL_NO_TRANSFORMS")
            .get(null);
        Collection<?> transformers = (Collection<?>) main.getMethod("getRfbTransformers")
            .invoke(null);
        return (byte[]) loader.getClass()
            .getMethod("runRfbTransformers", Collection.class, contextType, Manifest.class, String.class, byte[].class)
            .invoke(loader, transformers, context, manifest, name, bytes);
    }

    public static byte[] replay(String binaryName, byte[] rawBytes, List<IClassTransformer> transformers) {
        byte[] bytes = rawBytes.clone();
        for (IClassTransformer transformer : transformers) {
            // Skip UniMixins' stateful proxy so its injections cause a fidelity mismatch
            String transformerName = transformer.getClass()
                .getName();
            if (!"org.spongepowered.asm.mixin.transformer.Proxy".equals(transformerName)) {
                bytes = transformer.transform(binaryName, binaryName, bytes);
            }
        }
        return bytes;
    }

    /** Normalizes metadata and constant pool layout for comparison only. Never load these bytes. */
    public static byte[] canonical(byte[] bytecode) {
        return canonical(bytecode, false);
    }

    /** Java 8 HotSpot permits adding and removing private static methods, including lambda bodies. */
    public static boolean schemaChanged(byte[] before, byte[] after) {
        return schemaChanged(before, after, "1.8".equals(System.getProperty("java.specification.version")));
    }

    static boolean schemaChanged(byte[] before, byte[] after, boolean allowPrivateStaticMethods) {
        return !schema(before, allowPrivateStaticMethods).equals(schema(after, allowPrivateStaticMethods));
    }

    private static Set<String> schema(byte[] bytes, boolean allowPrivateStaticMethods) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        Set<String> members = new HashSet<>();
        members.add(node.access + " " + node.superName + " " + node.interfaces);
        node.fields.forEach(field -> members.add("field " + field.access + " " + field.name + " " + field.desc));
        int privateStatic = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC;
        for (var method : node.methods) {
            if (allowPrivateStaticMethods && (method.access & privateStatic) == privateStatic) continue;
            members.add("method " + method.access + " " + method.name + method.desc);
        }
        return members;
    }

    public static boolean isSynthetic(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        if ((reader.getAccess() & Opcodes.ACC_SYNTHETIC) != 0) return true;
        ClassNode node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node.innerClasses.stream()
            .anyMatch(entry -> node.name.equals(entry.name) && (entry.access & Opcodes.ACC_SYNTHETIC) != 0);
    }

    public static boolean hasStaticInitializerChanged(byte[] beforeBytes, byte[] afterBytes) {
        return !Arrays.equals(canonical(beforeBytes, true), canonical(afterBytes, true));
    }

    private static byte[] canonical(byte[] bytecode, boolean initializerOnly) {
        ClassWriter writer = new ClassWriter(0);
        if (initializerOnly) {
            // Isolate the initializer's constant pool from all other members and class attributes
            writer.visit(Opcodes.V1_8, 0, "Initializer", null, "java/lang/Object", null);
        }
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM5, initializerOnly ? null : writer) {

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                String[] exceptions) {
                if (initializerOnly && !"<clinit>".equals(name)) {
                    return null;
                }
                MethodVisitor method = writer.visitMethod(access, name, descriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM5, method) {

                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        super.visitMaxs(0, 0);
                    }
                };
            }
        };
        new ClassReader(bytecode).accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return writer.toByteArray();
    }
}
