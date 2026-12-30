package com.gtnewhorizons.horizonqa.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import com.google.common.io.ByteStreams;
import com.gtnewhorizons.horizonqa.HorizonQAProperties.SelectorType;
import com.gtnewhorizons.horizonqa.HorizonQAProperties.TestSelector;
import com.gtnewhorizons.horizonqa.api.GameTestArguments;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.annotation.AfterBatch;
import com.gtnewhorizons.horizonqa.api.annotation.BeforeBatch;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.api.annotation.MethodSource;

import cpw.mods.fml.common.discovery.ASMDataTable;

public class GameTestRegistryOverlayTest {

    private static final ClassLoader LOADER = GameTestRegistryOverlayTest.class.getClassLoader();
    private static final String SHARED = "suite:Tests.shared";

    @Test
    public void sameNameReplacementUpdatesTestsAndBothHooksWithoutMutatingStartup() throws Exception {
        GameTestCatalog startup = startup(Tests.class);
        Map<String, byte[]> staged = renamedBytes(Tests.class);
        ClassLoader loader = inMemoryLoader(staged);
        String name = Tests.class.getName();
        GameTestCatalog merged = GameTestRegistry.discoverLive(
            startup,
            Collections.singleton(name),
            Collections.singletonMap(name, staged.get(name)),
            loader,
            mod -> true,
            false);

        assertFalse(hasErrors(merged));
        assertEquals(Arrays.asList("suite:Tests.newCase", SHARED), merged.testIds());
        Class<?> replacement = loader.loadClass(name);
        assertSame(replacement, sharedHolder(merged));
        assertEquals(
            Collections.singletonList(replacement.getMethod("newBefore")),
            merged.batchHooks("group")
                .beforeMethods());
        assertEquals(
            Collections.singletonList(replacement.getMethod("newAfter")),
            merged.batchHooks("group")
                .afterMethods());
        assertEquals(Arrays.asList("suite:Tests.oldCase", SHARED), startup.testIds());
        assertSame(Tests.class, sharedHolder(startup));
        assertEquals(
            Collections.singletonList(Tests.class.getMethod("oldBefore")),
            startup.batchHooks("group")
                .beforeMethods());
        assertEquals(
            Collections.singletonList(Tests.class.getMethod("oldAfter")),
            startup.batchHooks("group")
                .afterMethods());
    }

    @Test
    public void deletionDropsHooksTestsAndDiagnosticsAndRestoresSurvivingDuplicate() throws IOException {
        GameTestCatalog startup = startup(Tests.class, Invalid.class, Other.Tests.class);
        assertTrue(hasErrors(startup));
        assertNull(startup.findTest(SHARED));
        assertEquals(
            1,
            startup.diagnostics()
                .invalidTests()
                .size());
        assertEquals(
            1,
            startup.diagnostics()
                .invalidHooks()
                .size());
        GameTestCatalog merged = overlay(
            startup,
            new HashSet<>(Arrays.asList(Tests.class.getName(), Invalid.class.getName())));
        assertFalse(hasErrors(merged));
        assertEquals(Collections.singletonList(SHARED), merged.testIds());
        assertSame(Other.Tests.class, sharedHolder(merged));
        assertTrue(
            merged.batchHooks("group")
                .beforeMethods()
                .isEmpty());
        assertTrue(
            merged.batchHooks("group")
                .afterMethods()
                .isEmpty());
        assertTrue(hasErrors(startup));
    }

    @Test
    public void rejectsCollisionsAcrossStartupAndOverlayOrWithinOverlay() throws IOException {
        GameTestCatalog startup = startup(Tests.class);
        GameTestCatalog mixed = overlay(startup, Collections.emptySet(), Other.Tests.class);
        GameTestCatalog both = overlay(GameTestCatalog.empty(), Collections.emptySet(), Tests.class, Other.Tests.class);
        for (GameTestCatalog catalog : Arrays.asList(mixed, both)) {
            assertTrue(hasErrors(catalog));
            assertEquals(Collections.singletonList("suite:Tests.oldCase"), catalog.testIds());
            assertEquals(
                SHARED,
                catalog.diagnostics()
                    .duplicateIds()
                    .get(0)
                    .testId());
            assertEquals(
                "DUPLICATE_TEST_ID",
                catalog.diagnostics()
                    .issues()
                    .get(0)
                    .kind());
            assertEquals(
                2,
                catalog.diagnostics()
                    .duplicateIds()
                    .get(0)
                    .methods()
                    .size());
        }
        assertFalse(hasErrors(startup));
    }

