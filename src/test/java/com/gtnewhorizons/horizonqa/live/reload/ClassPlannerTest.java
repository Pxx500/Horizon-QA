package com.gtnewhorizons.horizonqa.live.reload;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

import net.minecraft.launchwrapper.Launch;
import net.minecraft.launchwrapper.LaunchClassLoader;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;

public class ClassPlannerTest {

    private static final String HOLDER = Type.getDescriptor(GameTestHolder.class);

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Path baseline;
    private Path stage;
    private ReloadState state;

    @Before
    public void setUp() throws Exception {
        baseline = folder.newFolder("baseline")
            .toPath();
        stage = folder.newFolder("stage")
            .toPath();
        write(baseline, "mod/a/ModItem.class", clazz("a.ModItem", 1, false));
        write(baseline, "test/a/Suite.class", clazz("a.Suite", 1, true));
        write(baseline, "test/a/Suite$1.class", clazz("a.Suite$1", 1, false));
        state = new ReloadState(baseline);
    }

    @Test
    public void failedRedefinitionRestoresDynamicFilesAndState() throws Exception {
        Path directory = folder.newFolder("dynamic")
            .toPath();
        byte[] before = clazz("a.Pending", 1, false);
        write(directory, "a/Pending.class", before);
        state.recordPublished("a.Pending", before);
        write(stage, "mod/a/Pending.class", clazz("a.Pending", 2, false));
        write(stage, "mod/a/New.class", clazz("a.New", 1, false));
        ClassPlan batch = plan();
        LaunchClassLoader original = Launch.classLoader;
        try (LaunchClassLoader loader = new LaunchClassLoader(new URL[0])) {
            Launch.classLoader = loader;
            // No instrumentation is attached to the unit test worker
            assertThrows(
                IllegalStateException.class,
                () -> state.apply(directory, batch, Collections.singletonMap(getClass(), new byte[0])));
        } finally {
            Launch.classLoader = original;
        }
        assertFalse(Files.exists(directory.resolve("a/New.class")));
        assertArrayEquals(before, Files.readAllBytes(directory.resolve("a/Pending.class")));
        assertArrayEquals(before, state.stagedBytes("a.Pending"));
        assertEquals(1, state.dynamicClassCount());
    }

    @Test
    public void editedBaselineClassesRouteToRedefineAndEmptyStageRestoresBaseline() throws Exception {
        byte[] editedMod = clazz("a.ModItem", 2, false);
        byte[] editedSuite = clazz("a.Suite", 2, true);
        write(stage, "mod/a/ModItem.class", editedMod);
        write(stage, "test/a/Suite.class", editedSuite);

        ClassPlan first = plan();
        assertEquals(emptyList(), first.blockers());
        assertEquals(
            set("a.ModItem", "a.Suite"),
            first.redefineClasses()
                .keySet());
        assertEquals(emptySet(), first.restoredClasses());
        assertEquals(emptyMap(), first.dynamicClasses());
        assertEquals(
            singleton("a.Suite"),
            first.activeHolderClasses()
                .keySet());
        assertArrayEquals(
            editedSuite,
            first.activeHolderClasses()
                .get("a.Suite"));

        state.commitApplied(first.redefineTargetShas());

        // Cumulative stage with same bytes needs no redefinition but keeps the modified holder active
        ClassPlan same = plan();
        assertEquals(emptyMap(), same.redefineClasses());
        assertEquals(
            singleton("a.Suite"),
            same.activeHolderClasses()
                .keySet());

        // Empty stage restores both previously redefined classes back to launch baseline
        stage = folder.newFolder("stage-revert")
            .toPath();
        ClassPlan reverted = plan();
        assertEquals(emptyList(), reverted.blockers());
        assertEquals(
            set("a.ModItem", "a.Suite"),
            reverted.redefineClasses()
                .keySet());
        assertEquals(set("a.ModItem", "a.Suite"), reverted.restoredClasses());
        assertEquals(emptyMap(), reverted.activeHolderClasses());
    }

