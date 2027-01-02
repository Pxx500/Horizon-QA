package com.gtnewhorizons.horizonqa.examples.tests;

import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.examples.ExamplesMod;
import com.gtnewhorizons.horizonqa.examples.live.LiveCounterItem;

@GameTestHolder(ExamplesMod.MODID)
public final class LiveExampleTests {

    private LiveExampleTests() {}

    @GameTest(template = "live_counter")
    public static void counterStackLimit(GameTestHelper helper) {
        helper.assertBlockPresent(Blocks.stone, "stone");
        helper.assertBlockPresent(Blocks.chest, "chest");
        helper.assertEquals(32, new ItemStack(LiveCounterItem.INSTANCE).getMaxStackSize(), "Live counter stack limit");
        helper.succeed();
    }

    @GameTest(template = "live_counter")
    public static void preparedCounterChest(GameTestHelper helper) {
        helper.assertBlockPresent(Blocks.stone, "stone");
        helper.assertBlockPresent(Blocks.chest, "chest");
        helper.insertItem("chest", new ItemStack(LiveCounterItem.INSTANCE, 4));
        helper.assertInventoryCount("chest", new ItemStack(LiveCounterItem.INSTANCE), 4);
        helper.succeed();
    }
}
