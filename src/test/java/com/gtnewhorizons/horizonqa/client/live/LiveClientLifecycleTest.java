package com.gtnewhorizons.horizonqa.client.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

public class LiveClientLifecycleTest {

    @Test
    public void timeoutDuringHandoffImmediatelyReturnsControlToAutomation() {
        List<Boolean> changes = new ArrayList<>();
        CompletableFuture<Void> result = new CompletableFuture<>();
        LiveClientLifecycle.completeHandoff(result, human -> {
            changes.add(human);
            if (human) result.cancel(false);
        });
        assertEquals(Arrays.asList(true, false), changes);
    }

    @Test
    public void waitsForFramesThenResetsOncePerRun() {
        List<String> calls = new ArrayList<>();
        CompletableFuture<Void> closing = new CompletableFuture<>();
        LiveClientLifecycle lifecycle = new LiveClientLifecycle(() -> {
            calls.add("close");
            return closing;
        }, () -> calls.add("interrupt"), () -> calls.add("reset"));
        lifecycle.completeLiveRun(() -> calls.add("idle"));
        assertThrows(IllegalStateException.class, () -> lifecycle.completeLiveRun(() -> {}));
        assertEquals(Collections.emptyList(), calls);
        lifecycle.tick(0);
        lifecycle.tick(1);
        assertEquals(Collections.singletonList("close"), calls);
        closing.complete(null);
        lifecycle.tick(2);
        lifecycle.tick(3);
        lifecycle.completeLiveRun(() -> calls.add("idle"));
        lifecycle.tick(4);
        assertEquals(Arrays.asList("close", "reset", "idle", "close", "reset", "idle"), calls);
    }

    @Test
    public void interruptsStalledTeardownBeforeReset() {
        List<String> calls = new ArrayList<>();
        CompletableFuture<Void> closing = new CompletableFuture<>();
        LiveClientLifecycle lifecycle = new LiveClientLifecycle(() -> closing, () -> {
            calls.add("interrupt");
            closing.completeExceptionally(new IllegalStateException("interrupted"));
        }, () -> calls.add("reset"));
        lifecycle.completeLiveRun(() -> calls.add("idle"));
        lifecycle.tick(1);
        lifecycle.tick(TimeUnit.SECONDS.toNanos(5));
        assertEquals(Collections.emptyList(), calls);
        lifecycle.tick(TimeUnit.SECONDS.toNanos(5) + 1);
        assertEquals(Arrays.asList("interrupt", "reset", "idle"), calls);
    }
}
