package com.gtnewhorizons.horizonqa.live;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.launchwrapper.Launch;
import net.minecraft.network.play.server.S00PacketKeepAlive;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.internal.FatalErrors;
import com.gtnewhorizons.horizonqa.internal.GameTestCatalog;
import com.gtnewhorizons.horizonqa.internal.GameTestInstance;
import com.gtnewhorizons.horizonqa.internal.GameTestRunner;
import com.gtnewhorizons.horizonqa.internal.GameTestStatus;
import com.gtnewhorizons.horizonqa.internal.GridSweeper;
import com.gtnewhorizons.horizonqa.internal.HeldCells;
import com.gtnewhorizons.horizonqa.internal.InteractiveScenario;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles;
import com.gtnewhorizons.horizonqa.internal.ReportedRun;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.LiveMailbox.StatusSnapshot;
import com.gtnewhorizons.horizonqa.live.LiveProtocol.LiveRequest;
import com.gtnewhorizons.horizonqa.live.inspect.CellInspector;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot;
import com.gtnewhorizons.horizonqa.live.inspect.RunLogBuffer;
import com.gtnewhorizons.horizonqa.live.inspect.SyncedState;
import com.gtnewhorizons.horizonqa.live.profile.TickProfiler;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanWarning;

import cpw.mods.fml.common.FMLCommonHandler;

/** Owns one launch baseline and advances live commands only between complete server ticks. */
public final class LiveSession {

    private final Thread serverThread = Thread.currentThread();
    private final GameTestCatalog startupCatalog;
    private final LiveProtocol protocol;
    private final LiveMailbox mailbox;
    private final LiveReload reload;

    private final RunLogBuffer logs = new RunLogBuffer();

    // Publish one atomic state to the client thread without exposing server-owned run state
    private enum Pause {
        NONE,
        ORDINARY,
        INTERACTIVE
    }

    private volatile Pause pauseState = Pause.NONE;
    private HeldCells held;
    private Step step;
    private String pendingBreakpoint;
    private String breakpoint;
    private boolean ignoreBreakpoints;
    private long tick;
    private long lastTickNanos;
    private int completedRuns;
    private LiveRun active;
    private PendingReply pendingReply;
    private PendingClient<?> pendingClient;
    private boolean handoff;
    private Map<String, PlayerSnapshot> players;
    private long lastHeartbeat;
    private volatile boolean clientIdle;
    private volatile Shutdown shutdown;
    private boolean closed;

    private static final class Step {

        final LiveRequest request;
        final MinecraftServer server;
        final CellInspector target;
        final CellSnapshot before;
        final SyncedState syncedBefore;
        int remaining;
        int executed;

        Step(LiveRequest request, int remaining, MinecraftServer server, CellInspector target, CellSnapshot before,
            SyncedState syncedBefore) {
            this.server = server;
            this.request = request;
            this.remaining = remaining;
            this.target = target;
            this.before = before;
            this.syncedBefore = syncedBefore;
        }
    }

    @Desugar
    private record PendingClient<T> (LiveRequest request, CompletableFuture<T> result, Consumer<T> finish,
        long started) {

        void complete() {
            finish.accept(result.getNow(null));
        }
    }

    @Desugar
    private record Shutdown(String reason, String message) {}

    @Desugar
    record PendingReply(String json, List<TestCell> cells) {

        String settle(WorldServer world) {
            JsonObject reply = null;
            for (TestCell cell : cells) {
                GridSweeper.clearEntities(world, cell);
                if (GridSweeper.isCellEmpty(world, cell)) continue;
                if (reply == null) reply = LiveProtocol.JSON.fromJson(json, JsonObject.class);
                PlanWarning warning = new PlanWarning("CELL_NOT_EMPTY", cell.testId(), "Test cell did not clear");
                reply.getAsJsonArray("warnings")
                    .add(LiveProtocol.JSON.toJsonTree(warning));
            }
            return reply == null ? json : LiveProtocol.JSON.toJson(reply);
        }
    }

    LiveSession(GameTestCatalog catalog, LiveProtocol protocol) throws IOException {
        startupCatalog = catalog;
        this.protocol = protocol;
        reload = new LiveReload(protocol);
        for (String dir : new String[] { "requests", "replies", "runs" }) {
            Files.createDirectories(protocol.root.resolve(dir));
        }
        mailbox = new LiveMailbox(protocol);
    }

