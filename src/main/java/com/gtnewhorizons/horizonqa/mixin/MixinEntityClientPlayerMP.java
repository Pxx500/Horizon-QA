package com.gtnewhorizons.horizonqa.mixin;

import net.minecraft.client.entity.EntityClientPlayerMP;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.gtnewhorizons.horizonqa.client.ClientTestRuntime;
import com.gtnewhorizons.horizonqa.live.LiveGate;

@Mixin(EntityClientPlayerMP.class)
public abstract class MixinEntityClientPlayerMP {

    @Inject(method = "onUpdate", at = @At("HEAD"), cancellable = true)
    private void horizonqa$pauseInteractivePlayerUpdates(CallbackInfo ci) {
        if (LiveGate.isInteractivePaused() && ClientTestRuntime.automationOwnsInput()) ci.cancel();
    }
}
