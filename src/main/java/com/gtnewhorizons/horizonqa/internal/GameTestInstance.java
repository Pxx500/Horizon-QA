package com.gtnewhorizons.horizonqa.internal;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import net.minecraft.world.WorldServer;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.github.bsideup.jabel.Desugar;
import com.google.common.base.Ticker;
import com.gtnewhorizons.horizonqa.api.GameTestAssertException;
import com.gtnewhorizons.horizonqa.api.GameTestAssumptionException;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.GameTestInfrastructureException;
import com.gtnewhorizons.horizonqa.api.PlacedStructure;
import com.gtnewhorizons.horizonqa.api.TestIsolationViolation;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.api.TickCallbackHandle;
import com.gtnewhorizons.horizonqa.api.event.AssertionFailed;
import com.gtnewhorizons.horizonqa.api.event.IsolationViolation;
import com.gtnewhorizons.horizonqa.api.event.TestFinished;
import com.gtnewhorizons.horizonqa.api.event.TestStarted;
import com.gtnewhorizons.horizonqa.api.event.TickCallbackStateChanged;
import com.gtnewhorizons.horizonqa.report.CaseTiming;
import com.gtnewhorizons.horizonqa.report.StepResult;
import com.gtnewhorizons.horizonqa.structure.HybridStructureTemplate;
import com.gtnewhorizons.horizonqa.structure.StructurePlacer;

public class GameTestInstance {

    private static final Logger LOG = LogManager.getLogger("GameTest");

    private final GameTestDefinition definition;
    private final Ticker ticker;
    private final ElapsedTimer totalTime;
    private final ElapsedTimer executionTime;
    private final ElapsedTimer cleanupTime;
    private final int originX;
    private final int originY;
    private final int originZ;
    private final PlacedStructure structure;
    private final TestCell cell;

    private GameTestStatus status = GameTestStatus.NOT_STARTED;
    private int tickCount = 0;
    private GameTestHelper helper;
    private InteractiveScenario interactive;
    private EachTickCallback runningCallback;
    private Throwable failureCause;
    private Throwable cleanupFailureCause;
    private String failureContext = "";
    private SequenceRunner sequence;
    private BooleanSupplier succeedWhen;
    private boolean succeedAtTimeout;
    private final List<EachTickCallback> eachTickCallbacks = new ArrayList<>();
    private final List<DelayedAction> delayedActions = new ArrayList<>();
    private final List<Runnable> cleanupCallbacks = new ArrayList<>();
    private final Deque<AsyncCleanup> asynchronousCleanup = new ArrayDeque<>();
    private CompletableFuture<?> cleanupInFlight;
    private int cleanupTicks;
    private Error fatalCleanupFailure;
    private boolean cleaningUp;
    private Runnable beforeFailureCleanup;
    private final List<String> warnings = new ArrayList<>();
    private final List<String> diagnostics = new ArrayList<>();
    private final TestEventRecorder recorder = new TestEventRecorder();

    private int failX, failY, failZ;
    private boolean hasFailPosition;

    public GameTestInstance(GameTestDefinition definition, int originX, int originY, int originZ) {
        this(definition, originX, originY, originZ, null);
    }

    public GameTestInstance(GameTestDefinition definition, int originX, int originY, int originZ,
        HybridStructureTemplate template) {
        this(definition, originX, originY, originZ, template, Ticker.systemTicker());
    }

    GameTestInstance(GameTestDefinition definition, int originX, int originY, int originZ,
        HybridStructureTemplate template, Ticker ticker) {
        this.ticker = ticker;
        totalTime = new ElapsedTimer(ticker);
        executionTime = new ElapsedTimer(ticker);
        cleanupTime = new ElapsedTimer(ticker);
        this.definition = definition;
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
        this.structure = new PlacedStructure(
            definition == null ? "<unknown>" : definition.getTemplateName(),
            TestPos.at(originX, originY, originZ),
            template,
            definition == null ? 0 : definition.getRotation());
        int rotation = definition == null ? 0 : definition.getRotation();
        this.cell = TestCell.reserve(
            definition == null ? "<unknown>" : definition.getTestId(),
            TestPos.at(originX, originY, originZ),
            template == null ? 0 : StructurePlacer.placedSizeX(template, rotation),
            template == null ? 0 : template.getSizeY(),
            template == null ? 0 : StructurePlacer.placedSizeZ(template, rotation));
    }

