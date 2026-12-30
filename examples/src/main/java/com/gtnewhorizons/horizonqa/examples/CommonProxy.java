package com.gtnewhorizons.horizonqa.examples;

import com.gtnewhorizons.horizonqa.examples.live.LiveCounterItem;

import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPostInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.registry.GameRegistry;

public class CommonProxy {

    public void preInit(FMLPreInitializationEvent event) {
        Config.synchronizeConfiguration(event.getSuggestedConfigurationFile());

        GameRegistry.registerItem(LiveCounterItem.INSTANCE, "live_counter");
        ExamplesMod.LOG.info(Config.greeting);
        ExamplesMod.LOG.info("I am GTNH GameTest Examples at version " + Tags.VERSION);
    }

    public void init(FMLInitializationEvent event) {}

    public void postInit(FMLPostInitializationEvent event) {}

    public void serverStarting(FMLServerStartingEvent event) {}
}