    @Test
    public void stagesDynamicModAndTestClassesAndRedefinesLaterEdits() throws Exception {
        byte[] newMod = clazz("a.NewModHelper", 10, false);
        byte[] newHolder = clazz("a.NewSuite", 10, true);
        write(stage, "mod/a/NewModHelper.class", newMod);
        write(stage, "test/a/NewSuite.class", newHolder);

        ClassPlan added = plan();
        assertEquals(emptyList(), added.blockers());
        assertEquals(emptyMap(), added.redefineClasses());
        assertEquals(
            set("a.NewModHelper", "a.NewSuite"),
            added.dynamicClasses()
                .keySet());
        assertEquals(
            singleton("a.NewSuite"),
            added.activeHolderClasses()
                .keySet());

        added.dynamicClasses()
            .forEach(state::recordPublished);
        state.reconcileDynamic(name -> true);

        // Unchanged cumulative stage skips dynamic staging and redefinition, keeping holder active
        ClassPlan repeated = plan();
        assertEquals(emptyMap(), repeated.dynamicClasses());
        assertEquals(emptyMap(), repeated.redefineClasses());
        assertEquals(
            singleton("a.NewSuite"),
            repeated.activeHolderClasses()
                .keySet());

        // Subsequent edit to previously dynamic classes routes to redefinition (not restored)
        stage = folder.newFolder("stage-edit-dynamic")
            .toPath();
        write(stage, "mod/a/NewModHelper.class", clazz("a.NewModHelper", 20, false));
        write(stage, "test/a/NewSuite.class", clazz("a.NewSuite", 20, true));
        ClassPlan edited = plan();
        assertEquals(emptyList(), edited.blockers());
        assertEquals(emptyMap(), edited.dynamicClasses());
        assertEquals(
            set("a.NewModHelper", "a.NewSuite"),
            edited.redefineClasses()
                .keySet());
        assertEquals(emptySet(), edited.restoredClasses());
        assertEquals(
            singleton("a.NewSuite"),
            edited.activeHolderClasses()
                .keySet());

        state.commitApplied(edited.redefineTargetShas());

        // Removing dynamic classes from stage drops dynamic holder without attempting baseline restore
        stage = folder.newFolder("stage-delete-dynamic")
            .toPath();
        ClassPlan removed = plan();
        assertEquals(singleton("a.NewSuite"), removed.removedHolderClasses());
        assertNotUnloaded(removed, "a.NewModHelper");
        assertEquals(emptyList(), removed.blockers());
        assertEquals(emptyMap(), removed.redefineClasses());
        assertEquals(emptyMap(), removed.dynamicClasses());
        assertEquals(emptyMap(), removed.activeHolderClasses());
    }

    @Test
    public void independentTestBundlesReplaceActiveHoldersAndCanRevisitAnEarlierClass() throws IOException {
        write(stage, "test/a/TestA.class", clazz("a.TestA", 1, true));
        ClassPlan first = plan();
        assertEquals(
            singleton("a.TestA"),
            first.dynamicClasses()
                .keySet());
        first.dynamicClasses()
            .forEach(state::recordPublished);
        state.reconcileDynamic(name -> true);

        stage = folder.newFolder("bundle-b")
            .toPath();
        write(stage, "test/a/TestB.class", clazz("a.TestB", 1, true));
        ClassPlan second = plan();
        assertEquals(emptyList(), second.blockers());
        assertEquals(emptyList(), second.warnings());
        assertEquals(singleton("a.TestA"), second.removedHolderClasses());
        assertEquals(
            singleton("a.TestB"),
            second.activeHolderClasses()
                .keySet());
        second.dynamicClasses()
            .forEach(state::recordPublished);
        state.reconcileDynamic(name -> true);

        stage = folder.newFolder("bundle-a-edited")
            .toPath();
        byte[] edited = clazz("a.TestA", 2, true);
        write(stage, "test/a/TestA.class", edited);
        ClassPlan third = plan();
        assertEquals(emptyList(), third.blockers());
        assertEquals(singleton("a.TestB"), third.removedHolderClasses());
        assertEquals(
            singleton("a.TestA"),
            third.activeHolderClasses()
                .keySet());
        assertArrayEquals(
            edited,
            third.redefineClasses()
                .get("a.TestA"));
        assertEquals(emptyMap(), third.dynamicClasses());
    }

    @Test
    public void unloadedEditsReplaceTheFileUntilThePublishedVersionIsDefined() throws IOException {
        String name = "a.NewModHelper";
        byte[] first = clazz(name, 1, false);
        byte[] second = clazz(name, 2, false);
        state.recordPublished(name, first);
        state.reconcileDynamic(candidate -> false);
        ClassPlan removal = plan();
        assertEquals(singleton(name), removal.removedDynamicClasses());
        assertEquals(emptyList(), removal.warnings());
        write(stage, "mod/a/NewModHelper.class", second);
        ClassPlan edit = plan();
        assertArrayEquals(
            second,
            edit.dynamicClasses()
                .get(name));
        assertEquals(emptyMap(), edit.redefineClasses());
        state.recordPublished(name, second);
        assertEquals(emptyMap(), plan().dynamicClasses());
        state.reconcileDynamic(name::equals);
        assertArrayEquals(second, state.baselineBytes(name));
        write(stage, "mod/a/NewModHelper.class", first);
        assertArrayEquals(
            first,
            plan().redefineClasses()
                .get(name));
        assertEquals(1, state.dynamicClassCount());
    }

