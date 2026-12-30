package com.gtnewhorizons.horizonqa.live.reload;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.net.URL;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.jar.Manifest;

import net.minecraft.launchwrapper.IClassTransformer;
import net.minecraft.launchwrapper.LaunchClassLoader;

import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;

import com.gtnewhorizons.horizonqa.live.reload.ClassReplay.FidelityVerdict;

public class ClassReplayTest {

    private static final String NAME = "sample.Subject";

    @Test
    public void standardRedefinitionAllowsBodyEditsButRejectsAddedFields() {
        byte[] before = subject(1, 2, false);
        assertFalse(ClassReplay.schemaChanged(before, subject(2, 3, true)));
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(before).accept(writer, 0);
        writer.visitField(Opcodes.ACC_PRIVATE, "extra", "I", null, null)
            .visitEnd();
        assertTrue(ClassReplay.schemaChanged(before, writer.toByteArray()));
    }

    @Test
    public void onlyJava8AllowsAddingAndRemovingPrivateStaticLambdaBodies() {
        byte[] before = subject(1, null, false);
        byte[] lambda = addMethod(before, Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC);
        assertFalse(ClassReplay.schemaChanged(before, lambda, true));
        assertFalse(ClassReplay.schemaChanged(lambda, before, true));
        assertTrue(ClassReplay.schemaChanged(before, lambda, false));
        assertTrue(ClassReplay.schemaChanged(before, addMethod(before, Opcodes.ACC_STATIC), true));
        assertTrue(ClassReplay.schemaChanged(before, addMethod(before, Opcodes.ACC_PRIVATE), true));
        assertEquals(
            !"1.8".equals(System.getProperty("java.specification.version")),
            ClassReplay.schemaChanged(before, lambda));
    }