    public TestCell getCell() {
        return cell;
    }

    public void enableInteractive() {
        if (status != GameTestStatus.NOT_STARTED) {
            throw new IllegalStateException("Interactive mode must be enabled before start");
        }
        interactive = new InteractiveScenario();
    }

    public boolean isInteractive() {
        return interactive != null;
    }

    public InteractiveScenario interactive() {
        return interactive;
    }

    public boolean isInteractiveReady() {
        return interactive != null && interactive.isReady();
    }

    public boolean isExecuting() {
        return status == GameTestStatus.RUNNING && (interactive == null || interactive.isExecuting());
    }

    boolean canTickSequence() {
        return !status.isDone() && (interactive == null || interactive.isExecuting());
    }

    public boolean hasFailed() {
        if (interactive != null && interactive.hasFailure()) return true;
        return switch (status) {
            case FAILED, ERROR, TIMED_OUT -> true;
            case NOT_STARTED, RUNNING, SKIPPED, PASSED -> false;
        };
    }

    /** Whether success and failure end the current body instead of the case. */
    private boolean scenarioOpen() {
        return interactive != null && !interactive.isTerminated();
    }

    /**
     * Whether the running code may complete the current body. Callbacks from earlier bodies stay active as supply or
     * invariants. They can fail a later action, but only the action itself can arrange its success.
     */
    private boolean controlsCompletion() {
        return !scenarioOpen() || (interactive.isExecuting() && authorBody() == interactive.bodyNumber());
    }

    /** The body whose code is running. A callback registered by another callback belongs to the same body. */
    private int authorBody() {
        if (runningCallback != null) return runningCallback.body;
        return interactive == null ? 0 : interactive.bodyNumber();
    }

    void setSettleCondition(BooleanSupplier condition) {
        if (interactive != null) interactive.setSettleCondition(condition);
    }