    /** Opens the server mailbox after startup discovery. Invalid combinations must never start another runner. */
    public static void open(GameTestCatalog catalog) {
        try {
            Path root = Paths.get(HorizonQAProperties.liveDir());
            Files.createDirectories(root);
            validate(root);
            LiveSession session = new LiveSession(
                catalog,
                new LiveProtocol(
                    root,
                    UUID.randomUUID()
                        .toString()));
            if (HorizonQAMod.proxy.isClientLiveMode() || MultiplayerFiles.server()) {
                MinecraftServer server = MinecraftServer.getServer();
                if (!server.getConfigurationManager().playerEntityList.isEmpty()) {
                    session.players = PlayerSnapshot.captureAll(server);
                }
            }
            session.start();
        } catch (IOException | RuntimeException | LinkageError failure) {
            HorizonQAMod.LOG.error("Live session startup failed", failure);
            LiveGate.shutdown("startup-failed", failure.toString());
            if (HorizonQAMod.proxy.isClientLiveMode()) HorizonQAMod.proxy.stopLiveRuntime(2);
            else FMLCommonHandler.instance()
                .exitJava(2, false);
        }
    }

    static void closeBeforeStartup(String reason, String message) {
        try {
            Path root = Files.createDirectories(Paths.get(HorizonQAProperties.liveDir()));
            if (!Files.exists(root.resolve("ready.json")) && !Files.exists(root.resolve("closed.json"))) {
                new LiveProtocol(
                    root,
                    UUID.randomUUID()
                        .toString()).closed(reason, message);
            }
        } catch (IOException | RuntimeException writeError) {
            HorizonQAMod.LOG.error("Cannot publish live startup failure", writeError);
        }
    }

    static void validate(Path root) {
        if (Files.exists(root.resolve("ready.json")) || Files.exists(root.resolve("closed.json"))) {
            throw new IllegalStateException("Live mode requires a fresh session directory: " + root);
        }
        if (!HorizonQAProperties.isCi() || HorizonQAProperties.autoRunTests()
            || HorizonQAProperties.stopServerAfterRun()) {
            throw new IllegalStateException(
                "Live mode requires horizonqa.mode=ci, horizonqa.autoRun=false and horizonqa.stopServer=false");
        }
        if (!HorizonQAProperties.manualSessionId()
            .isEmpty() || (HorizonQAProperties.clientTestsEnabled() && !HorizonQAMod.proxy.isClientLiveMode())) {
            throw new IllegalStateException("Live mode excludes manual sessions and client tests on dedicated servers");
        }
    }

    void start() throws IOException {
        LiveGate.attach(this);
        try {
            logs.attach();
            mailbox.start();
            protocol.ready(
                startupCatalog.tests()
                    .size());
        } catch (IOException | RuntimeException | LinkageError failure) {
            LiveGate.shutdown("startup-failed", failure.toString());
            throw failure;
        }
    }

    int redefinedClassCount() {
        return reload.state.redefinedClasses()
            .size();
    }

    int dynamicClassCount() {
        return reload.state.dynamicClassCount();
    }

    int limitTickMultiplier(int requestedMultiplier) {
        return step != null || pendingReply != null ? 1 : requestedMultiplier;
    }

    void requestBreakpoint(String reason) {
        if (!ignoreBreakpoints) pendingBreakpoint = String.valueOf(reason);
    }

    boolean beforeServerTick(MinecraftServer server) {
        if (shutdown != null) {
            LiveGate.shutdown(shutdown.reason(), shutdown.message());
            return true;
        }
        lastTickNanos = System.nanoTime();
        if (pendingBreakpoint != null) {
            breakpoint = pendingBreakpoint;
            pendingBreakpoint = null;
            pause();
            HorizonQAMod.LOG.info("[BREAKPOINT] {}", breakpoint);
            if (step != null) finishStep();
        }
        updateStatus();
        if (pendingReply != null && clientIdle) publishSettled(server);
        pollClient();
        LiveRequest request;
        while (!closed && (request = mailbox.poll()) != null) {
            try {
                dispatch(request, server);
            } catch (LiveProtocol.RequestException invalid) {
                respond(request, invalid.code, invalid.getMessage());
            } catch (IllegalArgumentException invalid) {
                respond(request, LiveCode.INVALID_REQUEST, invalid.getMessage());
            } catch (IOException | RuntimeException | LinkageError failure) {
                HorizonQAMod.LOG.error("Live command failed", failure);
                respond(request, LiveCode.INTERNAL_ERROR, failure.toString());
            }
        }
        if (isPaused() && MultiplayerFiles.server()) heartbeat(server);
        return !isPaused();
    }

