package com.gtnewhorizons.horizonqa.structure;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

/** Staged structure resources for one live run. Paths are classpath-relative, without a leading slash. */
public final class OverlayResourceLoader {

    private final Map<String, byte[]> resources;
    private final Set<String> deletedStructureResources;

    public OverlayResourceLoader(Map<String, byte[]> resources) {
        this(resources, Collections.emptySet());
    }

    public OverlayResourceLoader(Map<String, byte[]> resources, Set<String> deletedStructureResources) {
        ImmutableMap.Builder<String, byte[]> copy = ImmutableMap.builder();
        resources.forEach((name, bytes) -> copy.put(name, bytes.clone()));
        this.resources = copy.build();
        this.deletedStructureResources = ImmutableSet.copyOf(deletedStructureResources);
    }

    public boolean hasOverlayResource(String normalizedPath) {
        return resources.containsKey(normalizedPath) || deletedStructureResources.contains(normalizedPath);
    }

    /** Returns null for a missing sidecar or deleted template even if the classpath has an older copy. */
    public InputStream openOverlayResource(String normalizedPath) {
        byte[] bytes = resources.get(normalizedPath);
        return bytes == null ? null : new ByteArrayInputStream(bytes);
    }
}
