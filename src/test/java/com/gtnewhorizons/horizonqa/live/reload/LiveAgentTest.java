package com.gtnewhorizons.horizonqa.live.reload;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import org.hamcrest.Matcher;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import com.google.common.collect.ImmutableMap;

public class LiveAgentTest {

    @Rule
    public final TemporaryFolder baseline = new TemporaryFolder();

    @Test
    public void missingAgentIsOptional() {
        assertFalse(AgentBridge.isAttached());
        assertFalse(AgentBridge.isRedefineClassesSupported());
        assertNull(AgentBridge.definedBytes("sample.First"));
    }

    @Test
    public void watchesBothBaselineRootsAndRedefinesAtomically() throws Exception {
        baseline.newFolder("mod", "sample");
        baseline.newFolder("test", "sample");
        baseline.newFile("mod/sample/First.class");
        baseline.newFile("test/sample/Second.class");
        baseline.newFolder("sample");
        baseline.newFile("sample/Other.class");
        fork(
            baseline.getRoot()
                .getAbsolutePath());
    }

    private static void fork(String watch) throws Exception {
        String classpath = String.join(
            File.pathSeparator,
            location(Probe.class),
            location(AgentBridge.class),
            location(ClassWriter.class),
            location(ClassNode.class),
            location(ImmutableMap.class),
            location(Assert.class),
            location(Matcher.class));
        Process child = new ProcessBuilder(
            new File(System.getProperty("java.home"), "bin/java").getPath(),
            "-javaagent:" + System.getProperty("horizonqa.test.agentJar") + "=" + watch,
            "-cp",
            classpath,
            Probe.class.getName()).inheritIO()
                .start();
        try {
            assertTrue("Agent probe timed out", child.waitFor(30, TimeUnit.SECONDS));
            assertEquals("Agent probe failed", 0, child.exitValue());
        } finally {
            child.destroyForcibly();
        }
    }

    private static String location(Class<?> type) throws URISyntaxException {
        return new File(
            type.getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI()).getPath();
    }

    public static final class LambdaEdit {

        public static int value() {
            IntSupplier supplier = () -> 42;
            return supplier.getAsInt();
        }
    }

    /** Runs outside the Gradle worker so the agent sees the definitions before any test instrumentation. */
    public static final class Probe extends ClassLoader {

        public static void main(String[] args) throws Exception {
            assertTrue(AgentBridge.isAttached());
            assertTrue(AgentBridge.isRedefineClassesSupported());
            Probe loader = new Probe();
            if ("1.8".equals(System.getProperty("java.specification.version"))) loader.redefineLambda();
            byte[] original = definition("sample.First", 1, false);
            Class<?> first = loader.define("sample.First", original);
            Class<?> second = loader.define("sample.Second", definition("sample.Second", 2, false));
            loader.define("sample.Other", definition("sample.Other", 3, false));
            assertNull(AgentBridge.definedBytes("sample.Other"));
            assertArrayEquals(original, AgentBridge.definedBytes("sample.First"));
            assertArrayEquals(definition("sample.Second", 2, false), AgentBridge.definedBytes("sample.Second"));
            AgentBridge.watch("sample.Dynamic");
            byte[] dynamicOriginal = definition("sample.Dynamic", 4, false);
            Class<?> dynamic = loader.define("sample.Dynamic", dynamicOriginal);
            assertArrayEquals(dynamicOriginal, AgentBridge.definedBytes("sample.Dynamic"));
            assertEquals(4, value(dynamic));
            byte[] copy = AgentBridge.definedBytes("sample/First");
            assertNotNull(copy);
            copy[0] = 0;
            assertArrayEquals(original, AgentBridge.definedBytes("sample.First"));
            assertEquals(1, value(first));
            assertEquals(2, value(second));

            Map<Class<?>, byte[]> batch = new LinkedHashMap<>();
            batch.put(first, definition(first.getName(), 10, false));
            batch.put(second, definition(second.getName(), 20, false));
            batch.put(dynamic, definition(dynamic.getName(), 40, false));
            AgentBridge.redefine(batch);
            assertEquals(10, value(first));
            assertEquals(20, value(second));
            assertEquals(40, value(dynamic));
            assertArrayEquals(original, AgentBridge.definedBytes("sample.First"));
            assertArrayEquals(dynamicOriginal, AgentBridge.definedBytes("sample.Dynamic"));

            batch.put(first, definition(first.getName(), 11, false));
            batch.put(second, definition("sample.WrongTarget", 21, false));
            IllegalArgumentException mismatch = assertThrows(
                IllegalArgumentException.class,
                () -> AgentBridge.redefine(batch));
            assertTrue(
                mismatch.getMessage()
                    .contains("sample.WrongTarget"));
            assertEquals(10, value(first));
            assertEquals(20, value(second));

            batch.put(second, definition(second.getName(), 21, true));
            assertThrows(UnsupportedOperationException.class, () -> AgentBridge.redefine(batch));
            assertEquals(10, value(first));
            assertEquals(20, value(second));
        }

        private void redefineLambda() throws Exception {
            String name = LambdaEdit.class.getName();
            ClassNode edit = new ClassNode();
            new ClassReader(name).accept(edit, 0);
            // Match the flags and constructor-free shape emitted by definition()
            edit.access = Opcodes.ACC_PUBLIC;
            edit.methods.removeIf(method -> "<init>".equals(method.name));
            ClassWriter writer = new ClassWriter(0);
            edit.accept(writer);
            byte[] before = definition(name, 1, false);
            byte[] after = writer.toByteArray();
            Class<?> type = define(name, before);
            assertEquals(1, value(type));
            assertFalse(ClassReplay.schemaChanged(before, after));
            edit.methods.stream()
                .filter(method -> method.name.startsWith("lambda$"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing compiled lambda body")).access = Opcodes.ACC_STATIC;
            ClassWriter nonPrivate = new ClassWriter(0);
            edit.accept(nonPrivate);
            byte[] unsupported = nonPrivate.toByteArray();
            assertTrue(ClassReplay.schemaChanged(before, unsupported));
            assertThrows(
                UnsupportedOperationException.class,
                () -> AgentBridge.redefine(ImmutableMap.of(type, unsupported)));
            AgentBridge.redefine(ImmutableMap.of(type, after));
            assertEquals(42, value(type));
            AgentBridge.redefine(ImmutableMap.of(type, before));
            assertEquals(1, value(type));
        }

        private Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }

        private static int value(Class<?> type) throws ReflectiveOperationException {
            return (int) type.getMethod("value")
                .invoke(null);
        }

        private static byte[] definition(String name, int value, boolean addField) {
            ClassWriter writer = new ClassWriter(0);
            writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
            if (addField) {
                writer.visitField(Opcodes.ACC_PUBLIC, "extra", "I", null, null)
                    .visitEnd();
            }
            MethodVisitor method = writer
                .visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "value", "()I", null, null);
            method.visitCode();
            method.visitLdcInsn(value);
            method.visitInsn(Opcodes.IRETURN);
            method.visitMaxs(1, 0);
            method.visitEnd();
            writer.visitEnd();
            return writer.toByteArray();
        }
    }
}