    private void heartbeat(MinecraftServer server) {
        long now = System.nanoTime();
        if (now - lastHeartbeat < TimeUnit.SECONDS.toNanos(5)) return;
        lastHeartbeat = now;
        for (EntityPlayerMP player : server.getConfigurationManager().playerEntityList) {
            // Priority packets bypass the parked tick. Unmatched replies do not update vanilla ping.
            var connection = player.playerNetServerHandler.netManager;
            if (connection.isChannelOpen()) connection.scheduleOutboundPacket(new S00PacketKeepAlive(0));
        }
    }

    private <T> void awaitClient(LiveRequest request, CompletableFuture<T> result, Consumer<T> finish) {
        pendingClient = new PendingClient<>(request, result, finish, System.nanoTime());
    }

    private void pollClient() {
        PendingClient<?> pending = pendingClient;
        if (pending == null) return;
        if (!pending.result()
            .isDone()) {
            if (System.nanoTime() - pending.started() < TimeUnit.SECONDS.toNanos(5)) return;
            if (pending.result()
                .cancel(false)) {
                pendingClient = null;
                respond(pending.request(), LiveCode.INTERNAL_ERROR, "Client operation timed out after five seconds");
                return;
            }
        }
        pendingClient = null;
        try {
            pending.complete();
        } catch (RuntimeException | LinkageError failure) {
            respond(pending.request(), LiveCode.INTERNAL_ERROR, failure.toString());
        }
    }

    private void dispatch(LiveRequest request, MinecraftServer server)
        throws IOException, LiveProtocol.RequestException {
        String command = request.command();
        if (pendingClient != null && !"stop".equals(command)) {
            respond(request, LiveCode.BUSY, "Waiting for the integrated client");
            return;
        }
        if (handoff && !"reclaim".equals(command)
            && !"stop".equals(command)
            && !"command".equals(command)
            && !"inspect".equals(command)) {
            respond(request, LiveCode.INVALID_STATE, "Reclaim input first");
            return;
        }
        switch (request.command()) {
            case "stop" -> {
                if (request.seq() != 0) respond(request, LiveCode.OK, null);
                LiveGate.shutdown("stop", null);
                HorizonQAMod.proxy.stopLiveRuntime(0);
            }
            case "command" -> executeCommand(request, server);
            case "handoff" -> handoff(request, server);
            case "reclaim" -> reclaim(request, server);
            case "inspect" -> {
                if (step != null) respond(request, LiveCode.BUSY, "Step in progress");
                else inspect(request, server);
            }
            case "step" -> step(request, server);
            case "pause", "resume" -> {
                if (step != null) {
                    respond(request, LiveCode.INVALID_STATE, "Step in progress");
                    return;
                }
                if ("pause".equals(request.command())) pause();
                else resume();
                updateStatus();
                ok(request, tickData());
            }
            case "act" -> act(request);
            case "finish" -> finish(request);
            case "run", "release", "prepare", "apply", "abortPrepare" -> {
                if (active != null || GameTestRunner.isActive() || step != null) {
                    respond(request, LiveCode.BUSY, "Another run or step is active");
                    return;
                }
                if ("run".equals(request.command())) {
                    run(request, server);
                } else if (!"release".equals(request.command())) {
                    reload.dispatch(request, true);
                } else {
                    JsonObject data = new JsonObject();
                    data.addProperty("releasedCells", release(server));
                    resume();
                    updateStatus();
                    ok(request, data);
                }
            }
            default -> respond(request, LiveCode.UNSUPPORTED_COMMAND, "Unsupported command: " + request.command());
        }
    }

    private static LiveClient requireClient() {
        if (!HorizonQAMod.proxy.isClientLiveMode())
            throw new IllegalArgumentException("Requires an integrated live client");
        return HorizonQAMod.proxy.liveClient();
    }

    private void handoff(LiveRequest request, MinecraftServer server) {
        LiveClient client = requireClient();
        if (active != null || GameTestRunner.isActive() || step != null) {
            respond(request, LiveCode.BUSY, "Another run or step is active");
            return;
        }
        if (players == null) players = PlayerSnapshot.captureAll(server);
        awaitClient(request, client.handoff(), ignored -> {
            handoff = true;
            resume();
            updateStatus();
            ok(request, tickData());
        });
    }

