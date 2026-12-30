package com.gtnewhorizons.horizonqa.live.reload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import com.github.bsideup.jabel.Desugar;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanBlocker;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanWarning;

/** Plans one cumulative stage against the launch snapshot without changing the running JVM. */
public final class ClassPlanner {

    private final ReloadState state;
    private final Map<String, StagedClass> staged = new LinkedHashMap<>();
    private final Set<String> deleted = new LinkedHashSet<>();
    private final Map<String, byte[]> resources = new LinkedHashMap<>();
    private final Set<String> deletedResources = new LinkedHashSet<>();

    private final Map<String, byte[]> redefine = new LinkedHashMap<>();
    private final Set<String> restored = new LinkedHashSet<>();
    private final Map<String, String> redefineTargets = new LinkedHashMap<>();
    private final Map<String, byte[]> dynamic = new LinkedHashMap<>();
    private final Map<String, byte[]> activeHolders = new LinkedHashMap<>();
    private final Set<String> removedHolders = new LinkedHashSet<>();
    private final List<PlanBlocker> blockers = new ArrayList<>();
    private final List<PlanWarning> warnings = new ArrayList<>();

    private ClassPlanner(ReloadState state) {
        this.state = state;
    }

    public static ClassPlan plan(Path baselineDir, Path stageDir, Set<String> deletedModPaths,
        Set<String> deletedTestPaths, ReloadState state) throws IOException {
        ClassPlanner planner = new ClassPlanner(state);
        planner.readChanges(baselineDir.resolve("mod"), stageDir.resolve("mod"), deletedModPaths);
        planner.readChanges(baselineDir.resolve("test"), stageDir.resolve("test"), deletedTestPaths);
        return planner.route();
    }

    private void readChanges(Path baseline, Path root, Set<String> deletions) throws IOException {
        Set<String> paths = new TreeSet<>(deletions);
        if (Files.isDirectory(root)) {
            try (Stream<Path> files = Files.walk(root)) {
                files.filter(Files::isRegularFile)
                    .map(
                        file -> root.relativize(file)
                            .toString()
                            .replace('\\', '/'))
                    .forEach(paths::add);
            }
        }
        for (String path : paths) {
            Path file = deletions.contains(path) ? null : root.resolve(path);
            if (path.endsWith(".class")) {
                String name = ReloadState.binaryName(path);
                readClass(name, file, state.containsBaselineFile(name, baseline.resolve(path)));
            } else {
                readResource(path, file);
            }
        }
    }

    private void readClass(String name, Path file, boolean inBaseline) throws IOException {
        if (file == null) {
            if (inBaseline) deleted.add(name);
            return;
        }
        byte[] bytes = Files.readAllBytes(file);
        String sha = ReloadState.sha256(bytes);
        if (inBaseline && sha.equals(state.baselineSha(name))) return;
        staged.put(name, new StagedClass(bytes, sha));
    }

    private void readResource(String path, Path file) throws IOException {
        String name = path.substring(path.lastIndexOf('/') + 1);
        if ((name.startsWith("mixins.") && name.endsWith(".json")) || name.endsWith("_at.cfg")
            || path.equals("META-INF/MANIFEST.MF")) {
            blockers
                .add(new PlanBlocker("STRUCTURE_CHANGE_UNSUPPORTED", path, "Loader configuration requires a restart"));
        } else if (path.startsWith("assets/") && path.contains("/horizonqastructures/")) {
            if (file != null) resources.put(path, Files.readAllBytes(file));
            else if (path.endsWith(".json")) deletedResources.add(path);
        } else {
            warnings.add(new PlanWarning("RESOURCE_NOT_RELOADED", path, "Only structure resources can be reloaded"));
        }
    }

    private ClassPlan route() throws IOException {
        deleted.addAll(state.definedDynamicNames());
        deleted.removeAll(staged.keySet());
        deletedResources.removeAll(resources.keySet());

        for (Map.Entry<String, StagedClass> entry : staged.entrySet()) {
            String name = entry.getKey();
            StagedClass replacement = entry.getValue();
            if (state.isKnown(name)) {
                planRedefinition(name, replacement.bytes, replacement.sha);
            } else if (!Arrays.equals(replacement.bytes, state.stagedBytes(name))) {
                dynamic.put(name, replacement.bytes);
            }
            if (ReloadState.isHolder(replacement.bytes)) activeHolders.put(name, replacement.bytes);
            else if (state.wasHolder(name)) removedHolders.add(name);
        }

        Set<String> removedDynamic = new LinkedHashSet<>(state.stagedNames());
        removedDynamic.removeAll(staged.keySet());
        for (String name : deleted) {
            if (state.wasHolder(name)) removedHolders.add(name);
            else warnings.add(
                new PlanWarning("CLASS_NOT_UNLOADED", name, "Deleted class remains loaded in this JVM until restart"));
        }

        // An empty stage can still undo a previous successful redefinition
        for (String name : state.redefinedClasses()) {
            if (staged.containsKey(name) || deleted.contains(name) || !state.isBaseline(name)) continue;
            planRedefinition(name, state.baselineBytes(name), state.baselineSha(name));
        }

        return new ClassPlan(
            redefine,
            restored,
            redefineTargets,
            dynamic,
            removedDynamic,
            resources,
            deletedResources,
            activeHolders,
            removedHolders,
            blockers,
            warnings);
    }

    private void planRedefinition(String name, byte[] bytes, String sha) {
        if (sha.equals(state.currentSha(name))) return;
        redefine.put(name, bytes);
        redefineTargets.put(name, sha);
        if (state.isBaseline(name) && sha.equals(state.baselineSha(name))) restored.add(name);
    }

    @Desugar
    private record StagedClass(byte[] bytes, String sha) {}
}
