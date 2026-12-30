package com.gtnewhorizons.horizonqa.live.profile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.UncheckedIOException;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.TickProfile;
import com.gtnewhorizons.horizonqa.api.TickProfileResult;

/** Exercises overlapping server tick windows and their artifact lifecycle. */
public class TickProfilerTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final List<TickProfile> windows = new ArrayList<>();

    private TickProfile start(int warmup, int samples) {
        String name = "window" + windows.size();
        TickProfile profile = TickProfiler
            .start(name, warmup, samples, () -> new File(folder.getRoot(), name + ".json"));
        windows.add(profile);
        return profile;
    }

    @After
    public void cleanup() {
        for (TickProfile window : windows) {
            if (!window.isComplete()) TickProfiler.finish(window);
        }
        assertEquals(0L, TickProfiler.beforeServerTick());
    }

    private static void tick() {
        TickProfiler.afterServerTick(TickProfiler.beforeServerTick());
    }

    @Test
    public void emptyTicksHaveLowAllocationOverheadAfterWarmup() {
        if (AllocationCounter.read() == null) return;
        start(0, 512);
        for (int i = 0; i < 512; i++) tick();
        TickProfile profile = start(0, 1024);
        for (int i = 0; i < 1024; i++) tick();
        double bytes = profile.result()
            .allocatedBytesPerTick();
        assertTrue("Empty tick allocated " + bytes + " bytes", bytes < 512);
    }

    @Test
    public void nearestRankUsesOnlyTheRecordedPrefix() {
        long[] samples = new long[101];
        for (int i = 0; i < 100; i++) samples[i] = (i + 1) * 1_000_000L;
        assertEquals(0.0, TickProfiler.percentileMs(samples, 0, 50), 0);
        assertEquals(1.0, TickProfiler.percentileMs(samples, 100, 0), 0);
        assertEquals(50.0, TickProfiler.percentileMs(samples, 100, 50), 0);
        assertEquals(95.0, TickProfiler.percentileMs(samples, 100, 95), 0);
        assertEquals(99.0, TickProfiler.percentileMs(samples, 100, 99), 0);
        assertEquals(3.0, TickProfiler.percentileMs(samples, 5, 50), 0);
        assertEquals(5.0, TickProfiler.percentileMs(samples, 5, 99), 0);
    }

    @Test
    public void overlappingWindowsMeasureOnlyWholeTicksAndPublishOnce() throws Exception {
        TickProfile run = start(1, 1);
        assertThrows(IllegalStateException.class, run::result);
        long first = TickProfiler.beforeServerTick();
        TickProfile test = start(0, 2);
        TickProfiler.afterServerTick(first);
        assertFalse(run.isComplete());
        tick();
        assertTrue(run.isComplete());
        assertFalse(test.isComplete());
        TickProfiler.markInterrupted();
        tick();
        assertTrue(test.isComplete());
        assertFalse(
            run.result()
                .interrupted());
        assertTrue(
            test.result()
                .interrupted());
        assertEquals(
            1,
            run.result()
                .actualWarmupTicks());
        assertEquals(
            2,
            test.result()
                .actualSampleTicks());
        assertFalse(
            test.result()
                .truncated());
        assertSame(test.result(), TickProfiler.finish(test));
        byte[] bytes = Files.readAllBytes(
            test.artifactFile()
                .toPath());
        JsonObject saved = new Gson().fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
        assertEquals(
            test.result()
                .toJson(),
            saved);
        assertEquals(
            20,
            saved.entrySet()
                .size());
        for (String key : new String[] { "name", "requestedWarmupTicks", "actualWarmupTicks", "requestedSampleTicks",
            "actualSampleTicks", "minMs", "meanMs", "p50Ms", "p95Ms", "p99Ms", "effectiveTps", "allocatedBytesPerTick",
            "gcCountDelta", "gcTimeMsDelta", "heapDeltaBytes", "turboMultiplier", "javaVersion", "classesRedefined",
            "interrupted", "truncated" }) assertTrue(key, saved.has(key));
    }

    @Test
    public void budgetsAllowEqualityAndReportTheExceededMetric() {
        TickProfile profile = start(0, 2);
        tick();
        tick();
        TickProfileResult result = profile.result();
        result.assertMeanUnder(result.meanMs());
        result.assertP95Under(result.p95Ms());
        AssertionError mean = assertThrows(
            AssertionError.class,
            () -> result.assertMeanUnder(Math.nextDown(result.meanMs())));
        AssertionError p95 = assertThrows(
            AssertionError.class,
            () -> result.assertP95Under(Math.nextDown(result.p95Ms())));
        assertTrue(
            mean.getMessage()
                .contains("mean"));
        assertTrue(
            p95.getMessage()
                .contains("p95"));
        assertTrue(
            p95.getMessage()
                .contains("2 sampled ticks"));
    }

    @Test
    public void earlyFinishExcludesAllocationsInTheUnfinishedTick() {
        TickProfile profile = start(0, 3);
        tick();
        long unfinished = TickProfiler.beforeServerTick();
        byte[] cleanup = new byte[10 * 1024 * 1024];
        TickProfileResult result = TickProfiler.finish(profile);
        TickProfiler.afterServerTick(unfinished);
        assertTrue(result.truncated());
        assertEquals(1, result.actualSampleTicks());
        if (AllocationCounter.read() != null) {
            assertTrue(result.allocatedBytesPerTick() < cleanup.length);
        }
    }

    @Test
    public void teardownDuringWarmupPublishesEmptyWindow() {
        TickProfile profile = start(3, 5);
        tick();
        TickProfileResult result = TickProfiler.finish(profile);
        assertTrue(result.truncated());
        assertEquals(1, result.actualWarmupTicks());
        assertEquals(0, result.actualSampleTicks());
        assertThrows(AssertionError.class, () -> result.assertMeanUnder(10));
        assertThrows(AssertionError.class, () -> result.assertP95Under(10));
        assertEquals(0, result.meanMs(), 0);
        assertEquals(0, result.effectiveTps(), 0);
        assertTrue(
            result.toJson()
                .get("allocatedBytesPerTick")
                .isJsonNull());
        assertTrue(
            profile.artifactFile()
                .isFile());
    }

    @Test
    public void helperValidatesBeforeReservingFileAndCleansUpEarly() {
        List<Runnable> cleanup = new ArrayList<>();
        GameTestHelper helper = new GameTestHelper(null, null, 0, 0, 0) {

            @Override
            public File artifact(String name) {
                return new File(folder.getRoot(), name);
            }

            @Override
            public void afterTest(Runnable action) {
                cleanup.add(action);
            }
        };
        assertThrows(IllegalArgumentException.class, () -> helper.profileTicks(null, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> helper.profileTicks(" ", 0, 1));
        assertThrows(IllegalArgumentException.class, () -> helper.profileTicks("test", -1, 1));
        assertThrows(IllegalArgumentException.class, () -> helper.profileTicks("test", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> helper.profileTicks("test", 120_001, 1));
        assertThrows(IllegalArgumentException.class, () -> helper.profileTicks("test", 0, 12_001));
        TickProfile test = helper.profileTicks("test /value", 0, 3);
        windows.add(test);
        tick();
        cleanup.forEach(Runnable::run);
        assertTrue(
            test.result()
                .truncated());
        assertEquals(
            1,
            test.result()
                .actualSampleTicks());
        assertEquals(
            test.result()
                .meanMs(),
            test.result()
                .minMs(),
            0);
        assertEquals(
            "profile-test__value.json",
            test.artifactFile()
                .getName());
        assertTrue(
            test.artifactFile()
                .isFile());
    }

    @Test
    public void failedPublicationReleasesSlotAndReportsErrorToOwner() {
        TickProfile profile = TickProfiler.start("bad", 0, 1, folder::getRoot);
        windows.add(profile);
        tick();
        assertTrue(profile.isComplete());
        assertThrows(UncheckedIOException.class, () -> TickProfiler.finish(profile));
    }

    @Test
    public void allocationCounterChecksCapabilitiesAndUsesCallingThread() {
        long self = Thread.currentThread()
            .getId();
        com.sun.management.ThreadMXBean bean = mock(com.sun.management.ThreadMXBean.class);
        when(bean.getThreadAllocatedBytes(self)).thenReturn(123L);
        assertNull(AllocationCounter.read(mock(ThreadMXBean.class)));
        assertNull(AllocationCounter.read(bean));
        when(bean.isThreadAllocatedMemorySupported()).thenReturn(true);
        assertNull(AllocationCounter.read(bean));
        when(bean.isThreadAllocatedMemoryEnabled()).thenReturn(true);
        assertEquals(Long.valueOf(123), AllocationCounter.read(bean));
    }
}