    private void reclaim(LiveRequest request, MinecraftServer server) {
        requireClient();
        if (!handoff) {
            respond(request, LiveCode.INVALID_STATE, "Input has not been handed off");
            return;
        }
        CompletableFuture<Void> reset = new CompletableFuture<>();
        HorizonQAMod.proxy.completeLiveRun(() -> reset.complete(null));
        awaitClient(request, reset, ignored -> {
            try {
                JsonObject data = tickData();
                data.addProperty("releasedCells", release(server));
                PlayerSnapshot.restoreAll(server, players);
                handoff = false;
                updateStatus();
                ok(request, data);
            } finally {
                if (handoff) {
                    handoff = false;
                    updateStatus();
                }
            }
        });
    }

    private void executeCommand(LiveRequest request, MinecraftServer server) {
        String command = CellInspector.string(
            request.args()
                .get("command"))
            .trim();
        if (command.isEmpty()) throw new IllegalArgumentException("Expected a non-empty command");
        if (shutdown != null || server == null
            || !server.isServerRunning()
            || server.worldServers == null
            || server.worldServers.length == 0) {
            respond(request, LiveCode.INVALID_STATE, "Server is not running");
            return;
        }
        try {
            LiveCommandSender sender = new LiveCommandSender(server.worldServers[0]);
            int result = server.getCommandManager()
                .executeCommand(sender, command);
            ok(request, sender.reply(command, result));
        } catch (Throwable failure) {
            FatalErrors.rethrow(failure);
            HorizonQAMod.LOG.error("Server command failed", failure);
            respond(request, LiveCode.INTERNAL_ERROR, failure.toString());
        }
    }

    private void pause() {
        pauseState = active != null && active.interactive && !active.isFinishing() && pendingReply == null
            ? Pause.INTERACTIVE
            : Pause.ORDINARY;
        TickProfiler.markInterrupted();
    }

    private void resume() {
        breakpoint = null;
        pauseState = Pause.NONE;
    }

    boolean isPaused() {
        return pauseState != Pause.NONE;
    }

    boolean isInteractivePaused() {
        return pauseState == Pause.INTERACTIVE;
    }

    private JsonObject tickData() {
        JsonObject data = new JsonObject();
        data.addProperty("tick", tick);
        return data;
    }

    private void step(LiveRequest request, MinecraftServer server) throws LiveProtocol.RequestException {
        boolean clientDiff = request.flag("clientDiff");
        if (clientDiff) requireClient();
        if (!isPaused()) {
            respond(request, LiveCode.INVALID_STATE, "Pause before stepping");
            return;
        }
        JsonObject args = request.args();
        int ticks = CellInspector.integer(args.get("ticks"));
        if (ticks < 1 || ticks > 12000) throw new IllegalArgumentException("Expected 1..12000 ticks");
        CellInspector target = null;
        CellSnapshot before = null;
        SyncedState syncedBefore = null;
        if (args.has("inspect") || clientDiff) {
            if (args.has("inspect") && !args.get("inspect")
                .isJsonObject()) throw new IllegalArgumentException("Expected inspect object");
            target = CellInspector
                .resolve(args.has("inspect") ? args.getAsJsonObject("inspect") : new JsonObject(), held);
            WorldServer world = server.worldServerForDimension(0);
            if (args.has("inspect")) before = target.capture(world, tick, logs);
            if (clientDiff) syncedBefore = new SyncedState(target, world, PlayerSnapshot.player(server));
        }
        step = new Step(request, ticks, server, target, before, syncedBefore);
        breakpoint = null;
        pauseState = Pause.NONE;
        updateStatus();
    }

    void onServerTickEnd() {
        tick++;
        boolean settledReady = checkInteractiveReady();
        if (step == null) {
            if (settledReady) updateStatus();
            return;
        }
        step.executed++;
        if (pendingBreakpoint != null || (--step.remaining > 0 && !settledReady)) return;
        pause();
        finishStep();
    }

    private boolean checkInteractiveReady() {
        if (active == null || !active.interactive || !active.hasOutstandingRequest() || active.isFinishing()) {
            return false;
        }
        GameTestInstance instance = ReportedRun.activeInteractiveInstance();
        if (instance == null || !instance.isInteractiveReady()) return false;
        pause();
        publishInteractiveReady(instance);
        return true;
    }

