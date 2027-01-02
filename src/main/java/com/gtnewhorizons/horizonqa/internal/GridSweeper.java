package com.gtnewhorizons.horizonqa.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.NextTickListEntry;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import com.gtnewhorizons.horizonqa.mixin.WorldServerAccessor;

import cpw.mods.fml.common.Loader;

public final class GridSweeper {

    private GridSweeper() {}

    public static void clearCells(WorldServer world, List<TestCell> cells) {
        for (TestCell cell : cells) {
            clearWithMargin(world, cell, true);
        }
    }

    static void clearWithMargin(WorldServer world, TestCell cell, boolean notifyClients) {
        int margin = GameTestGridLayout.INTER_CELL_GAP;
        clear(
            world,
            cell.minX() - margin,
            cell.minY() - margin,
            cell.minZ() - margin,
            cell.maxX() + margin,
            cell.maxY() + margin,
            cell.maxZ() + margin,
            notifyClients);
    }

    public static void clearEntities(WorldServer world, TestCell cell) {
        clearEntities(world, cell.minX(), cell.minY(), cell.minZ(), cell.maxX(), cell.maxY(), cell.maxZ());
    }

    public static boolean isCellEmpty(WorldServer world, TestCell cell) {
        for (int x = cell.minX(); x <= cell.maxX(); x++) {
            for (int z = cell.minZ(); z <= cell.maxZ(); z++) {
                for (int y = Math.max(0, cell.minY()); y <= Math.min(255, cell.maxY()); y++) {
                    if (world.getBlock(x, y, z) != Blocks.air || world.getTileEntity(x, y, z) != null) return false;
                }
            }
        }
        return entitiesInRegion(world, cell.minX(), cell.minY(), cell.minZ(), cell.maxX(), cell.maxY(), cell.maxZ())
            .isEmpty();
    }

    static void clear(WorldServer world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        clear(world, minX, minY, minZ, maxX, maxY, maxZ, false);
    }

    static void clearAndNotify(WorldServer world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        clear(world, minX, minY, minZ, maxX, maxY, maxZ, true);
    }