    private static byte[] addMethod(byte[] before, int access) {
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(before).accept(writer, 0);
        MethodVisitor method = writer.visitMethod(access, "lambda$run$0", "()V", null, null);
        method.visitCode();
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 1);
        method.visitEnd();
        return writer.toByteArray();
    }

    @Test
    public void canonicalIgnoresDebugFramesAndMaxima() {
        byte[] plain = subject(1, 2, false);
        byte[] annotated = subject(1, 2, true);
        assertFalse(Arrays.equals(plain, annotated));
        assertArrayEquals(ClassReplay.canonical(plain), ClassReplay.canonical(annotated));
        assertFalse(ClassReplay.hasStaticInitializerChanged(plain, annotated));
    }

    @Test
    public void reserializationPreservesFidelityAndVerdictIsCachedPerInstance() {
        byte[] raw = subject(1, 2, true);
        IClassTransformer rewrite = (name, mapped, bytes) -> {
            ClassWriter writer = new ClassWriter(0);
            new ClassReader(bytes).accept(writer, ClassReader.SKIP_DEBUG);
            return writer.toByteArray();
        };
        ClassReplay replay = new ClassReplay();
        FidelityVerdict verdict = replay.checkFidelity(NAME, raw, raw, loader(rewrite));
        assertTrue(verdict.reason(), verdict.redefinable());
        assertFalse(Arrays.equals(raw, verdict.replayedBaseline()));
        assertSame(verdict, replay.checkFidelity(NAME, raw, null, loader()));
        assertFalse(
            new ClassReplay().checkFidelity(NAME, raw, null, loader())
                .redefinable());
        assertFalse(
            replay.checkFidelity("sample.Other", raw, new byte[0], loader())
                .redefinable());
    }

    @Test
    public void deterministicTransformersReplayInOrderWithoutMutatingTheBaseline() {
        byte[] raw = subject(1, 2, false);
        byte[] injected = inject(raw);
        IClassTransformer first = (name, mapped, bytes) -> {
            assertEquals(NAME, name);
            assertEquals(NAME, mapped);
            byte[] result = inject(bytes);
            bytes[0] = 0;
            return result;
        };
        IClassTransformer second = (name, mapped, bytes) -> {
            assertArrayEquals(injected, bytes);
            return inject(bytes);
        };
        byte[] defined = inject(injected);
        FidelityVerdict verdict = new ClassReplay().checkFidelity(NAME, raw, defined, loader(first, second));
        assertTrue(verdict.reason(), verdict.redefinable());
        assertArrayEquals(defined, verdict.replayedBaseline());
        verdict.replayedBaseline()[0] = 0;
        assertArrayEquals(defined, verdict.replayedBaseline());
        assertArrayEquals(subject(1, 2, false), raw);
    }

    @Test
    public void skipsMixinProxyAndRejectsItsUnreproducibleInjection() throws ReflectiveOperationException {
        byte[] raw = subject(1, 2, false);
        IClassTransformer proxy = new ProxyLoader().createProxy();
        byte[] defined = proxy.transform(NAME, NAME, raw);

        FidelityVerdict verdict = new ClassReplay().checkFidelity(NAME, raw, defined, loader(proxy));
        assertFalse(verdict.redefinable());
        assertNotNull(verdict.reason());
        assertArrayEquals(raw, verdict.replayedBaseline());
    }

    @Test
    public void comparesOnlyTheStaticInitializerIncludingItsPresence() {
        byte[] before = subject(1, 2, false);
        assertFalse(ClassReplay.hasStaticInitializerChanged(before, subject(3, 2, false)));
        assertTrue(ClassReplay.hasStaticInitializerChanged(before, subject(1, 4, false)));
        byte[] noInitializer = subject(1, null, false);
        assertTrue(ClassReplay.hasStaticInitializerChanged(before, noInitializer));
        assertTrue(ClassReplay.hasStaticInitializerChanged(noInitializer, before));
        assertFalse(ClassReplay.hasStaticInitializerChanged(noInitializer, subject(2, null, false)));
    }

    @Test
    public void launchExclusionsSkipTheFirstPass() {
        LaunchClassLoader loader = loader(new Injector());
        loader.addTransformerExclusion("sample.");
        byte[] raw = subject(1, 2, false);
        assertArrayEquals(raw, ClassReplay.replay(NAME, raw, loader));
    }

    @Test
    public void reflectiveRfbPassReceivesLaunchContextAndTransformedInput() throws Exception {
        byte[] raw = subject(1, 2, false);
        try (RfbLoader loader = new RfbLoader()) {
            for (boolean transform : new boolean[] { true, false }) {
                byte[] input = transform ? inject(raw) : raw;
                byte[] result = ClassReplay
                    .runRfbTransformers(loader, RfbLoader.class, Context.class, transform, NAME, input);
                assertEquals(transform ? Context.LCL_WITH_TRANSFORMS : Context.LCL_NO_TRANSFORMS, loader.context);
                assertArrayEquals(inject(input), result);
            }
        }
    }

    public enum Context {
        LCL_WITH_TRANSFORMS,
        LCL_NO_TRANSFORMS
    }

    public static final class RfbLoader extends LaunchClassLoader {

        Context context;

        RfbLoader() {
            super(new URL[0]);
        }

        public static List<String> getRfbTransformers() {
            return Collections.singletonList("uuid");
        }

        public byte[] runRfbTransformers(Collection<?> transformers, Context context, Manifest manifest, String name,
            byte[] bytes) {
            assertEquals(NAME, name);
            assertEquals(getRfbTransformers(), transformers);
            assertNull(manifest);
            this.context = context;
            return inject(bytes);
        }
    }

    private static LaunchClassLoader loader(IClassTransformer... transformers) {
        return new LaunchClassLoader(new URL[0]) {

            @Override
            public List<IClassTransformer> getTransformers() {
                return Arrays.asList(transformers);
            }
        };
    }

    private static byte[] subject(int value, Integer initializer, boolean metadata) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, NAME.replace('.', '/'), null, "java/lang/Object", null);
        if (metadata) {
            writer.visitSource("Subject.java", null);
        }
        method(writer, "run", value, metadata);
        if (initializer != null) {
            method(writer, "<clinit>", initializer, metadata);
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void method(ClassWriter writer, String name, int value, boolean metadata) {
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_STATIC, name, "()V", null, null);
        method.visitCode();
        method.visitInsn(Opcodes.NOP);
        if (metadata) {
            Label label = new Label();
            method.visitLabel(label);
            method.visitLineNumber(42, label);
            method.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        }
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.POP);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(metadata ? 3 : 1, metadata ? 2 : 0);
        method.visitEnd();
    }

    private static byte[] inject(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        node.methods.get(0).instructions.insert(new InsnNode(Opcodes.NOP));
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    public static class Injector implements IClassTransformer {

        @Override
        public byte[] transform(String name, String mapped, byte[] bytes) {
            return inject(bytes);
        }
    }

    // Use UniMixins' proxy name in an isolated loader to avoid initializing Mixin
    private static final class ProxyLoader extends ClassLoader {

        ProxyLoader() {
            super(Injector.class.getClassLoader());
        }

        IClassTransformer createProxy() throws ReflectiveOperationException {
            String parent = Type.getInternalName(Injector.class);
            ClassWriter writer = new ClassWriter(0);
            writer.visit(
                Opcodes.V1_8,
                Opcodes.ACC_PUBLIC,
                "org/spongepowered/asm/mixin/transformer/Proxy",
                null,
                parent,
                null);
            MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
            constructor.visitCode();
            constructor.visitVarInsn(Opcodes.ALOAD, 0);
            constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, parent, "<init>", "()V", false);
            constructor.visitInsn(Opcodes.RETURN);
            constructor.visitMaxs(1, 1);
            constructor.visitEnd();
            writer.visitEnd();
            byte[] bytes = writer.toByteArray();
            return (IClassTransformer) defineClass(null, bytes, 0, bytes.length).getDeclaredConstructor()
                .newInstance();
        }
    }
}
