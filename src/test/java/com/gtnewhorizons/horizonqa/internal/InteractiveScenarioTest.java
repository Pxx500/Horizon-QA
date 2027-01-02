package com.gtnewhorizons.horizonqa.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Before;
import org.junit.Test;

import com.gtnewhorizons.horizonqa.api.GameTestAssertException;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.GameTestInfrastructureException;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.report.CaseResult;

public class InteractiveScenarioTest {

    @Before
    public void reset() {
        Actions.reset();
    }

    private static GameTestInstance interactiveInstance(String methodName, int timeoutTicks) throws Exception {
        Method method = Actions.class.getMethod(methodName, GameTestHelper.class);
        GameTestDefinition definition = new GameTestDefinition(
            "mod:Interactive." + methodName,
            method,
            "",
            timeoutTicks,
            "",
            true,
            0);
        GameTestInstance instance = new GameTestInstance(definition, 0, 0, 0);
        instance.enableInteractive();
        return instance;
    }

    private static Method action(String methodName) throws Exception {
        return Actions.class.getMethod(methodName, GameTestHelper.class);
    }

    private static void tick(GameTestInstance instance) {
        instance.tickStart();
        instance.tickEnd();
    }

    @Test
    public void exceptionAfterSuccessFailsTheCurrentActionBeforeReady() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        instance.start(null);
        assertEquals(
            "RUNNING",
            instance.interactive()
                .verdict());
        tick(instance);
        instance.runInteractiveAction("lateFailure", action("lateFailure"), 10);
        InteractiveScenario.BodyResult result = instance.interactive()
            .lastBodyResult();
        assertEquals("FAILED", result.outcome());
        assertEquals("after success", result.message());
        assertEquals(
            "FAILED",
            instance.interactive()
                .snapshot(1, "test")
                .actions()
                .get(0)
                .outcome());
        instance.finishInteractive();
        assertEquals(GameTestStatus.FAILED, instance.getStatus());
    }

    @Test
    public void succeedsFromStepCallbackDelayedPredicateTimeoutAndSynchronousBodyWithSameHelper() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        instance.start(null);
        // Synchronous prep settles on first tickEnd
        tick(instance);
        assertTrue(instance.isInteractiveReady());
        assertEquals(GameTestStatus.RUNNING, instance.getStatus());
        assertEquals(0, Actions.cleanupCount.get());
        GameTestHelper prepHelper = Actions.seenHelpers.get(0);

        // Synchronous action completes immediately without extra tick
        instance.runInteractiveAction("Actions.syncPass", action("syncPass"), 10);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            0,
            instance.interactive()
                .lastBodyResult()
                .ticks());
        assertSame(prepHelper, Actions.seenHelpers.get(1));

        // Sequence step success
        instance.runInteractiveAction("Actions.stepPass", action("stepPass"), 10);
        assertEquals(
            InteractiveScenario.Phase.ACTING,
            instance.interactive()
                .phase());
        tick(instance);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "PASSED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
        assertEquals(
            1,
            instance.interactive()
                .lastBodyResult()
                .ticks());

        // Delayed world effects outlive the body that started them
        Actions.currentInstance = instance;
        instance.runInteractiveAction("Actions.delayedPass", action("delayedPass"), 10);
        tick(instance);
        assertTrue(instance.isInteractiveReady());
        tick(instance);
        assertEquals(1, Actions.delayedEffects.get());

        // succeedWhen predicate success
        instance.runInteractiveAction("Actions.predicatePass", action("predicatePass"), 10);
        tick(instance);
        assertFalse(instance.isInteractiveReady());
        tick(instance);
        assertTrue(instance.isInteractiveReady());

        // onEachTick callback success
        instance.runInteractiveAction("Actions.eachTickPass", action("eachTickPass"), 10);
        tick(instance);
        assertTrue(instance.isInteractiveReady());

        // succeedAtTimeout with its own budget
        instance.runInteractiveAction("Actions.timeoutPass", action("timeoutPass"), 2);
        tick(instance);
        assertFalse(instance.isInteractiveReady());
        tick(instance);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "PASSED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
        assertEquals(
            2,
            instance.interactive()
                .lastBodyResult()
                .ticks());

        // Calling startSequence twice in the same action throws and is recorded as a failure
        assertEquals(0, Actions.cleanupCount.get());
        instance.finishInteractive();
        assertEquals(GameTestStatus.PASSED, instance.getStatus());
        assertTrue(instance.isDone());
        assertEquals(1, Actions.cleanupCount.get());
        CaseResult result = CaseResult.from(instance);
        assertTrue(
            result.outputLines()
                .contains("interactive=true"));
        assertTrue(
            result.outputLines()
                .contains("interactiveAction=Actions.stepPass"));
    }

    @Test
    public void firstFailureSurvivesLaterPassingFailingAndSkippedDiagnosticActions() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        AtomicInteger preCleanupCaptures = new AtomicInteger();
        RunOptions options = RunOptions.live(
            "mod:Interactive.prepSync",
            false,
            new java.io.File("."),
            "launch",
            null,
            (inst, cell) -> preCleanupCaptures.incrementAndGet(),
            true);
        instance.observeFailure(options, instance.getCell());
        instance.start(null);
        tick(instance);

        // Action 1 fails with position
        instance.runInteractiveAction("Actions.failPositioned", action("failPositioned"), 10);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "FAILED",
            instance.interactive()
                .verdict());
        assertEquals(
            "FAILED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
        assertTrue(instance.hasFailed());
        assertEquals(1, preCleanupCaptures.get());
        assertEquals(0, Actions.cleanupCount.get());

        // Action 2 passes individually and observes helper.hasFailed() == true
        instance.runInteractiveAction("Actions.assertHasFailedAndPass", action("assertHasFailedAndPass"), 10);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "PASSED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
        assertEquals(
            "FAILED",
            instance.interactive()
                .verdict());

        // Action 3 fails again (recorded as diagnostic, does not overwrite first failure or rerun pre-cleanup capture)
        instance.runInteractiveAction("Actions.failSecond", action("failSecond"), 10);
        assertTrue(instance.isInteractiveReady());
        assertEquals(1, preCleanupCaptures.get());

        // Action 4 hits assumeTrue(false) (must NOT turn the case into SKIPPED!)
        instance.runInteractiveAction("Actions.skipAction", action("skipAction"), 10);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "SKIPPED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
        assertEquals(
            "FAILED",
            instance.interactive()
                .verdict());
        assertEquals(GameTestStatus.RUNNING, instance.getStatus());

        // Finish restores the original failure and runs cleanup once
        instance.finishInteractive();
        assertEquals(GameTestStatus.FAILED, instance.getStatus());
        assertEquals(
            "original failure",
            instance.getFailureCause()
                .getMessage());
        assertTrue(instance.hasFailPosition());
        assertEquals(2, instance.getFailX());
        assertEquals(3, instance.getFailY());
        assertEquals(4, instance.getFailZ());
        assertEquals(1, Actions.cleanupCount.get());
        CaseResult result = CaseResult.from(instance);
        assertEquals(CaseResult.Status.FAILED, result.status());
        assertTrue(
            result.outputLines()
                .stream()
                .anyMatch(line -> line.contains("interactiveActionFailure=Actions.failSecond")));
        assertTrue(
            result.outputLines()
                .stream()
                .anyMatch(line -> line.contains("interactiveActionSkipped=Actions.skipAction")));
    }

    @Test
    public void assumptionFailureWithoutPriorFailureSkipsImmediately() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        instance.start(null);
        tick(instance);
        instance.runInteractiveAction("Actions.skipAction", action("skipAction"), 10);
        assertEquals(GameTestStatus.SKIPPED, instance.getStatus());
        assertTrue(instance.isDone());
        assertEquals(1, Actions.cleanupCount.get());
    }

    @Test
    public void abortAfterHeldFailurePrioritizesExecutionAbortedAndSuppressesOriginal() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        instance.start(null);
        tick(instance);
        instance.runInteractiveAction("Actions.failPositioned", action("failPositioned"), 10);
        assertTrue(instance.isInteractiveReady());

        instance.abortExecution("finished during action", null);
        assertEquals(GameTestStatus.ERROR, instance.getStatus());
        assertTrue(instance.isDone());
        assertTrue(instance.getFailureCause() instanceof GameTestInfrastructureException);
        assertEquals("EXECUTION_ABORTED", ((GameTestInfrastructureException) instance.getFailureCause()).kind());
        assertEquals(
            1,
            instance.getFailureCause()
                .getSuppressed().length);
        assertEquals(
            "original failure",
            instance.getFailureCause()
                .getSuppressed()[0].getMessage());
        assertEquals(1, Actions.cleanupCount.get());
    }

    @Test
    public void settleWaitsForIdleConditionAndFailsAfterLimit() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        AtomicBoolean idle = new AtomicBoolean(false);
        instance.setSettleCondition(idle::get);
        instance.start(null);

        tick(instance);
        assertEquals(
            InteractiveScenario.Phase.SETTLING,
            instance.interactive()
                .phase());
        tick(instance);
        assertEquals(
            InteractiveScenario.Phase.SETTLING,
            instance.interactive()
                .phase());

        idle.set(true);
        tick(instance);
        assertTrue(instance.isInteractiveReady());

        // Now block settling indefinitely and verify 100-tick limit terminates with infrastructure error
        idle.set(false);
        instance.runInteractiveAction("Actions.syncPass", action("syncPass"), 10);
        assertEquals(
            InteractiveScenario.Phase.SETTLING,
            instance.interactive()
                .phase());
        for (int i = 0; i < InteractiveScenario.SETTLE_LIMIT_TICKS; i++) {
            tick(instance);
            assertEquals(GameTestStatus.RUNNING, instance.getStatus());
        }
        tick(instance);
        assertEquals(GameTestStatus.ERROR, instance.getStatus());
        assertTrue(instance.isDone());
        assertEquals("CLIENT_SETTLE_TIMEOUT", ((GameTestInfrastructureException) instance.getFailureCause()).kind());
        assertEquals(1, Actions.cleanupCount.get());
    }

    @Test
    public void throwingEachTickCallbackDisablesItselfInInteractiveMode() throws Exception {
        GameTestInstance instance = interactiveInstance("prepWithFlakyInvariant", 10);
        instance.start(null);
        tick(instance);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "FAILED",
            instance.interactive()
                .verdict());
        assertEquals(1, Actions.invariantCalls.get());

        // Subsequent ticks while READY must not re-fire the failed callback
        tick(instance);
        tick(instance);
        assertEquals(1, Actions.invariantCalls.get());
        assertEquals(GameTestStatus.RUNNING, instance.getStatus());

        instance.finishInteractive();
        assertEquals(GameTestStatus.FAILED, instance.getStatus());
        assertNull(instance.getCleanupFailureCause());
    }

    @Test
    public void earlierBodyCannotArrangeTheSuccessOfALaterAction() throws Exception {
        assertEarlierBodyCannotPass("prepWithSucceedingCallback");
        assertEarlierBodyCannotPass("prepWithPredicateCallback");
        assertEarlierBodyCannotPass("prepWithTimeoutCallback");
        assertEarlierBodyCannotPass("prepWithNestedCallback");
        assertEarlierBodyCannotPass("prepWithLateRegistration");
    }

    private static void assertEarlierBodyCannotPass(String prep) throws Exception {
        GameTestInstance instance = interactiveInstance(prep, 10);
        instance.start(null);
        tick(instance);
        assertTrue(instance.isInteractiveReady());

        instance.runInteractiveAction("Actions.waitThenFail", action("waitThenFail"), 3);
        tick(instance);
        assertFalse(prep, instance.isInteractiveReady());
        tick(instance);
        tick(instance);
        assertEquals(
            prep,
            "FAILED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
    }

    @Test
    public void staticInitializerErrorFailsOnlyTheAction() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        instance.start(null);
        tick(instance);
        instance.runInteractiveAction("Broken.run", BrokenInitializer.class.getMethod("run", GameTestHelper.class), 10);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "initializer broke",
            instance.interactive()
                .lastBodyResult()
                .message());
    }

    @Test
    public void skipAfterSuccessRetractsThePass() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        instance.start(null);
        tick(instance);
        instance.runInteractiveAction("Actions.failPositioned", action("failPositioned"), 10);
        instance.runInteractiveAction("Actions.succeedThenSkip", action("succeedThenSkip"), 10);
        assertEquals(
            "SKIPPED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
    }

    @Test
    public void reportsOnlyTheStepThatCausedTheRetainedFailure() throws Exception {
        GameTestInstance synchronous = interactiveInstance("prepSync", 10);
        synchronous.start(null);
        tick(synchronous);
        synchronous.runInteractiveAction("Actions.failPositioned", action("failPositioned"), 10);
        synchronous.runInteractiveAction("Actions.waitThenFail", action("waitThenFail"), 10);
        for (int i = 0; i < 3; i++) tick(synchronous);
        assertEquals(0, synchronous.failedStepIndex());

        GameTestInstance sequenced = interactiveInstance("prepSync", 10);
        sequenced.start(null);
        tick(sequenced);
        sequenced.runInteractiveAction("Actions.stepPass", action("stepPass"), 10);
        tick(sequenced);
        sequenced.runInteractiveAction("Actions.waitThenFail", action("waitThenFail"), 10);
        for (int i = 0; i < 3; i++) tick(sequenced);
        assertEquals(4, sequenced.failedStepIndex());
    }

    public static final class BrokenInitializer {

        static {
            if (true) throw new AssertionError("initializer broke");
        }

        public static void run(GameTestHelper helper) {
            helper.succeed();
        }
    }

    @Test
    public void secondStartSequenceInSameActionThrows() throws Exception {
        GameTestInstance instance = interactiveInstance("prepSync", 10);
        instance.start(null);
        tick(instance);
        instance.runInteractiveAction("Actions.doubleSequence", action("doubleSequence"), 10);
        assertTrue(instance.isInteractiveReady());
        assertEquals(
            "FAILED",
            instance.interactive()
                .lastBodyResult()
                .outcome());
        assertTrue(
            instance.interactive()
                .lastBodyResult()
                .message()
                .contains("only one sequence"));
    }

    public static final class Actions {

        static final List<GameTestHelper> seenHelpers = new ArrayList<>();
        static final AtomicInteger cleanupCount = new AtomicInteger();
        static final AtomicInteger delayedEffects = new AtomicInteger();
        static final AtomicInteger predicatePolls = new AtomicInteger();
        static final AtomicInteger invariantCalls = new AtomicInteger();
        static GameTestInstance currentInstance;

        static void reset() {
            seenHelpers.clear();
            cleanupCount.set(0);
            delayedEffects.set(0);
            predicatePolls.set(0);
            invariantCalls.set(0);
            currentInstance = null;
        }

        public static void prepSync(GameTestHelper helper) {
            seenHelpers.add(helper);
            helper.afterTest(cleanupCount::incrementAndGet);
            helper.succeed();
        }

        public static void prepWithFlakyInvariant(GameTestHelper helper) {
            helper.onEachTick("flaky", () -> {
                invariantCalls.incrementAndGet();
                helper.fail("invariant broken");
            });
            helper.succeed();
        }

        public static void prepWithSucceedingCallback(GameTestHelper helper) {
            helper.onEachTick("done", helper::succeed);
        }

        public static void prepWithPredicateCallback(GameTestHelper helper) {
            helper.onEachTick("done", () -> helper.succeedWhen(() -> true));
        }

        public static void prepWithTimeoutCallback(GameTestHelper helper) {
            helper.onEachTick("arm", helper::succeedAtTimeout);
            helper.succeed();
        }

        public static void prepWithNestedCallback(GameTestHelper helper) {
            helper.onEachTick("outer", () -> helper.onEachTick("inner", helper::succeed));
            helper.succeed();
        }

        public static void prepWithLateRegistration(GameTestHelper helper) {
            helper.succeed();
            helper.succeedWhen(() -> true);
            helper.succeedAtTimeout();
        }

        public static void succeedThenSkip(GameTestHelper helper) {
            helper.succeed();
            helper.assumeTrue(false, "late skip");
        }

        public static void waitThenFail(GameTestHelper helper) {
            helper.startSequence()
                .thenIdle(2)
                .thenExecute("check", () -> helper.fail("action check ran"));
        }

        public static void lateFailure(GameTestHelper helper) {
            helper.succeed();
            throw new AssertionError("after success");
        }

        public static void syncPass(GameTestHelper helper) {
            seenHelpers.add(helper);
            helper.succeed();
        }

        public static void stepPass(GameTestHelper helper) {
            helper.startSequence()
                .thenExecute("check", () -> {})
                .thenSucceed();
        }

        public static void delayedPass(GameTestHelper helper) {
            currentInstance.scheduleDelayed(1, helper::succeed);
            currentInstance.scheduleDelayed(2, delayedEffects::incrementAndGet);
        }

        public static void predicatePass(GameTestHelper helper) {
            predicatePolls.set(0);
            helper.succeedWhen(() -> predicatePolls.incrementAndGet() >= 2);
        }

        public static void eachTickPass(GameTestHelper helper) {
            final com.gtnewhorizons.horizonqa.api.TickCallbackHandle[] ref = new com.gtnewhorizons.horizonqa.api.TickCallbackHandle[1];
            ref[0] = helper.onEachTick("trigger pass", () -> {
                ref[0].remove();
                helper.succeed();
            });
        }

        public static void timeoutPass(GameTestHelper helper) {
            helper.succeedAtTimeout();
        }

        public static void failPositioned(GameTestHelper helper) {
            throw new GameTestAssertException("original failure", new TestPos(2, 3, 4));
        }

        public static void assertHasFailedAndPass(GameTestHelper helper) {
            helper.assertTrue(helper.hasFailed(), "Expected retained failure to be visible");
            helper.succeed();
        }

        public static void failSecond(GameTestHelper helper) {
            helper.fail("secondary diagnostic failure");
        }

        public static void skipAction(GameTestHelper helper) {
            helper.assumeTrue(false, "skip reason");
        }

        public static void doubleSequence(GameTestHelper helper) {
            helper.startSequence()
                .thenExecute("first", () -> {});
            helper.startSequence();
        }
    }
}