    @Test
    public void addingAndRemovingHoldersNeedsNoStructuralRedefinition() throws IOException {
        write(stage, "test/a/AddedSuite.class", clazz("a.AddedSuite", 1, true));
        ClassPlan plan = ClassPlanner.plan(baseline, stage, emptySet(), singleton("a/Suite.class"), state);
        assertEquals(emptyList(), plan.blockers());
        assertEquals(emptyList(), plan.warnings());
        assertEquals(emptyMap(), plan.redefineClasses());
        assertEquals(
            singleton("a.AddedSuite"),
            plan.dynamicClasses()
                .keySet());
        assertEquals(
            singleton("a.AddedSuite"),
            plan.activeHolderClasses()
                .keySet());
        assertEquals(singleton("a.Suite"), plan.removedHolderClasses());
    }

    @Test
    public void deletedClassesWarnEvenWhenTheirHolderIsRemoved() throws IOException {
        ClassPlan removed = ClassPlanner
            .plan(baseline, stage, singleton("a/ModItem.class"), set("a/Suite.class", "a/Suite$1.class"), state);
        assertEquals(emptyList(), removed.blockers());
        assertEquals(singleton("a.Suite"), removed.removedHolderClasses());
        assertNotUnloaded(removed, "a.ModItem", "a.Suite$1");
    }

    private static void assertNotUnloaded(ClassPlan plan, String... names) {
        assertEquals(
            set(names),
            plan.warnings()
                .stream()
                .map(ClassPlan.PlanWarning::subject)
                .collect(Collectors.toSet()));
        for (ClassPlan.PlanWarning warning : plan.warnings()) assertEquals("CLASS_NOT_UNLOADED", warning.code());
    }

    @Test
    public void removingHolderAnnotationMarksStartupHolderRemoved() throws Exception {
        write(stage, "test/a/Suite.class", clazz("a.Suite", 2, false));
        ClassPlan plan = plan();
        assertEquals(emptyList(), plan.blockers());
        assertEquals(
            singleton("a.Suite"),
            plan.redefineClasses()
                .keySet());
        assertEquals(emptyMap(), plan.activeHolderClasses());
        assertEquals(singleton("a.Suite"), plan.removedHolderClasses());
    }

    @Test
    public void blocksLoaderConfigsStagesStructuresAndWarnsOnOtherResources() throws Exception {
        write(stage, "mod/mixins.demo.json", "{}".getBytes(StandardCharsets.UTF_8));
        write(stage, "mod/META-INF/demo_at.cfg", "public a".getBytes(StandardCharsets.UTF_8));
        write(stage, "mod/META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
        write(stage, "mod/mcmod.info", "[]".getBytes(StandardCharsets.UTF_8));
        byte[] json = "{\"size\":[1,1,1]}".getBytes(StandardCharsets.UTF_8);
        write(stage, "test/assets/demo/horizonqastructures/box.json", json);

        ClassPlan plan = ClassPlanner
            .plan(baseline, stage, emptySet(), singleton("assets/demo/horizonqastructures/gone.json"), state);
        assertEquals(
            set("mixins.demo.json", "META-INF/demo_at.cfg", "META-INF/MANIFEST.MF"),
            plan.blockers()
                .stream()
                .map(ClassPlan.PlanBlocker::subject)
                .collect(Collectors.toSet()));
        assertArrayEquals(
            json,
            plan.overlayResources()
                .get("assets/demo/horizonqastructures/box.json"));
        assertEquals(singleton("assets/demo/horizonqastructures/gone.json"), plan.deletedStructureResources());
        assertEquals(
            1,
            plan.warnings()
                .size());
        assertEquals(
            "RESOURCE_NOT_RELOADED",
            plan.warnings()
                .get(0)
                .code());
        assertEquals(
            "mcmod.info",
            plan.warnings()
                .get(0)
                .subject());
    }

    private ClassPlan plan() throws IOException {
        return ClassPlanner.plan(baseline, stage, emptySet(), emptySet(), state);
    }

    private static Set<String> set(String... values) {
        return new LinkedHashSet<>(Arrays.asList(values));
    }

    private static void write(Path root, String relative, byte[] bytes) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    private static byte[] clazz(String name, int value, boolean holder) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        if (holder) {
            writer.visitAnnotation(HOLDER, true)
                .visitEnd();
        }
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "value", "()I", null, null);
        method.visitCode();
        method.visitLdcInsn(value);
        method.visitInsn(Opcodes.IRETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
