package com.gtnewhorizons.horizonqa.examples.tests;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.MultiplayerScenario;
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