    public void start(WorldServer world) {
        totalTime.start();
        executionTime.start();
        status = GameTestStatus.RUNNING;
        helper = new GameTestHelper(this, world, originX, originY, originZ);
        if (interactive != null) {
            addDiagnostic("interactive=true");
            interactive.beginPreparation(definition.getTimeoutTicks());
        }
        recorder.record(
            () -> new TestStarted(
                recorder.clock()
                    .tick(),
                definition.getTestId(),
                new TestPos(originX, originY, originZ)));
        try {
            Object[] suppliedArguments = definition.getArguments();
            Object[] invocationArguments = new Object[suppliedArguments.length + 1];
            invocationArguments[0] = helper;
            System.arraycopy(suppliedArguments, 0, invocationArguments, 1, suppliedArguments.length);
            definition.getMethod()
                .invoke(null, invocationArguments);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            FatalErrors.rethrow(cause);
            fail(cause != null ? cause : e);
        } catch (IllegalAccessException | RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    /** Invokes one newly loaded action body against this open interactive instance and helper. */
    public void runInteractiveAction(String actionName, Method method, int timeoutTicks) {
        if (interactive == null || !interactive.isReady() || status != GameTestStatus.RUNNING) {
            throw new IllegalStateException("Interactive scenario is not ready for an action");
        }
        addDiagnostic("interactiveAction=" + actionName);
        interactive.beginAction(actionName, timeoutTicks, stepResults().size());
        try {
            method.invoke(null, helper);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            FatalErrors.rethrow(cause);
            fail(cause != null ? cause : e);
        } catch (Throwable e) {
            // A static initializer can throw any error directly through reflection
            FatalErrors.rethrow(e);
            fail(e);
        }
        if (scenarioOpen() && interactive.phase() == InteractiveScenario.Phase.SETTLING) {
            pollSettle(false);
        }
    }

    /** Applies the retained interactive outcome and runs the normal cleanup path once. */
    public void finishInteractive() {
        if (interactive == null || interactive.isTerminated() || status != GameTestStatus.RUNNING) {
            throw new IllegalStateException("No open interactive scenario to finish");
        }
        interactive.terminate();
        succeedWhen = null;
        succeedAtTimeout = false;
        delayedActions.clear();
        InteractiveScenario.Failure failure = interactive.failure();
        if (failure == null) {
            status = GameTestStatus.PASSED;
        } else {
            status = failure.status();
            failureContext = failure.context();
            setFailureCause(failure.cause());
        }
        runCleanup();
    }

    void failSetup(GameTestInfrastructureException cause) {
        if (status != GameTestStatus.NOT_STARTED) return;
        if (interactive != null) interactive.terminate();
        status = GameTestStatus.RUNNING;
        fail(cause);
    }

    void abortExecution(String message, Throwable cause) {
        if (status != GameTestStatus.RUNNING) return;
        GameTestInfrastructureException failure = new GameTestInfrastructureException("EXECUTION_ABORTED", message);
        if (cause != null) failure.initCause(cause);
        if (interactive != null) {
            Throwable held = interactive.heldFailureCause();
            if (held != null && held != cause) failure.addSuppressed(held);
            interactive.terminate();
        }
        fail(failure);
    }

    public void tickStart() {
        if (status != GameTestStatus.RUNNING) return;
        tickCount++;
        recorder.clock()
            .advance();
        if (interactive != null) interactive.onTickStart();

        // World effects such as a redstone pulse must end on time even if the body that started them is over
        Iterator<DelayedAction> it = delayedActions.iterator();
        while (it.hasNext()) {
            DelayedAction action = it.next();
            if (tickCount < action.triggerTick) continue;
            it.remove();
            try {
                action.action.run();
            } catch (Throwable t) {
                FatalErrors.rethrow(t);
                fail(t);
            }
            if (status != GameTestStatus.RUNNING) return;
        }

        if (sequence != null && isExecuting()) {
            try {
                sequence.tick(tickCount, TestPhase.START);
            } catch (Throwable t) {
                FatalErrors.rethrow(t);
                fail(t);
            }
        }
    }

    public void tickEnd() {
        if (cleaningUp) {
            pollCleanup();
            return;
        }
        // An interactive command can start a test after the server's START phase.
        if (status != GameTestStatus.RUNNING || tickCount == 0) return;

        if (!eachTickCallbacks.isEmpty()) {
            EachTickCallback[] callbacks = eachTickCallbacks.toArray(new EachTickCallback[0]);
            for (EachTickCallback callback : callbacks) {
                if (!callback.isEnabled()) continue;
                try {
                    runningCallback = callback;
                    callback.runCallback();
                    if (status != GameTestStatus.RUNNING) return;
                } catch (Throwable t) {
                    FatalErrors.rethrow(t);
                    if (scenarioOpen()) callback.disable();
                    setFailureContext("Per-tick callback '" + callback.name + "' failed");
                    fail(t);
                    if (status != GameTestStatus.RUNNING || interactive == null) return;
                } finally {
                    runningCallback = null;
                }
            }
        }

        if (isExecuting() && succeedWhen != null) {
            try {
                if (succeedWhen.getAsBoolean()) {
                    succeed();
                }
            } catch (Throwable t) {
                FatalErrors.rethrow(t);
                fail(t);
            }
            if (status != GameTestStatus.RUNNING) return;
        }

        if (isExecuting() && sequence != null) {
            try {
                sequence.tick(tickCount, TestPhase.END);
            } catch (Throwable t) {
                FatalErrors.rethrow(t);
                fail(t);
            }
            if (status != GameTestStatus.RUNNING) return;
        }

        if (isExecuting()) {
            int timeoutLimit = interactive == null ? definition.getTimeoutTicks() : interactive.bodyTimeoutTicks();
            int elapsed = interactive == null ? tickCount : interactive.bodyElapsedTicks();
            if (elapsed >= timeoutLimit) {
                if (succeedAtTimeout) {
                    succeed();
                } else if (succeedWhen != null) {
                    fail("succeedWhen predicate did not return true within " + timeoutLimit + " ticks");
                } else {
                    timeout();
                }
                if (status != GameTestStatus.RUNNING) return;
            }
        }

        if (scenarioOpen() && interactive.phase() == InteractiveScenario.Phase.SETTLING) {
            pollSettle(true);
        }
    }

    private void pollSettle(boolean countTick) {
        try {
            if (interactive.trySettle(stepResults())) return;
        } catch (Throwable t) {
            FatalErrors.rethrow(t);
            terminateInteractiveInfrastructure("CLIENT_SETTLE_ERROR", "Client settle check failed: " + t, t);
            return;
        }
        if (countTick && interactive.exceedSettleLimit()) {
            terminateInteractiveInfrastructure(
                "CLIENT_SETTLE_TIMEOUT",
                "Client task queue did not become idle within " + InteractiveScenario.SETTLE_LIMIT_TICKS + " ticks",
                null);
        }
    }

    private void terminateInteractiveInfrastructure(String kind, String message, Throwable cause) {
        GameTestInfrastructureException failure = new GameTestInfrastructureException(kind, message);
        if (cause != null) failure.initCause(cause);
        Throwable held = interactive.heldFailureCause();
        if (held != null && held != cause) failure.addSuppressed(held);
        interactive.terminate();
        fail(failure);
    }

    public void scheduleDelayed(int delayTicks, Runnable action) {
        delayedActions.add(new DelayedAction(tickCount + delayTicks, action));
    }

    public void succeed() {
        if (status != GameTestStatus.RUNNING) return;
        if (scenarioOpen()) {
            if (controlsCompletion()) completeInteractiveBody(GameTestStatus.PASSED, null);
            return;
        }
        status = GameTestStatus.PASSED;
        runCleanup();
    }

    public void fail(String message) {
        fail(new GameTestAssertException(message, originX, originY, originZ));
    }

    public void fail(Throwable cause) {
        if (status != GameTestStatus.RUNNING) return;
        if (scenarioOpen()) {
            if (cause instanceof GameTestAssumptionException assumption) {
                if (!interactive.hasFailure()) {
                    interactive.terminate();
                    skip(assumption);
                    return;
                }
                addDiagnostic(
                    "interactiveActionSkipped=" + interactive.currentBodyLabel() + ": " + assumption.getMessage());
                if (interactive.isExecuting()) {
                    endInteractiveBodyState();
                    interactive.enterSettling(GameTestStatus.SKIPPED.name(), assumption.getMessage());
                } else interactive.retractSuccess(GameTestStatus.SKIPPED, assumption.getMessage());
                failureContext = "";
                return;
            }
            GameTestStatus outcomeStatus = cause instanceof GameTestInfrastructureException ? GameTestStatus.ERROR
                : GameTestStatus.FAILED;
            completeInteractiveBody(outcomeStatus, cause);
            return;
        }
        if (cause instanceof GameTestAssumptionException assumption) {
            skip(assumption);
            return;
        }
        status = cause instanceof GameTestInfrastructureException ? GameTestStatus.ERROR : GameTestStatus.FAILED;
        setFailureCause(cause);
        recordFailure(status, cause, failureMessage(cause));
        finishFailure();
    }

    private void setFailureCause(Throwable cause) {
        failureCause = cause;
        if (cause instanceof GameTestAssertException gae && gae.hasPosition()) {
            failX = gae.getX();
            failY = gae.getY();
            failZ = gae.getZ();
            hasFailPosition = true;
        }
    }

    private void recordFailure(GameTestStatus outcome, Throwable cause, String detail) {
        if (outcome != GameTestStatus.TIMED_OUT) {
            recorder.record(() -> {
                String type = cause != null ? cause.getClass()
                    .getName() : "java.lang.AssertionError";
                TestPos pos = cause instanceof GameTestAssertException gae && gae.hasPosition()
                    ? new TestPos(gae.getX(), gae.getY(), gae.getZ())
                    : null;
                return new AssertionFailed(
                    recorder.clock()
                        .tick(),
                    detail,
                    type,
                    pos);
            });
        }
        String label = outcome == GameTestStatus.ERROR ? "ERROR "
            : outcome == GameTestStatus.TIMED_OUT ? "TIMEOUT " : "FAILED";
        LOG.error("{}   {} - {}{}", label, testIdForLog(), optionalPrefix(outcome), detail);
        boolean stoppedOnRequest = isExecutionAborted() && cause.getCause() == null;
        if (cause != null && !(cause instanceof GameTestAssertException)
            && !(cause instanceof GameTestTimeoutException)
            && !stoppedOnRequest) {
            // Log4j's extended stack formatter can load mod classes through the wrong classloader
            LOG.error("Caused by:\n{}", ExceptionUtils.getStackTrace(cause));
        }
    }

    private void completeInteractiveBody(GameTestStatus outcomeStatus, Throwable cause) {
        String detail = outcomeStatus == GameTestStatus.PASSED ? null : failureMessage(cause);
        boolean wasExecuting = interactive.isExecuting();
        if (wasExecuting) endInteractiveBodyState();
        if (outcomeStatus != GameTestStatus.PASSED) {
            if (interactive.recordFirstFailure(outcomeStatus, cause, failureContext, detail, stepResults().size())) {
                recordFailure(outcomeStatus, cause, detail);
                captureFailureBeforeCleanup();
            } else {
                addDiagnostic("interactiveActionFailure=" + interactive.currentBodyLabel() + ": " + detail);
                LOG.warn("DIAGNOSTIC {} ({}) - {}", testIdForLog(), interactive.currentBodyLabel(), detail);
            }
        }
        failureContext = "";
        if (wasExecuting) interactive.enterSettling(outcomeStatus.name(), detail);
    }

    private void endInteractiveBodyState() {
        succeedWhen = null;
        succeedAtTimeout = false;
        if (sequence != null) sequence.endInteractiveBody(tickCount);
    }

    private void captureFailureBeforeCleanup() {
        Runnable observer = beforeFailureCleanup;
        beforeFailureCleanup = null;
        if (observer == null) return;
        try {
            observer.run();
        } catch (Throwable failure) {
            FatalErrors.rethrow(failure);
            LOG.warn("Cannot capture failure state for {}: {}", testIdForLog(), failure.toString());
        }
    }

    private String optionalPrefix(GameTestStatus outcome) {
        return outcome == GameTestStatus.ERROR || definition == null || definition.isRequired() ? "" : "(optional) ";
    }

    private String testIdForLog() {
        return definition == null ? "<unknown>" : definition.getTestId();
    }

    private void skip(GameTestAssumptionException assumption) {
        if (status != GameTestStatus.RUNNING) return;
        status = GameTestStatus.SKIPPED;
        failureCause = assumption;
        LOG.info("SKIPPED  {} - {}", definition.getTestId(), assumption.getMessage());
        runCleanup();
    }

    private void timeout() {
        if (status != GameTestStatus.RUNNING) return;
        int elapsed = scenarioOpen() ? interactive.bodyElapsedTicks() : tickCount;
        String message = "Timed out after " + elapsed + " ticks";
        AssertionError lastAssertion = null;
        if (sequence != null) {
            message += ". " + sequence.describeActiveStep(tickCount);
            SequenceRunner.SequenceStepSnapshot activeStep = sequence.getActiveStep();
            if (activeStep != null) lastAssertion = activeStep.lastAssertion();
            sequence.failActiveStep(tickCount);
        }
        GameTestTimeoutException timeout = new GameTestTimeoutException(message, lastAssertion);
        if (scenarioOpen()) {
            completeInteractiveBody(GameTestStatus.TIMED_OUT, timeout);
            return;
        }
        failureCause = timeout;
        status = GameTestStatus.TIMED_OUT;
        LOG.warn("TIMEOUT  {} - {}{}", definition.getTestId(), optionalPrefix(status), message);
        finishFailure();
    }

    void observeFailure(RunOptions options, TestCell cell) {
        if (options.beforeCleanupObserver() != null) {
            beforeFailureCleanup = () -> options.beforeCleanupObserver()
                .accept(this, cell);
        }
    }

    private void finishFailure() {
        try {
            captureFailureBeforeCleanup();
        } finally {
            runCleanup();
        }
    }

    public void addCleanup(Runnable callback) {
        if (callback == null) throw new IllegalArgumentException("cleanup callback must not be null");
        cleanupCallbacks.add(callback);
    }

    /** Registers bounded teardown to run before synchronous restoration. */
    public void addAsyncCleanup(int maxTicks, Supplier<? extends CompletionStage<?>> callback) {
        if (maxTicks <= 0 || callback == null) throw new IllegalArgumentException("Invalid asynchronous cleanup");
        if (status.isDone()) throw new IllegalStateException("Cannot register asynchronous cleanup after execution");
        asynchronousCleanup.push(new AsyncCleanup(maxTicks, callback));
    }

    @Desugar
    private record AsyncCleanup(int maxTicks, Supplier<? extends CompletionStage<?>> action) {}

    public void addWarning(String message) {
        if (message != null) warnings.add(message);
    }

    public List<String> getWarnings() {
        return warnings;
    }

    public void addDiagnostic(String message) {
        diagnostics.add(message);
    }

    public List<String> getDiagnostics() {
        return diagnostics;
    }

    private void runCleanup() {
        beforeFailureCleanup = null;
        executionTime.finish(isExecutionAborted());
        cleanupTime.start();
        cleaningUp = true;
        if (sequence != null) sequence.endExecution(tickCount);
        pollCleanup();
    }

    private void pollCleanup() {
        drainCleanup(null);
    }

    private void drainCleanup(String interruption) {
        while (!asynchronousCleanup.isEmpty()) {
            AsyncCleanup callback = asynchronousCleanup.element();
            try {
                if (cleanupInFlight == null) {
                    cleanupInFlight = callback.action()
                        .get()
                        .toCompletableFuture();
                    cleanupTicks = 0;
                }
                if (!cleanupInFlight.isDone()) {
                    if (interruption != null) throw new GameTestInfrastructureException(
                        "CLEANUP_INTERRUPTED",
                        "CLEANUP_INTERRUPTED: " + interruption);
                    if (cleanupTicks++ < callback.maxTicks()) return;
                    throw new GameTestInfrastructureException(
                        "CLEANUP_TIMEOUT",
                        "Asynchronous teardown did not finish within " + callback.maxTicks() + " ticks");
                }
                cleanupInFlight.join();
            } catch (Throwable t) {
                Throwable cause = t instanceof CompletionException && t.getCause() != null ? t.getCause() : t;
                recordCleanupFailure(cause);
            }
            asynchronousCleanup.pop();
            cleanupInFlight = null;
        }
        try {
            runSynchronousCleanup();
        } finally {
            cleaningUp = false;
            cleanupTime.finish(cleanupFailureCause != null);
            totalTime.finish(isExecutionAborted() || cleanupFailureCause != null);
            recordFinished();
        }
        if (fatalCleanupFailure != null) throw fatalCleanupFailure;
        if (status == GameTestStatus.PASSED) LOG.info("PASSED   {}", definition.getTestId());
    }

    /** Finishes available cleanup when shutdown has removed the ticks needed to await client teardown */
    void interruptCleanup(String message) {
        if (cleaningUp) drainCleanup(message);
    }

    void recordCleanupFailure(Throwable cause) {
        if (cleanupFailureCause == null) {
            cleanupFailureCause = cause;
            if (isExecutionAborted() && cause != failureCause) failureCause.addSuppressed(cause);
        } else if (cleanupFailureCause != cause) {
            cleanupFailureCause.addSuppressed(cause);
        }
        if (fatalCleanupFailure == null && FatalErrors.isFatal(cause)) fatalCleanupFailure = (Error) cause;
        status = GameTestStatus.ERROR;
    }

    private void runSynchronousCleanup() {
        List<Runnable> callbacks = new ArrayList<>(cleanupCallbacks);
        cleanupCallbacks.clear();
        // A later callback restores what an earlier one saved, so unwind in reverse
        Collections.reverse(callbacks);
        // Clear the scratch save last, even if the case never opened a client session
        if (ScratchWorldMobs.INSTANCE.isRegistered()) callbacks.add(() -> ScratchWorldMobs.INSTANCE.setEnabled(false));
        for (Runnable cb : callbacks) {
            try {
                cb.run();
            } catch (Throwable t) {
                recordCleanupFailure(t);
                if (t instanceof TestIsolationViolation violation) recordIsolationViolation(violation);
                LOG.error("Exception in cleanup callback for {}: {}", definition.getTestId(), t.getMessage(), t);
            }
        }
    }

    private void recordIsolationViolation(TestIsolationViolation violation) {
        final TestIsolationViolation iv = violation;
        recorder.record(
            () -> new IsolationViolation(
                recorder.clock()
                    .tick(),
                iv.getClass()
                    .getSimpleName(),
                null,
                iv.getMessage()));
        LOG.error("ISOLATION {} - {}", definition.getTestId(), violation.getMessage());
    }

    private void recordFinished() {
        recorder.record(
            () -> new TestFinished(
                recorder.clock()
                    .tick(),
                definition.getTestId(),
                finishedStatusName(),
                recorder.clock()
                    .tick()));
    }

    private String finishedStatusName() {
        return switch (status) {
            case SKIPPED -> "skipped";
            case PASSED -> "passed";
            case FAILED -> "failed";
            case TIMED_OUT -> "timed out";
            case ERROR -> "error";
            default -> status.name()
                .toLowerCase();
        };
    }

    public SequenceRunner startSequence() {
        if (scenarioOpen()) {
            if (!controlsCompletion()) {
                throw new IllegalStateException("Only the running interactive action can start a sequence");
            }
            if (interactive.markSequenceUsed()) {
                throw new IllegalStateException("A test can own only one sequence");
            }
            if (sequence == null) sequence = new SequenceRunner(this);
            sequence.resumeAt(tickCount);
            return sequence;
        }
        SequenceRunner seq = new SequenceRunner(this);
        setSequence(seq);
        return seq;
    }

    public void setSequence(SequenceRunner seq) {
        if (sequence != null) throw new IllegalStateException("A test can own only one sequence");
        this.sequence = java.util.Objects.requireNonNull(seq, "sequence");
    }

    ElapsedTimer newTimer() {
        return new ElapsedTimer(ticker);
    }

    /** Immutable wall-time observations, including asynchronous cleanup while it is in flight */
    public CaseTiming timing() {
        boolean interrupted = isExecutionAborted();
        return new CaseTiming(
            totalTime.snapshot(interrupted),
            executionTime.snapshot(interrupted),
            cleanupTime.snapshot(interrupted));
    }

    /** Structured step observations independent of whether diagnostic event recording is enabled */
    public List<StepResult> stepResults() {
        return sequence == null ? java.util.Collections.emptyList() : sequence.stepResults();
    }

    /** One-based index of the sequence step that caused the reported failure, or zero. */
    public int failedStepIndex() {
        List<StepResult> steps = stepResults();
        int first = 0;
        int last = steps.size();
        if (interactive != null && interactive.hasFailure()) {
            first = interactive.failure()
                .precedingSteps();
            last = interactive.failure()
                .lastStep();
        }
        for (StepResult step : steps.subList(first, last)) {
            if ("FAILED".equals(step.status())) return step.index();
        }
        return 0;
    }

    String describeProgress() {
        String phase = status.isDone() ? "cleanup"
            : scenarioOpen() ? "interactive " + interactive.phase() : "execution";
        double seconds = status.isDone() ? cleanupTime.snapshot()
            .seconds()
            : executionTime.snapshot()
                .seconds();
        if (!status.isDone() && isExecuting() && sequence != null) {
            for (StepResult step : stepResults()) {
                if (!step.status()
                    .equals("RUNNING")
                    && !step.status()
                        .equals("PENDING"))
                    continue;
                phase = step.kind() + " " + step.label() + " [" + step.status() + "]";
                seconds = step.elapsed()
                    .seconds();
                break;
            }
        }
        return String.format(java.util.Locale.ROOT, "%s | %s | %.1f s elapsed", definition.getTestId(), phase, seconds);
    }

    int tickMultiplier() {
        return isExecuting() && sequence != null ? sequence.tickMultiplier() : 1;
    }

    public void setSucceedWhen(BooleanSupplier predicate) {
        if (predicate == null) {
            throw new IllegalArgumentException("succeedWhen predicate must not be null");
        }
        if (!controlsCompletion()) return;
        if (this.succeedWhen != null) {
            throw new IllegalStateException("succeedWhen has already been set on this test");
        }
        this.succeedWhen = predicate;
    }

    public void setSucceedAtTimeout() {
        if (controlsCompletion()) succeedAtTimeout = true;
    }

    public TickCallbackHandle addEachTickCallback(String name, Runnable callback, boolean enabled) {
        String normalizedName = normalizeCallbackName(name);
        if (callback == null) {
            throw new IllegalArgumentException("onEachTick callback must not be null");
        }
        EachTickCallback registration = new EachTickCallback(normalizedName, callback, enabled);
        eachTickCallbacks.add(registration);
        registration.recordState(enabled ? "registered-enabled" : "registered-disabled");
        return registration;
    }

    void setFailureContext(String context) {
        failureContext = context == null ? "" : context.trim();
    }

    private static String normalizeCallbackName(String name) {
        if (name == null || name.trim()
            .isEmpty()) {
            throw new IllegalArgumentException("onEachTick name must not be blank");
        }
        return name.trim();
    }

    private String failureMessage(Throwable cause) {
        String detail = cause != null && cause.getMessage() != null ? cause.getMessage() : "unknown";
        return failureContext.isEmpty() ? detail : failureContext + ": " + detail;
    }

    private final class EachTickCallback implements TickCallbackHandle {

        private final String name;
        private final Runnable callback;
        private final int body = authorBody();
        private boolean enabled;
        private boolean removed;

        private EachTickCallback(String name, Runnable callback, boolean enabled) {
            this.name = name;
            this.callback = callback;
            this.enabled = enabled;
        }

        private void runCallback() {
            callback.run();
        }

        @Override
        public void enable() {
            if (removed || enabled) return;
            enabled = true;
            recordState("enabled");
        }

        @Override
        public void disable() {
            if (removed || !enabled) return;
            enabled = false;
            recordState("disabled");
        }

        @Override
        public void remove() {
            if (removed) return;
            removed = true;
            enabled = false;
            eachTickCallbacks.remove(this);
            recordState("removed");
        }

        @Override
        public boolean isEnabled() {
            return enabled && !removed;
        }

        @Override
        public boolean isRemoved() {
            return removed;
        }

        private void recordState(String state) {
            recorder.record(
                () -> new TickCallbackStateChanged(
                    recorder.clock()
                        .tick(),
                    name,
                    state));
        }
    }

    public boolean isDone() {
        return status.isDone() && !cleaningUp;
    }

    public GameTestStatus getStatus() {
        return status;
    }

    public GameTestDefinition getDefinition() {
        return definition;
    }

    public Throwable getFailureCause() {
        return failureCause;
    }

    public Throwable getCleanupFailureCause() {
        return cleanupFailureCause;
    }

    public boolean isExecutionAborted() {
        return failureCause instanceof GameTestInfrastructureException infrastructure
            && "EXECUTION_ABORTED".equals(infrastructure.kind());
    }

    public String getFailureContext() {
        return failureContext;
    }

    public int getOriginX() {
        return originX;
    }

    public int getOriginY() {
        return originY;
    }

    public int getOriginZ() {
        return originZ;
    }

    public int getTickCount() {
        return tickCount;
    }

    public boolean hasFailPosition() {
        return hasFailPosition;
    }

    public int getFailX() {
        return failX;
    }

    public int getFailY() {
        return failY;
    }

    public int getFailZ() {
        return failZ;
    }

    public TestEventRecorder getRecorder() {
        return recorder;
    }

    public TestPos resolveLabel(String label) {
        return structure.pos(label);
    }

    @Desugar
    private record DelayedAction(int triggerTick, Runnable action) {

    }
}
