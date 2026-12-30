package com.gtnewhorizons.horizonqa.internal;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Queue;

import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.client.C0EPacketClickWindow;
import net.minecraft.network.play.client.C17PacketCustomPayload;

import org.junit.Test;

public class MultiplayerBarrierTest {

    private final NetworkManager alice = connection();
    private final NetworkManager bob = connection();
    private final MultiplayerBarrier barrier = new MultiplayerBarrier(7);
    private final Queue<Packet> first = new ArrayDeque<>();
    private final Queue<Packet> second = new ArrayDeque<>();

    private static NetworkManager connection() {
        NetworkManager manager = mock(NetworkManager.class);
        when(manager.isChannelOpen()).thenReturn(true);
        return manager;
    }

    private static Packet marker(long id) {
        return new C17PacketCustomPayload(
            "hqa:barrier",
            ByteBuffer.allocate(8)
                .putLong(id)
                .array());
    }

    private void arm() {
        barrier.arm(alice, "Alice", C0EPacketClickWindow.class);
        barrier.arm(bob, "Bob", C0EPacketClickWindow.class);
        for (Queue<Packet> queue : java.util.Arrays.asList(first, second)) {
            queue.add(marker(7));
            queue.add(new C0EPacketClickWindow());
        }
        assertTrue(barrier.queueEmpty(alice, first));
        assertTrue(barrier.queueEmpty(bob, second));
        first.add(marker(-7));
    }

    @Test
    public void waitsForBothEndsAndReleasesOnlyAtStartOfNextTick() {
        arm();
        second.add(marker(-6));
        barrier.startTick();
        second.add(marker(-7));
        assertTrue(barrier.queueEmpty(alice, first));
        assertTrue(barrier.queueEmpty(bob, second));
        barrier.endTick(1);
        assertFalse(barrier.result.isDone());
        barrier.startTick();
        while (!barrier.queueEmpty(alice, first)) first.remove();
        while (!barrier.queueEmpty(bob, second)) second.remove();
        assertTrue(first.isEmpty() && second.isEmpty());
        assertFalse(barrier.result.isDone());
        barrier.endTick(2);
        barrier.reply(null, null);
        assertFalse(barrier.result.isDone());
        barrier.reply(null, null);
        assertTrue(barrier.result.isDone());
        barrier.result.join();
    }

    @Test
    public void fastFileRepliesCannotReleaseTheQueueOrHideAMissingClick() {
        arm();
        barrier.reply(null, null);
        barrier.reply(null, null);
        barrier.startTick();
        assertTrue(barrier.queueEmpty(alice, first));
        second.removeIf(packet -> packet instanceof C0EPacketClickWindow);
        second.add(marker(-7));
        barrier.startTick();
        while (!barrier.queueEmpty(alice, first)) first.remove();
        while (!barrier.queueEmpty(bob, second)) second.remove();
        barrier.endTick(2);
        assertTrue(barrier.result.isCompletedExceptionally());
    }

    @Test
    public void failsIfOneQueueDoesNotDrainDuringReleaseTick() {
        arm();
        second.add(marker(-7));
        barrier.startTick();
        while (!barrier.queueEmpty(alice, first)) first.remove();
        barrier.endTick(1);
        assertTrue(barrier.result.isCompletedExceptionally());
    }

    @Test
    public void disconnectFailsWithoutTakingPacketsOutOfVanillaQueues() {
        arm();
        when(bob.isChannelOpen()).thenReturn(false);
        barrier.startTick();
        assertTrue(barrier.result.isCompletedExceptionally());
        assertTrue(first.size() == 3 && second.size() == 2);
    }
}