    private static void clear(WorldServer world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
        boolean notifyClients) {
        if (minY < 0) minY = 0;
        if (maxY > 255) maxY = 255;
        if (minX > maxX || minY > maxY || minZ > maxZ) return;

        int chunkMinX = minX >> 4;
        int chunkMaxX = maxX >> 4;
        int chunkMinZ = minZ >> 4;
        int chunkMaxZ = maxZ >> 4;

        for (int cx = chunkMinX; cx <= chunkMaxX; cx++) {
            for (int cz = chunkMinZ; cz <= chunkMaxZ; cz++) {
                Chunk chunk = world.getChunkFromChunkCoords(cx, cz);
                clearChunkRegion(chunk, world, cx, cz, minX, minY, minZ, maxX, maxY, maxZ, notifyClients);
            }
        }
        clearEntities(world, minX, minY, minZ, maxX, maxY, maxZ);
        clearPendingTicks((WorldServerAccessor) world, minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static void clearEntities(WorldServer world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        for (Entity entity : entitiesInRegion(world, minX, minY, minZ, maxX, maxY, maxZ)) {
            world.removeEntity(entity);
        }
    }

    static void clearPendingTicks(WorldServerAccessor world, int minX, int minY, int minZ, int maxX, int maxY,
        int maxZ) {
        // getPendingBlockUpdates(chunk, true) also drains ticks outside the cell, including other heights
        Predicate<NextTickListEntry> inside = tick -> tick.xCoord >= minX && tick.xCoord <= maxX
            && tick.yCoord >= minY
            && tick.yCoord <= maxY
            && tick.zCoord >= minZ
            && tick.zCoord <= maxZ;
        world.horizonqa$pendingTicks()
            .removeIf(inside);
        world.horizonqa$pendingTickIndex()
            .removeIf(inside);
        world.horizonqa$currentTicks()
            .removeIf(inside);
    }

    private static List<Entity> entitiesInRegion(WorldServer world, int minX, int minY, int minZ, int maxX, int maxY,
        int maxZ) {
        AxisAlignedBB selection = AxisAlignedBB
            .getBoundingBox(minX, minY, minZ, (double) maxX + 1.0D, (double) maxY + 1.0D, (double) maxZ + 1.0D);
        List<Entity> toRemove = new ArrayList<>();

        for (Object object : world.loadedEntityList) {
            if (!(object instanceof Entity entity) || entity instanceof EntityPlayer || entity.isDead) {
                continue;
            }
            if (isEntityInSelection(entity, selection)) {
                toRemove.add(entity);
            }
        }

        return toRemove;
    }

    private static boolean isEntityInSelection(Entity entity, AxisAlignedBB selection) {
        if (entity.boundingBox != null && entity.boundingBox.intersectsWith(selection)) {
            return true;
        }
        return entity.posX >= selection.minX && entity.posX < selection.maxX
            && entity.posY >= selection.minY
            && entity.posY < selection.maxY
            && entity.posZ >= selection.minZ
            && entity.posZ < selection.maxZ;
    }

    private static void clearChunkRegion(Chunk chunk, WorldServer world, int cx, int cz, int minX, int minY, int minZ,
        int maxX, int maxY, int maxZ, boolean notifyClients) {

        int chunkBaseX = cx << 4;
        int chunkBaseZ = cz << 4;

        int localMinX = Math.max(0, minX - chunkBaseX);
        int localMaxX = Math.min(15, maxX - chunkBaseX);
        int localMinZ = Math.max(0, minZ - chunkBaseZ);
        int localMaxZ = Math.min(15, maxZ - chunkBaseZ);

        ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        int sectionMin = minY >> 4;
        int sectionMax = maxY >> 4;

        boolean modified = false;
        for (int sy = sectionMin; sy <= sectionMax; sy++) {
            ExtendedBlockStorage section = sections[sy];
            if (section == null) continue;

            int sectionBaseY = sy << 4;
            int localMinY = Math.max(0, minY - sectionBaseY);
            int localMaxY = Math.min(15, maxY - sectionBaseY);

            NibbleArray blockLight = section.getBlocklightArray();
            NibbleArray skyLight = section.getSkylightArray();

            for (int lx = localMinX; lx <= localMaxX; lx++) {
                for (int lz = localMinZ; lz <= localMaxZ; lz++) {
                    for (int ly = localMinY; ly <= localMaxY; ly++) {
                        boolean wasNotAir = section.getBlockByExtId(lx, ly, lz) != Blocks.air;
                        section.func_150818_a(lx, ly, lz, Blocks.air);
                        section.setExtBlockMetadata(lx, ly, lz, 0);
                        if (blockLight != null) blockLight.set(lx, ly, lz, 0);
                        if (skyLight != null) skyLight.set(lx, ly, lz, 15);
                        if (notifyClients && wasNotAir) {
                            world.markBlockForUpdate(chunkBaseX + lx, sectionBaseY + ly, chunkBaseZ + lz);
                        }
                    }
                }
            }
            modified = true;
        }

        Map<ChunkPosition, TileEntity> teMap = chunk.chunkTileEntityMap;
        if (!teMap.isEmpty()) {
            List<ChunkPosition> toRemove = new ArrayList<>();
            for (Map.Entry<ChunkPosition, TileEntity> entry : teMap.entrySet()) {
                TileEntity te = entry.getValue();
                if (te == null) continue;
                if (te.xCoord >= minX && te.xCoord <= maxX
                    && te.yCoord >= minY
                    && te.yCoord <= maxY
                    && te.zCoord >= minZ
                    && te.zCoord <= maxZ) {
                    toRemove.add(entry.getKey());
                }
            }
            for (ChunkPosition pos : toRemove) {
                TileEntity te = teMap.remove(pos);
                if (te != null) {
                    if (Loader.isModLoaded("gregtech_nh")) GTFixtureOwner.prepareForRemoval(te);
                    te.invalidate();
                }
                if (notifyClients) {
                    world.markBlockForUpdate(chunkBaseX + pos.chunkPosX, pos.chunkPosY, chunkBaseZ + pos.chunkPosZ);
                }
            }
            if (!toRemove.isEmpty()) modified = true;
        }

        if (modified) chunk.setChunkModified();
    }
}
