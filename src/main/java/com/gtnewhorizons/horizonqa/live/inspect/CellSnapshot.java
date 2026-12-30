package com.gtnewhorizons.horizonqa.live.inspect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.github.bsideup.jabel.Desugar;
import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.api.TestPos;

/** Immutable values only. A step may finish after the inspected run and its class loader have gone away. */
public final class CellSnapshot {

    private static final int MAX_LOG_LINES = 200;
    private static final Gson JSON = new Gson();
    private final Box box;
    private final long tick;
    private final boolean truncated;
    private final boolean logsTruncated;
    private final List<BlockState> blocks;
    private final List<TileState> tileEntities;
    private final List<EntityState> entities;
    private final List<PlayerState> players;
    private final List<String> logs;
    private final transient long logCursor;

    @Desugar
    record Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {}

    @Desugar
    record BlockState(int x, int y, int z, String block, int meta) {}

    @Desugar
    record TileState(int x, int y, int z, String type, String nbt, String error) {}

    @Desugar
    record EntityState(int id, String type, double x, double y, double z, boolean dead) {}

    @Desugar
    record PlayerState(String name, double x, double y, double z, float yaw, float pitch, float health, int food,
        String gameType, String heldItem) {}

    static final class Builder {

        final List<BlockState> blocks = new ArrayList<>();
        final List<TileState> tiles = new ArrayList<>();
        final List<EntityState> entities = new ArrayList<>();
        final List<PlayerState> players = new ArrayList<>();
        boolean truncated;

        boolean canAddBlock(int limit) {
            if (blocks.size() < limit) return true;
            truncated = true;
            return false;
        }

        void tile(int x, int y, int z, String type, String nbt, String error) {
            if (nbt != null && nbt.length() > 16384) {
                truncated = true;
                nbt = nbt.substring(0, 16384);
            }
            tiles.add(new TileState(x, y, z, type, nbt, error));
        }
    }

    CellSnapshot(Box box, long tick, Builder values, RunLogBuffer.Tail tail) {
        this.box = box;
        this.tick = tick;
        blocks = ImmutableList.copyOf(values.blocks);
        tileEntities = ImmutableList.copyOf(values.tiles);
        entities = ImmutableList.copyOf(values.entities);
        players = ImmutableList.copyOf(values.players);
        logCursor = tail.cursor();
        int end = tail.lines()
            .size();
        logs = ImmutableList.copyOf(
            tail.lines()
                .subList(Math.max(0, end - MAX_LOG_LINES), end));
        truncated = values.truncated;
        logsTruncated = end > MAX_LOG_LINES;
    }

    public boolean truncated() {
        return truncated;
    }

    public boolean logsTruncated() {
        return logsTruncated;
    }

    public JsonObject summary() {
        JsonObject counts = new JsonObject();
        counts.addProperty("blocks", blocks.size());
        counts.addProperty("tileEntities", tileEntities.size());
        counts.addProperty("entities", entities.size());
        counts.addProperty("players", players.size());
        counts.addProperty("logs", logs.size());
        counts.addProperty("logsTruncated", logsTruncated);
        return counts;
    }

    private enum DiffMode {
        MEMBERSHIP,
        VALUES,
        BOTH
    }

    /** Matches blocks and tiles by position, entities by ID and players by name. */
    public static JsonObject diff(CellSnapshot before, CellSnapshot after) {
        JsonObject result = new JsonObject();
        changes(result, "blocks", before.blocks, after.blocks, b -> TestPos.at(b.x(), b.y(), b.z()), DiffMode.BOTH);
        changes(
            result,
            "tileEntities",
            before.tileEntities,
            after.tileEntities,
            t -> TestPos.at(t.x(), t.y(), t.z()),
            DiffMode.VALUES);
        changes(result, "entities", before.entities, after.entities, EntityState::id, DiffMode.MEMBERSHIP);
        changes(result, "players", before.players, after.players, PlayerState::name, DiffMode.VALUES);
        int size = after.logs.size();
        long delta = after.logCursor - before.logCursor;
        int count = (int) Math.min(size, Math.max(0, delta));
        result.add("newLogs", JSON.toJsonTree(after.logs.subList(size - count, size)));
        result.addProperty("truncated", before.truncated || after.truncated);
        result.addProperty("logsTruncated", delta > size);
        return result;
    }

    private static <T, K> void changes(JsonObject result, String name, List<T> before, List<T> after,
        Function<T, K> key, DiffMode mode) {
        boolean separateMembership = mode != DiffMode.VALUES;
        boolean compareValues = mode != DiffMode.MEMBERSHIP;
        Map<K, T> previous = new LinkedHashMap<>();
        for (T value : before) previous.put(key.apply(value), value);
        JsonArray added = new JsonArray();
        JsonArray removed = new JsonArray();
        JsonArray changed = new JsonArray();
        for (T value : after) {
            T old = previous.remove(key.apply(value));
            if (old == null && separateMembership) added.add(JSON.toJsonTree(value));
            else if (compareValues && !value.equals(old)) changed.add(change(old, value));
        }
        for (T old : previous.values()) {
            if (separateMembership) removed.add(JSON.toJsonTree(old));
            else changed.add(change(old, null));
        }
        if (separateMembership) {
            result.add(name + "Added", added);
            result.add(name + "Removed", removed);
        }
        if (compareValues) result.add(name + "Changed", changed);
    }

    private static JsonObject change(Object before, Object after) {
        JsonObject entry = new JsonObject();
        entry.add("before", JSON.toJsonTree(before));
        entry.add("after", JSON.toJsonTree(after));
        return entry;
    }
}
