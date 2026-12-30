package com.gtnewhorizons.horizonqa.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import net.minecraft.world.NextTickListEntry;

import org.junit.Test;

import com.gtnewhorizons.horizonqa.mixin.WorldServerAccessor;

public class GridSweeperTest {

    @Test
    public void removesOnlyTicksWithinInclusiveBoundsFromBothIndexesAndCurrentTick() {
        TickQueues queues = new TickQueues();
        List<NextTickListEntry> outside = Arrays
            .asList(tick(-3, 10, 1), tick(3, 10, 1), tick(0, 9, 1), tick(0, 13, 1), tick(0, 10, 0), tick(0, 10, 4));
        queues.current.addAll(outside);
        queues.current.addAll(Arrays.asList(tick(-2, 10, 1), tick(2, 12, 3), tick(0, 11, 2)));
        queues.pending.addAll(queues.current);
        queues.index.addAll(queues.current);

        GridSweeper.clearPendingTicks(queues, -2, 10, 1, 2, 12, 3);

        assertEquals(outside.size(), queues.current.size());
        assertEquals(outside.size(), queues.pending.size());
        assertEquals(outside.size(), queues.index.size());
        for (int i = 0; i < outside.size(); i++) {
            NextTickListEntry tick = outside.get(i);
            assertSame(tick, queues.current.get(i));
            assertSame(tick, queues.pending.pollFirst());
            assertTrue(queues.index.contains(tick));
        }
    }

    private static NextTickListEntry tick(int x, int y, int z) {
        return new NextTickListEntry(x, y, z, null);
    }

    private static final class TickQueues implements WorldServerAccessor {

        final Set<NextTickListEntry> index = new HashSet<>();
        final TreeSet<NextTickListEntry> pending = new TreeSet<>();
        final List<NextTickListEntry> current = new ArrayList<>();

        @Override
        public Set<NextTickListEntry> horizonqa$pendingTickIndex() {
            return index;
        }

        @Override
        public TreeSet<NextTickListEntry> horizonqa$pendingTicks() {
            return pending;
        }

        @Override
        public List<NextTickListEntry> horizonqa$currentTicks() {
            return current;
        }
    }
}
