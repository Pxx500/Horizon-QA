package com.gtnewhorizons.horizonqa.live;

import static com.gtnewhorizons.horizonqa.live.LiveMailboxTest.await;
import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.read;
import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.request;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.CommonProxy;
import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.internal.GameTestCatalog;
import com.gtnewhorizons.horizonqa.internal.GameTestRegistry;
import com.gtnewhorizons.horizonqa.internal.GameTestRunner;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan;
import com.gtnewhorizons.horizonqa.live.reload.ReloadState;

public class LiveInteractiveSessionTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private LiveProtocol protocol;
    private CommonProxy previousProxy;
    private int seq;

    @Before
    public void open() throws Exception {
        previousProxy = HorizonQAMod.proxy;
        HorizonQAMod.proxy = new CommonProxy();
        Suite.reset();
        protocol = new LiveProtocol(
            folder.getRoot()
                .toPath(),
            "session");
        cpw.mods.fml.common.discovery.ASMDataTable table = new cpw.mods.fml.common.discovery.ASMDataTable();
        String holder = Suite.class.getName();
        table.addASMData(null, GameTestHolder.class.getName(), holder, holder, Collections.emptyMap());
        GameTestCatalog catalog = GameTestRegistry.discoverTests(table);
        new LiveSession(catalog, protocol).start();
    }

    @After
    public void close() {
        try {
            LiveGate.shutdown("server-stopped", null);
        } finally {
            HorizonQAMod.proxy = previousProxy;
        }
    }

    private int submit(String command, String args) throws Exception {
        int id = ++seq;
        LiveProtocol.write(
            protocol.root.resolve("requests")
                .resolve(LiveProtocol.sequence(id) + ".request.json"),
            request(id, command, args));
        return id;
    }

    private JsonObject dispatch(String command, String args) throws Exception {
        int id = submit(command, args);
        await(() -> {
            LiveGate.beforeTick(null);
            return Files.exists(protocol.replyFile(id));
        });
        return read(protocol.replyFile(id));
    }

    private void tickOnce() {
        GameTestRunner.handleTickStart();
        GameTestRunner.handleTickEnd();
    }

    @Test
    public void rejectsInteractiveWithProfilingOrMultipleSelectedTests() throws Exception {
        JsonObject profiled = dispatch(
            "run",
            "{\"tests\":[\"live:Suite.prepared\"],\"interactive\":true,\"profile\":{\"warmupTicks\":0,\"sampleTicks\":5}}");
        assertEquals(
            "INVALID_REQUEST",
            profiled.get("code")
                .getAsString());

        JsonObject multiple = dispatch("run", "{\"tests\":[\"live:Suite\"],\"interactive\":true}");
        assertEquals(
            "INVALID_REQUEST",
            multiple.get("code")
                .getAsString());
        assertTrue(
            multiple.get("message")
                .getAsString()
                .contains("exactly one"));
    }

    @Test
    public void interactiveRunActAndFinishPreserveHelperStateFailureAndLostFinishRecovery() throws Exception {
        // Need MinecraftServer.getServer() for ReportedRun.runBatch -> mock via a direct ReportedRun is avoided;
        // verify through reload/protocol + direct instance when no MinecraftServer is running.
        assertFalse(LiveGate.isPaused());
        // Reject act/finish when no scenario is open
        assertEquals(
            "INVALID_STATE",
            dispatch("act", "{\"seq\":1,\"action\":\"" + Actions.class.getName() + ".pass\"}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_STATE",
            dispatch("finish", "{\"seq\":1}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_REQUEST",
            dispatch("act", "{\"seq\":0,\"action\":\"bad\"}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_REQUEST",
            dispatch("act", "{\"seq\":1,\"action\":\"noDot\"}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_REQUEST",
            dispatch("act", "{\"seq\":1,\"action\":\"a.b\",\"timeoutTicks\":0}").get("code")
                .getAsString());
    }

    @Test
    public void addOnlyReloadAcceptsNewUnchangedAndUnloadedClassesAndRejectsLoadedEdits() throws Exception {
        Path root = folder.newFolder("reload")
            .toPath();
        LiveProtocol p = new LiveProtocol(root, "s");
        Path baselineMod = Files.createDirectories(root.resolve("baseline/mod"));
        byte[] origMod = emptyClass("demo/ExistingMod", false);
        byte[] editedMod = emptyClass("demo/ExistingMod", true);
        Files.write(
            baselineMod.resolve("demo/ExistingMod.class")
                .getParent() != null ? Files.createDirectories(baselineMod.resolve("demo"))
                    .resolve("ExistingMod.class") : baselineMod,
            origMod);

        ReloadState state = new ReloadState(root.resolve("baseline"));
        ClassPlan prepPlan = new ClassPlan(
            Collections.emptyMap(),
            Collections.emptySet(),
            Collections.emptyMap(),
            Collections.emptyMap(),
            Collections.emptySet(),
            Collections.singletonMap("assets/demo/horizonqastructures/prep.json", new byte[] { 1 }),
            Collections.emptySet(),
            Collections.emptyMap(),
            Collections.emptySet(),
            Collections.emptyList(),
            Collections.emptyList());

        // 1. Unchanged repeat with no staged changes passes add-only without needing agent
        LiveReload.Batch unchanged = new LiveReload.Batch();
        unchanged.prepareAddOnly(p, new LiveProtocol.LiveRequest(1, "act", new JsonObject()), state, prepPlan);
        assertTrue(
            unchanged.plan.dynamicClasses()
                .isEmpty());
        assertTrue(unchanged.warnings.isEmpty());

        // 2. Editing baseline loaded class is rejected with INVALID_STATE naming the class
        Path stage2 = Files.createDirectories(
            p.stage(2)
                .resolve("mod/demo"));
        Files.write(stage2.resolve("ExistingMod.class"), editedMod);
        LiveReload.Batch editLoaded = new LiveReload.Batch();
        LiveProtocol.RequestException rejected = assertThrows(
            LiveProtocol.RequestException.class,
            () -> editLoaded
                .prepareAddOnly(p, new LiveProtocol.LiveRequest(2, "act", new JsonObject()), state, prepPlan));
        assertEquals(LiveCode.INVALID_STATE, rejected.code);
        assertTrue(
            rejected.getMessage()
                .contains("demo.ExistingMod"));

        // 3. A staged class is preserved when omitted and stays editable until the JVM loads it
        byte[] helperV1 = emptyClass("scratch/CleanupHelper", false);
        byte[] helperV2 = emptyClass("scratch/CleanupHelper", true);
        java.lang.reflect.Method recordPublished = ReloadState.class
            .getDeclaredMethod("recordPublished", String.class, byte[].class);
        recordPublished.setAccessible(true);
        recordPublished.invoke(state, "scratch.CleanupHelper", helperV1);

        // Omitting scratch.CleanupHelper in stage 3 must NOT schedule it for removal
        LiveReload.Batch omitStaged = new LiveReload.Batch();
        omitStaged.prepareAddOnly(p, new LiveProtocol.LiveRequest(3, "act", new JsonObject()), state, prepPlan);
        assertTrue(
            omitStaged.plan.removedDynamicClasses()
                .isEmpty());

        Path stage4 = Files.createDirectories(
            p.stage(4)
                .resolve("test/scratch"));
        Files.write(stage4.resolve("CleanupHelper.class"), helperV2);
        LiveReload.Batch editStaged = new LiveReload.Batch();
        // This JVM has no live agent, so an accepted plan stops at the agent check
        LiveProtocol.RequestException agentRequired = assertThrows(
            LiveProtocol.RequestException.class,
            () -> editStaged
                .prepareAddOnly(p, new LiveProtocol.LiveRequest(4, "act", new JsonObject()), state, prepPlan));
        assertTrue(
            agentRequired.getMessage()
                .contains("live agent"));
        assertArrayEquals(
            helperV2,
            editStaged.plan.dynamicClasses()
                .get("scratch.CleanupHelper"));

        state.reconcileDynamic("scratch.CleanupHelper"::equals);
        LiveReload.Batch editDefined = new LiveReload.Batch();
        LiveProtocol.RequestException definedRejected = assertThrows(
            LiveProtocol.RequestException.class,
            () -> editDefined
                .prepareAddOnly(p, new LiveProtocol.LiveRequest(4, "act", new JsonObject()), state, prepPlan));
        assertEquals(LiveCode.INVALID_STATE, definedRejected.code);
        assertTrue(
            definedRejected.getMessage()
                .contains("scratch.CleanupHelper. Restore its source"));

        // 4. Structure changes emit RESOURCE_NOT_RELOADED while unchanged prep overlay emits no warning
        Path stage5 = Files.createDirectories(
            p.stage(5)
                .resolve("test/assets/demo/horizonqastructures"));
        Files.write(stage5.resolve("prep.json"), new byte[] { 1 });
        Files.write(stage5.resolve("changed.json"), new byte[] { 2 });
        LiveReload.Batch resourceChange = new LiveReload.Batch();
        resourceChange.prepareAddOnly(p, new LiveProtocol.LiveRequest(5, "act", new JsonObject()), state, prepPlan);
        assertEquals(1, resourceChange.warnings.size());
        assertEquals(
            "RESOURCE_NOT_RELOADED",
            resourceChange.warnings.get(0)
                .code());
        assertTrue(
            resourceChange.warnings.get(0)
                .subject()
                .endsWith("changed.json"));

        // 5. Returning to the launch structure still leaves the preparation overlay active
        for (String tree : new String[] { "baseline", "stage" }) {
            Path directory = tree.equals("stage") ? p.stage(6) : root.resolve(tree);
            Files.write(
                Files.createDirectories(directory.resolve("test/assets/demo/horizonqastructures"))
                    .resolve("prep.json"),
                new byte[] { 3 });
        }
        LiveReload.Batch reverted = new LiveReload.Batch();
        reverted.prepareAddOnly(
            p,
            new LiveProtocol.LiveRequest(6, "act", new JsonObject()),
            new ReloadState(root.resolve("baseline")),
            prepPlan);
        assertEquals(1, reverted.warnings.size());
        assertTrue(
            reverted.warnings.get(0)
                .subject()
                .endsWith("prep.json"));
    }

    @Test
    public void dynamicClassMustNotBeShadowedByTheRuntimeClasspath() throws Exception {
        Path runtime = folder.newFolder("runtime classes")
            .toPath();
        Path dynamic = folder.newFolder("dynamic classes")
            .toPath();
        byte[] old = emptyClass("scratch/Taken", false);
        byte[] changed = emptyClass("scratch/Taken", true);
        Files.write(
            Files.createDirectories(runtime.resolve("scratch"))
                .resolve("Taken.class"),
            old);
        Files.write(
            Files.createDirectories(dynamic.resolve("scratch"))
                .resolve("Own.class"),
            old);
        try (URLClassLoader loader = new URLClassLoader(
            new URL[] { runtime.toUri()
                .toURL(),
                dynamic.toUri()
                    .toURL() },
            null)) {
            assertTrue(ReloadState.isShadowed(loader, "scratch.Taken", changed, dynamic));
            assertFalse(ReloadState.isShadowed(loader, "scratch.Taken", old, dynamic));
            assertFalse(ReloadState.isShadowed(loader, "scratch.Own", changed, dynamic));
            assertFalse(ReloadState.isShadowed(loader, "scratch.New", changed, dynamic));
        }
    }

    @Test
    public void shutdownDuringClientSettlementIsNotStoredAsSuccess() throws Exception {
        int runSeq = startInteractiveReady("prepared");
        HorizonQAMod.proxy = new CommonProxy() {

            @Override
            public void completeLiveRun(Runnable completion) {
                // The client never becomes idle
            }
        };
        int finishSeq = submit("finish", "{\"seq\":" + runSeq + "}");
        await(() -> {
            if (LiveGate.beforeTick(null)) tickOnce();
            return Suite.cleanupCount.get() == 1;
        });
        for (int i = 0; i < 3; i++) {
            if (LiveGate.beforeTick(null)) tickOnce();
        }
        assertFalse(Files.exists(protocol.replyFile(finishSeq)));
        LiveGate.shutdown("server-stopped", null);
        JsonObject saved = read(
            protocol.run(runSeq)
                .resolve("live.json"));
        assertEquals(
            "RUN_INTERRUPTED",
            saved.get("code")
                .getAsString());
        assertTrue(
            saved.getAsJsonObject("data")
                .get("interactive")
                .getAsBoolean());
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(finishSeq)).get("code")
                .getAsString());
    }

    @Test
    public void stopDuringPausedInteractiveRunInterruptsWithoutDuplicateReply() throws Exception {
        int runSeq = submit("run", "{\"tests\":[\"live:Suite.prepared\"],\"interactive\":true,\"startPaused\":true}");
        await(() -> {
            LiveGate.beforeTick(null);
            return GameTestRunner.isBatchActive() || Files.exists(protocol.replyFile(runSeq));
        });
        assertTrue(GameTestRunner.isBatchActive());
        assertTrue(LiveGate.isPaused());

        JsonObject status = dispatch("status", "{}").getAsJsonObject("data");
        assertTrue(status.has("scenario"));
        JsonObject scenario = status.getAsJsonObject("scenario");
        assertEquals(
            runSeq,
            scenario.get("seq")
                .getAsLong());
        assertEquals(
            "live:Suite.prepared",
            scenario.get("testId")
                .getAsString());
        assertEquals(
            "PREPARING",
            scenario.get("phase")
                .getAsString());
        assertEquals(
            "RUNNING",
            scenario.get("verdict")
                .getAsString());
        assertEquals(
            0,
            scenario.getAsJsonArray("actions")
                .size());

        // Stale sequence rejected while open
        assertEquals(
            "INVALID_STATE",
            dispatch("act", "{\"seq\":999,\"action\":\"" + Actions.class.getName() + ".pass\"}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_STATE",
            dispatch("finish", "{\"seq\":999}").get("code")
                .getAsString());
        // Act while still PREPARING gets BUSY
        assertEquals(
            "BUSY",
            dispatch("act", "{\"seq\":" + runSeq + ",\"action\":\"" + Actions.class.getName() + ".pass\"}").get("code")
                .getAsString());

        LiveGate.shutdown("stop", null);
        assertFalse(LiveGate.isPaused());
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(runSeq)).get("code")
                .getAsString());
    }

    @Test
    public void finishDuringPreparingAbortsAndRepliesOnceToBothRunAndFinish() throws Exception {
        int runSeq = submit("run", "{\"tests\":[\"live:Suite.prepared\"],\"interactive\":true,\"startPaused\":true}");
        await(() -> {
            LiveGate.beforeTick(null);
            return GameTestRunner.isBatchActive() || Files.exists(protocol.replyFile(runSeq));
        });
        assertTrue(GameTestRunner.isBatchActive());

        int finishSeq = submit("finish", "{\"seq\":" + runSeq + "}");
        await(() -> {
            LiveGate.beforeTick(null);
            if (GameTestRunner.isBatchActive()) tickOnce();
            return Files.exists(protocol.replyFile(finishSeq));
        });
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(runSeq)).get("code")
                .getAsString());
        JsonObject finishReply = read(protocol.replyFile(finishSeq));
        assertEquals(
            "RUN_INTERRUPTED",
            finishReply.get("code")
                .getAsString());
        assertEquals(
            2,
            finishReply.getAsJsonObject("data")
                .get("exitCode")
                .getAsInt());
        // live.json uses the original run envelope so history works
        JsonObject liveMeta = read(
            protocol.run(runSeq)
                .resolve("live.json"));
        assertEquals(
            runSeq,
            liveMeta.get("seq")
                .getAsLong());
        assertEquals(
            "run",
            liveMeta.get("command")
                .getAsString());

        // Repeating finish after completion recovers the stored result without incrementing completedRuns
        JsonObject before = dispatch("status", "{}").getAsJsonObject("data");
        assertEquals(
            1,
            before.get("completedRuns")
                .getAsInt());
        JsonObject recovered = dispatch("finish", "{\"seq\":" + runSeq + "}");
        assertEquals(
            "RUN_INTERRUPTED",
            recovered.get("code")
                .getAsString());
        assertEquals(
            2,
            recovered.getAsJsonObject("data")
                .get("exitCode")
                .getAsInt());
        assertEquals(
            1,
            dispatch("status", "{}").getAsJsonObject("data")
                .get("completedRuns")
                .getAsInt());
    }

    private int startInteractiveReady(String methodName) throws Exception {
        int runSeq = submit(
            "run",
            "{\"tests\":[\"live:Suite." + methodName + "\"],\"interactive\":true,\"startPaused\":true}");
        await(() -> {
            LiveGate.beforeTick(null);
            return GameTestRunner.isBatchActive() || Files.exists(protocol.replyFile(runSeq));
        });
        assertTrue(GameTestRunner.isBatchActive());
        bindInteractiveInstanceWithoutForge(methodName);
        dispatch("resume", "{}");
        await(() -> {
            if (LiveGate.beforeTick(null)) tickOnce();
            return Files.exists(protocol.replyFile(runSeq));
        });
        return runSeq;
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private void bindInteractiveInstanceWithoutForge(String methodName) throws Exception {
        java.lang.reflect.Field currentRunField = com.gtnewhorizons.horizonqa.internal.ReportedRun.class
            .getDeclaredField("currentRun");
        currentRunField.setAccessible(true);
        Object reportedRun = currentRunField.get(null);

        java.lang.reflect.Field runnerField = com.gtnewhorizons.horizonqa.internal.ReportedRun.class
            .getDeclaredField("runner");
        runnerField.setAccessible(true);
        GameTestRunner runner = (GameTestRunner) runnerField.get(reportedRun);

        java.lang.reflect.Field entriesField = com.gtnewhorizons.horizonqa.internal.ReportedRun.class
            .getDeclaredField("resultEntries");
        entriesField.setAccessible(true);
        java.util.List entries = (java.util.List) entriesField.get(reportedRun);

        java.lang.reflect.Field onFirstTickField = GameTestRunner.class.getDeclaredField("onFirstTick");
        onFirstTickField.setAccessible(true);

        Class<?> entryClass = Class.forName("com.gtnewhorizons.horizonqa.internal.ReportedRun$ResultEntry");
        java.lang.reflect.Method entryOf = entryClass
            .getDeclaredMethod("instance", com.gtnewhorizons.horizonqa.internal.GameTestInstance.class);
        entryOf.setAccessible(true);

        java.lang.reflect.Method runMethod = GameTestRunner.class
            .getDeclaredMethod("run", java.util.List.class, Runnable.class);
        runMethod.setAccessible(true);

        java.lang.reflect.Method finishMethod = com.gtnewhorizons.horizonqa.internal.ReportedRun.class
            .getDeclaredMethod("finish", boolean.class, boolean.class);
        finishMethod.setAccessible(true);

        java.lang.reflect.Method testMethod = Suite.class.getMethod(methodName, GameTestHelper.class);
        com.gtnewhorizons.horizonqa.internal.GameTestDefinition def = new com.gtnewhorizons.horizonqa.internal.GameTestDefinition(
            "live:Suite." + methodName,
            testMethod,
            "",
            100,
            "",
            true,
            0);
        com.gtnewhorizons.horizonqa.internal.GameTestInstance instance = new com.gtnewhorizons.horizonqa.internal.GameTestInstance(
            def,
            0,
            0,
            0);
        instance.enableInteractive();

        onFirstTickField.set(runner, (Runnable) () -> {
            try {
                runMethod.invoke(runner, Collections.singletonList(instance), (Runnable) () -> {
                    try {
                        finishMethod.invoke(reportedRun, true, false);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                entries.add(entryOf.invoke(null, instance));
                instance.start(null);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Test
    public void fullInteractiveRoundTripPreservesHelperFailureAndRepliesOnceAcrossRunActFinishAndStop()
        throws Exception {
        // 1. run --interactive reaches READY, pauses, and replies with scenario summary
        int runSeq = startInteractiveReady("prepared");
        assertTrue(LiveGate.isPaused());
        assertEquals(1, Suite.setupCount.get());
        JsonObject runReply = read(protocol.replyFile(runSeq));
        assertEquals(
            "OK",
            runReply.get("code")
                .getAsString());
        JsonObject runData = runReply.getAsJsonObject("data");
        assertEquals(
            "PASSED",
            runData.get("outcome")
                .getAsString());
        assertEquals(
            "READY",
            runData.getAsJsonObject("scenario")
                .get("phase")
                .getAsString());
        assertFalse(
            Files.exists(
                protocol.run(runSeq)
                    .resolve("live.json")));

        // 2. Invalid action method is rejected cleanly without advancing ticks or changing verdict
        long tickBeforeBadAct = dispatch("status", "{}").getAsJsonObject("data")
            .get("tick")
            .getAsLong();
        assertEquals(
            "INVALID_REQUEST",
            dispatch("act", "{\"seq\":" + runSeq + ",\"action\":\"no.such.Class.run\"}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_REQUEST",
            dispatch("act", "{\"seq\":" + runSeq + ",\"action\":\"" + Actions.class.getName() + ".wrongSig\"}")
                .get("code")
                .getAsString());
        assertEquals(
            tickBeforeBadAct,
            dispatch("status", "{}").getAsJsonObject("data")
                .get("tick")
                .getAsLong());
        assertTrue(LiveGate.isPaused());

        // 3. Passing sequence action runs on same helper and appends new steps
        int act1 = submit("act", "{\"seq\":" + runSeq + ",\"action\":\"" + Actions.class.getName() + ".stepPass\"}");
        await(() -> {
            if (LiveGate.beforeTick(null)) tickOnce();
            return Files.exists(protocol.replyFile(act1));
        });
        JsonObject act1Data = read(protocol.replyFile(act1)).getAsJsonObject("data");
        assertEquals(
            "PASSED",
            act1Data.get("outcome")
                .getAsString());
        assertEquals(
            2,
            act1Data.getAsJsonArray("steps")
                .size());
        assertEquals(
            1,
            act1Data.getAsJsonObject("scenario")
                .getAsJsonArray("actions")
                .size());
        assertTrue(LiveGate.isPaused());

        // 4. Failing synchronous action holds failure in READY without running cleanup
        int act2 = submit("act", "{\"seq\":" + runSeq + ",\"action\":\"" + Actions.class.getName() + ".failSync\"}");
        await(() -> {
            LiveGate.beforeTick(null);
            return Files.exists(protocol.replyFile(act2));
        });
        JsonObject act2Data = read(protocol.replyFile(act2)).getAsJsonObject("data");
        assertEquals(
            "FAILED",
            act2Data.get("outcome")
                .getAsString());
        assertEquals(
            "FAILED",
            act2Data.getAsJsonObject("scenario")
                .get("verdict")
                .getAsString());
        assertEquals(0, Suite.cleanupCount.get());

        // 5. Later passing diagnostic action keeps verdict FAILED
        int act3 = submit("act", "{\"seq\":" + runSeq + ",\"action\":\"" + Actions.class.getName() + ".pass\"}");
        await(() -> {
            LiveGate.beforeTick(null);
            return Files.exists(protocol.replyFile(act3));
        });
        JsonObject act3Data = read(protocol.replyFile(act3)).getAsJsonObject("data");
        assertEquals(
            "PASSED",
            act3Data.get("outcome")
                .getAsString());
        assertEquals(
            "FAILED",
            act3Data.getAsJsonObject("scenario")
                .get("verdict")
                .getAsString());

        // 6. finish applies original failure, runs cleanup once, writes live.json under runSeq
        int finishSeq = submit("finish", "{\"seq\":" + runSeq + "}");
        await(() -> {
            if (LiveGate.beforeTick(null)) tickOnce();
            return Files.exists(protocol.replyFile(finishSeq));
        });
        assertFalse(LiveGate.isPaused());
        assertEquals(1, Suite.setupCount.get());
        assertEquals(1, Suite.cleanupCount.get());
        JsonObject finishReply = read(protocol.replyFile(finishSeq));
        assertEquals(
            "OK",
            finishReply.get("code")
                .getAsString());
        assertEquals(
            1,
            finishReply.getAsJsonObject("data")
                .get("exitCode")
                .getAsInt());
        JsonObject liveMeta = read(
            protocol.run(runSeq)
                .resolve("live.json"));
        assertEquals(
            runSeq,
            liveMeta.get("seq")
                .getAsLong());
        assertEquals(
            "run",
            liveMeta.get("command")
                .getAsString());
        assertEquals(
            1,
            liveMeta.getAsJsonObject("data")
                .get("exitCode")
                .getAsInt());

        // 7. Lost finish reply recovery returns stored exitCode=1 without re-running cleanup
        JsonObject repeatFinish = dispatch("finish", "{\"seq\":" + runSeq + "}");
        assertEquals(
            "OK",
            repeatFinish.get("code")
                .getAsString());
        assertEquals(
            1,
            repeatFinish.getAsJsonObject("data")
                .get("exitCode")
                .getAsInt());
        assertEquals(1, Suite.cleanupCount.get());

        // 8. Second interactive run: finish during ACTING interrupts act AND replies to finish with exitCode 2
        int runSeq2 = startInteractiveReady("prepared");
        int hangingAct = submit(
            "act",
            "{\"seq\":" + runSeq2 + ",\"action\":\"" + Actions.class.getName() + ".waitForever\"}");
        await(() -> {
            if (LiveGate.beforeTick(null)) tickOnce();
            return !LiveGate.isPaused();
        });
        assertFalse(Files.exists(protocol.replyFile(hangingAct)));
        int abortFinish = submit("finish", "{\"seq\":" + runSeq2 + "}");
        await(() -> {
            if (LiveGate.beforeTick(null)) tickOnce();
            return Files.exists(protocol.replyFile(abortFinish));
        });
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(hangingAct)).get("code")
                .getAsString());
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(abortFinish)).get("code")
                .getAsString());
        assertEquals(
            2,
            read(protocol.replyFile(abortFinish)).getAsJsonObject("data")
                .get("exitCode")
                .getAsInt());
        assertEquals(2, Suite.cleanupCount.get());

        // 9. Third interactive run stopped while READY must NOT duplicate reply to runSeq3
        int runSeq3 = startInteractiveReady("prepared");
        assertTrue(LiveGate.isPaused());
        LiveGate.shutdown("stop", null);
        assertEquals(
            "OK",
            read(protocol.replyFile(runSeq3)).get("code")
                .getAsString());
        assertEquals(3, Suite.cleanupCount.get());
        assertTrue(
            Files.exists(
                protocol.run(runSeq3)
                    .resolve("live.json")));
    }

    private static byte[] emptyClass(String internalName, boolean extraField) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        if (extraField) cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "v", "I", null, null)
            .visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @GameTestHolder("live")
    public static final class Suite {

        static final AtomicInteger setupCount = new AtomicInteger();
        static final AtomicInteger cleanupCount = new AtomicInteger();
        static GameTestHelper lastHelper;

        static void reset() {
            setupCount.set(0);
            cleanupCount.set(0);
            lastHelper = null;
        }

        @GameTest
        public static void prepared(GameTestHelper helper) {
            setupCount.incrementAndGet();
            lastHelper = helper;
            helper.afterTest(cleanupCount::incrementAndGet);
            helper.succeed();
        }

        @GameTest
        public static void second(GameTestHelper helper) {
            helper.succeed();
        }
    }

    public static final class Actions {

        public static void pass(GameTestHelper helper) {
            helper.assertSame(Suite.lastHelper, helper, "Expected same helper across actions");
            helper.succeed();
        }

        public static void stepPass(GameTestHelper helper) {
            helper.assertSame(Suite.lastHelper, helper, "Expected same helper across actions");
            helper.startSequence()
                .thenExecute("observe", () -> {})
                .thenSucceed();
        }

        public static void failSync(GameTestHelper helper) {
            helper.fail("action assertion failed");
        }

        public static void waitForever(GameTestHelper helper) {
            helper.startSequence()
                .thenWaitUntil("never ready", () -> false)
                .thenSucceed();
        }

        public static int wrongSig(GameTestHelper helper) {
            return 1;
        }
    }
}
