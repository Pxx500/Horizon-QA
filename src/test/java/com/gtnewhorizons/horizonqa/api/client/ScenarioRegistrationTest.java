package com.gtnewhorizons.horizonqa.api.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.Test;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.client.ClientSession;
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

    @Test
    public void interactiveActionsReuseTheSameClientSessionAndRejectDoubleScenarioInOneBody() throws Exception {
        String prevMpClient = System.setProperty("horizonqa.multiplayer.client", "Alice");
        Field activeField = ClientSession.class.getDeclaredField("active");
        activeField.setAccessible(true);
        try {
            Method prep = InteractiveClientActions.class.getMethod("prep", GameTestHelper.class);
            GameTestDefinition def = new GameTestDefinition("test:clientInteractive", prep, "", 200, "", true, 0);
            GameTestInstance instance = new GameTestInstance(def, 0, 0, 0);
            instance.enableInteractive();
            InteractiveClientActions.firstClient = null;
            InteractiveClientActions.secondClient = null;

            instance.start(null);
            instance.tickStart();
            instance.tickEnd();
            assertTrue(instance.isInteractiveReady());
            ClientSession attached = (ClientSession) activeField.get(null);
            assertSame(
                InteractiveClientActions.firstClient,
                ClientSession.attachedClient(InteractiveClientActions.helper));

            Method act = InteractiveClientActions.class.getMethod("act", GameTestHelper.class);
            instance.runInteractiveAction("InteractiveClientActions.act", act, 200);
            instance.tickStart();
            instance.tickEnd();
            assertTrue(instance.isInteractiveReady());
            assertSame(attached, activeField.get(null));
            assertSame(InteractiveClientActions.firstClient, InteractiveClientActions.secondClient);

            // Second ClientTest.scenario in the same action body still throws
            Method doubleCall = InteractiveClientActions.class.getMethod("doubleCall", GameTestHelper.class);
            instance.runInteractiveAction("InteractiveClientActions.doubleCall", doubleCall, 200);
            assertEquals(
                "FAILED",
                instance.interactive()
                    .lastBodyResult()
                    .outcome());
        } finally {
            activeField.set(null, null);
            if (prevMpClient == null) System.clearProperty("horizonqa.multiplayer.client");
            else System.setProperty("horizonqa.multiplayer.client", prevMpClient);
        }
    }

    public static final class InteractiveClientActions {

        static GameTestHelper helper;
        static Object firstClient;
        static Object secondClient;

        public static void prep(GameTestHelper h) {
            helper = h;
            ClientTest.scenario(h)
                .server("prep step", () -> {})
                .succeed();
            firstClient = ClientSession.attachedClient(h);
        }

        public static void act(GameTestHelper h) {
            ClientTest.scenario(h)
                .server("action step", () -> {})
                .succeed();
            secondClient = ClientSession.attachedClient(h);
        }

        public static void doubleCall(GameTestHelper h) {
            ClientTest.scenario(h);
            ClientTest.scenario(h);
        }
    }
}
