package com.gtnewhorizons.horizonqa.live;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.HorizonQAProperties.SelectorParseResult;
import com.gtnewhorizons.horizonqa.api.TickProfile;
import com.gtnewhorizons.horizonqa.internal.GameTestCatalog;
import com.gtnewhorizons.horizonqa.internal.GameTestDefinition;
import com.gtnewhorizons.horizonqa.internal.GameTestRegistry;
import com.gtnewhorizons.horizonqa.internal.GameTestSelection;
import com.gtnewhorizons.horizonqa.internal.HeldCells;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles;
import com.gtnewhorizons.horizonqa.internal.ReportedRun;
import com.gtnewhorizons.horizonqa.internal.RunOptions;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.LiveRequest;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.RequestException;
import com.gtnewhorizons.horizonqa.live.inspect.CellInspector;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot;
import com.gtnewhorizons.horizonqa.live.inspect.RunLogBuffer;
import com.gtnewhorizons.horizonqa.live.profile.TickProfiler;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan;
import com.gtnewhorizons.horizonqa.structure.OverlayResourceLoader;

/** One server-thread request. Only serialized results, paths and coordinates escape completion. */
final class LiveRun {

    private final LiveProtocol protocol;
    final LiveRequest request;
    final boolean interactive;
    private LiveRequest outstandingRequest;
    private boolean finishing;
    private String testId;
    private int defaultTimeoutTicks;
    private TickProfile profile;
    private LiveReload.Batch batch = new LiveReload.Batch();
    private LiveReload.Batch actionBatch;
    private final Map<String, String> snapshots = new LinkedHashMap<>();
    private final RunLogBuffer logs;
    private final LongSupplier tick;

    @Desugar
    record ProfileOptions(int warmupTicks, int sampleTicks) {}

    static ProfileOptions profileOptions(JsonObject args) {
        if (!args.has("profile")) return null;
        if (!args.get("profile")
            .isJsonObject()) throw new IllegalArgumentException("Expected profile object");
        JsonObject value = args.getAsJsonObject("profile");
        int warmup = CellInspector.integer(value.get("warmupTicks"));
        int samples = CellInspector.integer(value.get("sampleTicks"));
        TickProfiler.validateCounts(warmup, samples);
        return new ProfileOptions(warmup, samples);
    }

    TickProfile finishProfile() {
        TickProfile current = profile;
        profile = null;
        if (current != null) TickProfiler.finish(current);
        return current;
    }

    @FunctionalInterface
    interface Completion {

        void complete(String liveJson, List<TestCell> swept, HeldCells held);
    }

    LiveRun(LiveProtocol protocol, LiveRequest request, boolean interactive, RunLogBuffer logs, LongSupplier tick) {
        this.logs = logs;
        this.tick = tick;
        this.protocol = protocol;
        this.request = request;
        this.interactive = interactive;
        this.outstandingRequest = request;
    }

    LiveRequest outstandingRequest() {
        return outstandingRequest;
    }

    boolean hasOutstandingRequest() {
        return outstandingRequest != null;
    }

    void clearOutstandingRequest() {
        outstandingRequest = null;
    }

    void beginAction(LiveRequest actRequest, LiveReload.Batch batch) {
        outstandingRequest = actRequest;
        actionBatch = batch;
    }

    void beginFinish(LiveRequest finishRequest) {
        outstandingRequest = finishRequest;
        actionBatch = null;
        finishing = true;
    }

    boolean isFinishing() {
        return finishing;
    }

    String testId() {
        return testId;
    }

    int defaultTimeoutTicks() {
        return defaultTimeoutTicks;
    }

    ClassPlan preparationPlan() {
        return batch.plan;
    }

    LiveReload.Batch replyBatch() {
        return actionBatch != null ? actionBatch : batch;
    }

    void clearActionBatch() {
        actionBatch = null;
    }

    String failure(LiveCode code, String message) {
        JsonObject data = new JsonObject();
        if (batch.hasChanges()) {
            data.add("applied", batch.applied());
        }
        return protocol.reply(request, code, message, batch.warnings, data);
    }

