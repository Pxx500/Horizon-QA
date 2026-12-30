package com.gtnewhorizons.horizonqa.live.inspect;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;

import com.google.common.collect.ImmutableSet;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.api.LabelResolutionException;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.internal.FatalErrors;
import com.gtnewhorizons.horizonqa.internal.GameTestInstance;
import com.gtnewhorizons.horizonqa.internal.HeldCells;
import com.gtnewhorizons.horizonqa.internal.ReportedRun;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.BlockState;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.Box;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.EntityState;
import com.gtnewhorizons.horizonqa.live.inspect.CellSnapshot.PlayerState;
import com.gtnewhorizons.horizonqa.structure.RegistryStringResolver;

/** Resolves the inspection once so both ends of a step read the same world coordinates. */
public final class CellInspector {

    private static final Set<String> SECTIONS = ImmutableSet
        .of("blocks", "tileEntities", "entities", "players", "logs");
    private final Box box;
    private final Set<String> include;
    private final int maxBlocks;
    private final boolean blocks;
    private final boolean tiles;

    private CellInspector(Box box, Set<String> include, int maxBlocks) {
        this.box = box;
        this.include = include;
        blocks = include.contains("blocks");
        tiles = include.contains("tileEntities");
        this.maxBlocks = Math.max(1, Math.min(16384, maxBlocks));
    }

    public static CellInspector forCell(TestCell cell) {
        return new CellInspector(bounds(cell), SECTIONS, 2048);
    }

    public static CellInspector resolve(JsonObject args, HeldCells held) {
        Set<String> include = SECTIONS;
        if (args.has("include")) {
            include = new HashSet<>();
            for (JsonElement element : array(args, "include")) {
                String section = string(element);
                if (!SECTIONS.contains(section)) throw new IllegalArgumentException("Unknown section: " + section);
                include.add(section);
            }
        }
        int limit = args.has("maxBlocks") ? integer(args.get("maxBlocks")) : 2048;
        return new CellInspector(target(args, held), include, limit);
    }

    private static Box target(JsonObject args, HeldCells held) {
        if (args.has("box")) {
            if (args.has("label") || args.has("testId")) throw new IllegalArgumentException("Choose a box or a test");
            JsonArray box = array(args, "box");
            if (box.size() != 6) throw new IllegalArgumentException("Expected six box coordinates");
            Box bounds = new Box(
                integer(box.get(0)),
                integer(box.get(1)),
                integer(box.get(2)),
                integer(box.get(3)),
                integer(box.get(4)),
                integer(box.get(5)));
            if (bounds.minX() > bounds.maxX() || bounds.minY() > bounds.maxY() || bounds.minZ() > bounds.maxZ()) {
                throw new IllegalArgumentException("Box minimum exceeds maximum");
            }
            return bounds;
        }
        List<TestCell> cells = held == null ? ReportedRun.activeCells() : held.cells();
        String id = args.has("testId") ? string(args.get("testId")) : null;
        if (id == null && cells.size() != 1) throw new IllegalArgumentException("Specify a testId or box");
        for (TestCell cell : cells) {
            if (id != null && !cell.testId()
                .equals(id)) continue;
            if (!args.has("label")) return bounds(cell);
            GameTestInstance instance = ReportedRun.activeInstance(cell.testId());
            if (instance == null) throw new IllegalArgumentException("Labels require an active test instance");
            try {
                TestPos local = instance.resolveLabel(string(args.get("label")));
                int x = cell.originX() + local.x();
                int y = cell.originY() + local.y();
                int z = cell.originZ() + local.z();
                return new Box(x, y, z, x, y, z);
            } catch (LabelResolutionException unknown) {
                throw new IllegalArgumentException(unknown.getMessage(), unknown);
            }
        }
        throw new IllegalArgumentException("No reserved cell for " + id);
    }

    private static Box bounds(TestCell cell) {
        return new Box(cell.minX(), cell.minY(), cell.minZ(), cell.maxX(), cell.maxY(), cell.maxZ());
    }

    private static JsonArray array(JsonObject args, String key) {
        if (!args.get(key)
            .isJsonArray()) throw new IllegalArgumentException("Expected array for " + key);
        return args.getAsJsonArray(key);
    }

    public static String string(JsonElement value) {
        if (value == null || !value.isJsonPrimitive()
            || !value.getAsJsonPrimitive()
                .isString())
            throw new IllegalArgumentException("Expected a JSON string");
        return value.getAsString();
    }

