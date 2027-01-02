package com.gtnewhorizons.horizonqa.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import com.github.bsideup.jabel.Desugar;
import com.gtnewhorizons.horizonqa.report.StepResult;

/** Tracks interactive Live scenario phases, action budgets, settling and retained failure state for one instance. */
public final class InteractiveScenario {

    public static final int SETTLE_LIMIT_TICKS = 100;

    public enum Phase {
        PREPARING,
        ACTING,
        SETTLING,
        READY
    }

    @Desugar
    public record ActionSummary(String action, String outcome, int ticks, String message) {}

    @Desugar
    public record Snapshot(long seq, String testId, Phase phase, String verdict, List<ActionSummary> actions) {}

    @Desugar
    public record BodyResult(String action, String outcome, String message, int ticks, List<StepResult> steps) {}

    private Phase phase = Phase.PREPARING;
    private boolean terminated;
    private int bodyNumber;
    private int bodyTimeoutTicks;
    private int bodyElapsedTicks;
    private boolean sequenceUsedInBody;
    private BooleanSupplier settleCondition;
    private int settleTicks;

    @Desugar
    record Failure(GameTestStatus status, Throwable cause, String context, int precedingSteps, int lastStep) {}

    private Failure failure;
    private String currentAction;
    private int bodyStepStartIndex;
    private String pendingBodyOutcome;
    private String pendingBodyMessage;
    private int pendingBodyTicks;
    private BodyResult lastBodyResult;
    private final List<ActionSummary> actions = new ArrayList<>();

    void beginPreparation(int timeoutTicks) {
        phase = Phase.PREPARING;
        bodyTimeoutTicks = timeoutTicks;
        bodyElapsedTicks = 0;
        sequenceUsedInBody = false;
        currentAction = null;
        bodyStepStartIndex = 0;
        pendingBodyOutcome = null;
        pendingBodyMessage = null;
        pendingBodyTicks = 0;
    }

    void beginAction(String action, int timeoutTicks, int currentStepCount) {
        if (terminated || phase != Phase.READY) {
            throw new IllegalStateException("Interactive scenario is not ready (phase: " + phase + ")");
        }
        if (timeoutTicks <= 0) throw new IllegalArgumentException("timeoutTicks must be greater than zero");
        currentAction = Objects.requireNonNull(action, "action");
        phase = Phase.ACTING;
        bodyNumber++;
        bodyTimeoutTicks = timeoutTicks;
        bodyElapsedTicks = 0;
        sequenceUsedInBody = false;
        bodyStepStartIndex = currentStepCount;
        pendingBodyOutcome = null;
        pendingBodyMessage = null;
        pendingBodyTicks = 0;
    }

    public Phase phase() {
        return phase;
    }

    public boolean isTerminated() {
        return terminated;
    }

    void terminate() {
        terminated = true;
    }

    public boolean isExecuting() {
        return !terminated && (phase == Phase.PREPARING || phase == Phase.ACTING);
    }

    public boolean isReady() {
        return !terminated && phase == Phase.READY;
    }

    void onTickStart() {
        if (isExecuting()) bodyElapsedTicks++;
    }

    /** Identifies the preparation or action that is current, so callbacks can be traced to their author. */
    int bodyNumber() {
        return bodyNumber;
    }

    int bodyTimeoutTicks() {
        return bodyTimeoutTicks;
    }

    int bodyElapsedTicks() {
        return bodyElapsedTicks;
    }

    boolean markSequenceUsed() {
        if (sequenceUsedInBody) return true;
        sequenceUsedInBody = true;
        return false;
    }

    void setSettleCondition(BooleanSupplier condition) {
        this.settleCondition = condition;
    }

    void enterSettling(String outcome, String message) {
        pendingBodyOutcome = outcome;
        pendingBodyMessage = message;
        pendingBodyTicks = bodyElapsedTicks;
        settleTicks = 0;
        phase = Phase.SETTLING;
    }

    boolean trySettle(List<StepResult> allSteps) {
        if (terminated || phase != Phase.SETTLING) return false;
        if (settleCondition != null && !settleCondition.getAsBoolean()) return false;
        List<StepResult> newSteps = bodyStepStartIndex >= allSteps.size() ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(allSteps.subList(bodyStepStartIndex, allSteps.size())));
        lastBodyResult = new BodyResult(
            currentAction,
            pendingBodyOutcome,
            pendingBodyMessage,
            pendingBodyTicks,
            newSteps);
        if (currentAction != null) {
            actions.add(new ActionSummary(currentAction, pendingBodyOutcome, pendingBodyTicks, pendingBodyMessage));
        }
        phase = Phase.READY;
        return true;
    }

    boolean exceedSettleLimit() {
        return settleTicks++ >= SETTLE_LIMIT_TICKS;
    }

    /** A callback or the body itself can still throw after succeed() on the same tick. */
    void retractSuccess(GameTestStatus status, String detail) {
        if (phase == Phase.SETTLING && GameTestStatus.PASSED.name()
            .equals(pendingBodyOutcome)) {
            pendingBodyOutcome = status.name();
            pendingBodyMessage = detail;
        }
    }

    boolean recordFirstFailure(GameTestStatus status, Throwable cause, String context, String detail, int stepCount) {
        retractSuccess(status, detail);
        if (failure != null) return false;
        failure = new Failure(status, cause, context, bodyStepStartIndex, stepCount);
        return true;
    }

    public boolean hasFailure() {
        return failure != null;
    }

    Failure failure() {
        return failure;
    }

    Throwable heldFailureCause() {
        return failure == null ? null : failure.cause();
    }

    String currentBodyLabel() {
        return currentAction == null ? "preparation" : currentAction;
    }

    public BodyResult lastBodyResult() {
        return lastBodyResult;
    }

    public String verdict() {
        if (failure != null) return failure.status()
            .name();
        return isReady() ? GameTestStatus.PASSED.name() : GameTestStatus.RUNNING.name();
    }

    public Snapshot snapshot(long seq, String testId) {
        return new Snapshot(seq, testId, phase, verdict(), Collections.unmodifiableList(new ArrayList<>(actions)));
    }
}
