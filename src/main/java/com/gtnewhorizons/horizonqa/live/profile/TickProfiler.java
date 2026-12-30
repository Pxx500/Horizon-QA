package com.gtnewhorizons.horizonqa.live.profile;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import com.github.bsideup.jabel.Desugar;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.api.TickProfile;
import com.gtnewhorizons.horizonqa.api.TickProfileResult;
import com.gtnewhorizons.horizonqa.live.LiveGate;
import com.gtnewhorizons.horizonqa.report.AtomicReportWriter;

/** Server-thread windows share a single clock even when a test runs inside a profiled live run. */
public final class TickProfiler {

    // The server tick loop is shared by all concurrent tests and the enclosing live run
    private static volatile ActiveProfile active;

    private TickProfiler() {}

    public static void validateCounts(int warmupTicks, int sampleTicks) {
        if (warmupTicks < 0 || warmupTicks > 120_000 || sampleTicks < 1 || sampleTicks > 12_000)
            throw new IllegalArgumentException("Expected warmupTicks in 0..120000 and sampleTicks in 1..12000");
    }

    public static TickProfile start(String name, int warmupTicks, int sampleTicks, Supplier<File> artifact) {
        validateCounts(warmupTicks, sampleTicks);
        ActiveProfile profile = new ActiveProfile(name, warmupTicks, sampleTicks, artifact.get());
        profile.next = active;
        active = profile;
        return profile;
    }

    public static long beforeServerTick() {
        ActiveProfile first = active;
        if (first == null) return 0L;
        Counters boundary = null;
        for (ActiveProfile profile = first; profile != null; profile = profile.next) {
            profile.started = true;
            if (profile.warmupRemaining == 0) {
                if (boundary == null) boundary = Counters.capture();
                if (profile.recorded == 0) profile.baseline = boundary;
                profile.tickStart = boundary;
            }
        }
        return System.nanoTime();
    }

    public static void afterServerTick(long startNanos) {
        if (startNanos == 0L) return;
        long elapsed = System.nanoTime() - startNanos;
        Counters boundary = null;
        for (ActiveProfile profile = active; profile != null;) {
            ActiveProfile next = profile.next;
            // Windows registered by this tick's callbacks start on the next whole tick
            if (profile.started && profile.reachedBoundary(elapsed)) {
                // Capture shared counters before any window serializes its results
                if (boundary == null) boundary = Counters.capture();
                complete(profile, boundary);
            }
            profile = next;
        }
    }

    public static void markInterrupted() {
        for (ActiveProfile profile = active; profile != null; profile = profile.next) profile.interrupted = true;
    }

    /** Idempotent teardown. Surface publication failures to the owner, outside the server tick hook. */
    public static TickProfileResult finish(TickProfile profile) {
        if (!profile.isComplete()) {
            ActiveProfile window = (ActiveProfile) profile;
            // Cleanup can finish a window inside a tick that will never count as a sample
            Counters end = window.tickStart;
            if (end == null) end = window.recorded == 0 ? window.baseline : Counters.capture();
            complete(window, end);
        }
        return profile.result();
    }

    private static void complete(ActiveProfile profile, Counters end) {
        if (profile == active) {
            active = profile.next;
        } else {
            ActiveProfile previous = active;
            while (previous.next != profile) previous = previous.next;
            previous.next = profile.next;
        }
        profile.next = null;
        profile.publish(end);
    }

    static double percentileMs(long[] sorted, int n, int percentile) {
        if (n == 0) return 0.0;
        int index = Math.max(0, Math.min(n - 1, (int) Math.ceil(percentile / 100.0 * n) - 1));
        return sorted[index] / 1_000_000.0;
    }

    @Desugar
    private record Counters(long gcCount, long gcTime, long heap, Long allocated) {

        private static final List<GarbageCollectorMXBean> COLLECTORS = ManagementFactory.getGarbageCollectorMXBeans();
        private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();
        static final Counters EMPTY = new Counters(0, 0, 0, null);

        static Counters capture() {
            long count = 0;
            long time = 0;
            for (GarbageCollectorMXBean collector : COLLECTORS) {
                count += Math.max(0L, collector.getCollectionCount());
                time += Math.max(0L, collector.getCollectionTime());
            }
            long used = MEMORY.getHeapMemoryUsage()
                .getUsed();
            return new Counters(count, time, used, AllocationCounter.read());
        }
    }

    private static final class ActiveProfile implements TickProfile {

        private final String name;
        private final int warmup;
        private final File file;
        private final int classesRedefined = LiveGate.redefinedClassCount();
        private ActiveProfile next;
        private long[] samples;
        private int warmupRemaining;
        private int recorded;
        private boolean started;
        private boolean interrupted;
        private Counters baseline = Counters.EMPTY;
        private Counters tickStart;
        private TickProfileResult result;
        private UncheckedIOException failure;

        ActiveProfile(String name, int warmup, int count, File file) {
            this.name = name;
            this.warmup = warmup;
            warmupRemaining = warmup;
            samples = new long[count];
            this.file = file;
        }

        @Override
        public boolean isComplete() {
            return result != null;
        }

        @Override
        public TickProfileResult result() {
            if (failure != null) throw failure;
            if (result == null) throw new IllegalStateException("Profile is still running: " + name);
            return result;
        }

        @Override
        public File artifactFile() {
            return file;
        }

        private boolean reachedBoundary(long elapsed) {
            if (warmupRemaining > 0) {
                warmupRemaining--;
                return false;
            }
            tickStart = null;
            samples[recorded++] = elapsed;
            return recorded == samples.length;
        }

        private void publish(Counters end) {
            TickProfileResult measurements = summarize(end);
            samples = null;
            try {
                AtomicReportWriter.writeJson(
                    file,
                    measurements.toJson()
                        .toString());
            } catch (IOException e) {
                failure = new UncheckedIOException("Cannot write tick profile " + file, e);
            }
            result = measurements;
        }

        private TickProfileResult summarize(Counters end) {
            Double allocated = null;
            if (recorded > 0 && baseline.allocated != null
                && end.allocated != null
                && end.allocated >= baseline.allocated) {
                allocated = (end.allocated - baseline.allocated) / (double) recorded;
            }
            double totalNanos = 0;
            for (int i = 0; i < recorded; i++) totalNanos += samples[i];
            double mean = recorded == 0 ? 0.0 : totalNanos / recorded / 1_000_000.0;
            Arrays.sort(samples, 0, recorded);
            return new TickProfileResult(
                name,
                warmup,
                warmup - warmupRemaining,
                samples.length,
                recorded,
                percentileMs(samples, recorded, 0),
                mean,
                percentileMs(samples, recorded, 50),
                percentileMs(samples, recorded, 95),
                percentileMs(samples, recorded, 99),
                mean > 0 ? 1000.0 / mean : 0.0,
                allocated,
                end.gcCount - baseline.gcCount,
                end.gcTime - baseline.gcTime,
                end.heap - baseline.heap,
                HorizonQAProperties.turboMultiplier(),
                System.getProperty("java.version"),
                classesRedefined,
                interrupted,
                recorded < samples.length);
        }
    }
}
