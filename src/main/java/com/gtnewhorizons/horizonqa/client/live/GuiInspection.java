package com.gtnewhorizons.horizonqa.client.live;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.inventory.Slot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.mixin.GuiScreenAccessor;

final class GuiInspection {

    private GuiInspection() {}

    static JsonObject capture() {
        GuiScreen screen = Minecraft.getMinecraft().currentScreen;
        JsonObject gui = new JsonObject();
        gui.addProperty("open", screen != null);
        gui.addProperty(
            "screenClass",
            screen == null ? null
                : screen.getClass()
                    .getName());
        JsonArray buttons = new JsonArray();
        JsonArray slots = new JsonArray();
        gui.add("buttons", buttons);
        gui.add("slots", slots);
        if (screen == null) return gui;
        gui.addProperty("width", screen.width);
        gui.addProperty("height", screen.height);
        for (GuiButton button : ((GuiScreenAccessor) screen).horizonqa$getButtons()) {
            if (button.visible) buttons.add(buttonData(button));
        }
        if (screen instanceof GuiContainer container) {
            for (Slot slot : container.inventorySlots.inventorySlots) slots.add(slotData(slot));
        }
        return gui;
    }

    private static JsonObject buttonData(GuiButton button) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", button.id);
        entry.addProperty("displayString", button.displayString);
        entry.addProperty("enabled", button.enabled);
        entry.addProperty("visible", button.visible);
        entry.addProperty("xPosition", button.xPosition);
        entry.addProperty("yPosition", button.yPosition);
        entry.addProperty("width", button.width);
        entry.addProperty("height", button.height);
        return entry;
    }

    private static JsonObject slotData(Slot slot) {
        JsonObject data = new JsonObject();
        data.addProperty("slotNumber", slot.slotNumber);
        data.addProperty("xDisplayPosition", slot.xDisplayPosition);
        data.addProperty("yDisplayPosition", slot.yDisplayPosition);
        ItemStack stack = slot.getStack();
        if (stack != null) {
            data.addProperty("item", Item.itemRegistry.getNameForObject(stack.getItem()));
            data.addProperty("stackSize", stack.stackSize);
            data.addProperty("metadata", stack.getItemDamage());
            data.addProperty("displayName", stack.getDisplayName());
        }
        return data;
    }
}
