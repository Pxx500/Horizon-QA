package com.gtnewhorizons.horizonqa.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;

import org.junit.Test;

public class ClientTestRuntimeWorldSettingsTest {

    @Test
    public void resolvesDefaultAndCustomFreshWorldSettings() {
        WorldSettings defaults = ClientTestRuntime.resolveWorldSettings(0L, "flat", "creative", false);
        assertEquals(0L, defaults.getSeed());
        assertEquals(WorldType.FLAT, defaults.getTerrainType());
        assertEquals(WorldSettings.GameType.CREATIVE, defaults.getGameType());
        assertFalse(defaults.isMapFeaturesEnabled());
        assertTrue(defaults.areCommandsAllowed());

        long seed = -1234567890123456789L;
        WorldSettings custom = ClientTestRuntime.resolveWorldSettings(seed, "DEFAULT", "survival", true);
        assertEquals(seed, custom.getSeed());
        assertEquals(WorldType.DEFAULT, custom.getTerrainType());
        assertEquals(WorldSettings.GameType.SURVIVAL, custom.getGameType());
        assertTrue(custom.isMapFeaturesEnabled());
        assertTrue(custom.areCommandsAllowed());
    }

    @Test
    public void rejectsUnknownWorldTypeAndGameMode() {
        IllegalArgumentException badType = assertThrows(
            IllegalArgumentException.class,
            () -> ClientTestRuntime.resolveWorldSettings(1L, "NoSuchWorldType", "survival", true));
        assertTrue(
            badType.getMessage()
                .contains("NoSuchWorldType"));
        assertTrue(
            badType.getMessage()
                .contains("flat"));

        assertThrows(
            IllegalArgumentException.class,
            () -> ClientTestRuntime.resolveWorldSettings(1L, "default", "invalid", false));
    }
}
