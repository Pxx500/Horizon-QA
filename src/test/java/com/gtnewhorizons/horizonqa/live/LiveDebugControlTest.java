package com.gtnewhorizons.horizonqa.live;

import static com.gtnewhorizons.horizonqa.live.LiveMailboxTest.await;
import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.read;
import static com.gtnewhorizons.horizonqa.live.LiveProtocolTest.request;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;

import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.CommonProxy;
import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.TickProfile;
import com.gtnewhorizons.horizonqa.internal.GameTestCatalog;
import com.gtnewhorizons.horizonqa.internal.GameTestInstance;
import com.gtnewhorizons.horizonqa.internal.GameTestRegistry;
import com.gtnewhorizons.horizonqa.internal.GameTestRunner;
import com.gtnewhorizons.horizonqa.internal.HeldCells;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.profile.TickProfiler;

public class LiveDebugControlTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();
    private LiveProtocol protocol;
    private LiveSession session;
    private CommonProxy previous;
    private int sequence;

    @Before
    public void start() throws Exception {
        previous = HorizonQAMod.proxy;
        HorizonQAMod.proxy = new CommonProxy();
        protocol = new LiveProtocol(
            folder.getRoot()
                .toPath(),
            "session");
        cpw.mods.fml.common.discovery.ASMDataTable table = new cpw.mods.fml.common.discovery.ASMDataTable();
        String suite = LiveSessionTest.Suite.class.getName();
        table.addASMData(
            null,
            com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder.class.getName(),
            suite,
            suite,
            Collections.emptyMap());
        GameTestCatalog catalog = GameTestRegistry.discoverTests(table);
        session = new LiveSession(catalog, protocol);
        session.start();
    }

    @After
    public void close() {
        try {
            LiveGate.shutdown("server-stopped", null);
        } finally {
            HorizonQAMod.proxy = previous;
        }
    }

    private int submit(String command, String args) throws Exception {
        int seq = ++sequence;
        LiveProtocol.write(
            protocol.root.resolve("requests")
                .resolve(LiveProtocol.sequence(seq) + ".request.json"),
            request(seq, command, args));
        return seq;
    }

    private JsonObject dispatch(String command, String args) throws Exception {
        return dispatch(null, command, args);
    }

    private JsonObject dispatch(MinecraftServer server, String command, String args) throws Exception {
        int seq = submit(command, args);
        await(() -> {
            LiveGate.beforeTick(server);
            return Files.exists(protocol.replyFile(seq));
        });
        return read(protocol.replyFile(seq));
    }

    @Test
    public void dedicatedServerRejectsClientOperationsBeforeSelectingCellsOrStepping() throws Exception {
        dispatch("pause", "{}");
        assertCode("INVALID_REQUEST", dispatch("step", "{\"ticks\":1,\"clientDiff\":true}"));
        assertCode("INVALID_REQUEST", dispatch("inspect", "{\"gui\":true}"));
        assertCode("INVALID_REQUEST", dispatch("handoff", "{}"));
        assertCode("INVALID_REQUEST", dispatch("reclaim", "{}"));
        assertTrue(LiveGate.isPaused());
    }

    private static void assertCode(String expected, JsonObject reply) {
        assertEquals(
            reply.toString(),
            expected,
            reply.get("code")
                .getAsString());
    }

    private static LiveClient client() {
        CommonProxy proxy = mock(CommonProxy.class);
        LiveClient client = mock(LiveClient.class);
        when(proxy.isClientLiveMode()).thenReturn(true);
        when(proxy.liveClient()).thenReturn(client);
        HorizonQAMod.proxy = proxy;
        return client;
    }

    @Test
    public void handoffResumesAndReclaimWaitsForClientResetBeforeRestoringPlayer() throws Exception {
        MinecraftServer server = PlayerSnapshotTest.integratedServer();
        LiveClient client = client();
        when(client.handoff()).thenReturn(CompletableFuture.completedFuture(null));
        dispatch("pause", "{}");
        assertCode("OK", dispatch(server, "handoff", "{}"));
        assertTrue(LiveGate.beforeTick(server));
        assertEquals(
            "HANDOFF",
            dispatch("status", "{}").getAsJsonObject("data")
                .get("state")
                .getAsString());
        for (String command : new String[] { "run", "step", "pause", "release", "resume", "handoff" }) {
            assertCode("INVALID_STATE", dispatch(command, "{}"));
        }
        PlayerSnapshot.player(server).experienceLevel = 42;
        int reclaim = submit("reclaim", "{}");
        assertCode("BUSY", dispatch(server, "run", "{}"));
        assertFalse(Files.exists(protocol.replyFile(reclaim)));
        ArgumentCaptor<Runnable> reset = ArgumentCaptor.forClass(Runnable.class);
        verify(HorizonQAMod.proxy).completeLiveRun(reset.capture());
        reset.getValue()
            .run();
        assertTrue(LiveGate.beforeTick(server));
        assertCode("OK", read(protocol.replyFile(reclaim)));
        assertEquals(0, PlayerSnapshot.player(server).experienceLevel);
        assertEquals(
            "IDLE",
            dispatch("status", "{}").getAsJsonObject("data")
                .get("state")
                .getAsString());
    }

    @Test
    public void pendingGuiReadLeavesTheGateResponsiveAndRejectsOverlaps() throws Exception {
        LiveClient client = client();
        CompletableFuture<JsonObject> screen = new CompletableFuture<>();
        when(client.inspectGui()).thenReturn(screen);
        dispatch("pause", "{}");
        assertCode("INVALID_STATE", dispatch("reclaim", "{}"));
        assertCode("INVALID_REQUEST", dispatch("inspect", "{\"gui\":1}"));
        assertCode("INVALID_REQUEST", dispatch("step", "{\"ticks\":1,\"clientDiff\":\"true\"}"));
        int inspection = submit("inspect", "{\"gui\":true}");
        for (String command : new String[] { "inspect", "step", "run", "handoff", "resume" }) {
            assertCode("BUSY", dispatch(command, "{}"));
        }
        assertFalse(Files.exists(protocol.replyFile(inspection)));
        assertTrue(LiveGate.isPaused());
        JsonObject closedScreen = new JsonObject();
        closedScreen.addProperty("open", false);
        screen.complete(closedScreen);
        assertFalse(LiveGate.beforeTick(null));
        JsonObject data = read(protocol.replyFile(inspection)).getAsJsonObject("data");
        assertEquals(closedScreen, data.get("gui"));
        assertFalse(data.has("file"));
        assertCode("OK", dispatch("resume", "{}"));
    }

    @Test
    public void shutdownCancelsPendingClientReadAndPublishesInterruption() throws Exception {
        CompletableFuture<JsonObject> screen = new CompletableFuture<>();
        LiveClient client = client();
        when(client.inspectGui()).thenReturn(screen);
        int inspection = submit("inspect", "{\"gui\":true}");
        assertCode("BUSY", dispatch("pause", "{}"));
        LiveGate.shutdown("stop", null);
        assertTrue(screen.isCancelled());
        assertCode("RUN_INTERRUPTED", read(protocol.replyFile(inspection)));
    }

    @Test
    public void linkageErrorsReturnRepliesAndLeaveThePausedSessionUsable() throws Exception {
        MinecraftServer server = mock(MinecraftServer.class);
        WorldServer world = mock(WorldServer.class);
        when(server.worldServerForDimension(0)).thenReturn(world);
        when(world.blockExists(0, 0, 0)).thenThrow(new NoSuchMethodError("inspect"))
            .thenThrow(new NoSuchMethodError("before"))
            .thenReturn(false)
            .thenThrow(new NoSuchMethodError("after"));
        when(world.getChunkFromChunkCoords(anyInt(), anyInt())).thenThrow(new NoSuchFieldError("release"));
        String inspect = "{\"box\":[0,0,0,0,0,0],\"include\":[\"blocks\"]}";
        String step = "{\"ticks\":1,\"inspect\":" + inspect + "}";
        dispatch("pause", "{}");
        assertInternalError(dispatch(server, "inspect", inspect), "inspect");
        assertInternalError(dispatch(server, "step", step), "before");
        int seq = submit("step", step);
        await(() -> LiveGate.beforeTick(server));
        LiveGate.onServerTickEnd();
        assertInternalError(read(protocol.replyFile(seq)), "after");
        TestCell cell = new TestCell("failed", 0, 0, 0, 0, 0, 0, 1, 1, 1);
        session.holdFailures(new HeldCells(Collections.singletonList(cell), Collections.emptyMap()));
        try {
            assertInternalError(dispatch(server, "release", "{}"), "release");
            assertTrue(LiveGate.isPaused());
        } finally {
            session.holdFailures(null);
        }
        assertEquals(
            "OK",
            dispatch("resume", "{}").get("code")
                .getAsString());
    }

    private static void assertInternalError(JsonObject reply, String message) {
        assertEquals(
            "INTERNAL_ERROR",
            reply.get("code")
                .getAsString());
        assertTrue(
            reply.toString(),
            reply.get("message")
                .getAsString()
                .endsWith(message));
    }

    @Test
    public void breakpointOutsideLiveModeOnlyRecordsTheDiagnostic() {
        LiveGate.shutdown("stop", null);
        GameTestInstance instance = new GameTestInstance(null, 0, 0, 0);
        new GameTestHelper(instance, null, 0, 0, 0).liveBreakpoint("ready");
        assertEquals(Collections.singletonList("breakpoint=ready"), instance.getDiagnostics());
        assertTrue(LiveGate.beforeTick(null));
        assertFalse(LiveGate.isPaused());
    }

    @Test
    public void breakpointPausesAtNextBoundaryAndResumeClearsReason() throws Exception {
        TickProfile profile = TickProfiler.start(
            "test",
            0,
            2,
            () -> folder.getRoot()
                .toPath()
                .resolve("profile.json")
                .toFile());
        try {
            long start = TickProfiler.beforeServerTick();
            GameTestInstance instance = new GameTestInstance(null, 0, 0, 0);
            new GameTestHelper(instance, null, 0, 0, 0).liveBreakpoint("chest filled");
            assertFalse(LiveGate.isPaused());
            GameTestRunner.handleTickEnd();
            TickProfiler.afterServerTick(start);
            assertFalse(LiveGate.isPaused());
            assertFalse(LiveGate.beforeTick(null));
            JsonObject status = dispatch("status", "{}").getAsJsonObject("data");
            assertEquals(
                "PAUSED",
                status.get("state")
                    .getAsString());
            assertEquals(
                "chest filled",
                status.get("breakpoint")
                    .getAsString());
            assertEquals(
                1,
                status.get("tick")
                    .getAsInt());
            dispatch("resume", "{}");
            assertTrue(LiveGate.beforeTick(null));
            assertFalse(
                dispatch("status", "{}").getAsJsonObject("data")
                    .has("breakpoint"));
        } finally {
            TickProfiler.finish(profile);
        }
        assertTrue(
            profile.result()
                .interrupted());
        assertEquals(
            1,
            profile.result()
                .actualSampleTicks());
    }

    @Test
    public void breakpointEndsStepEarlyAndNextRunClearsReason() throws Exception {
        LiveGate.requestBreakpoint("first");
        assertFalse(LiveGate.beforeTick(null));
        int step = submit("step", "{\"ticks\":5}");
        await(() -> LiveGate.beforeTick(null));
        assertFalse(
            dispatch("status", "{}").getAsJsonObject("data")
                .has("breakpoint"));
        LiveGate.requestBreakpoint("second");
        GameTestRunner.handleTickEnd();
        assertFalse(LiveGate.beforeTick(null));
        assertEquals(
            1,
            read(protocol.replyFile(step)).getAsJsonObject("data")
                .get("ticksExecuted")
                .getAsInt());
        assertEquals(
            "second",
            dispatch("status", "{}").getAsJsonObject("data")
                .get("breakpoint")
                .getAsString());
        submit("run", "{\"tests\":[\"live:Suite.pending\"],\"startPaused\":true}");
        await(() -> {
            LiveGate.beforeTick(null);
            return GameTestRunner.isBatchActive();
        });
        assertFalse(
            dispatch("status", "{}").getAsJsonObject("data")
                .has("breakpoint"));
    }

    @Test
    public void sharedRunRecordsBreakpointsWithoutPausing() throws Exception {
        submit("run", "{\"tests\":[\"live:Suite.pending\"],\"ignoreBreakpoints\":true}");
        await(() -> {
            LiveGate.beforeTick(null);
            return GameTestRunner.isBatchActive();
        });
        LiveGate.requestBreakpoint("unattended");
        assertTrue(LiveGate.beforeTick(null));
        assertFalse(LiveGate.isPaused());
    }

    @Test
    public void keptFailureEndsCurrentStepAndRemainsVisibleAfterResume() throws Exception {
        dispatch("pause", "{}");
        int step = submit("step", "{\"ticks\":1000}");
        await(() -> LiveGate.beforeTick(null));
        TestCell cell = new TestCell("failed", 0, 0, 0, 0, 0, 0, 1, 1, 1);
        session.holdFailures(new HeldCells(Collections.singletonList(cell), Collections.emptyMap()));
        try {
            GameTestRunner.handleTickEnd();
            assertFalse(LiveGate.beforeTick(null));
            assertEquals(
                1,
                read(protocol.replyFile(step)).getAsJsonObject("data")
                    .get("ticksExecuted")
                    .getAsInt());
            JsonObject held = dispatch("status", "{}").getAsJsonObject("data");
            assertEquals(
                "HELD",
                held.get("state")
                    .getAsString());
            assertEquals(
                1,
                held.get("heldCellCount")
                    .getAsInt());
            dispatch("resume", "{}");
            JsonObject resumed = dispatch("status", "{}").getAsJsonObject("data");
            assertEquals(
                "IDLE",
                resumed.get("state")
                    .getAsString());
            assertEquals(
                1,
                resumed.get("heldCellCount")
                    .getAsInt());
        } finally {
            session.holdFailures(null);
        }
    }

    @Test
    public void onlyCompletedTicksCountAndPausedGateStillDrainsCommands() throws Exception {
        assertEquals(
            "INVALID_STATE",
            dispatch("step", "{\"ticks\":1}").get("code")
                .getAsString());
        assertEquals(
            0,
            dispatch("pause", "{}").getAsJsonObject("data")
                .get("tick")
                .getAsLong());
        assertTrue(LiveGate.isPaused());
        assertFalse(LiveGate.beforeTick(null));
        assertEquals(
            "PAUSED",
            dispatch("status", "{}").getAsJsonObject("data")
                .get("state")
                .getAsString());
        for (String ticks : new String[] { "0", "12001", "1.5", "\"1\"", "null" }) {
            assertEquals(
                "INVALID_REQUEST",
                dispatch("step", "{\"ticks\":" + ticks + "}").get("code")
                    .getAsString());
        }
        int seq = submit("step", "{\"ticks\":2}");
        await(() -> LiveGate.beforeTick(null));
        assertTrue(LiveGate.beforeTick(null));
        assertEquals(1, LiveGate.limit(100));
        assertEquals(
            "INVALID_STATE",
            dispatch("pause", "{}").get("code")
                .getAsString());
        GameTestRunner.handleTickEnd();
        assertFalse(Files.exists(protocol.replyFile(seq)));
        assertTrue(LiveGate.beforeTick(null));
        GameTestRunner.handleTickEnd();
        assertFalse(LiveGate.beforeTick(null));
        JsonObject data = read(protocol.replyFile(seq)).getAsJsonObject("data");
        assertEquals(
            2,
            data.get("ticksExecuted")
                .getAsInt());
        assertEquals(
            2,
            data.get("tick")
                .getAsLong());
        assertEquals(
            2,
            dispatch("resume", "{}").getAsJsonObject("data")
                .get("tick")
                .getAsLong());
        assertTrue(LiveGate.beforeTick(null));
        assertEquals(100, LiveGate.limit(100));
    }

    @Test
    public void rejectedRunPreservesHeldCellsAndPausedState() throws Exception {
        TestCell cell = new TestCell("failed", 0, 0, 0, 0, 0, 0, 1, 1, 1);
        session.holdFailures(new HeldCells(Collections.singletonList(cell), Collections.emptyMap()));
        try {
            assertEquals(
                "INVALID_REQUEST",
                dispatch("run", "{\"tests\":[\"\"]}").get("code")
                    .getAsString());
            assertEquals(
                "NO_TESTS_MATCHED",
                dispatch("run", "{\"tests\":[\"live:NoSuchSuite.missing\"]}").get("code")
                    .getAsString());
            JsonObject status = dispatch("status", "{}").getAsJsonObject("data");
            assertEquals(
                "HELD",
                status.get("state")
                    .getAsString());
            assertEquals(
                1,
                status.get("heldCellCount")
                    .getAsInt());
            assertTrue(LiveGate.isPaused());
        } finally {
            session.holdFailures(null);
        }
    }

    @Test
    public void startPausedParksBeforeFirstStartAndShutdownResolvesBothRequests() throws Exception {
        assertEquals(
            "INVALID_REQUEST",
            dispatch("run", "{\"keepOnFailure\":1}").get("code")
                .getAsString());
        int run = submit("run", "{\"tests\":[\"live:Suite.pending\"],\"startPaused\":true}");
        await(() -> !LiveGate.beforeTick(null) || Files.exists(protocol.replyFile(run)));
        assertTrue(GameTestRunner.isBatchActive());
        assertTrue(LiveGate.isPaused());
        assertEquals(
            "BUSY",
            dispatch("release", "{}").get("code")
                .getAsString());
        assertEquals(
            0,
            dispatch("status", "{}").getAsJsonObject("data")
                .get("tick")
                .getAsLong());
        int step = submit("step", "{\"ticks\":9}");
        await(() -> LiveGate.beforeTick(null));
        LiveGate.shutdown("stop", null);
        assertFalse(GameTestRunner.isBatchActive());
        for (int seq : new int[] { run, step }) {
            assertEquals(
                "RUN_INTERRUPTED",
                read(protocol.replyFile(seq)).get("code")
                    .getAsString());
        }
    }
}
