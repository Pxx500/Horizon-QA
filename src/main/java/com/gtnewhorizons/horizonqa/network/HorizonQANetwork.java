package com.gtnewhorizons.horizonqa.network;

import java.nio.ByteBuffer;

import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.client.C17PacketCustomPayload;

import com.gtnewhorizons.horizonqa.HorizonQAMod;

import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

public final class HorizonQANetwork {

    public static final SimpleNetworkWrapper CHANNEL = NetworkRegistry.INSTANCE.newSimpleChannel(HorizonQAMod.MODID);

    private HorizonQANetwork() {}

    public static final class Barrier {

        // Keep this payload outside FML's channel codec so it remains visible in the vanilla inbound queue
        private static final String BARRIER = "hqa:barrier";

        private Barrier() {}

        @SideOnly(Side.CLIENT)
        public static void mark(NetworkManager connection, long marker) {
            connection.scheduleOutboundPacket(
                new C17PacketCustomPayload(
                    BARRIER,
                    ByteBuffer.allocate(Long.BYTES)
                        .putLong(marker)
                        .array()));
        }

        public static long marker(Packet packet) {
            if (!(packet instanceof C17PacketCustomPayload payload) || !BARRIER.equals(payload.func_149559_c()))
                return 0;
            byte[] bytes = payload.func_149558_e();
            return bytes != null && bytes.length == Long.BYTES ? ByteBuffer.wrap(bytes)
                .getLong() : 0;
        }

    }

    public static void init() {
        CHANNEL.registerMessage(WandLabelMessage.Handler.class, WandLabelMessage.class, 0, Side.SERVER);
        CHANNEL.registerMessage(WandSelectionMoveMessage.Handler.class, WandSelectionMoveMessage.class, 1, Side.SERVER);
        CHANNEL.registerMessage(
            WandSelectionResizeMessage.Handler.class,
            WandSelectionResizeMessage.class,
            2,
            Side.SERVER);
        CHANNEL.registerMessage(WandLabelMoveMessage.Handler.class, WandLabelMoveMessage.class, 3, Side.SERVER);
    }
}
