package com.gtnewhorizons.horizonqa.api;

import java.io.File;

/** Server-thread handle for one measurement started with {@link GameTestHelper#profileTicks}. */
public interface TickProfile {

    /** Whether sampling and artifact publication have finished, including early termination. */
    boolean isComplete();

    /**
     * Returns the completed measurements.
     *
     * @throws IllegalStateException        while the window is still running
     * @throws java.io.UncheckedIOException if writing the artifact failed
     */
    TickProfileResult result();

    /** Destination of the JSON artifact, available on disk after successful completion. */
    File artifactFile();
}
