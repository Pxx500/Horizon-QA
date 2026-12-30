package com.gtnewhorizons.horizonqa.live.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.Slot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.chunk.EmptyChunk;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.internal.TestCell;
import com.gtnewhorizons.horizonqa.live.inspect.SyncedState.BlockValue;

public class SyncedStateTest {

    private static World world(int dimension) throws ReflectiveOperationException {
        World world = mock(World.class);
        WorldProvider provider = mock(WorldProvider.class);
        provider.dimensionId = dimension;
        FieldUtils.writeField(World.class.getField("provider"), world, provider, true);
        return world;
    }

    @Test
    public void absentWorldAndOtherDimensionsLeaveOverworldBlocksUnobserved() throws ReflectiveOperationException {
        CellInspector target = CellInspector.forCell(new TestCell("fixture", 0, 0, 0, 0, 0, 0, 0, 0, 0));
        World nether = world(-1);
        for (World world : new World[] { nether, null }) {
            SyncedState state = new SyncedState(target, world, null);
            JsonObject diff = SyncedState.diff(state, state, state);
            assertEquals(
                1,
                diff.get("unobservedCount")
                    .getAsInt());
            assertEquals(
                0,
                diff.get("mismatchCount")
                    .getAsInt());
        }
        verify(nether, never()).blockExists(0, 0, 0);
    }

    @Test
    public void unloadedClientChunksAreNotAirAndPositionBudgetIncludesUnobservedBlocks()
        throws ReflectiveOperationException {
        World world = world(0);
        when(world.blockExists(1, 2, 3)).thenReturn(true);
        EmptyChunk chunk = mock(EmptyChunk.class);
        when(world.getChunkFromBlockCoords(1, 3)).thenReturn(chunk);
        EntityPlayer player = mock(EntityPlayer.class);
        player.inventory = new InventoryPlayer(player);
        JsonObject args = new JsonObject();
        JsonArray box = new JsonArray();
        for (int coordinate : new int[] { 1, 2, 3, 10, 2, 3 }) box.add(new JsonPrimitive(coordinate));
        args.add("box", box);
        args.addProperty("maxBlocks", 1);
        SyncedState state = new SyncedState(CellInspector.resolve(args, null), world, player);
        JsonObject diff = SyncedState.diff(state, state, state);
        assertEquals(
            1,
            diff.get("unobservedCount")
                .getAsInt());
        assertEquals(
            0,
            diff.get("mismatchCount")
                .getAsInt());
        assertTrue(
            diff.get("truncated")
                .getAsBoolean());
        verify(world, never()).getBlock(1, 2, 3);
        verify(world, never()).getTileEntity(1, 2, 3);
    }

    @Test
    public void clientCanMatchEitherEndpointButNotAnotherMetadataOrTileClass() {
        JsonArray changes = new JsonArray();
        TestPos key = TestPos.at(1, 2, 3);
        BlockValue before = new BlockValue("chest", 0, "Chest");
        BlockValue after = new BlockValue("chest", 1, "Chest");
        SyncedState.compare(changes, key, before, after, before);
        SyncedState.compare(changes, key, before, after, new BlockValue("chest", 1, "Chest"));
        assertEquals(0, changes.size());
        SyncedState.compare(changes, key, before, after, new BlockValue("chest", 3, "Chest"));
        SyncedState.compare(changes, key, before, after, new BlockValue("chest", 0, null));
        SyncedState.compare(changes, key, before, after, new BlockValue("chest", 0, "Other"));
        SyncedState.compare(changes, key, before, after, new BlockValue("stone", 0, null));
        assertEquals(4, changes.size());
    }

    @Test
    public void inventoryArmorAndOpenContainerIgnorePrivateTagsAndCompareCopiedStacks()
        throws ReflectiveOperationException {
        World world = world(0);
        EntityPlayer player = mock(EntityPlayer.class);
        player.inventory = new InventoryPlayer(player);
        Container container = new Container() {

            @Override
            public boolean canInteractWith(EntityPlayer user) {
                return true;
            }
        };
        container.windowId = 1;
        player.openContainer = container;
        Slot slot = mock(Slot.class);
        slot.slotNumber = 7;
        container.inventorySlots.add(slot);
        ItemStack stack = new ItemStack(new Item(), 1, 2);
        player.inventory.mainInventory[3] = stack;
        player.inventory.armorInventory[1] = stack;
        when(slot.getStack()).thenReturn(stack);
        CellInspector target = CellInspector.forCell(new TestCell("fixture", 0, 0, 0, 0, 0, 0, 1, 1, 1));
        SyncedState before = new SyncedState(target, world, player);
        stack.stackSize++;
        SyncedState after = new SyncedState(target, world, player);
        stack.setTagCompound(new NBTTagCompound());
        stack.getTagCompound()
            .setString("private", "ignored");
        SyncedState tagged = new SyncedState(target, world, player);
        assertEquals(
            0,
            SyncedState.diff(before, after, tagged)
                .get("mismatchCount")
                .getAsInt());
        stack.stackSize++;
        SyncedState changed = new SyncedState(target, world, player);
        JsonObject result = SyncedState.diff(before, after, changed);
        assertEquals(
            3,
            result.get("mismatchCount")
                .getAsInt());
        container.windowId = 0;
        SyncedState local = new SyncedState(target, world, player);
        player.openContainer = null;
        SyncedState closed = new SyncedState(target, world, player);
        assertEquals(
            0,
            SyncedState.diff(closed, closed, local)
                .get("mismatchCount")
                .getAsInt());
        assertEquals(
            7,
            result.getAsJsonArray("mismatches")
                .get(2)
                .getAsJsonObject()
                .get("slot")
                .getAsInt());
    }
}