    private void publishInteractiveReady(GameTestInstance instance) {
        LiveRequest target = active.outstandingRequest();
        LiveReload.Batch replyBatch = active.replyBatch();
        InteractiveScenario scenario = instance.interactive();
        InteractiveScenario.BodyResult body = scenario.lastBodyResult();
        InteractiveScenario.Snapshot snapshot = scenario.snapshot(active.request.seq(), active.testId());
        JsonObject data = LiveProtocol.bodyResultData(body, snapshot, replyBatch.applied());
        String json = protocol.reply(target, LiveCode.OK, null, replyBatch.warnings, data);
        active.clearOutstandingRequest();
        active.clearActionBatch();
        try {
            LiveProtocol.write(protocol.replyFile(target.seq()), json);
        } catch (IOException failure) {
            HorizonQAMod.LOG.error("Cannot publish interactive ready reply", failure);
        }
    }

    private void act(LiveRequest request) throws IOException, LiveProtocol.RequestException {
        if (step != null) {
            respond(request, LiveCode.BUSY, "Step in progress");
            return;
        }
        long runSeq = request.scenarioSequence();
        String action = CellInspector.string(
            request.args()
                .get("action"))
            .trim();
        int dot = action.lastIndexOf('.');
        if (dot <= 0 || dot >= action.length() - 1
            || action.chars()
                .anyMatch(Character::isWhitespace)) {
            throw new LiveProtocol.RequestException(
                LiveCode.INVALID_REQUEST,
                "Expected action as package.Class.method");
        }
        Integer requestedTimeout = null;
        if (request.args()
            .has("timeoutTicks")) {
            int value = CellInspector.integer(
                request.args()
                    .get("timeoutTicks"));
            if (value <= 0) {
                throw new LiveProtocol.RequestException(LiveCode.INVALID_REQUEST, "Expected positive timeoutTicks");
            }
            requestedTimeout = value;
        }
        if (active == null || !active.interactive) {
            respond(request, LiveCode.INVALID_STATE, "No interactive scenario is open");
            return;
        }
        if (active.request.seq() != runSeq) {
            respond(
                request,
                LiveCode.INVALID_STATE,
                "Scenario sequence " + runSeq + " does not match open scenario " + active.request.seq());
            return;
        }
        GameTestInstance instance = ReportedRun.activeInteractiveInstance();
        if (active.hasOutstandingRequest() || active.isFinishing()
            || pendingReply != null
            || instance == null
            || !instance.isInteractiveReady()) {
            respond(request, LiveCode.BUSY, "Interactive scenario is not ready");
            return;
        }
        LiveReload.Batch actionBatch = reload.forAction(request, active.preparationPlan());
        Method method = resolveActionMethod(action, action.substring(0, dot), action.substring(dot + 1));
        int timeoutTicks = requestedTimeout != null ? requestedTimeout : active.defaultTimeoutTicks();
        active.beginAction(request, actionBatch);
        breakpoint = null;
        instance.runInteractiveAction(action, method, timeoutTicks);
        if (instance.isInteractiveReady()) {
            pause();
            publishInteractiveReady(instance);
        } else {
            resume();
        }
        updateStatus();
    }

    private static Method resolveActionMethod(String action, String className, String methodName)
        throws LiveProtocol.RequestException {
        ClassLoader loader = Launch.classLoader != null ? Launch.classLoader : LiveSession.class.getClassLoader();
        Class<?> owner;
        try {
            owner = Class.forName(className, false, loader);
        } catch (ClassNotFoundException failure) {
            throw new LiveProtocol.RequestException(
                LiveCode.INVALID_REQUEST,
                "Action class not found: " + className,
                failure);
        } catch (LinkageError failure) {
            throw new LiveProtocol.RequestException(
                LiveCode.INVALID_REQUEST,
                "Cannot load action class " + className + ": " + failure,
                failure);
        }
        if (!Modifier.isPublic(owner.getModifiers())) {
            throw new LiveProtocol.RequestException(
                LiveCode.INVALID_REQUEST,
                "Action class must be public: " + className);
        }
        Method method;
        try {
            method = owner.getDeclaredMethod(methodName, GameTestHelper.class);
        } catch (NoSuchMethodException failure) {
            throw new LiveProtocol.RequestException(
                LiveCode.INVALID_REQUEST,
                "Expected public static void " + methodName + "(GameTestHelper) on " + className,
                failure);
        } catch (LinkageError failure) {
            throw new LiveProtocol.RequestException(
                LiveCode.INVALID_REQUEST,
                "Cannot inspect action " + action + ": " + failure,
                failure);
        }
        if (!Modifier.isPublic(method.getModifiers()) || !Modifier.isStatic(method.getModifiers())
            || method.getReturnType() != void.class) {
            throw new LiveProtocol.RequestException(
                LiveCode.INVALID_REQUEST,
                "Expected public static void " + methodName + "(GameTestHelper) on " + className);
        }
        return method;
    }

