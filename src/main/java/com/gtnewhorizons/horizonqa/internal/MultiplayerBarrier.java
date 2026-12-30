package com.gtnewhorizons.horizonqa.internal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;

import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;

import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.network.HorizonQANetwork;

/** Only the server thread inspects or consumes the queues. Netty keeps appending, including during cancellation. */
final class MultiplayerBarrier {

    private final Map<NetworkManager, Participant> participants = new LinkedHashMap<>();
    final CompletableFuture<Void> result = new CompletableFuture<>();
    final long id;
    private boolean released;
    private boolean drained;
    private int replies;

    MultiplayerBarrier(long id) {
        this.id = id;
    }

    void reply(Void unused, Throwable failure) {
        if (failure != null) result.completeExceptionally(failure);
        else {
            replies++;
            if (drained && replies == participants.size()) result.complete(null);
        }
    }

    void arm(NetworkManager manager, String name, Class<? extends Packet> expected) {
        participants.put(manager, new Participant(name, expected));
    }

    boolean queueEmpty(NetworkManager manager, Queue<Packet> packets) {
        Participant participant = participants.get(manager);
        if (participant == null || participant.finished) return packets.isEmpty();
        Packet head = packets.peek();
        if (head == null) return true;
        long marker = HorizonQANetwork.Barrier.marker(head);
        if (!released) {
            if (marker != id) return false;
            participant.queue = packets;
            return true;
        }
        if (marker == -id) participant.finished = true;
        else if (marker != id) {
            if (participant.expected != null && participant.expected.isInstance(head)) participant.observed = true;
            participant.packets.append(' ')
                .append(
                    head.getClass()
                        .getSimpleName());
        }
        return false;
    }

    void startTick() {
        if (released) return;
        boolean ready = true;
        for (Map.Entry<NetworkManager, Participant> entry : participants.entrySet()) {
            Participant participant = entry.getValue();
            if (!entry.getKey()
                .isChannelOpen()) {
                result.completeExceptionally(new IllegalStateException("Disconnected: " + participant.name));
                return;
            }
            ready &= participant.ready(id);
        }
        released = ready;
    }

    void endTick(int tick) {
        if (!released || drained) return;
        for (Participant participant : participants.values()) {
            if (!participant.finished) {
                result.completeExceptionally(
                    new IllegalStateException("Missing end marker for " + participant.name + " on tick " + tick));
                return;
            }
            if (participant.expected != null && !participant.observed) {
                result.completeExceptionally(
                    new AssertionError(
                        participant.name + " did not send "
                            + participant.expected.getSimpleName()
                            + " on tick "
                            + tick
                            + ", observed:"
                            + participant.packets));
                return;
            }
            HorizonQAMod.LOG
                .info("Barrier {} tick {} {} processed:{}", id, tick, participant.name, participant.packets);
        }
        drained = true;
        if (replies == participants.size()) result.complete(null);
    }

    private static final class Participant {

        private final String name;
        private final StringBuilder packets = new StringBuilder();
        private Queue<Packet> queue;
        private final Class<? extends Packet> expected;
        private boolean finished;
        private boolean observed;

        Participant(String name, Class<? extends Packet> expected) {
            this.expected = expected;
            this.name = name;
        }

        boolean ready(long id) {
            if (queue == null) return false;
            int count = 0;
            for (Packet packet : queue) {
                // Both markers must fit in one vanilla processReceivedPackets drain
                if (++count > 1000) throw new IllegalStateException("Too many packets for one tick from " + name);
                if (HorizonQANetwork.Barrier.marker(packet) == -id) return true;
            }
            return false;
        }
    }
}
