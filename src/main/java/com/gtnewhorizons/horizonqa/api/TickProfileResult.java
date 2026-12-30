package com.gtnewhorizons.horizonqa.api;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

/**
 * Measurements of complete server ticks, excluding warmup and time between tick calls.
 * Durations use milliseconds and nearest-rank percentiles. Effective TPS is the reciprocal of
 * mean tick time in seconds. All timing values are zero for an empty sample.
 *
 * <p>
 * Allocated bytes per tick covers the server thread alone and is null when unavailable or
 * no ticks were sampled. GC count, GC time and signed heap change cover the whole JVM.
 * The turbo setting, Java version and number of distinct classes redefined in this session
 * describe the measurement environment. A pause marks a window interrupted. A window that
 * ended before all requested samples were collected is truncated.
 */
@Desugar
public record TickProfileResult(String name, int requestedWarmupTicks, int actualWarmupTicks, int requestedSampleTicks,
    int actualSampleTicks, double minMs, double meanMs, double p50Ms, double p95Ms, double p99Ms, double effectiveTps,
    Double allocatedBytesPerTick, long gcCountDelta, long gcTimeMsDelta, long heapDeltaBytes, int turboMultiplier,
    String javaVersion, int classesRedefined, boolean interrupted, boolean truncated) {

    private static final Gson JSON = new GsonBuilder().serializeNulls()
        .create();

    /**
     * Checks the inclusive mean tick time budget.
     *
     * @param maxMeanMs maximum mean duration in milliseconds
     * @throws AssertionError if the sample is empty or the mean exceeds the budget
     */
    public void assertMeanUnder(double maxMeanMs) {
        assertUnder("mean", meanMs, maxMeanMs);
    }

    /**
     * Checks the inclusive 95th percentile tick time budget.
     *
     * @param maxP95Ms maximum 95th percentile in milliseconds
     * @throws AssertionError if the sample is empty or the percentile exceeds the budget
     */
    public void assertP95Under(double maxP95Ms) {
        assertUnder("p95", p95Ms, maxP95Ms);
    }

    private void assertUnder(String metric, double actual, double limit) {
        if (actualSampleTicks == 0 || actual > limit) {
            throw new AssertionError(
                name + " expected "
                    + metric
                    + " <= "
                    + limit
                    + " ms, got "
                    + actual
                    + " ms ("
                    + actualSampleTicks
                    + " sampled ticks)");
        }
    }

    /** Returns the same JSON object used for test artifacts and live run profiles, including null counters. */
    public JsonObject toJson() {
        return JSON.toJsonTree(this)
            .getAsJsonObject();
    }
}