    private void finish(LiveRequest request) throws IOException, LiveProtocol.RequestException {
        long runSeq = request.scenarioSequence();
        if (active == null) {
            String saved = protocol.completedScenario(runSeq, request);
            if (saved != null) {
                LiveProtocol.write(protocol.replyFile(request.seq()), saved);
                return;
            }
            respond(request, LiveCode.INVALID_STATE, "No interactive scenario for sequence " + runSeq);
            return;
        }
        if (!active.interactive || active.request.seq() != runSeq) {
            respond(
                request,
                LiveCode.INVALID_STATE,
                active.interactive
                    ? "Scenario sequence " + runSeq + " does not match open scenario " + active.request.seq()
                    : "Active run is not interactive");
            return;
        }
        if (active.isFinishing() || pendingReply != null) {
            respond(request, LiveCode.BUSY, "Finish is already in progress");
            return;
        }
        if (step != null) {
            respond(step.request, LiveCode.RUN_INTERRUPTED, "Interrupted by finish");
            step = null;
        }
        GameTestInstance instance = ReportedRun.activeInteractiveInstance();
        if (active.hasOutstandingRequest() || instance == null || !instance.isInteractiveReady()) {
            LiveRequest interrupted = active.outstandingRequest();
            if (interrupted != null) {
                respond(interrupted, LiveCode.RUN_INTERRUPTED, "Interrupted by finish");
            }
            active.beginFinish(request);
            ReportedRun.requestAbort("Interactive scenario finished during execution");
            resume();
            updateStatus();
            return;
        }
        active.beginFinish(request);
        resume();
        instance.finishInteractive();
        updateStatus();
    }

    private void finishStep() {
        Step current = step;
        step = null;
        updateStatus();
        JsonObject data = tickData();
        data.addProperty("ticksExecuted", current.executed);
        try {
            if (current.before != null) {
                CellSnapshot after = current.target.capture(current.server.worldServerForDimension(0), tick, logs);
                data.add("diff", CellSnapshot.diff(current.before, after));
            }
            if (current.syncedBefore != null) {
                SyncedState after = new SyncedState(
                    current.target,
                    current.server.worldServerForDimension(0),
                    PlayerSnapshot.player(current.server));
                awaitClient(
                    current.request,
                    requireClient().compare(current.target, current.syncedBefore, after),
                    diff -> {
                        data.add("clientDiff", diff);
                        ok(current.request, data);
                    });
            } else ok(current.request, data);
        } catch (RuntimeException | LinkageError failure) {
            respond(current.request, LiveCode.INTERNAL_ERROR, failure.toString());
        }
    }

    private void inspect(LiveRequest request, MinecraftServer server)
        throws IOException, LiveProtocol.RequestException {
        JsonObject args = request.args();
        boolean gui = request.flag("gui");
        LiveClient client = gui ? requireClient() : null;
        JsonObject data = new JsonObject();
        if (!gui || args
            .has("testId") || args.has("box") || args.has("label") || args.has("include") || args.has("maxBlocks")) {
            inspectWorld(request, server, data);
        }
        if (client == null) ok(request, data);
        else awaitClient(request, client.inspectGui(), screen -> {
            data.add("gui", screen);
            ok(request, data);
        });
    }

    private void inspectWorld(LiveRequest request, MinecraftServer server, JsonObject data) throws IOException {
        CellInspector target = CellInspector.resolve(request.args(), held);
        CellSnapshot snapshot = target.capture(server.worldServerForDimension(0), tick, logs);
        Path file = Files.createDirectories(protocol.root.resolve("inspect"))
            .resolve(LiveProtocol.sequence(request.seq()) + ".json");
        LiveProtocol.write(file, LiveProtocol.JSON.toJson(snapshot));
        data.addProperty("file", file.toString());
        data.add("summary", snapshot.summary());
        data.addProperty("truncated", snapshot.truncated());
        data.addProperty("logsTruncated", snapshot.logsTruncated());
    }