    @Test
    public void addsParameterizedTestsWithTemplateAndHooksAndKeepsResolvedRows() throws IOException {
        GameTestCatalog added = overlay(GameTestCatalog.empty(), Collections.emptySet(), Matrix.class);
        assertFalse(hasErrors(added));
        assertEquals(Arrays.asList("suite:Matrix.oldRow[a]", "suite:Matrix.oldRow[b]"), added.testIds());
        assertEquals(
            "suite:fixtures/cell",
            added.tests()
                .get(0)
                .getTemplateName());
        assertEquals(
            1,
            added.batchHooks("group")
                .beforeMethods()
                .size());
        assertEquals(
            1,
            added.batchHooks("group")
                .afterMethods()
                .size());
        GameTestCatalog next = overlay(startup(Matrix.class), Collections.emptySet(), Tests.class);
        assertFalse(hasErrors(next));
        assertNotNull(next.findTest("suite:Matrix.oldRow[a]"));
        assertNotNull(next.findTest(SHARED));
    }

    @Test
    public void overlayDiscoveryRefreshesSurvivingStartupProviders() {
        try {
            GameTestCatalog startup = startup(Dynamic.class, Tests.class);
            assertEquals(1, Dynamic.calls);
            GameTestCatalog refreshed = GameTestRegistry
                .discoverLive(startup, Collections.emptySet(), Collections.emptyMap());
            assertEquals(2, Dynamic.calls);
            assertNotNull(refreshed.findTest("suite:Dynamic.row[v2]"));
            assertNull(refreshed.findTest("suite:Dynamic.row[v1]"));
            assertNotNull(startup.findTest("suite:Dynamic.row[v1]"));
            assertNotNull(refreshed.findTest(SHARED));
        } finally {
            Dynamic.calls = 0;
        }
    }

    @GameTestHolder("suite")
    public static class Dynamic {

        static int calls;

        @GameTest
        @MethodSource("rows")
        public static void row(GameTestHelper helper, int value) {
            helper.assertEquals(calls, value, "Current provider invocation");
            helper.succeed();
        }

        public static List<GameTestArguments> rows() {
            calls++;
            return Collections.singletonList(GameTestArguments.named("v" + calls, calls));
        }
    }

