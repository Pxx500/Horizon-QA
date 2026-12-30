package com.gtnewhorizons.horizonqa.live.reload;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.github.bsideup.jabel.Desugar;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

/** Raw desired bytes for one request. The caller must reject a blocked plan before applying any changes. */
@Desugar
public record ClassPlan(Map<String, byte[]> redefineClasses, Set<String> restoredClasses,
    Map<String, String> redefineTargetShas, Map<String, byte[]> dynamicClasses, Set<String> removedDynamicClasses,
    Map<String, byte[]> overlayResources, Set<String> deletedStructureResources,
    Map<String, byte[]> activeHolderClasses, Set<String> removedHolderClasses, List<PlanBlocker> blockers,
    List<PlanWarning> warnings) {

    @Desugar
    public record PlanBlocker(String code, String subject, String message) {}

    @Desugar
    public record PlanWarning(String code, String subject, String message) {}

    public ClassPlan {
        redefineClasses = copyBytes(redefineClasses);
        restoredClasses = ImmutableSet.copyOf(restoredClasses);
        redefineTargetShas = ImmutableMap.copyOf(redefineTargetShas);
        dynamicClasses = copyBytes(dynamicClasses);
        removedDynamicClasses = ImmutableSet.copyOf(removedDynamicClasses);
        overlayResources = copyBytes(overlayResources);
        deletedStructureResources = ImmutableSet.copyOf(deletedStructureResources);
        activeHolderClasses = copyBytes(activeHolderClasses);
        removedHolderClasses = ImmutableSet.copyOf(removedHolderClasses);
        blockers = ImmutableList.copyOf(blockers);
        warnings = ImmutableList.copyOf(warnings);
    }

    static Map<String, byte[]> copyBytes(Map<String, byte[]> source) {
        ImmutableMap.Builder<String, byte[]> copy = ImmutableMap.builder();
        source.forEach((name, bytes) -> copy.put(name, bytes.clone()));
        return copy.build();
    }
}