    /** Close server containers first so the sweep also removes dropped workbench contents. */
    public static void clearCells(WorldServer world, List<TestCell> cells) {
        try {
            if (HorizonQAMod.proxy.isClientLiveMode() || MultiplayerFiles.server())
                PlayerSnapshot.closeContainers(MinecraftServer.getServer());
        } finally {
            GridSweeper.clearCells(world, cells);
        }
    }

    private int release(MinecraftServer server) {
        if (held == null) return 0;
        List<TestCell> cells = held.cells();
        try {
            clearCells(server.worldServerForDimension(0), cells);
        } finally {
            HorizonQAMod.CHUNK_LOADER.releaseAll();
        }
        held = null;
        resume();
        return cells.size();
    }

    private void updateStatus() {
        String state;
        if (closed) state = "STOPPING";
        else if (handoff) state = "HANDOFF";
        else if (isPaused()) state = held == null ? "PAUSED" : "HELD";
        else state = active == null && step == null ? "IDLE" : "RUNNING";
        InteractiveScenario.Snapshot scenario = null;
        if (active != null && active.interactive && !active.isFinishing() && pendingReply == null) {
            GameTestInstance instance = ReportedRun.activeInteractiveInstance();
            if (instance != null && instance.interactive() != null
                && !instance.interactive()
                    .isTerminated()) {
                scenario = instance.interactive()
                    .snapshot(active.request.seq(), active.testId());
            } else if (active.testId() != null) {
                scenario = new InteractiveScenario.Snapshot(
                    active.request.seq(),
                    active.testId(),
                    InteractiveScenario.Phase.PREPARING,
                    GameTestStatus.RUNNING.name(),
                    Collections.emptyList());
            }
        }
        mailbox.update(
            new StatusSnapshot(
                state,
                active == null ? null : active.request.seq(),
                tick,
                lastTickNanos,
                Thread.currentThread(),
                completedRuns,
                redefinedClassCount(),
                dynamicClassCount(),
                held == null ? 0
                    : held.cells()
                        .size(),
                breakpoint,
                scenario));
    }

    private void run(LiveRequest request, MinecraftServer server) throws LiveProtocol.RequestException {
        boolean interactive = request.flag("interactive");
        LiveRun.ProfileOptions profiling = LiveRun.profileOptions(request.args());
        LiveRun run = new LiveRun(protocol, request, interactive, logs, () -> tick + 1);
        active = run;
        try {
            boolean startPaused = request.flag("startPaused");
            boolean keep = request.flag("keepOnFailure");
            ignoreBreakpoints = request.flag("ignoreBreakpoints");
            run.start(startupCatalog, reload, keep, profiling, LiveSession::clearCells, () -> {
                release(server);
                breakpoint = null;
                logs.clear();
                updateStatus();
                if (players == null && HorizonQAMod.proxy.isClientLiveMode()) {
                    players = PlayerSnapshot.captureAll(server);
                }
            }, this::completed);
            if (pendingReply == null) {
                if (startPaused) pause();
                else pauseState = Pause.NONE;
            }
            updateStatus();
        } catch (LiveProtocol.RequestException rejection) {
            if (rejection.getCause() != null) HorizonQAMod.LOG.warn("Live request rejected", rejection);
            publish(run.request, run.failure(rejection.code, rejection.getMessage()));
        } catch (IOException | RuntimeException | LinkageError failure) {
            HorizonQAMod.LOG.error("Live run failed", failure);
            publish(run.request, run.failure(LiveCode.INTERNAL_ERROR, failure.toString()));
        }
    }

    void holdFailures(HeldCells failed) {
        held = failed;
        if (held == null) return;
        if (step != null) step.remaining = 1;
        else pause();
    }

    private void completed(String json, List<TestCell> cells, HeldCells failed) {
        holdFailures(failed);
        completedRuns++;
        if (closed || !active.interactive) json = saveRun(json);
        if (closed) return;
        pendingReply = new PendingReply(json, cells);
        clientIdle = false;
        HorizonQAMod.proxy.completeLiveRun(() -> clientIdle = true);
    }

    private String saveRun(String json) {
        try {
            LiveProtocol.write(
                protocol.run(active.request.seq())
                    .resolve("live.json"),
                json);
            return json;
        } catch (IOException | RuntimeException failure) {
            HorizonQAMod.LOG.error("Cannot publish run metadata", failure);
            return protocol.reply(
                active.request,
                LiveCode.INTERNAL_ERROR,
                failure.toString(),
                Collections.emptyList(),
                new JsonObject());
        }
    }