    void start(GameTestCatalog startup, LiveReload reload, boolean keep, ProfileOptions profiling,
        BiConsumer<WorldServer, List<TestCell>> sweep, Runnable beforeStart, Completion done)
        throws IOException, RequestException {
        if (interactive) {
            if (profiling != null) {
                throw new RequestException(
                    LiveCode.INVALID_REQUEST,
                    "Interactive mode cannot be combined with profiling");
            }
            if (MultiplayerFiles.server()) {
                throw new RequestException(
                    LiveCode.INVALID_REQUEST,
                    "Interactive mode is not supported in multiplayer sessions");
            }
        }
        String tests = request.tests();
        SelectorParseResult selectors = HorizonQAProperties.parseSelectors(tests);
        if (!selectors.issues()
            .isEmpty())
            throw new RequestException(
                LiveCode.INVALID_REQUEST,
                selectors.issues()
                    .get(0)
                    .message());
        batch = reload.forRun(request, batch);
        ClassPlan plan = batch.plan;

        GameTestCatalog catalog;
        try {
            catalog = GameTestRegistry.discoverLive(startup, plan.removedHolderClasses(), plan.activeHolderClasses());
        } catch (RuntimeException | LinkageError failure) {
            throw new RequestException(LiveCode.DISCOVERY_FAILED, failure.toString(), failure);
        }
        String error = catalog.discoveryFailure(
            plan.activeHolderClasses()
                .keySet(),
            selectors.selectsAll(),
            selectors.selectors());
        if (error != null) throw new RequestException(LiveCode.DISCOVERY_FAILED, error);
        GameTestSelection selection = catalog.select(selectors.selectsAll(), selectors.selectors());
        if (!selection.infrastructureIssues()
            .isEmpty()) {
            throw new RequestException(
                LiveCode.NO_TESTS_MATCHED,
                selection.infrastructureIssues()
                    .get(0)
                    .message());
        }
        if (selection.selectedTests()
            .isEmpty()) throw new RequestException(LiveCode.NO_TESTS_MATCHED, "No valid tests matched");
        if (interactive && selection.selectedTests()
            .size() != 1) {
            throw new RequestException(
                LiveCode.INVALID_REQUEST,
                "Interactive mode requires exactly one selected test, matched " + selection.selectedTests()
                    .size());
        }
        if (selection.selectedTests()
            .size() == 1) {
            GameTestDefinition selected = selection.selectedTests()
                .get(0);
            testId = selected.getTestId();
            defaultTimeoutTicks = selected.getTimeoutTicks();
        }

        Path dir = Files.createDirectory(protocol.run(request.seq()));
        OverlayResourceLoader resources = new OverlayResourceLoader(
            plan.overlayResources(),
            plan.deletedStructureResources());
        RunOptions options = RunOptions.live(
            tests,
            selectors.selectsAll(),
            dir.toFile(),
            protocol.sessionId + "-" + request.seq(),
            resources,
            keep ? (instance, cell) -> captureFailure(cell) : null,
            interactive);
        ReportedRun run = ReportedRun
            .live(catalog, selection.selectedTests(), options, sweep, (result, cells, failed) -> {
                HeldCells held = failed.isEmpty() ? null : new HeldCells(failed, snapshots);
                JsonObject data = LiveProtocol.runData(result, options, batch.applied(), held);
                try {
                    TickProfile finished = finishProfile();
                    if (finished != null) data.add("profile", LiveProtocol.profileSummary(finished));
                } catch (UncheckedIOException failure) {
                    done.complete(failure(LiveCode.INTERNAL_ERROR, failure.toString()), cells, held);
                    return;
                }
                boolean interrupted = result.issues()
                    .stream()
                    .anyMatch(issue -> "EXECUTION_ABORTED".equals(issue.kind()));
                LiveCode code = interrupted ? LiveCode.RUN_INTERRUPTED : LiveCode.OK;
                String message = interrupted ? "Reported run was interrupted" : null;
                if (interactive) data.addProperty("interactive", true);
                done.complete(protocol.reply(request, code, message, replyBatch().warnings, data), cells, held);
            });
        beforeStart.run();
        if (profiling != null) {
            profile = TickProfiler.start(
                "run",
                profiling.warmupTicks(),
                profiling.sampleTicks(),
                () -> dir.resolve("profile.json")
                    .toFile());
        }
        if (run.start() == ReportedRun.StartStatus.ALREADY_ACTIVE) {
            throw new RequestException(LiveCode.BUSY, "Another runner acquired the server");
        }
    }

    private void captureFailure(TestCell cell) {
        CellSnapshot snapshot = CellInspector.forCell(cell)
            .capture(
                MinecraftServer.getServer()
                    .worldServerForDimension(0),
                tick.getAsLong(),
                logs);
        try {
            Path file = Files.createDirectories(
                HorizonQAProperties.artifactDirectory(cell.testId())
                    .toPath())
                .resolve("failure-state.json")
                .toAbsolutePath();
            LiveProtocol.write(file, LiveProtocol.JSON.toJson(snapshot));
            snapshots.put(cell.testId(), file.toString());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

}
