package com.gtnewhorizons.horizonqa.client;

import static com.gtnewhorizons.horizonqa.client.ClientTaskQueue.Phase.END;
import static org.junit.Assert.*;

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
    public void cancellationDuringDragReleasesTheButtonOnDispatch() {
        AtomicBoolean held = new AtomicBoolean();
        var drag = queue.submitAsync(END, () -> {
            held.set(true);
            return false;
        }, () -> CompletableFuture.completedFuture(null), () -> held.set(false));
        queue.dispatch(END);
        drag.cancel(false);
        assertTrue(held.get());
        queue.dispatch(END);
        assertFalse(held.get());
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
}
