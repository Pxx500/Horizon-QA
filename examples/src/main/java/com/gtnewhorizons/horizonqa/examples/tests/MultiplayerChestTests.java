package com.gtnewhorizons.horizonqa.examples.tests;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Items;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.play.client.C0EPacketClickWindow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntityChest;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.MultiplayerScenario;
import com.gtnewhorizons.horizonqa.api.MultiplayerScenario.Action;
import com.gtnewhorizons.horizonqa.api.MultiplayerTest;
import com.gtnewhorizons.horizonqa.api.TestPos;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.examples.ExamplesMod;

/** Exercises chest synchronization between two supervised clients. */
@GameTestHolder(ExamplesMod.MODID)
public final class MultiplayerChestTests {

    static final String CHEST_IN_REACH = "horizonqaexamples:chestInReach";
    static final String OPEN_CHEST = "horizonqaexamples:openChest";
    static final String SEES_EMPTY_CHEST = "horizonqaexamples:emptyChest";
    static final String DEPOSIT_APPLE = "horizonqaexamples:depositApple";
    static final String TAKE_APPLE = "horizonqaexamples:takeApple";
    static final String CHECK_TAKE = "horizonqaexamples:checkTake";
    static final String SEES_APPLE = "horizonqaexamples:seeApple";

    // A heavily modded client may spend several seconds per frame initializing mods after joining
    private static final int ARRIVAL_TICKS = 400;

    private MultiplayerChestTests() {}

    /**
     * The reader sees an apple appear while both players have the chest open.
     *
     * @param helper provides the shared chest fixture
     */
    @GameTest(template = "multiplayer_chest", timeoutTicks = 800)
    public static void chestUpdateReachesSecondClient(GameTestHelper helper) {
        helper.assumeTrue(MultiplayerTest.isEnabled(), "Requires the multiplayer launcher");
        MultiplayerScenario scenario = MultiplayerTest.scenario(helper);
        depositApple(helper, scenario);
        scenario.succeed();
    }

    /** Both clients shift-click the last apple before either can observe the other's click. */
    @GameTest(template = "multiplayer_chest", timeoutTicks = 1200)
    public static void takeLastApple(GameTestHelper helper) {
        helper.assumeTrue(MultiplayerTest.isEnabled(), "Requires the multiplayer launcher");
        MultiplayerScenario scenario = MultiplayerTest.scenario(helper);
        EntityPlayerMP alice = scenario.client(0);
        EntityPlayerMP bob = scenario.client(1);
        TileEntityChest chest = helper.assertTileEntityPresent(TileEntityChest.class, "chest");
        TestPos pos = helper.absolute("chest");
        String argument = pos.x() + "," + pos.y() + "," + pos.z();
        chest.setInventorySlotContents(0, new ItemStack(Items.apple));
        for (EntityPlayerMP player : new EntityPlayerMP[] { alice, bob }) {
            restorePositionAfterTest(helper, player);
            NBTTagList inventory = (NBTTagList) player.inventory.writeToNBT(new NBTTagList())
                .copy();
            helper.afterTest(() -> {
                player.inventory.readFromNBT(inventory);
                player.sendContainerToPlayer(player.inventoryContainer);
            });
            player.inventory.clearInventory(null, -1);
            position(player, pos, player == alice ? 1 : -1);
            scenario.await(player, CHEST_IN_REACH, argument, ARRIVAL_TICKS)
                .act(player, OPEN_CHEST, argument)
                .await(player, SEES_APPLE);
        }
        scenario
            .sameTick(
                new Action(alice, TAKE_APPLE, "", C0EPacketClickWindow.class),
                new Action(bob, TAKE_APPLE, "", C0EPacketClickWindow.class))
            .server("exactly one player received the apple", () -> {
                int remaining = apples(chest);
                int first = apples(alice.inventory);
                int second = apples(bob.inventory);
                if (remaining != 0 || remaining + first + second != 1)
                    helper.fail("Apple counts: chest=" + remaining + ", Alice=" + first + ", Bob=" + second);
            });
        for (EntityPlayerMP player : new EntityPlayerMP[] { alice, bob }) {
            String name = player.getCommandSenderName();
            scenario.awaitAsync(
                "verify " + name + " inventory and chest",
                test -> test.action(name, CHECK_TAKE, Integer.toString(apples(player.inventory))));
        }
        scenario.succeed();
    }

