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

import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.HorizonQAProperties.SelectorParseResult;
import com.gtnewhorizons.horizonqa.internal.GameTestCatalog;
import com.gtnewhorizons.horizonqa.internal.GameTestRegistry;
import com.gtnewhorizons.horizonqa.internal.GameTestSelection;
import com.gtnewhorizons.horizonqa.internal.HeldCells;
import com.gtnewhorizons.horizonqa.internal.ReportedRun;
import com.gtnewhorizons.horizonqa.internal.RunOptions;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.LiveRequest;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.RequestException;
import com.gtnewhorizons.horizonqa.live.inspect.CellInspector;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot;
import com.gtnewhorizons.horizonqa.live.inspect.RunLogBuffer;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan;
import com.gtnewhorizons.horizonqa.structure.OverlayResourceLoader;

/** One server-thread request. Only serialized results, paths and coordinates escape completion. */
final class LiveRun {

    private final LiveProtocol protocol;
    final LiveRequest request;
    private LiveReload.Batch batch = new LiveReload.Batch();
    private final Map<String, String> snapshots = new LinkedHashMap<>();
    private final RunLogBuffer logs;
    private final LongSupplier tick;

    @FunctionalInterface
    interface Completion {

        void complete(String json, List<TestCell> swept, HeldCells held);
    }

    LiveRun(LiveProtocol protocol, LiveRequest request, RunLogBuffer logs, LongSupplier tick) {
        this.logs = logs;
        this.tick = tick;
        this.protocol = protocol;
        this.request = request;
    }

    String failure(LiveCode code, String message) {
        JsonObject data = new JsonObject();
        if (batch.hasChanges()) {
            data.add("applied", batch.applied());
        }
        return protocol.reply(request, code, message, batch.warnings, data);
    }

    void start(GameTestCatalog startup, LiveReload reload, boolean keep, BiConsumer<WorldServer, List<TestCell>> sweep,
        Runnable beforeStart, Completion done) throws IOException, RequestException {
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
            keep ? (instance, cell) -> captureFailure(cell) : null);
        ReportedRun run = ReportedRun
            .live(catalog, selection.selectedTests(), options, sweep, (result, cells, failed) -> {
                HeldCells held = failed.isEmpty() ? null : new HeldCells(failed, snapshots);
                JsonObject data = LiveProtocol.runData(result, options, batch.applied(), held);
                boolean interrupted = result.issues()
                    .stream()
                    .anyMatch(issue -> "EXECUTION_ABORTED".equals(issue.kind()));
                done.complete(
                    protocol.reply(
                        request,
                        interrupted ? LiveCode.RUN_INTERRUPTED : LiveCode.OK,
                        interrupted ? "Reported run was interrupted" : null,
                        batch.warnings,
                        data),
                    cells,
                    held);
            });
        beforeStart.run();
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
