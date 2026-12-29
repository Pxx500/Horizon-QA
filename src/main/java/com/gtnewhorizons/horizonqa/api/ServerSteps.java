package com.gtnewhorizons.horizonqa.api;

/**
 * Server operations shared by a dedicated test and an integrated client scenario.
 * Register steps while building the test. The caller owns the sequence and schedules its completion.
 */
public interface ServerSteps {

    /** Runs the action once at server END. */
    ServerSteps thenExecute(String label, Runnable action);

    /** Retries the assertion at server END for up to the supplied positive tick budget. */
    ServerSteps thenWaitUntil(String label, int maxTicks, Runnable assertion);

    /**
     * Retries a server-only assertion at END, requesting 1 to 100 server ticks per loop in CI.
     * The positive budget counts simulated ticks. Do not submit client work from the assertion.
     */
    ServerSteps thenWaitUntilAccelerated(String label, int maxTicks, int multiplier, Runnable assertion);

    /** Advances the schedule by a nonnegative number of server ticks. */
    ServerSteps thenIdle(int ticks);
}
