package com.gtnewhorizons.horizonqa.live;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.gtnewhorizons.horizonqa.internal.InteractiveScenario;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.LiveRequest;

/** Filesystem polling and status remain available even while a world tick is stalled. */
final class LiveMailbox implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("hqa-live-ipc");
    private static final Pattern REQUEST = Pattern.compile("([0-9]{6,19})\\.request\\.json");
    private final LiveProtocol protocol;
    private final Path requests;
    private final Queue<LiveRequest> commands = new ConcurrentLinkedQueue<>();
    private final Thread worker = new Thread(this::listen, "hqa-live-ipc");
    private volatile StatusSnapshot status = new StatusSnapshot(
        "IDLE",
        null,
        0,
        System.nanoTime(),
        Thread.currentThread(),
        0,
        0,
        0,
        0,
        null,
        null);
    private volatile boolean closed;
    private boolean stopRequested;

    @Desugar
    record StatusSnapshot(String state, Long activeSeq, long tick, long lastTickNanos, Thread serverThread,
        int completedRuns, int redefinedClassCount, int dynamicClassCount, int heldCellCount, String breakpoint,
        InteractiveScenario.Snapshot scenario) {

        JsonObject data(boolean threads) {
            JsonObject data = new JsonObject();
            data.addProperty("state", state);
            data.addProperty("activeSeq", activeSeq);
            if (breakpoint != null) data.addProperty("breakpoint", breakpoint);
            if (scenario != null) data.add("scenario", LiveProtocol.scenarioSummary(scenario));
            data.addProperty("tick", tick);
            data.addProperty("completedRuns", completedRuns);
            data.addProperty("heldCellCount", heldCellCount);
            data.addProperty("redefinedClassCount", redefinedClassCount);
            data.addProperty("dynamicClassCount", dynamicClassCount);
            Runtime runtime = Runtime.getRuntime();
            data.addProperty("heapUsedBytes", runtime.totalMemory() - runtime.freeMemory());
            data.addProperty("metaspaceUsedBytes", metaspaceUsedBytes());
            long age = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastTickNanos);
            data.addProperty("lastTickAgeMs", age);
            if (age > 10_000) {
                StringBuilder stack = new StringBuilder();
                for (StackTraceElement frame : serverThread.getStackTrace()) {
                    stack.append("at ")
                        .append(frame)
                        .append('\n');
                }
                data.addProperty("serverStack", stack.toString());
            }
            if (threads || age > 10_000) {
                ThreadMXBean bean = ManagementFactory.getThreadMXBean();
                long[] deadlocked = bean.findDeadlockedThreads();
                data.add(
                    "deadlockedThreads",
                    deadlocked == null ? new JsonArray() : LiveProtocol.JSON.toJsonTree(deadlocked));
                if (threads) data.add("threads", threadSummaries(bean));
            }
            return data;
        }

        private static JsonArray threadSummaries(ThreadMXBean bean) {
            JsonArray threads = new JsonArray();
            for (ThreadInfo info : bean.getThreadInfo(bean.getAllThreadIds(), 32)) {
                if (info == null) continue;
                JsonObject thread = new JsonObject();
                thread.addProperty("id", info.getThreadId());
                thread.addProperty("name", info.getThreadName());
                thread.addProperty(
                    "state",
                    info.getThreadState()
                        .name());
                JsonArray stack = new JsonArray();
                for (StackTraceElement frame : info.getStackTrace()) stack.add(new JsonPrimitive(frame.toString()));
                thread.add("stack", stack);
                threads.add(thread);
            }
            return threads;
        }

        private static long metaspaceUsedBytes() {
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getName()
                    .contains("Metaspace")) {
                    MemoryUsage usage = pool.getUsage();
                    if (usage != null) return usage.getUsed();
                }
            }
            return -1;
        }
    }

    LiveMailbox(LiveProtocol protocol) {
        this.protocol = protocol;
        requests = protocol.root.resolve("requests");
        worker.setDaemon(true);
    }

    void start() {
        worker.start();
    }

    void update(StatusSnapshot snapshot) {
        status = snapshot;
    }

    LiveRequest poll() {
        return commands.poll();
    }

    private void listen() {
        while (!closed) {
            try {
                scan();
            } catch (IOException | RuntimeException error) {
                if (!closed) LOG.error("Live mailbox poll failed", error);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException stopped) {
                return;
            }
        }
    }

    private void scan() throws IOException {
        if (!stopRequested && Files.isRegularFile(protocol.root.resolve("stop"))) {
            stopRequested = true;
            commands.add(new LiveRequest(0, "stop", new JsonObject()));
        }
        List<Long> pending = new ArrayList<>();
        try (Stream<Path> files = Files.list(requests)) {
            files.forEach(file -> {
                Matcher match = REQUEST.matcher(
                    file.getFileName()
                        .toString());
                if (match.matches()) {
                    try {
                        long seq = Long.parseLong(match.group(1));
                        if (LiveProtocol.sequence(seq)
                            .equals(match.group(1))) pending.add(seq);
                    } catch (NumberFormatException ignored) {
                        // Outside the protocol's sequence range
                    }
                }
            });
        }
        pending.sort(Comparator.naturalOrder());
        for (long seq : pending) {
            if (closed) return;
            String name = LiveProtocol.sequence(seq);
            Path claimed = requests.resolve(name + ".claimed.json");
            if (Files.exists(claimed)) continue;
            LiveProtocol.move(requests.resolve(name + ".request.json"), claimed);
            dispatch(seq, claimed);
        }
    }

    private void dispatch(long seq, Path claimed) throws IOException {
        LiveRequest request;
        try {
            request = protocol.parse(seq, new String(Files.readAllBytes(claimed), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException invalid) {
            protocol.respond(
                new LiveRequest(seq, "", new JsonObject()),
                LiveCode.INVALID_REQUEST,
                invalid.getMessage(),
                new JsonObject());
            return;
        }
        if ("status".equals(request.command())) {
            try {
                boolean threads = request.flag("threads");
                if (request.flag("gc")) System.gc();
                protocol.respond(request, LiveCode.OK, null, status.data(threads));
            } catch (LiveProtocol.RequestException invalid) {
                protocol.respond(request, invalid.code, invalid.getMessage(), new JsonObject());
            } catch (SecurityException | UnsupportedOperationException unavailable) {
                protocol.respond(request, LiveCode.INTERNAL_ERROR, unavailable.toString(), new JsonObject());
            }
        } else {
            commands.add(request);
        }
    }

    @Override
    public void close() {
        closed = true;
        worker.interrupt();
        boolean interrupted = false;
        while (worker.isAlive()) {
            try {
                worker.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread()
            .interrupt();
        LiveRequest abandoned;
        while ((abandoned = commands.poll()) != null) {
            if (abandoned.seq() == 0) continue;
            boolean stop = "stop".equals(abandoned.command());
            try {
                protocol.respond(
                    abandoned,
                    stop ? LiveCode.OK : LiveCode.RUN_INTERRUPTED,
                    stop ? null : "Live session closed before the request started",
                    new JsonObject());
            } catch (IOException failure) {
                LOG.error("Cannot reply to an abandoned live request", failure);
            }
        }
    }
}
