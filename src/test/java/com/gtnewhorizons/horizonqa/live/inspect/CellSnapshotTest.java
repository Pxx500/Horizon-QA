package com.gtnewhorizons.horizonqa.live.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.message.Message;
import org.junit.Test;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.gtnewhorizons.horizonqa.internal.HeldCells;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.BlockState;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.Box;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.Builder;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.EntityState;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.PlayerState;

public class CellSnapshotTest {

    private static final Box BOX = new Box(0, 0, 0, 4, 4, 4);

    @Test
    public void diffsUseCoordinatesAndIdentityAndKeepRepeatedNewLogLines() {
        RunLogBuffer logs = new RunLogBuffer();
        logs.add("repeat");
        Builder old = new Builder();
        old.blocks.add(new BlockState(1, 0, 0, "stone", 0));
        old.blocks.add(new BlockState(2, 0, 0, "wool", 0));
        old.tile(2, 0, 0, "tile", "{x:1}", null);
        old.entities.add(new EntityState(1, "pig", 0, 0, 0, false));
        old.players.add(new PlayerState("player", 0, 0, 0, 0, 0, 20, 20, "creative", null));
        CellSnapshot before = new CellSnapshot(BOX, 1, old, logs.tail());
        old.blocks.clear();
        Builder next = new Builder();
        next.blocks.add(new BlockState(2, 0, 0, "wool", 1));
        next.blocks.add(new BlockState(3, 0, 0, "stone", 0));
        next.tile(2, 0, 0, "tile", "{x:2}", null);
        next.entities.add(new EntityState(2, "pig", 0, 0, 0, false));
        next.players.add(new PlayerState("player", 1, 0, 0, 0, 0, 20, 20, "creative", null));
        logs.add("repeat");
        CellSnapshot after = new CellSnapshot(BOX, 2, next, logs.tail());
        JsonObject diff = CellSnapshot.diff(before, after);
        for (String section : new String[] { "blocksAdded", "blocksRemoved", "blocksChanged", "tileEntitiesChanged",
            "entitiesAdded", "entitiesRemoved", "playersChanged", "newLogs" }) {
            assertEquals(
                section,
                1,
                diff.getAsJsonArray(section)
                    .size());
            assertEquals(
                0,
                CellSnapshot.diff(after, after)
                    .getAsJsonArray(section)
                    .size());
        }
        assertEquals(
            3,
            diff.getAsJsonArray("blocksAdded")
                .get(0)
                .getAsJsonObject()
                .get("x")
                .getAsInt());
        assertFalse(
            diff.get("truncated")
                .getAsBoolean());
    }

    @Test
    public void blockLimitMarksOnlyAnOmittedBlockAndPropagatesToDiff() {
        Builder values = new Builder();
        RunLogBuffer logs = new RunLogBuffer();
        assertTrue(values.canAddBlock(1));
        values.blocks.add(new BlockState(1, 0, 0, "stone", 0));
        CellSnapshot full = new CellSnapshot(BOX, 0, values, logs.tail());
        assertFalse(full.truncated());
        assertFalse(values.canAddBlock(1));
        CellSnapshot capped = new CellSnapshot(BOX, 1, values, logs.tail());
        assertTrue(capped.truncated());
        assertTrue(
            CellSnapshot.diff(full, capped)
                .get("truncated")
                .getAsBoolean());
    }

    @Test
    public void logLimitDoesNotMarkWorldDataTruncated() {
        try (RunLogBuffer logs = new RunLogBuffer()) {
            CellSnapshot before = new CellSnapshot(BOX, 0, new Builder(), logs.tail());
            for (int i = 0; i < 200; i++) logs.add("line");
            assertFalse(new CellSnapshot(BOX, 1, new Builder(), logs.tail()).logsTruncated());
            logs.add("last");
            CellSnapshot after = new CellSnapshot(BOX, 2, new Builder(), logs.tail());
            JsonObject saved = new Gson().toJsonTree(after)
                .getAsJsonObject();
            assertTrue(
                saved.get("logsTruncated")
                    .getAsBoolean());
            assertFalse(
                saved.get("truncated")
                    .getAsBoolean());
            assertTrue(
                after.summary()
                    .get("logsTruncated")
                    .getAsBoolean());
            JsonObject diff = CellSnapshot.diff(before, after);
            assertTrue(
                diff.get("logsTruncated")
                    .getAsBoolean());
            assertFalse(
                diff.get("truncated")
                    .getAsBoolean());
            assertFalse(
                CellSnapshot.diff(after, after)
                    .get("logsTruncated")
                    .getAsBoolean());
        }
    }

