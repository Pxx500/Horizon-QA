package com.gtnewhorizons.horizonqa.internal;

import java.io.File;

/** Server and client threads write artifacts for the same active run. */
public final class RunScope {

    private static volatile File activeArtifactsRoot;

    private RunScope() {}

    public static synchronized void setArtifactsRoot(File root) {
        activeArtifactsRoot = root;
    }

    public static synchronized void clearArtifactsRoot(File expectedRoot) {
        if (activeArtifactsRoot == expectedRoot) activeArtifactsRoot = null;
    }

    public static File activeArtifactsRoot() {
        return activeArtifactsRoot;
    }
}