    public static int integer(JsonElement value) {
        if (value == null || !value.isJsonPrimitive()
            || !value.getAsJsonPrimitive()
                .isNumber())
            throw new IllegalArgumentException("Expected an integer");
        return Integer.parseInt(value.getAsString());
    }

    public CellSnapshot capture(WorldServer world, long tick, RunLogBuffer logs) {
        CellSnapshot.Builder values = new CellSnapshot.Builder();
        if (blocks || tiles) scan(world, values);
        if (include.contains("entities")) {
            for (Object object : world.loadedEntityList) {
                if (object instanceof Entity entity && !(entity instanceof EntityPlayer) && contains(entity)) {
                    values.entities.add(
                        new EntityState(
                            entity.getEntityId(),
                            entity.getClass()
                                .getName(),
                            entity.posX,
                            entity.posY,
                            entity.posZ,
                            entity.isDead));
                }
            }
        }
        if (include.contains("players")) {
            for (Object object : world.playerEntities) {
                if (!(object instanceof EntityPlayer player)) continue;
                ItemStack item = player.getHeldItem();
                String mode = player instanceof EntityPlayerMP mp ? mp.theItemInWorldManager.getGameType()
                    .name() : null;
                values.players.add(
                    new PlayerState(
                        player.getCommandSenderName(),
                        player.posX,
                        player.posY,
                        player.posZ,
                        player.rotationYaw,
                        player.rotationPitch,
                        player.getHealth(),
                        player.getFoodStats()
                            .getFoodLevel(),
                        mode,
                        item == null ? null : item.toString()));
            }
        }
        return new CellSnapshot(
            box,
            tick,
            values,
            include.contains("logs") ? logs.tail() : new RunLogBuffer.Tail(0, Collections.emptyList()));
    }

    private boolean contains(Entity entity) {
        return entity.posX >= box.minX() && entity.posX < box.maxX() + 1D
            && entity.posY >= box.minY()
            && entity.posY < box.maxY() + 1D
            && entity.posZ >= box.minZ()
            && entity.posZ < box.maxZ() + 1D;
    }

    private void scan(WorldServer world, CellSnapshot.Builder values) {
        // Bound sparse and unloaded selections too. Inspection must never generate terrain or stall the command pump.
        if (!scan(1_048_576, (x, y, z) -> {
            captureAt(world, values, x, y, z);
            return !values.truncated || values.blocks.size() < maxBlocks || tiles;
        })) values.truncated = true;
    }

    interface Visitor {

        boolean visit(int x, int y, int z);
    }

    boolean scanSyncedBlocks(Visitor visitor) {
        // Include air so that blocks present only on the client can also be detected
        return scan(maxBlocks, visitor);
    }

    private boolean scan(int budget, Visitor visitor) {
        for (long x = box.minX(); x <= box.maxX(); x++) {
            for (long z = box.minZ(); z <= box.maxZ(); z++) {
                for (long y = box.minY(); y <= box.maxY(); y++) {
                    if (budget-- == 0 || !visitor.visit((int) x, (int) y, (int) z)) return false;
                }
            }
        }
        return true;
    }

    private void captureAt(WorldServer world, CellSnapshot.Builder values, int x, int y, int z) {
        if (!world.blockExists(x, y, z)) {
            values.truncated = true;
            return;
        }
        if (blocks && !world.isAirBlock(x, y, z) && values.canAddBlock(maxBlocks)) {
            Block block = world.getBlock(x, y, z);
            values.blocks
                .add(new BlockState(x, y, z, RegistryStringResolver.getName(block), world.getBlockMetadata(x, y, z)));
        }
        if (tiles) captureTile(world, values, x, y, z);
    }

    private static void captureTile(WorldServer world, CellSnapshot.Builder values, int x, int y, int z) {
        String type = null;
        try {
            TileEntity tile = world.getTileEntity(x, y, z);
            if (tile == null) return;
            type = tile.getClass()
                .getName();
            NBTTagCompound tag = new NBTTagCompound();
            tile.writeToNBT(tag);
            values.tile(x, y, z, type, tag.toString(), null);
        } catch (Throwable failure) {
            FatalErrors.rethrow(failure);
            values.tile(x, y, z, type, null, failure.toString());
        }
    }
}
