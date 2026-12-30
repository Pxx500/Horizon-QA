package com.gtnewhorizons.horizonqa;

import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.common.MinecraftForge;

import com.gtnewhorizons.horizonqa.client.ClientSession;
import com.gtnewhorizons.horizonqa.client.ClientTestRuntime;
import com.gtnewhorizons.horizonqa.client.LwjglInput;
import com.gtnewhorizons.horizonqa.client.MultiplayerClientRuntime;
import com.gtnewhorizons.horizonqa.internal.InteractiveTestSession;
import com.gtnewhorizons.horizonqa.internal.MultiplayerFiles;
import com.gtnewhorizons.horizonqa.live.LiveClient;
import com.gtnewhorizons.horizonqa.visual.GameTestOverlayRenderer;
import com.gtnewhorizons.horizonqa.visual.SelectionOutlineClientRenderer;
import com.gtnewhorizons.horizonqa.visual.VisualManager;
import com.gtnewhorizons.horizonqa.visual.WandHudOverlay;
import com.gtnewhorizons.horizonqa.visual.WandLabelInput;
import com.gtnewhorizons.horizonqa.visual.WandLabelRenderer;
import com.gtnewhorizons.horizonqa.visual.editor.WandFreecamController;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

public class ClientProxy extends CommonProxy {

    private com.gtnewhorizons.horizonqa.client.ClientTestRuntime clientTests;

    @Override
    public void init(FMLInitializationEvent event) {
        super.init(event);
        if (MultiplayerFiles.client() && !MultiplayerFiles.lanHost()) {
            FMLCommonHandler.instance()
                .bus()
                .register(new MultiplayerClientRuntime());
        } else if (HorizonQAProperties.clientTestsEnabled()) {
            clientTests = new com.gtnewhorizons.horizonqa.client.ClientTestRuntime(() -> startTests(null), preview);
            FMLCommonHandler.instance()
                .bus()
                .register(clientTests);
        }
        if (HorizonQAProperties.clientAutomationEnabled()) MinecraftForge.EVENT_BUS.register(this);
        if (!HorizonQAProperties.interactiveFeaturesEnabled()) return;
        WandLabelInput.registerKeyBinding();
        WandFreecamController.registerKeyBinding();
        FMLCommonHandler.instance()
            .bus()
            .register(new WandLabelInput());
        FMLCommonHandler.instance()
            .bus()
            .register(WandFreecamController.INSTANCE);
        MinecraftForge.EVENT_BUS.register(WandFreecamController.INSTANCE);
        MinecraftForge.EVENT_BUS.register(new SelectionOutlineClientRenderer());
        MinecraftForge.EVENT_BUS.register(new GameTestOverlayRenderer());
        MinecraftForge.EVENT_BUS.register(new WandHudOverlay());
        MinecraftForge.EVENT_BUS.register(new WandLabelRenderer());
        InteractiveTestSession.onClearAllCallback = VisualManager::clearAll;
    }

    /** Angelica polls native input again while rendering the world, which would drop held test input. */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void beforeScreenDraw(GuiScreenEvent.DrawScreenEvent.Pre event) {
        if (ClientTestRuntime.automationOwnsInput()) LwjglInput.applyPointer();
    }

    @SubscribeEvent
    public void screenDrawFinished(GuiScreenEvent.DrawScreenEvent.Post event) {
        ClientSession.screenDrawFinished(event.gui);
    }

    @Override
    public boolean isClientLiveMode() {
        return clientTests != null && HorizonQAProperties.isLiveMode();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public LiveClient liveClient() {
        return clientTests.liveLifecycle();
    }

    @Override
    public void completeLiveRun(Runnable onIdle) {
        if (isClientLiveMode()) clientTests.completeLiveRun(onIdle);
        else super.completeLiveRun(onIdle);
    }

    @Override
    public void stopLiveRuntime(int exitCode) {
        if (isClientLiveMode()) clientTests.stopLiveSession(exitCode);
        else super.stopLiveRuntime(exitCode);
    }

    @Override
    public void finishRun(com.gtnewhorizons.horizonqa.report.RunResult result) {
        if (clientTests != null) clientTests.finish(result);
        else super.finishRun(result);
    }
}
