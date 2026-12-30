package com.gtnewhorizons.horizonqa.live;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.ContainerPlayer;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.play.server.S09PacketHeldItemChange;
import net.minecraft.network.play.server.S1FPacketSetExperience;
import net.minecraft.potion.PotionEffect;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Teleporter;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldSettings.GameType;

/** One participant's launch state, independent of the current player entity and mutable item tags. */
final class PlayerSnapshot {

    private final int dimension;
    private final int experienceLevel;
    private final float experience;
    private final int experienceTotal;
    private final NBTTagCompound capabilities = new NBTTagCompound();
    private final double x;
    private final double y;
    private final double z;
    private final float yaw;
    private final float pitch;
    private final GameType gameType;
    private final float health;
    private final NBTTagCompound food = new NBTTagCompound();
    private final List<NBTTagCompound> effects = new ArrayList<>();
    private final Inventory inventory;

    private PlayerSnapshot(EntityPlayerMP player) {
        dimension = player.dimension;
        experienceLevel = player.experienceLevel;
        experience = player.experience;
        experienceTotal = player.experienceTotal;
        player.capabilities.writeCapabilitiesToNBT(capabilities);
        x = player.posX;
        y = player.posY;
        z = player.posZ;
        yaw = player.rotationYaw;
        pitch = player.rotationPitch;
        gameType = player.theItemInWorldManager.getGameType();
        health = player.getHealth();
        player.getFoodStats()
            .writeNBT(food);
        for (PotionEffect effect : player.getActivePotionEffects()) {
            effects.add(effect.writeCustomPotionEffectToNBT(new NBTTagCompound()));
        }
        inventory = new Inventory(player.inventory);
    }

    static EntityPlayerMP player(MinecraftServer server) {
        var manager = server.getConfigurationManager();
        if (manager.playerEntityList.size() == 1) return manager.playerEntityList.get(0);
        EntityPlayerMP host = manager.func_152612_a(server.getServerOwner());
        if (host == null) throw new IllegalStateException("Integrated player is offline");
        return host;
    }

    static Map<String, PlayerSnapshot> captureAll(MinecraftServer server) {
        Map<String, PlayerSnapshot> snapshots = new LinkedHashMap<>();
        for (EntityPlayerMP player : server.getConfigurationManager().playerEntityList) {
            snapshots.put(player.getCommandSenderName(), new PlayerSnapshot(player));
        }
        return snapshots;
    }

    static void restoreAll(MinecraftServer server, Map<String, PlayerSnapshot> snapshots) {
        for (EntityPlayerMP player : new ArrayList<>(server.getConfigurationManager().playerEntityList)) {
            PlayerSnapshot snapshot = snapshots.get(player.getCommandSenderName());
            if (snapshot == null)
                throw new IllegalStateException("Missing snapshot for " + player.getCommandSenderName());
            snapshot.restore(server, player);
        }
        if (server.getConfigurationManager().playerEntityList.size() != snapshots.size())
            throw new IllegalStateException("Missing live participant, expected " + snapshots.keySet());
    }

    static void closeContainers(MinecraftServer server) {
        for (EntityPlayerMP player : server.getConfigurationManager().playerEntityList) closeContainer(player);
    }

    private static void closeContainer(EntityPlayerMP player) {
        player.clearItemInUse();
        player.inventory.setItemStack(null);
        if (player.openContainer != player.inventoryContainer) player.closeScreen();
        InventoryCrafting matrix = ((ContainerPlayer) player.inventoryContainer).craftMatrix;
        for (int slot = 0; slot < matrix.getSizeInventory(); slot++) {
            if (matrix.getStackInSlot(slot) != null) matrix.setInventorySlotContents(slot, null);
        }
    }

    private void restore(MinecraftServer server, EntityPlayerMP player) {
        NetHandlerPlayServer connection = player.playerNetServerHandler;
        float currentHealth = player.getHealth();
        if (player.isDead || currentHealth <= 0 || (player.dimension == 1 && dimension != 1)) {
            EntityPlayerMP replaced = server.getConfigurationManager()
                .respawnPlayer(player, dimension, player.dimension == 1 && !player.isDead && currentHealth > 0);
            if (connection != null) connection.playerEntity = replaced;
            player = replaced;
        }
        if (player.dimension != dimension) {
            server.getConfigurationManager()
                .transferPlayerToDimension(
                    player,
                    dimension,
                    new NoPortalTeleporter(server.worldServerForDimension(dimension)));
        }
        closeContainer(player);
        player.experienceLevel = experienceLevel;
        player.experience = experience;
        player.experienceTotal = experienceTotal;
        player.playerNetServerHandler
            .sendPacket(new S1FPacketSetExperience(experience, experienceTotal, experienceLevel));
        // Changing game mode resets flight and other abilities
        if (player.theItemInWorldManager.getGameType() != gameType) player.setGameType(gameType);
        player.capabilities.readCapabilitiesFromNBT(capabilities);
        player.sendPlayerAbilities();
        player.clearActivePotions();
        for (NBTTagCompound tag : effects) {
            player.addPotionEffect(PotionEffect.readCustomPotionEffectFromNBT(tag));
        }
        inventory.restore(player.inventory);
        player.setHealth(health);
        player.getFoodStats()
            .readNBT(food);
        player.setPlayerHealthUpdated();
        player.sendContainerToPlayer(player.inventoryContainer);
        player.playerNetServerHandler.sendPacket(new S09PacketHeldItemChange(player.inventory.currentItem));
        player.motionX = player.motionY = player.motionZ = 0;
        player.fallDistance = 0;
        player.playerNetServerHandler.setPlayerLocation(x, y, z, yaw, pitch);
    }

    // Restoration sets the saved coordinates itself and must never create a portal in the destination
    static final class NoPortalTeleporter extends Teleporter {

        NoPortalTeleporter(WorldServer world) {
            super(world);
        }

        @Override
        public void placeInPortal(Entity entity, double x, double y, double z, float yaw) {}

        @Override
        public boolean placeInExistingPortal(Entity entity, double x, double y, double z, float yaw) {
            return false;
        }

        @Override
        public boolean makePortal(Entity entity) {
            return false;
        }
    }

    static final class Inventory {

        private final NBTTagList slots;
        private final ItemStack cursor;
        private final int selected;

        Inventory(InventoryPlayer inventory) {
            slots = (NBTTagList) inventory.writeToNBT(new NBTTagList())
                .copy();
            cursor = ItemStack.copyItemStack(inventory.getItemStack());
            selected = inventory.currentItem;
        }

        void restore(InventoryPlayer inventory) {
            inventory.readFromNBT((NBTTagList) slots.copy());
            inventory.setItemStack(ItemStack.copyItemStack(cursor));
            inventory.currentItem = selected;
            inventory.markDirty();
        }
    }
}