    private void publishSettled(MinecraftServer server) {
        PendingReply reply = pendingReply;
        pendingReply = null;
        String settled;
        try {
            if (players != null) PlayerSnapshot.restoreAll(server, players);
            settled = reply.cells()
                .isEmpty() ? reply.json() : reply.settle(server.worldServerForDimension(0));
        } catch (RuntimeException | LinkageError failure) {
            settled = protocol.reply(
                active.request,
                LiveCode.INTERNAL_ERROR,
                failure.toString(),
                Collections.emptyList(),
                new JsonObject());
        }
        // Persist only after player restoration and the final cell check, so a retry sees the same result
        if (active.interactive) settled = saveRun(settled);
        LiveRequest target = active.outstandingRequest();
        if (target != null && target != active.request) {
            settled = LiveProtocol.addressedTo(LiveProtocol.JSON.fromJson(settled, JsonObject.class), target);
        }
        publish(target, settled);
    }

    private void finishActiveProfile() {
        try {
            active.finishProfile();
        } catch (UncheckedIOException failure) {
            HorizonQAMod.LOG.error("Cannot finish live profile", failure);
        }
    }

    private void publish(LiveRequest target, String json) {
        finishActiveProfile();
        active = null;
        updateStatus();
        if (target == null) return;
        Path file = protocol.replyFile(target.seq());
        try {
            LiveProtocol.write(file, json);
        } catch (IOException failure) {
            HorizonQAMod.LOG.error("Cannot publish live run reply", failure);
        }
    }

    private void respond(LiveRequest request, LiveCode code, String message) {
        respond(request, code, message, new JsonObject());
    }

    private void ok(LiveRequest request, JsonObject data) {
        respond(request, LiveCode.OK, null, data);
    }

    private void respond(LiveRequest request, LiveCode code, String message, JsonObject data) {
        try {
            protocol.respond(request, code, message, data);
        } catch (IOException failure) {
            HorizonQAMod.LOG.error("Cannot publish live command reply", failure);
        }
    }

    // LiveGate serializes requests. Only the server thread can sweep the world and release chunk tickets.
    boolean requestShutdown(String reason, String message) {
        if (shutdown == null) shutdown = new Shutdown(reason, message);
        return Thread.currentThread() == serverThread;
    }

    void close() {
        closed = true;
        if (MultiplayerFiles.server()) {
            try {
                MultiplayerFiles.requestStop();
            } catch (UncheckedIOException failure) {
                HorizonQAMod.LOG.error("Cannot signal multiplayer shutdown", failure);
            }
        }
        updateStatus();
        mailbox.close();
        logs.close();
        if (pendingClient != null) {
            pendingClient.result()
                .cancel(false);
            respond(pendingClient.request(), LiveCode.RUN_INTERRUPTED, "Session closed during client operation");
            pendingClient = null;
        }
        if (step != null) {
            respond(step.request, LiveCode.RUN_INTERRUPTED, "Session closed during step");
            step = null;
        }
        if (active != null) {
            LiveRequest pending = active.outstandingRequest();
            if (pendingReply != null && active.interactive) saveRun(pendingReply.json());
            if (pendingReply == null) {
                ReportedRun.requestAbort("Live session stopped");
                try {
                    ReportedRun.shutdown();
                } catch (RuntimeException | LinkageError failure) {
                    HorizonQAMod.LOG.error("Cannot finish interrupted live run", failure);
                }
            }
            finishActiveProfile();
            if (pending != null) {
                respond(pending, LiveCode.RUN_INTERRUPTED, "Live session ended: " + shutdown.reason());
            }
            active = null;
            pendingReply = null;
        }
        if (held != null) {
            try {
                release(MinecraftServer.getServer());
            } catch (RuntimeException | LinkageError failure) {
                HorizonQAMod.LOG.error("Cannot release held test cells during shutdown", failure);
            }
        }
        if (handoff) {
            try {
                PlayerSnapshot.restoreAll(MinecraftServer.getServer(), players);
            } catch (RuntimeException | LinkageError failure) {
                HorizonQAMod.LOG.error("Cannot restore player during shutdown", failure);
            }
            handoff = false;
        }
        try {
            protocol.closed(shutdown.reason(), shutdown.message());
        } catch (IOException failure) {
            HorizonQAMod.LOG.error("Cannot publish live shutdown", failure);
        }
    }
}
