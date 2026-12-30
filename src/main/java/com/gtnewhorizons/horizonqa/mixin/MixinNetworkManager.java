package com.gtnewhorizons.horizonqa.mixin;

import java.util.Queue;

import net.minecraft.network.INetHandler;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import com.gtnewhorizons.horizonqa.internal.MultiplayerRun;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

/** Stops a server-side drain at an armed marker without blocking Netty or priority packets. */
@Mixin(NetworkManager.class)
public abstract class MixinNetworkManager {

    @Shadow
    private INetHandler netHandler;

    @WrapOperation(
        method = "processReceivedPackets",
        at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z", remap = false))
    private boolean horizonqa$pauseAtBarrier(Queue<Packet> packets, Operation<Boolean> original) {
        return original.call(packets) || (netHandler instanceof NetHandlerPlayServer server
            && MultiplayerRun.pauseAtBarrier(server.netManager, packets));
    }
}
