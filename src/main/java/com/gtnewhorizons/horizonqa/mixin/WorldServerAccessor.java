package com.gtnewhorizons.horizonqa.mixin;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import net.minecraft.world.NextTickListEntry;
import net.minecraft.world.WorldServer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the two scheduled tick indexes and the current queue for bounded cell cleanup between world ticks. */
@Mixin(WorldServer.class)
public interface WorldServerAccessor {

    @Accessor("pendingTickListEntriesHashSet")
    Set<NextTickListEntry> horizonqa$pendingTickIndex();

    @Accessor("pendingTickListEntriesTreeSet")
    TreeSet<NextTickListEntry> horizonqa$pendingTicks();

    @Accessor("pendingTickListEntriesThisTick")
    List<NextTickListEntry> horizonqa$currentTicks();
}
