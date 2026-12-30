package com.gtnewhorizons.horizonqa.live;

import static com.gtnewhorizons.horizonqa.live.LiveMailboxTest.await;
import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.read;
import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.request;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import net.minecraft.command.ICommandManager;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.world.WorldServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.CommonProxy;
import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.internal.GameTestCatalog;
import com.gtnewhorizons.horizonqa.internal.GameTestRegistry;
import com.gtnewhorizons.horizonqa.internal.GameTestRunner;
import com.gtnewhorizons.horizonqa.internal.ReportedRun;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.profile.TickProfiler;
import com.gtnewhorizons.horizonqa.live.reload.ClassPlan.PlanWarning;
import com.gtnewhorizons.horizonqa.live.reload.ClassReplay;
import com.gtnewhorizons.horizonqa.live.reload.ReloadState;
import com.gtnewhorizons.horizonqa.mixin.MixinMinecraftServer;

public class LiveSessionTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private LiveProtocol protocol;
    private CommonProxy previousProxy;

    @Before
    public void open() throws Exception {
        previousProxy = HorizonQAMod.proxy;
        HorizonQAMod.proxy = new CommonProxy();
        protocol = new LiveProtocol(
            folder.getRoot()
                .toPath(),
            "session");
        new LiveSession(GameTestCatalog.empty(), protocol).start();
    }

    @After
    public void close() {
        try {
            LiveGate.shutdown("server-stopped", null);
        } finally {
            HorizonQAMod.proxy = previousProxy;
        }
    }

    private JsonObject dispatch(long seq, String command, String args) throws Exception {
        return dispatch(seq, command, args, null);
    }

    private JsonObject dispatch(long seq, String command, String args, MinecraftServer server) throws Exception {
        Path requestFile = protocol.root.resolve("requests")
            .resolve(LiveProtocol.sequence(seq) + ".request.json");
        LiveProtocol.write(requestFile, request(seq, command, args));
        await(() -> {
            LiveGate.beforeTick(server);
            return Files.exists(protocol.replyFile(seq));
        });
        return read(protocol.replyFile(seq));
    }

    @Test
    public void rejectsUnavailableCommandsAndBadRunArgumentsWithoutStartingARun() throws Exception {
        assertEquals(
            "UNSUPPORTED_COMMAND",
            dispatch(1, "unknown", "{}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_REQUEST",
            dispatch(2, "run", "{\"tests\":[7]}").get("code")
                .getAsString());
        assertEquals(
            "INVALID_REQUEST",
            dispatch(3, "run", "{\"deleted\":{\"mod\":[\"../bad\"]}}").get("code")
                .getAsString());
        assertEquals(
            "NO_TESTS_MATCHED",
            dispatch(4, "run", "{}").get("code")
                .getAsString());
        assertFalse(Files.exists(protocol.run(4)));
        assertEquals(
            "INVALID_REQUEST",
            dispatch(5, "status", "{\"gc\":\"true\"}").get("code")
                .getAsString());
    }

    @Test
    public void rejectsInvalidServerCommandsBeforeExecution() throws Exception {
        int seq = 0;
        for (String args : new String[] { "{}", "{\"command\":\"  \"}", "{\"command\":42}", "{\"command\":null}" }) {
            assertEquals(
                "INVALID_REQUEST",
                dispatch(++seq, "command", args).get("code")
                    .getAsString());
        }
        assertEquals(
            "INVALID_STATE",
            dispatch(++seq, "command", "{\"command\":\"list\"}").get("code")
                .getAsString());
    }

    @Test
    public void capturesBoundedCommandOutputWhilePausedAndReportsExecutionFailures() throws Exception {
        MinecraftServer server = mock(MinecraftServer.class);
        WorldServer overworld = mock(WorldServer.class);
        server.worldServers = new WorldServer[] { overworld };
        ICommandManager manager = mock(ICommandManager.class);
        when(server.isServerRunning()).thenReturn(true);
        when(server.getCommandManager()).thenReturn(manager);
        Thread caller = Thread.currentThread();
        when(manager.executeCommand(any(), eq("/list"))).thenAnswer(invocation -> {
            ICommandSender sender = invocation.getArgument(0);
            assertSame(caller, Thread.currentThread());
            assertSame(overworld, sender.getEntityWorld());
            assertEquals("horizonqa-live", sender.getCommandSenderName());
            assertTrue(sender.canCommandSenderUseCommand(4, "list"));
            for (int i = 0; i <= 500; i++) sender.addChatMessage(new ChatComponentText("line " + i));
            return 0;
        })
            .thenThrow(new IllegalArgumentException("execution failure"));
        dispatch(1, "pause", "{}");
        String args = "{\"command\":\"  /list  \"}";
        JsonObject data = dispatch(2, "command", args, server).getAsJsonObject("data");
        assertEquals(
            "/list",
            data.get("command")
                .getAsString());
        assertEquals(
            0,
            data.get("result")
                .getAsInt());
        assertEquals(
            500,
            data.getAsJsonArray("lines")
                .size());
        assertEquals(
            "line 499",
            data.getAsJsonArray("lines")
                .get(499)
                .getAsString());
        assertTrue(
            data.get("truncated")
                .getAsBoolean());
        assertEquals(
            "INTERNAL_ERROR",
            dispatch(3, "command", args, server).get("code")
                .getAsString());
        assertTrue(LiveGate.isPaused());
    }

    @Test
    public void explicitGcReportsMemoryAndCountsOnlyFinishedRuns() throws Exception {
        beginRun();
        JsonObject running = dispatch(4, "status", "{\"gc\":true}").getAsJsonObject("data");
        assertEquals(
            0,
            running.get("completedRuns")
                .getAsInt());
        assertEquals(
            0,
            running.get("redefinedClassCount")
                .getAsInt());
        assertEquals(
            0,
            running.get("dynamicClassCount")
                .getAsInt());
        assertFalse(running.has("liveOverlays"));

        assertTrue(ReportedRun.requestAbort("test cancellation"));
        GameTestRunner.handleTickStart();
        LiveGate.beforeTick(null);
        assertTrue(Files.exists(protocol.replyFile(1)));
        JsonObject idle = dispatch(5, "status", "{\"gc\":true}").getAsJsonObject("data");
        assertEquals(
            "IDLE",
            idle.get("state")
                .getAsString());
        assertEquals(
            1,
            idle.get("completedRuns")
                .getAsInt());
        assertEquals(
            0,
            idle.get("dynamicClassCount")
                .getAsInt());
    }

    @Test
    public void manualRunBlocksPlanningAndBlockedPlanDoesNotPoisonNextRequest() throws Exception {
        GameTestRunner manual = new GameTestRunner();
        assertTrue(manual.tryStartManual(() -> {}, () -> {}));
        try {
            assertEquals(
                "BUSY",
                dispatch(1, "run", "{}").get("code")
                    .getAsString());
        } finally {
            manual.closeManual();
        }
        JsonObject reply = dispatch(2, "run", "{\"deleted\":{\"mod\":[\"mixins.demo.json\"]}}");
        assertEquals(
            "STRUCTURE_CHANGE_UNSUPPORTED",
            reply.get("code")
                .getAsString());
        assertTrue(
            reply.get("restartRequired")
                .getAsBoolean());
        assertEquals(
            "NO_TESTS_MATCHED",
            dispatch(3, "run", "{\"tests\":[\"unknown\"]}").get("code")
                .getAsString());
    }

    @GameTestHolder("live")
    public static class Suite {

        @GameTest
        public static void pending(GameTestHelper helper) {
            helper.succeed();
        }
    }

    @GameTestHolder("live")
    public static class InvalidSuite {

        @GameTest(timeoutTicks = 0)
        public static void broken(GameTestHelper helper) {
            helper.succeed();
        }
    }

    @Test
    public void changedModWithoutAgentDoesNotReachSelection() throws Exception {
        LiveGate.shutdown("server-stopped", null);
        protocol = new LiveProtocol(
            folder.newFolder("no-agent")
                .toPath(),
            "session");
        Path baseline = Files.createDirectories(protocol.root.resolve("baseline/mod"));
        Path stage = Files.createDirectories(
            protocol.stage(1)
                .resolve("mod"));
        try (InputStream original = LiveCode.class.getResourceAsStream("LiveCode.class");
            InputStream changed = LiveGate.class.getResourceAsStream("LiveGate.class")) {
            Files.copy(original, baseline.resolve("Subject.class"));
            Files.copy(changed, stage.resolve("Subject.class"));
        }
        new LiveSession(GameTestCatalog.empty(), protocol).start();
        JsonObject reply = dispatch(1, "run", "{}");
        assertEquals(
            "AGENT_NOT_ATTACHED",
            reply.get("code")
                .getAsString());
        assertTrue(
            reply.get("restartRequired")
                .getAsBoolean());
        assertFalse(Files.exists(protocol.run(1)));
    }

    @Test
    public void rejectsInvalidProfileBeforeDiscovery() throws Exception {
        int seq = 1;
        for (String value : new String[] { "null", "[]", "{}", "{\"warmupTicks\":-1,\"sampleTicks\":1}",
            "{\"warmupTicks\":0,\"sampleTicks\":0}", "{\"warmupTicks\":0,\"sampleTicks\":1.5}",
            "{\"warmupTicks\":120001,\"sampleTicks\":1}", "{\"warmupTicks\":0,\"sampleTicks\":12001}",
            "{\"warmupTicks\":0,\"sampleTicks\":2147483647}", "{\"warmupTicks\":\"0\",\"sampleTicks\":1}" }) {
            assertEquals(
                "INVALID_REQUEST",
                dispatch(seq++, "run", "{\"profile\":" + value + "}").get("code")
                    .getAsString());
        }
    }

    @Test
    public void pausedRunPublishesPartialProfileOnAbort() throws Exception {
        beginRun(",\"profile\":{\"warmupTicks\":0,\"sampleTicks\":3}");
        TickProfiler.afterServerTick(TickProfiler.beforeServerTick());
        dispatch(4, "pause", "{}");
        dispatch(5, "resume", "{}");
        assertTrue(ReportedRun.requestAbort("test cancellation"));
        GameTestRunner.handleTickStart();
        LiveGate.beforeTick(null);
        JsonObject summary = read(protocol.replyFile(1)).getAsJsonObject("data")
            .getAsJsonObject("profile");
        Path file = protocol.run(1)
            .resolve("profile.json");
        assertEquals(
            file.toString(),
            summary.get("file")
                .getAsString());
        JsonObject full = read(file);
        assertEquals(
            1,
            full.get("actualSampleTicks")
                .getAsInt());
        assertTrue(
            full.get("truncated")
                .getAsBoolean());
        assertTrue(
            full.get("interrupted")
                .getAsBoolean());
        assertEquals(
            12,
            summary.entrySet()
                .size());
        summary.remove("file");
        summary.entrySet()
            .forEach(entry -> assertEquals(full.get(entry.getKey()), entry.getValue()));
        assertEquals(0L, TickProfiler.beforeServerTick());
    }

    @Test
    public void closingSessionReleasesRunWindow() throws Exception {
        beginRun(",\"startPaused\":true,\"profile\":{\"warmupTicks\":1,\"sampleTicks\":3}");
        LiveGate.shutdown("server-stopped", null);
        JsonObject full = read(
            protocol.run(1)
                .resolve("profile.json"));
        assertTrue(
            full.get("truncated")
                .getAsBoolean());
        assertTrue(
            full.get("interrupted")
                .getAsBoolean());
        assertEquals(0L, TickProfiler.beforeServerTick());
    }

    private void beginRun() throws Exception {
        beginRun("");
    }

    private void beginRun(String extra) throws Exception {
        LiveGate.shutdown("server-stopped", null);
        protocol = new LiveProtocol(
            folder.newFolder("run")
                .toPath(),
            "session");
        cpw.mods.fml.common.discovery.ASMDataTable table = new cpw.mods.fml.common.discovery.ASMDataTable();
        for (Class<?> holder : Arrays.asList(Suite.class, InvalidSuite.class)) {
            table.addASMData(
                null,
                GameTestHolder.class.getName(),
                holder.getName(),
                holder.getName(),
                Collections.emptyMap());
        }
        GameTestCatalog catalog = GameTestRegistry.discoverTests(table);
        new LiveSession(catalog, protocol).start();
        JsonObject invalid = dispatch(3, "run", "{\"tests\":[\"live:InvalidSuite.broken\"]}");
        assertEquals(
            "DISCOVERY_FAILED",
            invalid.get("code")
                .getAsString());
        assertTrue(
            invalid.get("message")
                .getAsString()
                .contains("timeoutTicks"));
        LiveProtocol.write(
            protocol.root.resolve("requests/000001.request.json"),
            request(1, "run", "{\"tests\":[\"live:Suite.pending\"]" + extra + "}"));
        await(() -> {
            LiveGate.beforeTick(null);
            return GameTestRunner.isBatchActive() || Files.exists(protocol.replyFile(1));
        });
        assertTrue(GameTestRunner.isBatchActive());
    }

    @Test
    public void completionWritesRunMetadataAndDefersReplyUntilTickBoundary() throws Exception {
        beginRun();
        assertEquals(
            "BUSY",
            dispatch(2, "run", "{}").get("code")
                .getAsString());
        assertTrue(ReportedRun.requestAbort("test cancellation"));
        GameTestRunner.handleTickStart();
        assertFalse(GameTestRunner.isBatchActive());
        assertFalse(Files.exists(protocol.replyFile(1)));
        Path run = protocol.run(1);
        JsonObject metadata = read(run.resolve("live.json"));
        assertEquals(
            2,
            metadata.getAsJsonObject("data")
                .get("exitCode")
                .getAsInt());
        JsonObject report = read(run.resolve("horizonqa-result.json"));
        assertEquals(
            5,
            report.get("schemaVersion")
                .getAsInt());
        assertEquals(
            "session-1",
            report.get("launchId")
                .getAsString());
        assertTrue(Files.exists(run.resolve("TEST-horizonqa.xml")));
        LiveGate.beforeTick(null);
        assertEquals(metadata, read(protocol.replyFile(1)));
    }

    @Test
    public void waitsForClientCleanupAndPublishesOnlyOnTheServerThread() throws Exception {
        class DeferredProxy extends CommonProxy {

            Runnable idle;

            @Override
            public void completeLiveRun(Runnable done) {
                idle = done;
            }
        }
        DeferredProxy proxy = new DeferredProxy();
        HorizonQAMod.proxy = proxy;
        beginRun();
        assertTrue(ReportedRun.requestAbort("test cancellation"));
        GameTestRunner.handleTickStart();
        LiveGate.beforeTick(null);
        assertFalse(Files.exists(protocol.replyFile(1)));
        assertEquals(
            "BUSY",
            dispatch(2, "run", "{}").get("code")
                .getAsString());
        Thread client = new Thread(proxy.idle);
        client.start();
        client.join();
        assertFalse(Files.exists(protocol.replyFile(1)));
        LiveGate.beforeTick(null);
        assertEquals(
            read(
                protocol.run(1)
                    .resolve("live.json")),
            read(protocol.replyFile(1)));
    }

    @Test
    public void clientFailureDefersWorldCleanupToTheServerThread() throws Exception {
        beginRun();
        Thread client = new Thread(() -> LiveGate.shutdown("crash", "lost client world"));
        client.start();
        client.join();
        assertTrue(GameTestRunner.isBatchActive());
        LiveGate.beforeTick(null);
        assertFalse(GameTestRunner.isBatchActive());
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(1)).get("code")
                .getAsString());
        JsonObject closed = read(protocol.root.resolve("closed.json"));
        assertEquals(
            "crash",
            closed.get("reason")
                .getAsString());
        assertEquals(
            "lost client world",
            closed.get("message")
                .getAsString());
    }

    @Test
    public void dirtyCellAfterRemovingDropsPreservesRunOutcomeAndOtherWarnings() {
        WorldServer world = mock(WorldServer.class);
        EntityItem drop = mock(EntityItem.class);
        world.loadedEntityList = Collections.singletonList(drop);
        TestCell cell = new TestCell("failed", 0, 0, 0, 0, 0, 0, 0, 0, 0);
        JsonObject data = new JsonObject();
        data.addProperty("exitCode", 1);
        data.addProperty("status", "failed");
        String json = protocol.reply(
            new LiveProtocol.LiveRequest(1, "run", new JsonObject()),
            LiveCode.OK,
            null,
            Collections.singletonList(new PlanWarning("RESOURCE_NOT_RELOADED", "asset", "unchanged")),
            data);
        String settled = new LiveSession.PendingReply(json, Collections.singletonList(cell)).settle(world);
        verify(world).removeEntity(drop);
        JsonObject reply = LiveProtocol.JSON.fromJson(settled, JsonObject.class);
        assertEquals(
            "OK",
            reply.get("code")
                .getAsString());
        assertEquals(data, reply.getAsJsonObject("data"));
        assertEquals(
            2,
            reply.getAsJsonArray("warnings")
                .size());
        JsonObject warning = reply.getAsJsonArray("warnings")
            .get(1)
            .getAsJsonObject();
        assertEquals(
            "CELL_NOT_EMPTY",
            warning.get("code")
                .getAsString());
        assertEquals(
            "failed",
            warning.get("subject")
                .getAsString());
    }

    @Test
    public void liveTickCrashReachesBothReportsBeforeShutdown() throws Exception {
        beginRun();
        String previous = System.setProperty(HorizonQAProperties.LIVE_DIR_PROPERTY, protocol.root.toString());
        try {
            MinecraftServer server = mock(MinecraftServer.class);
            IllegalStateException crash = new IllegalStateException("live tick exploded");
            doThrow(crash).when(server)
                .tick();
            Method tick = MixinMinecraftServer.class
                .getDeclaredMethod("gametest$tickAtTurboRate", MinecraftServer.class);
            tick.setAccessible(true);
            MixinMinecraftServer mixin = mock(MixinMinecraftServer.class);
            assertSame(
                crash,
                assertThrows(InvocationTargetException.class, () -> tick.invoke(mixin, server)).getCause());
            Path run = protocol.run(1);
            String trace = read(run.resolve("horizonqa-result.json")).getAsJsonArray("issues")
                .get(0)
                .getAsJsonObject()
                .get("stackTrace")
                .getAsString();
            assertTrue(trace.contains(crash.toString()));
            assertTrue(
                new String(Files.readAllBytes(run.resolve("TEST-horizonqa.xml")), StandardCharsets.UTF_8)
                    .contains(crash.toString()));
            assertEquals(
                "crash",
                read(protocol.root.resolve("closed.json")).get("reason")
                    .getAsString());
        } finally {
            if (previous == null) System.clearProperty(HorizonQAProperties.LIVE_DIR_PROPERTY);
            else System.setProperty(HorizonQAProperties.LIVE_DIR_PROPERTY, previous);
        }
    }

    @Test
    public void failedSecondStartupDoesNotCloseTheActiveDirectory() throws Exception {
        LiveGate.shutdown("server-stopped", null);
        Path root = folder.newFolder("active")
            .toPath();
        Files.createFile(root.resolve("ready.json"));
        String previous = System.setProperty(HorizonQAProperties.LIVE_DIR_PROPERTY, root.toString());
        try {
            assertThrows(IllegalStateException.class, () -> LiveSession.validate(root));
            LiveGate.shutdown("startup-failed", "directory in use");
            assertFalse(Files.exists(root.resolve("closed.json")));
        } finally {
            if (previous == null) System.clearProperty(HorizonQAProperties.LIVE_DIR_PROPERTY);
            else System.setProperty(HorizonQAProperties.LIVE_DIR_PROPERTY, previous);
        }
    }

    @Test
    public void startupFailureBeforeAttachmentPublishesClosure() throws Exception {
        LiveGate.shutdown("server-stopped", null);
        Path root = folder.newFolder("startup")
            .toPath();
        String previous = System.setProperty(HorizonQAProperties.LIVE_DIR_PROPERTY, root.toString());
        try {
            LiveGate.shutdown("startup-failed", "invalid client settings");
            LiveGate.shutdown("crash", "later failure");
            JsonObject closed = read(root.resolve("closed.json"));
            assertEquals(
                "startup-failed",
                closed.get("reason")
                    .getAsString());
            assertEquals(
                "invalid client settings",
                closed.get("message")
                    .getAsString());
        } finally {
            if (previous == null) System.clearProperty(HorizonQAProperties.LIVE_DIR_PROPERTY);
            else System.setProperty(HorizonQAProperties.LIVE_DIR_PROPERTY, previous);
        }
    }

    @Test
    public void shutdownInterruptsTheRunAndReleasesTheRunner() throws Exception {
        beginRun();
        LiveGate.shutdown("stop", null);
        assertFalse(GameTestRunner.isBatchActive());
        assertEquals(
            "RUN_INTERRUPTED",
            read(protocol.replyFile(1)).get("code")
                .getAsString());
        assertEquals(
            2,
            read(
                protocol.run(1)
                    .resolve("horizonqa-result.json")).get("exitCode")
                        .getAsInt());
    }

    @Test
    public void closeIsIdempotentAndExistingReadyFileBlocksReuse() throws Exception {
        assertThrows(IllegalStateException.class, () -> LiveSession.validate(protocol.root));
        LiveGate.shutdown("stop", null);
        LiveGate.shutdown("server-stopped", null);
        assertEquals(
            "stop",
            read(protocol.root.resolve("closed.json")).get("reason")
                .getAsString());
        assertEquals(19, LiveGate.limit(19));
        assertTrue(LiveGate.beforeTick(null));
    }

    @Test
    public void preparedBatchesAreSingleUseAndRejectedStagesDiscardThePreviousPlan() throws Exception {
        String first = "{\"transaction\":\"first\"}";
        String next = "{\"transaction\":\"next\"}";
        assertEquals(
            "OK",
            dispatch(1, "prepare", first).get("code")
                .getAsString());
        assertEquals(
            "INVALID_STATE",
            dispatch(2, "apply", next).get("code")
                .getAsString());
        assertEquals(
            "OK",
            dispatch(3, "abortPrepare", first).get("code")
                .getAsString());
        assertEquals(
            "INVALID_STATE",
            dispatch(4, "apply", first).get("code")
                .getAsString());
        assertEquals(
            "OK",
            dispatch(5, "prepare", first).get("code")
                .getAsString());
        Path file = protocol.stage(6)
            .resolve("mod/mixins.changed.json");
        Files.createDirectories(file.getParent());
        Files.createFile(file);
        assertEquals(
            "STRUCTURE_CHANGE_UNSUPPORTED",
            dispatch(6, "prepare", next).get("code")
                .getAsString());
        assertEquals(
            "INVALID_STATE",
            dispatch(7, "apply", first).get("code")
                .getAsString());
        assertFalse(Files.exists(protocol.root.resolve("dynamic")));
        assertEquals(
            "OK",
            dispatch(8, "prepare", next).get("code")
                .getAsString());
        assertEquals(
            "OK",
            dispatch(9, "apply", next).get("code")
                .getAsString());
        assertEquals(
            "INVALID_STATE",
            dispatch(10, "apply", next).get("code")
                .getAsString());
        assertEquals(
            "NO_TESTS_MATCHED",
            dispatch(11, "run", next).get("code")
                .getAsString());
        assertEquals(
            "INVALID_STATE",
            dispatch(12, "run", next).get("code")
                .getAsString());
    }

    @Test
    public void newClassRequiresTheAgentButPassesPlanningWithoutEnhancedRedefinition() throws Exception {
        Path staged = protocol.stage(1)
            .resolve("test/live/StagedOnly.class");
        Files.createDirectories(staged.getParent());
        Files.write(staged, initializedClass(0, "live/StagedOnly", false));
        JsonObject reply = dispatch(1, "run", "{\"tests\":[\"live:NoSuchSuite.missing\"]}");
        assertEquals(
            "AGENT_NOT_ATTACHED",
            reply.get("code")
                .getAsString());
        assertFalse(Files.exists(protocol.run(1)));
    }

    @Test
    public void changedSyntheticInitializerRequiresRestartButOrdinaryInitializerOnlyWarns() throws Exception {
        var run = new LiveReload.Batch();
        String name = "live/Switch$1";
        byte[] before = initializedClass(Opcodes.ACC_SYNTHETIC, name, false);
        byte[] after = initializedClass(0, name, true);
        assertTrue(ClassReplay.isSynthetic(before));
        assertTrue(ClassReplay.isSynthetic(after));
        run.checkInitializer(name, before, before);
        LiveProtocol.RequestException failure = assertThrows(
            LiveProtocol.RequestException.class,
            () -> run.checkInitializer(name, before, after));
        assertEquals(LiveCode.STRUCTURE_CHANGE_UNSUPPORTED, failure.code);
        assertTrue(failure.code.restartRequired());
        byte[] ordinary = initializedClass(0, "live/Switch", true);
        assertFalse(ClassReplay.isSynthetic(ordinary));
        run.checkInitializer("live.Switch", initializedClass(0, "live/Switch", false), ordinary);
        assertEquals("STATIC_INIT_CHANGED", warningCode(run));
    }

    private static byte[] initializedClass(int access, String name, boolean edited) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, access, name, null, "java/lang/Object", null);
        if (access == 0) writer.visitInnerClass("live/Switch$1", null, null, Opcodes.ACC_SYNTHETIC);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        method.visitCode();
        if (edited) method.visitInsn(Opcodes.NOP);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    public void wrongSideClassIsSkippedAcrossRequestsEvenWhenTheLoaderLosesTheCause() throws Exception {
        ReloadState state = new ReloadState(protocol.root.resolve("baseline"));
        String name = "client.Unavailable";
        state.markUnloadable(name);
        for (int seq = 1; seq <= 2; seq++) {
            var run = new LiveReload.Batch();
            assertNull(run.load(name, state));
            assertEquals("CLASS_UNLOADABLE_ON_SIDE", warningCode(run));
        }
    }

    private static String warningCode(LiveReload.Batch run) {
        assertEquals(1, run.warnings.size());
        return run.warnings.get(0)
            .code();
    }

    @Test
    public void missingDependenciesAreNotSilentlyTreatedAsClientClasses() {
        assertTrue(
            LiveReload.Batch.wrongSide(
                new ClassNotFoundException(
                    "Example",
                    new RuntimeException("Attempted to load class Example for invalid side SERVER"))));
        assertTrue(
            LiveReload.Batch
                .wrongSide(new RuntimeException("Attempted to load class Example for invalid side CLIENT")));
        assertFalse(LiveReload.Batch.wrongSide(new NoClassDefFoundError("missing/library/Dependency")));
    }
}
