package com.gtnewhorizons.horizonqa.client;

import static com.gtnewhorizons.horizonqa.client.ClientTaskQueue.Phase.END;
import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

/** Checks cancellation and failure propagation for input scheduled on the client thread. */
public class ClientTaskQueueTest {

    private final ClientTaskQueue queue = new ClientTaskQueue();

    @Test
    public void cancellationBeforeDispatchSkipsPositioningAndInput() {
        AtomicBoolean touched = new AtomicBoolean();
        var click = queue.submitAsync(END, () -> {
            touched.set(true);
            return true;
        }, () -> CompletableFuture.completedFuture(null));
        click.cancel(false);
        var next = queue.submit(END, () -> true);
        queue.dispatch(END);
        queue.dispatch(END);
        assertFalse(touched.get());
        assertTrue(next.isDone());
    }

    @Test
    public void cancellationCleansUpOnDispatchBeforeTheNextTask() {
        List<String> events = new ArrayList<>();
        CompletableFuture<Boolean> gesture = queue.submitAsync(END, () -> {
            events.add("press");
            return false;
        }, () -> CompletableFuture.completedFuture(events.add("complete")), () -> events.add("release"));
        queue.submit(END, () -> events.add("next"));

        queue.dispatch(END);
        assertTrue(gesture.cancel(false));
        assertEquals(Collections.singletonList("press"), events);

        queue.dispatch(END);
        queue.dispatch(END);
        assertEquals(Arrays.asList("press", "release", "next"), events);
    }

    @Test
    public void cancellationAfterPressStillWaitsForRelease() {
        CompletableFuture<Void> released = new CompletableFuture<>();
        var click = queue.submitAsync(END, () -> true, () -> released);
        var next = queue.submit(END, () -> true);
        queue.dispatch(END);
        click.cancel(false);
        queue.dispatch(END);
        assertFalse(next.isDone());
        released.complete(null);
        queue.dispatch(END);
        assertTrue(next.isDone());
    }

    @Test
    public void isIdleTracksPendingExecutingAndInFlightTasks() {
        assertTrue(queue.isIdle());

        CompletableFuture<Void> gesture = new CompletableFuture<>();
        boolean[] idleDuringExecute = { true };
        queue.submitAsync(END, () -> {
            idleDuringExecute[0] = queue.isIdle();
            return true;
        }, () -> gesture);
        assertFalse(queue.isIdle());

        queue.dispatch(END);
        assertFalse(idleDuringExecute[0]);
        assertFalse(queue.isIdle());

        gesture.complete(null);
        assertTrue(queue.isIdle());
    }
}
