package com.gtnewhorizons.horizonqa.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;

import net.minecraft.entity.DataWatcher;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.entity.player.PlayerCapabilities;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.ContainerPlayer;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.play.server.S1FPacketSetExperience;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.ItemInWorldManager;
import net.minecraft.server.management.ServerConfigurationManager;
import net.minecraft.util.FoodStats;
import net.minecraft.world.Teleporter;
import net.minecraft.world.WorldServer;

import org.junit.Test;
import org.mockito.ArgumentCaptor;

public class PlayerSnapshotTest {

    private static void supplyField(Object target, Class<?> owner, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static EntityPlayerMP player(NetHandlerPlayServer connection) throws Exception {
        EntityPlayerMP player = mock(EntityPlayerMP.class);
        DataWatcher health = mock(DataWatcher.class);
        when(health.getWatchableObjectFloat(anyInt())).thenReturn(20F);
        supplyField(player, Entity.class, "dataWatcher", health);
        supplyField(player, EntityPlayerMP.class, "theItemInWorldManager", mock(ItemInWorldManager.class));
        player.playerNetServerHandler = connection;
        player.inventory = new InventoryPlayer(player);
        player.capabilities = new PlayerCapabilities();
        when(player.getFoodStats()).thenReturn(new FoodStats());
        ContainerPlayer container = mock(ContainerPlayer.class);
        container.craftMatrix = new InventoryCrafting(container, 2, 2);
        player.inventoryContainer = player.openContainer = container;
        return player;
    }

    static MinecraftServer integratedServer() throws Exception {
        MinecraftServer server = mock(MinecraftServer.class);
        ServerConfigurationManager manager = mock(ServerConfigurationManager.class);
        when(server.getConfigurationManager()).thenReturn(manager);
        supplyField(manager, ServerConfigurationManager.class, "playerEntityList", new ArrayList<EntityPlayerMP>());
        NetHandlerPlayServer connection = mock(NetHandlerPlayServer.class);
        EntityPlayerMP original = player(connection);
        connection.playerEntity = original;
        manager.playerEntityList.add(original);
        when(server.worldServerForDimension(0)).thenReturn(mock(WorldServer.class));
        return server;
    }

    @Test
    public void restoresLaunchStateAcrossTravelAndRespawnAndClearsCraftingSlots() throws Exception {
        MinecraftServer server = integratedServer();
        ServerConfigurationManager manager = server.getConfigurationManager();
        EntityPlayerMP original = PlayerSnapshot.player(server);
        NetHandlerPlayServer connection = original.playerNetServerHandler;
        original.experienceLevel = 7;
        original.experience = 0.25F;
        original.experienceTotal = 123;
        original.capabilities.allowFlying = original.capabilities.isFlying = true;
        var snapshots = PlayerSnapshot.captureAll(server);

        original.dimension = -1;
        original.experienceLevel = original.experienceTotal = 0;
        original.experience = 0;
        original.capabilities.allowFlying = original.capabilities.isFlying = false;
        original.openContainer = mock(Container.class);
        InventoryCrafting grid = ((ContainerPlayer) original.inventoryContainer).craftMatrix;
        for (int i = 0; i < 4; i++) grid.setInventorySlotContents(i, new ItemStack(new Item()));
        PlayerSnapshot.closeContainers(server);
        verify(original).closeScreen();
        for (int i = 0; i < 4; i++) assertNull(grid.getStackInSlot(i));
        original.openContainer = original.inventoryContainer;
        PlayerSnapshot.restoreAll(server, snapshots);
        ArgumentCaptor<Teleporter> transfer = ArgumentCaptor.forClass(Teleporter.class);
        verify(manager).transferPlayerToDimension(eq(original), eq(0), transfer.capture());
        Teleporter teleporter = transfer.getValue();
        assertTrue(teleporter instanceof PlayerSnapshot.NoPortalTeleporter);
        teleporter.placeInPortal(original, 0, 0, 0, 0);
        assertFalse(teleporter.placeInExistingPortal(original, 0, 0, 0, 0));
        assertFalse(teleporter.makePortal(original));
        assertLaunchState(original);

        original.dimension = 1;
        EntityPlayerMP returned = player(connection);
        when(manager.respawnPlayer(original, 0, true)).thenAnswer(call -> {
            manager.playerEntityList.set(0, returned);
            return returned;
        });
        PlayerSnapshot.restoreAll(server, snapshots);
        verify(manager).respawnPlayer(original, 0, true);
        assertSame(returned, connection.playerEntity);
        assertLaunchState(returned);

        returned.isDead = true;
        EntityPlayerMP replacement = player(connection);
        when(manager.respawnPlayer(returned, 0, false)).thenAnswer(call -> {
            manager.playerEntityList.set(0, replacement);
            return replacement;
        });
        PlayerSnapshot.restoreAll(server, snapshots);
        verify(manager).respawnPlayer(returned, 0, false);
        assertSame(replacement, connection.playerEntity);
        assertLaunchState(replacement);
        verify(connection, times(3)).sendPacket(any(S1FPacketSetExperience.class));
    }

    @Test
    public void restoresAllPlayersByNameAfterReordering() throws Exception {
        MinecraftServer server = integratedServer();
        EntityPlayerMP alice = PlayerSnapshot.player(server);
        EntityPlayerMP bob = player(mock(NetHandlerPlayServer.class));
        when(alice.getCommandSenderName()).thenReturn("Alice");
        when(bob.getCommandSenderName()).thenReturn("Bob");
        var players = server.getConfigurationManager().playerEntityList;
        players.add(bob);
        alice.experienceLevel = 3;
        bob.experienceLevel = 9;
        bob.capabilities.allowFlying = true;
        var snapshots = PlayerSnapshot.captureAll(server);
        java.util.Collections.reverse(players);
        alice.experienceLevel = bob.experienceLevel = 0;
        bob.capabilities.allowFlying = false;
        PlayerSnapshot.restoreAll(server, snapshots);
        assertEquals(3, alice.experienceLevel);
        assertEquals(9, bob.experienceLevel);
        assertFalse(alice.capabilities.allowFlying);
        assertTrue(bob.capabilities.allowFlying);
    }

    private static void assertLaunchState(EntityPlayerMP player) {
        assertEquals(7, player.experienceLevel);
        assertEquals(0.25F, player.experience, 0F);
        assertEquals(123, player.experienceTotal);
        assertTrue(player.capabilities.allowFlying);
        assertTrue(player.capabilities.isFlying);
        verify(player).sendPlayerAbilities();
    }

    @Test
    public void restoresEmptySlotsSelectionAndIndependentCursorOnEveryRun() {
        InventoryPlayer inventory = new InventoryPlayer(null);
        inventory.currentItem = 4;
        ItemStack cursor = new ItemStack(new Item(), 3);
        cursor.setTagCompound(new NBTTagCompound());
        cursor.getTagCompound()
            .setString("label", "original");
        inventory.setItemStack(cursor);
        PlayerSnapshot.Inventory snapshot = new PlayerSnapshot.Inventory(inventory);
        for (int run = 0; run < 2; run++) {
            inventory.currentItem = 1;
            inventory.mainInventory[1] = new ItemStack(new Item());
            inventory.armorInventory[0] = new ItemStack(new Item());
            inventory.getItemStack()
                .getTagCompound()
                .setString("label", "changed");
            inventory.setItemStack(null);
            snapshot.restore(inventory);
            assertEquals(4, inventory.currentItem);
            assertNull(inventory.mainInventory[1]);
            assertNull(inventory.armorInventory[0]);
            assertEquals(
                "original",
                inventory.getItemStack()
                    .getTagCompound()
                    .getString("label"));
        }
    }
}
