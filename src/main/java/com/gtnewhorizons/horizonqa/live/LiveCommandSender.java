package com.gtnewhorizons.horizonqa.live;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.command.ICommandSender;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;

import com.google.gson.JsonObject;

/** Captures the messages sent to one privileged, non-player command sender before the command returns. */
final class LiveCommandSender implements ICommandSender {

    private static final int MAX_LINES = 500;
    private final World world;
    private final List<String> lines = new ArrayList<>();
    private boolean truncated;

    LiveCommandSender(World world) {
        this.world = world;
    }

    @Override
    public String getCommandSenderName() {
        return "horizonqa-live";
    }

    @Override
    public IChatComponent func_145748_c_() {
        return new ChatComponentText(getCommandSenderName());
    }

    @Override
    public synchronized void addChatMessage(IChatComponent message) {
        if (message == null) return;
        String text = message.getUnformattedText();
        if (lines.size() < MAX_LINES) lines.add(text == null ? "" : text);
        else truncated = true;
    }

    synchronized JsonObject reply(String command, int result) {
        JsonObject data = new JsonObject();
        data.addProperty("command", command);
        data.addProperty("result", result);
        data.add("lines", LiveProtocol.JSON.toJsonTree(lines));
        data.addProperty("truncated", truncated);
        return data;
    }

    @Override
    public boolean canCommandSenderUseCommand(int permissionLevel, String commandName) {
        return true;
    }

    @Override
    public ChunkCoordinates getPlayerCoordinates() {
        return new ChunkCoordinates(0, 0, 0);
    }

    @Override
    public World getEntityWorld() {
        return world;
    }
}
