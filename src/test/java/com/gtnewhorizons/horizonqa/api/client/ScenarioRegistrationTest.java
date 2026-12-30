package com.gtnewhorizons.horizonqa.api.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.internal.GameTestDefinition;
import com.gtnewhorizons.horizonqa.internal.GameTestInstance;
import com.gtnewhorizons.horizonqa.internal.SequenceRunner;

public class ScenarioRegistrationTest {

    @Test
    public void worldStepsDeferBindingResolutionAndTranslateTheCellOrigin() {
        var definition = new GameTestDefinition("test:input", null, "", 200, "", true, 0);
        var helper = new GameTestHelper(new GameTestInstance(definition, 8, 64, -4), null, 8, 64, -4);
        var sequence = (SequenceRunner) helper.startSequence();
        var scenario = new ClientScenario(helper, sequence, new ClientTest(helper));
        assertThrows(IllegalArgumentException.class, () -> scenario.hold(settings -> settings.keyBindJump, 0));
        scenario.lookAt(TestPos.at(1, 2, 3))
            .hold(settings -> { throw new AssertionError("Resolved while authoring"); }, 10)
            .succeed();
        assertEquals(
            "look at 9.5, 66.5, -0.5",
            sequence.stepResults()
                .get(0)
                .label());
    }

    @Test
    public void secondSequenceCannotDiscardScheduledChecks() {
        GameTestInstance instance = new GameTestInstance(null, 0, 0, 0);
        GameTestHelper helper = new GameTestHelper(instance, null, 0, 0, 0);
        helper.startSequence()
            .thenFail("must run");
        assertThrows(IllegalStateException.class, helper::startSequence);
        assertEquals(
            1,
            instance.stepResults()
                .size());
    }

    @Test
    public void tickWaitConsumesOnlyItsOwnLabelAndRejectsBudgets() {
        var definition = new GameTestDefinition("test:wait", null, "", 200, "", true, 0);
        var helper = new GameTestHelper(new GameTestInstance(definition, 0, 0, 0), null, 0, 0, 0);
        var sequence = (SequenceRunner) helper.startSequence();
        var scenario = new ClientScenario(helper, sequence, new ClientTest(helper));

        assertThrows(IllegalArgumentException.class, () -> scenario.waitTicks(-1));
        assertThrows(IllegalArgumentException.class, () -> scenario.waitTicks(0));
        scenario.step("observe the cooldown")
            .waitTicks(5)
            .server("check state", () -> {});
        var steps = sequence.stepResults();
        assertEquals(2, steps.size());
        assertEquals(
            "IDLE",
            steps.get(0)
                .kind());
        assertEquals(
            "observe the cooldown",
            steps.get(0)
                .label());
        assertEquals(
            "check state",
            steps.get(1)
                .label());

        scenario.withinTicks(10);
        assertThrows(IllegalStateException.class, () -> scenario.waitTicks(1));
        scenario.awaitServer("ready", () -> {})
            .succeed();
        assertThrows(IllegalStateException.class, () -> scenario.waitTicks(1));
    }

    @Test
    public void sharedServerStepsKeepTheScenarioOrderAndLeaveCompletionToTheCaller() {
        var definition = new GameTestDefinition("test:shared", null, "", 200, "", true, 0);
        var helper = new GameTestHelper(new GameTestInstance(definition, 0, 0, 0), null, 0, 0, 0);
        var sequence = (SequenceRunner) helper.startSequence();
        var scenario = new ClientScenario(helper, sequence, new ClientTest(helper));

        scenario.step("before");
        assertThrows(IllegalStateException.class, () -> scenario.serverSteps(steps -> {}));
        scenario.server("setup", () -> {})
            .serverSteps(
                steps -> steps.thenExecute("start", () -> {})
                    .thenIdle(3)
                    .thenWaitUntilAccelerated("ready", 40, 10, () -> {}))
            .capture("after")
            .succeed();

        var steps = sequence.stepResults();
        assertEquals(6, steps.size());
        assertEquals(
            "before",
            steps.get(0)
                .label());
        assertEquals(
            "start",
            steps.get(1)
                .label());
        assertEquals(
            "IDLE",
            steps.get(2)
                .kind());
        assertEquals(
            "ready",
            steps.get(3)
                .label());
        assertEquals(
            "CAPTURE",
            steps.get(4)
                .operation());
        assertThrows(IllegalStateException.class, () -> scenario.serverSteps(s -> {}));
    }

    @Test
    public void unfinishedDragCannotBeSkipped() throws Exception {
        GameTestDefinition definition = new GameTestDefinition(
            "test:drag",
            getClass().getMethod("unfinishedDragCannotBeSkipped"),
            "",
            200,
            "",
            true,
            0);
        GameTestHelper helper = new GameTestHelper(new GameTestInstance(definition, 0, 0, 0), null, 0, 0, 0);
        var sequence = (SequenceRunner) helper.startSequence();
        var scenario = new ClientScenario(helper, sequence, new ClientTest(helper));
        var drag = scenario.drag(ClientTarget.of("slider", window -> null))
            .to(200, 100);
        assertThrows(IllegalStateException.class, scenario::succeed);
        assertThrows(IllegalStateException.class, scenario::escape);
        drag.overFrames(2)
            .succeed();
        assertEquals(
            "DRAG",
            sequence.stepResults()
                .get(0)
                .operation());
    }
}
