package com.gtnewhorizons.horizonqa.live.inspect;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.Slot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.chunk.EmptyChunk;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.structure.RegistryStringResolver;

/** Only state shared over the network. Neither tile NBT nor stack tags are guaranteed to reach the client. */
public final class SyncedState {

    private static final Gson JSON = new GsonBuilder().serializeNulls()
        .create();
    private final Map<TestPos, BlockValue> blocks = new LinkedHashMap<>();
    private final Map<SlotKey, StackValue> slots = new LinkedHashMap<>();
    private final boolean truncated;

    @Desugar
    record BlockValue(String block, int metadata, String tileClass) {}

    @Desugar
    record SlotKey(String inventory, int slot) {}

    @Desugar
    record StackValue(String item, int stackSize, int metadata) {}

    public SyncedState(CellInspector target, World world, EntityPlayer player) {
        // Inspection coordinates always refer to the server's Overworld
        boolean overworld = world != null && world.provider.dimensionId == 0;
        truncated = !target.scanSyncedBlocks((x, y, z) -> {
            blocks.put(TestPos.at(x, y, z), overworld ? blockAt(world, x, y, z) : null);
            return true;
        });
        if (player == null) return;
        capture("main", player.inventory.mainInventory);
        capture("armor", player.inventory.armorInventory);
        Container container = player.openContainer;
        // Window zero includes client-only views such as the creative item catalog
        if (container != null && container != player.inventoryContainer && container.windowId != 0) {
            for (Slot slot : container.inventorySlots) {
                slots.put(new SlotKey("container", slot.slotNumber), stack(slot.getStack()));
            }
        }
    }

    static BlockValue blockAt(World world, int x, int y, int z) {
        // ChunkProviderClient reports that even unloaded chunks exist
        if (!world.blockExists(x, y, z) || world.getChunkFromBlockCoords(x, z) instanceof EmptyChunk) return null;
        TileEntity tile = world.getTileEntity(x, y, z);
        return new BlockValue(
            RegistryStringResolver.getName(world.getBlock(x, y, z)),
            world.getBlockMetadata(x, y, z),
            tile == null ? null
                : tile.getClass()
                    .getName());
    }

    private void capture(String inventory, ItemStack[] stacks) {
        for (int i = 0; i < stacks.length; i++) slots.put(new SlotKey(inventory, i), stack(stacks[i]));
    }

    private static StackValue stack(ItemStack stack) {
        return stack == null ? null
            : new StackValue(
                Item.itemRegistry.getNameForObject(stack.getItem()),
                stack.stackSize,
                stack.getItemDamage());
    }

    /** Updates from the last world tick may still be queued when the server pauses. Accept either endpoint. */
    public static JsonObject diff(SyncedState before, SyncedState after, SyncedState client) {
        JsonArray mismatches = new JsonArray();
        JsonArray unobserved = new JsonArray();
        for (Map.Entry<TestPos, BlockValue> entry : client.blocks.entrySet()) {
            TestPos pos = entry.getKey();
            BlockValue first = before.blocks.get(pos);
            BlockValue last = after.blocks.get(pos);
            if (first == null || last == null || entry.getValue() == null) unobserved.add(JSON.toJsonTree(pos));
            else compare(mismatches, pos, first, last, entry.getValue());
        }
        Set<SlotKey> keys = new LinkedHashSet<>(before.slots.keySet());
        keys.addAll(after.slots.keySet());
        keys.addAll(client.slots.keySet());
        for (SlotKey key : keys) {
            compare(mismatches, key, before.slots.get(key), after.slots.get(key), client.slots.get(key));
        }
        JsonObject result = new JsonObject();
        result.add("mismatches", mismatches);
        result.addProperty("mismatchCount", mismatches.size());
        result.add("unobservedBlocks", unobserved);
        result.addProperty("unobservedCount", unobserved.size());
        result.addProperty("truncated", before.truncated || after.truncated || client.truncated);
        return result;
    }

    static void compare(JsonArray mismatches, Object key, Object before, Object after, Object client) {
        if (Objects.equals(client, before) || Objects.equals(client, after)) return;
        JsonObject mismatch = JSON.toJsonTree(key)
            .getAsJsonObject();
        mismatch.add("before", JSON.toJsonTree(before));
        mismatch.add("after", JSON.toJsonTree(after));
        mismatch.add("client", JSON.toJsonTree(client));
        mismatches.add(mismatch);
    }
}