    @Test
    public void nullMessagesAndNullFormattedTextAreRecorded() {
        LogEvent event = mock(LogEvent.class);
        when(event.getLoggerName()).thenReturn("test");
        try (RunLogBuffer logs = new RunLogBuffer()) {
            logs.append(event);
            when(event.getMessage()).thenReturn(mock(Message.class));
            logs.append(event);
            assertEquals(
                Collections.nCopies(2, "[null] test: null"),
                logs.tail()
                    .lines());
        }
    }

    @Test
    public void logTailIncludesAtMostTwentyLinesOfEachThrowable() {
        IllegalStateException failure = new IllegalStateException("test failure");
        StackTraceElement[] frames = new StackTraceElement[30];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = new StackTraceElement("Example", "frame" + i, "Example.java", i + 1);
        }
        failure.setStackTrace(frames);
        try (RunLogBuffer buffer = new RunLogBuffer()) {
            buffer.attach();
            LogManager.getRootLogger()
                .error("live-throwable-marker", failure);
            List<String> lines = buffer.tail()
                .lines();
            assertEquals(21, lines.size());
            assertTrue(
                lines.get(0)
                    .endsWith("live-throwable-marker"));
            assertEquals("java.lang.IllegalStateException: test failure", lines.get(1));
            assertTrue(
                lines.get(2)
                    .contains("Example.frame0("));
            assertTrue(
                lines.get(20)
                    .contains("Example.frame18("));
        }
    }

    @Test
    public void capsLogsAndTileDataAndDetachesFromRootLogger() {
        RunLogBuffer buffer = new RunLogBuffer();
        try (RunLogBuffer attached = buffer) {
            attached.attach();
            LogManager.getRootLogger()
                .error("live-buffer-marker");
            assertTrue(
                attached.tail()
                    .lines()
                    .toString()
                    .contains("live-buffer-marker"));
            attached.clear();
            for (int i = 0; i < 510; i++) attached.add("line " + i);
            assertEquals(
                500,
                attached.tail()
                    .lines()
                    .size());
            assertEquals(
                "line 10",
                attached.tail()
                    .lines()
                    .get(0));
            Builder values = new Builder();
            values.tile(0, 0, 0, "tile", new String(new char[17000]), null);
            CellSnapshot snapshot = new CellSnapshot(BOX, 0, values, attached.tail());
            assertTrue(snapshot.truncated());
            assertEquals(
                200,
                snapshot.summary()
                    .get("logs")
                    .getAsInt());
            JsonObject json = new Gson().toJsonTree(snapshot)
                .getAsJsonObject();
            assertEquals(
                16384,
                json.getAsJsonArray("tileEntities")
                    .get(0)
                    .getAsJsonObject()
                    .get("nbt")
                    .getAsString()
                    .length());
            assertFalse(json.has("logCursor"));
        }
        LogManager.getRootLogger()
            .error("after-close-marker");
        assertTrue(
            buffer.tail()
                .lines()
                .isEmpty());
    }

    @Test
    public void resolvesSingleHeldCellWithoutKeepingItsSourceListAndRejectsBadTargets() {
        List<TestCell> cells = new ArrayList<>();
        cells.add(new TestCell("held", 0, 1, 2, 0, 1, 2, 4, 5, 6));
        HeldCells held = new HeldCells(cells, Collections.emptyMap());
        cells.clear();
        JsonObject args = new JsonParser().parse("{\"include\":[\"logs\"]}")
            .getAsJsonObject();
        CellSnapshot snapshot = CellInspector.resolve(args, held)
            .capture(null, 5, new RunLogBuffer());
        assertEquals(
            6,
            new Gson().toJsonTree(snapshot)
                .getAsJsonObject()
                .getAsJsonObject("box")
                .get("maxZ")
                .getAsInt());
        for (String invalid : new String[] { "{\"box\":[1,2]}", "{\"box\":[2,0,0,1,1,1]}", "{\"testId\":\"missing\"}",
            "{\"label\":\"missing\"}", "{\"include\":[\"bad\"]}" }) {
            assertThrows(
                IllegalArgumentException.class,
                () -> CellInspector.resolve(
                    new JsonParser().parse(invalid)
                        .getAsJsonObject(),
                    held));
        }
    }
}
