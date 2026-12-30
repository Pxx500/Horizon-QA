package com.gtnewhorizons.horizonqa.examples.tests;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.inventory.GuiContainerCreative;

import org.lwjgl.input.Mouse;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.api.client.ClientTest;

@GameTestHolder(value = "horizonqaexamples", clientOnly = true)
public final class InventoryClientTests {

    /** Reuses the dedicated chest checks and captures the next rendered frame after they pass. */
    @GameTest(timeoutTicks = 400)
    public static void captureAfterChestInsert(GameTestHelper helper) {
        ClientTest.scenario(helper)
            .serverSteps(steps -> HelperApiTests.fillChest(helper, steps))
            .capture("after-chest-insert")
            .succeed();
    }

    @GameTest(timeoutTicks = 400)
    public static void opensAndClosesInventory(GameTestHelper helper) {
        ClientTest.scenario(helper)
            .client("open inventory", c -> {
                Minecraft mc = Minecraft.getMinecraft();
                mc.displayGuiScreen(new GuiContainerCreative(mc.thePlayer));
            })
            .awaitScreen(GuiContainerCreative.class)
            .client("inventory releases world focus", c -> {
                if (Minecraft.getMinecraft().inGameHasFocus || Mouse.isGrabbed())
                    throw new AssertionError("Inventory retained world focus or grabbed the cursor");
            })
            .capture("inventory")
            .escape()
            .awaitClient("inventory closed", c -> {
                if (c.screen() != null || !Minecraft.getMinecraft().inGameHasFocus || Mouse.isGrabbed())
                    throw new AssertionError("Expected world focus without a cursor grab");
            })
            .succeed();
    }
}
