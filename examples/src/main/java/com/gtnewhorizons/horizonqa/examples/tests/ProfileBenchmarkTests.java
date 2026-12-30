package com.gtnewhorizons.horizonqa.examples.tests;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.TickProfile;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.examples.ExamplesMod;
import com.gtnewhorizons.horizonqa.examples.live.LiveWorkload;

/** Measures a repeatable workload in CI and in a live session. */
@GameTestHolder(ExamplesMod.MODID)
public final class ProfileBenchmarkTests {

    private ProfileBenchmarkTests() {}

    /**
     * Verifies all samples and the JSON artifact before the test passes.
     *
     * @param helper server-side test context
     */
    @GameTest
    public static void tickWorkloadBenchmark(GameTestHelper helper) {
        long[] checksum = { 0 };
        helper.onEachTick("workload", () -> checksum[0] ^= LiveWorkload.runStep());
        TickProfile profile = helper.profileTicks("workload", 10, 40);
        helper.onEachTick("verify profile", () -> {
            if (!profile.isComplete()) return;
            helper.assertEquals(
                40,
                profile.result()
                    .actualSampleTicks(),
                "Completed workload ticks");
            helper.assertTrue(
                profile.artifactFile()
                    .isFile(),
                "Missing workload profile");
            helper.recordDiagnostic("Workload checksum " + checksum[0]);
        });
        helper.succeedWhen(profile::isComplete);
    }
}
