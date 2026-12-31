package com.gtnewhorizons.horizonqa.mixin;

import java.util.Queue;

import net.minecraft.network.INetHandler;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import com.gtnewhorizons.horizonqa.internal.MultiplayerRun;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;

/** Stops a server-side drain at an armed marker without blocking Netty or priority packets. */
@Mixin(NetworkManager.class)
public abstract class MixinNetworkManager {

    @Shadow
    private INetHandler netHandler;

    @Shadow
    @Final
    private Queue<Packet> receivedPacketsQueue;

    // Keep the original queue read ahead of barrier work during the handshake-to-login transition
    @ModifyExpressionValue(
        method = "processReceivedPackets",
        at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z", remap = false))
    private boolean horizonqa$pauseAtBarrier(boolean empty) {
        return empty || (netHandler instanceof NetHandlerPlayServer server
            && MultiplayerRun.pauseAtBarrier(server.netManager, receivedPacketsQueue));
    }
}
