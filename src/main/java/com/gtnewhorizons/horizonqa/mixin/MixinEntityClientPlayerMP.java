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

    // The parked server would replay every queued movement packet on resume and age the player by the whole pause
    @Inject(method = "onUpdate", at = @At("HEAD"), cancellable = true)
    private void horizonqa$holdPlayerWhilePaused(CallbackInfo ci) {
        if (LiveGate.isPaused() && ClientTestRuntime.automationOwnsInput()) ci.cancel();
    }
}
