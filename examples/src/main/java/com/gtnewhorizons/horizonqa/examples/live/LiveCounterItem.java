package com.gtnewhorizons.horizonqa.examples.live;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;

/** A registered singleton whose stack limit can change between live runs. */
public final class LiveCounterItem extends Item {

    public static final LiveCounterItem INSTANCE = new LiveCounterItem();

    private LiveCounterItem() {
        setUnlocalizedName("live_counter");
    }

    @Override
    public int getItemStackLimit(ItemStack stack) {
        return 32;
    }
}
