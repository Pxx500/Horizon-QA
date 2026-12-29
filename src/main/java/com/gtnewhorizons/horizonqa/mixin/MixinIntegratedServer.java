package com.gtnewhorizons.horizonqa.mixin;

import java.io.IOException;
import java.net.InetAddress;

import net.minecraft.client.multiplayer.ThreadLanServerPing;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.HttpUtil;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;

import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles;

/** Keeps the supervised LAN world private to the machine running the test clients. */
@Mixin(IntegratedServer.class)
public abstract class MixinIntegratedServer {

    @Redirect(
        method = "shareToLAN",
        require = 1,
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/HttpUtil;func_76181_a()I"))
    private int horizonqa$port() throws IOException {
        return MultiplayerFiles.lanHost() ? MultiplayerFiles.port() : HttpUtil.func_76181_a();
    }

    @ModifyArg(
        method = "shareToLAN",
        require = 1,
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/NetworkSystem;addLanEndpoint(Ljava/net/InetAddress;I)V"),
        index = 0)
    private InetAddress horizonqa$address(InetAddress address) throws IOException {
        return MultiplayerFiles.lanHost() ? InetAddress.getByName("127.0.0.1") : address;
    }

    @Redirect(
        method = "shareToLAN",
        require = 1,
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ThreadLanServerPing;start()V",
            remap = false))
    private void horizonqa$advertise(ThreadLanServerPing ping) {
        if (!MultiplayerFiles.lanHost()) ping.start();
    }
}