    @Test
    public void liveDiscoveryGatesStagedHoldersBeforeLinking() throws IOException {
        Map<String, byte[]> holders = new LinkedHashMap<>();
        holders.put(Matrix.class.getName(), classBytes(Matrix.class));
        holders.put(Screens.class.getName(), classBytes(Screens.class));
        ClassLoader guard = new ClassLoader(LOADER) {

            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (holders.containsKey(name)) throw new AssertionError("Linked gated holder " + name);
                return super.loadClass(name, resolve);
            }
        };
        GameTestCatalog catalog = GameTestRegistry
            .discoverLive(GameTestCatalog.empty(), Collections.emptySet(), holders, guard, mod -> false, false);
        assertFalse(hasErrors(catalog));
        assertEquals("CLIENT_ONLY_TEST_SELECTION", selectionIssue(catalog));
        GameTestDefinition skipped = catalog.findTest("suite:Matrix.oldRow");
        assertNotNull(skipped);
        assertEquals("Required mod is not loaded: optional", skipped.getDiscoverySkipReason());
    }

    @Test
    public void missingModSkipsFamilyAndHooksUsingStagedMetadata() throws Exception {
        Map<String, byte[]> staged = renamedBytes(Matrix.class);
        GameTestCatalog catalog = GameTestRegistry.discoverLive(
            GameTestCatalog.empty(),
            Collections.emptySet(),
            Collections.singletonMap(Matrix.class.getName(), staged.get(Matrix.class.getName())),
            LOADER,
            mod -> false,
            false);
        assertFalse(hasErrors(catalog));
        assertTrue(
            catalog.batchHooks("group")
                .beforeMethods()
                .isEmpty());
        assertTrue(
            catalog.batchHooks("group")
                .afterMethods()
                .isEmpty());
        assertEquals(Collections.singletonList("suite:Matrix.newRow"), catalog.testIds());
        GameTestDefinition skipped = catalog.tests()
            .get(0);
        assertTrue(skipped.isUnresolvedCaseFamily());
        assertEquals("Required mod is not loaded: optional", skipped.getDiscoverySkipReason());
        assertEquals("suite:fixtures/cell", skipped.getTemplateName());
        assertNull(skipped.getMethod());
    }

    @Test
    public void removingOneMissingModHolderRestoresTheSkippedFamilyOfTheOther() {
        ASMDataTable table = new ASMDataTable();
        String removed = "first.Matrix";
        String retained = "other.Matrix";
        for (String name : Arrays.asList(removed, retained)) {
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("value", "suite");
            metadata.put("requiredMods", Collections.singletonList("absent"));
            table.addASMData(null, GameTestHolder.class.getName(), name, name, metadata);
            table.addASMData(null, GameTest.class.getName(), name, "row()V", Collections.emptyMap());
            table.addASMData(null, MethodSource.class.getName(), name, "row()V", Collections.emptyMap());
        }
        GameTestCatalog startup = GameTestRegistry.discoverTests(table, mod -> false, false);
        assertTrue(
            startup.tests()
                .isEmpty());
        assertEquals(
            1,
            startup.diagnostics()
                .duplicateIds()
                .size());
        GameTestCatalog merged = GameTestRegistry
            .discoverLive(startup, Collections.singleton(removed), Collections.emptyMap(), LOADER, mod -> false, false);
        assertFalse(hasErrors(merged));
        GameTestDefinition family = merged.findTest("suite:Matrix.row");
        assertNotNull(family);
        assertTrue(family.isUnresolvedCaseFamily());
        assertEquals(retained, family.getHolderClassName());
        assertEquals("Required mod is not loaded: absent", family.getDiscoverySkipReason());
    }

    @Test
    public void clientOnlySelectorsFollowBothStartupAndOverlayHolders() throws IOException {
        String name = Screens.class.getName();
        ASMDataTable table = new ASMDataTable();
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("value", "suite");
        metadata.put("clientOnly", true);
        table.addASMData(null, GameTestHolder.class.getName(), name, name, metadata);
        table.addASMData(null, GameTest.class.getName(), name, "open()V", Collections.emptyMap());
        GameTestCatalog startup = GameTestRegistry.discoverTests(table, mod -> true, false);
        GameTestCatalog server = overlay(GameTestCatalog.empty(), Collections.emptySet(), Screens.class);
        assertFalse(hasErrors(startup));
        assertFalse(hasErrors(server));
        assertEquals("CLIENT_ONLY_TEST_SELECTION", selectionIssue(overlay(startup, Collections.emptySet())));
        assertEquals("CLIENT_ONLY_TEST_SELECTION", selectionIssue(server));
        assertEquals("UNMATCHED_SELECTOR", selectionIssue(overlay(startup, Collections.singleton(name))));
        GameTestCatalog client = GameTestRegistry.discoverLive(
            startup,
            Collections.singleton(name),
            Collections.singletonMap(name, classBytes(Screens.class)),
            LOADER,
            mod -> true,
            true);
        assertEquals(Collections.singletonList("suite:Screens.open"), client.testIds());
    }

    @Test
    public void reportsMissingAndUnlinkableHoldersAndPreservesUnrelatedErrors() throws IOException {
        ClassLoader broken = new ClassLoader(LOADER) {

            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if ("broken.Holder".equals(name)) throw new NoClassDefFoundError("unavailable dependency");
                return super.loadClass(name, resolve);
            }
        };
        Map<String, byte[]> holders = new LinkedHashMap<>();
        ClassNode node = new ClassNode();
        new ClassReader(classBytes(Tests.class)).accept(node, 0);
        node.name = "broken/Holder";
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        holders.put("broken.Holder", writer.toByteArray());
        holders.put("missing.Holder", null);
        holders.put(Invalid.class.getName(), classBytes(Invalid.class));
        GameTestCatalog catalog = GameTestRegistry
            .discoverLive(GameTestCatalog.empty(), Collections.emptySet(), holders, broken, mod -> true, false);
        assertTrue(hasErrors(catalog));
        assertEquals(
            1,
            catalog.diagnostics()
                .invalidTests()
                .size());
        assertEquals(
            1,
            catalog.diagnostics()
                .invalidHooks()
                .size());
        assertEquals(
            4,
            catalog.diagnostics()
                .issues()
                .size());
        assertTrue(
            catalog.diagnostics()
                .issues()
                .stream()
                .anyMatch(
                    issue -> issue.message()
                        .contains("unavailable dependency")));
        assertTrue(
            catalog.diagnostics()
                .issues()
                .stream()
                .anyMatch(
                    issue -> issue.message()
                        .contains("Missing holder bytecode")));
        ASMDataTable startupTable = new ASMDataTable();
        for (String name : Arrays.asList("missing.Holder", Invalid.class.getName())) {
            startupTable.addASMData(null, GameTestHolder.class.getName(), name, name, Collections.emptyMap());
        }
        GameTestCatalog startup = GameTestRegistry.discoverTests(startupTable, mod -> true, false);
        GameTestCatalog retained = overlay(startup, Collections.singleton(Invalid.class.getName()));
        assertEquals(
            1,
            retained.diagnostics()
                .issues()
                .size());
        assertEquals(
            "discovery:holderLoad:missing.Holder",
            retained.diagnostics()
                .issues()
                .get(0)
                .id());
        assertFalse(
            hasErrors(overlay(startup, new HashSet<>(Arrays.asList(Invalid.class.getName(), "missing.Holder")))));
    }

    private static Class<?> sharedHolder(GameTestCatalog catalog) {
        GameTestDefinition shared = catalog.findTest(SHARED);
        assertNotNull(shared);
        assertNotNull(shared.getMethod());
        return shared.getMethod()
            .getDeclaringClass();
    }

    private static String selectionIssue(GameTestCatalog catalog) {
        return catalog
            .select(
                false,
                Collections.singletonList(new TestSelector(SelectorType.TEST_ID_PREFIX, "suite:Screens.open")))
            .infrastructureIssues()
            .get(0)
            .kind();
    }

    private static GameTestCatalog startup(Class<?>... holders) {
        ASMDataTable table = new ASMDataTable();
        for (Class<?> holder : holders) {
            String name = holder.getName();
            table.addASMData(null, GameTestHolder.class.getName(), name, name, Collections.emptyMap());
        }
        return GameTestRegistry.discoverTests(table, mod -> true, false);
    }

    private static GameTestCatalog overlay(GameTestCatalog startup, Set<String> removed, Class<?>... added)
        throws IOException {
        Map<String, byte[]> holders = new LinkedHashMap<>();
        for (Class<?> holder : added) holders.put(holder.getName(), classBytes(holder));
        return GameTestRegistry.discoverLive(startup, removed, holders, LOADER, mod -> true, false);
    }

    private static Map<String, byte[]> renamedBytes(Class<?> type) throws IOException {
        ClassNode node = new ClassNode();
        new ClassReader(classBytes(type)).accept(node, 0);
        for (MethodNode method : node.methods) {
            if (method.name.startsWith("old")) method.name = "new" + method.name.substring(3);
        }
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        Map<String, byte[]> classes = new HashMap<>();
        classes.put(type.getName(), writer.toByteArray());
        classes.put(GameTestRegistryOverlayTest.class.getName(), classBytes(GameTestRegistryOverlayTest.class));
        return classes;
    }

    private static ClassLoader inMemoryLoader(Map<String, byte[]> classes) {
        return new ClassLoader(LOADER) {

            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] bytes = classes.get(name);
                if (bytes == null) return super.loadClass(name, resolve);
                Class<?> existing = findLoadedClass(name);
                if (existing == null) existing = defineClass(name, bytes, 0, bytes.length);
                if (resolve) resolveClass(existing);
                return existing;
            }
        };
    }

    private static byte[] classBytes(Class<?> type) throws IOException {
        String path = type.getName()
            .replace('.', '/') + ".class";
        try (InputStream bytes = LOADER.getResourceAsStream(path)) {
            assertNotNull(path, bytes);
            return ByteStreams.toByteArray(bytes);
        }
    }

    @GameTestHolder("suite")
    public static class Tests {

        @GameTest
        public static void oldCase(GameTestHelper helper) {}

        @GameTest
        public static void shared(GameTestHelper helper) {}

        @BeforeBatch("group")
        public static void oldBefore() {}

        @AfterBatch("group")
        public static void oldAfter() {}
    }

    public static class Other {

        @GameTestHolder("suite")
        public static class Tests {

            @GameTest
            public static void shared(GameTestHelper helper) {}
        }
    }

    @GameTestHolder("suite")
    public static class Invalid {

        @GameTest
        public static void invalid() {}

        @BeforeBatch("group")
        public static void badHook(int argument) {}
    }

    @GameTestHolder(value = "suite", templatePrefix = "fixtures", requiredMods = "optional")
    public static class Matrix {

        @GameTest(template = "cell", batch = "group")
        @MethodSource("rows")
        public static void oldRow(GameTestHelper helper, int value) {}

        public static List<GameTestArguments> rows() {
            return Arrays.asList(GameTestArguments.named("a", 1), GameTestArguments.named("b", 2));
        }

        @BeforeBatch("group")
        public static void before() {}

        @AfterBatch("group")
        public static void after() {}
    }

    @GameTestHolder(value = "suite", clientOnly = true)
    public static class Screens {

        @GameTest
        public static void open(GameTestHelper helper) {}
    }

    private static boolean hasErrors(GameTestCatalog catalog) {
        GameTestCatalog.DiscoveryDiagnostics diagnostics = catalog.diagnostics();
        return !diagnostics.invalidTests()
            .isEmpty()
            || !diagnostics.invalidHooks()
                .isEmpty()
            || !diagnostics.duplicateIds()
                .isEmpty()
            || !diagnostics.issues()
                .isEmpty();
    }
}
