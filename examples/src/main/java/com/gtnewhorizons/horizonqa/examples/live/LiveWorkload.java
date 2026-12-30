package com.gtnewhorizons.horizonqa.examples.live;

/** Edit only the method body to compare a different workload via live class redefinition. */
public final class LiveWorkload {

    private LiveWorkload() {}

    /**
     * Performs a small computation on each benchmark tick.
     *
     * @return the checksum consumed by the benchmark
     */
    public static long runStep() {
        long value = System.nanoTime();
        for (int i = 0; i < 64; i++) value = Long.rotateLeft(value * 31 + i, 7);
        return value;
    }
}