    static int apples(IInventory inventory) {
        int count = 0;
        for (int slot = 0; slot < inventory.getSizeInventory(); slot++) {
            ItemStack stack = inventory.getStackInSlot(slot);
            if (stack != null && stack.getItem() == Items.apple) count += stack.stackSize;
        }
        return count;
    }

    static void depositApple(GameTestHelper helper, MultiplayerScenario scenario) {
        EntityPlayerMP writer = scenario.client(0);
        EntityPlayerMP reader = scenario.client(1);
        TestPos chest = helper.absolute("chest");
        String position = chest.x() + "," + chest.y() + "," + chest.z();
        prepareChest(helper, scenario, writer, reader, chest, position);
        depositApple(helper, scenario, writer, position).await(reader, SEES_APPLE);
    }

    /**
     * The writer changes the chest while the reader is offline. The returning client observes the change.
     *
     * @param helper provides the shared chest fixture
     */
    @GameTest(template = "multiplayer_chest", timeoutTicks = 1400)
    public static void guestRejoinsAfterHostProgress(GameTestHelper helper) {
        helper.assumeTrue(MultiplayerTest.isEnabled(), "Requires the multiplayer launcher");
        MultiplayerScenario scenario = MultiplayerTest.scenario(helper);
        EntityPlayerMP writer = scenario.client(0);
        EntityPlayerMP guest = scenario.client(1);
        TestPos chest = helper.absolute("chest");
        String position = chest.x() + "," + chest.y() + "," + chest.z();
        prepareChest(helper, scenario, writer, guest, chest, position).disconnect(guest)
            .server("confirm logout", () -> {
                if (MinecraftServer.getServer()
                    .getConfigurationManager()
                    .func_152612_a(guest.getCommandSenderName()) != null) helper.fail("Guest still connected");
            });
        depositApple(helper, scenario, writer, position).reconnect(guest)
            .server("position the returning player", () -> {
                EntityPlayerMP returned = scenario.client(1);
                if (returned == guest || !returned.getUniqueID()
                    .equals(guest.getUniqueID())) helper.fail("Expected a new player entity for the same account");
                position(returned, chest, -1);
            })
            .await(guest, CHEST_IN_REACH, position, ARRIVAL_TICKS)
            .act(guest, OPEN_CHEST, position)
            .await(guest, SEES_APPLE)
            .succeed();
    }

    private static MultiplayerScenario prepareChest(GameTestHelper helper, MultiplayerScenario scenario,
        EntityPlayerMP writer, EntityPlayerMP reader, TestPos chest, String position) {
        return scenario.server("prepare both players", () -> {
            restorePositionAfterTest(helper, writer);
            restorePositionAfterTest(helper, reader);
            position(writer, chest, 1);
            position(reader, chest, -1);
            ItemStack original = writer.inventory.getStackInSlot(0);
            helper.afterTest(() -> writer.inventory.setInventorySlotContents(0, original));
            writer.inventory.setInventorySlotContents(0, new ItemStack(Items.apple));
        })
            .await(reader, CHEST_IN_REACH, position, ARRIVAL_TICKS)
            .act(reader, OPEN_CHEST, position)
            .await(reader, SEES_EMPTY_CHEST);
    }

    private static MultiplayerScenario depositApple(GameTestHelper helper, MultiplayerScenario scenario,
        EntityPlayerMP writer, String position) {
        return scenario.await(writer, CHEST_IN_REACH, position, ARRIVAL_TICKS)
            .act(writer, OPEN_CHEST, position)
            .await(writer, SEES_EMPTY_CHEST)
            .act(writer, DEPOSIT_APPLE)
            .awaitServer(
                "server receives apple",
                () -> helper.assertInventoryContains("chest", new ItemStack(Items.apple)));
    }

    private static void restorePositionAfterTest(GameTestHelper helper, EntityPlayerMP player) {
        double x = player.posX;
        double y = player.posY;
        double z = player.posZ;
        float yaw = player.rotationYaw;
        float pitch = player.rotationPitch;
        String name = player.getCommandSenderName();
        helper.afterTest(
            () -> MinecraftServer.getServer()
                .getConfigurationManager()
                .func_152612_a(name).playerNetServerHandler.setPlayerLocation(x, y, z, yaw, pitch));
    }

    private static void position(EntityPlayerMP player, TestPos chest, int side) {
        player.playerNetServerHandler
            .setPlayerLocation(chest.x() + 0.5 + side, chest.y(), chest.z() + 0.5, side * 90.0F, 0.0F);
    }
}
