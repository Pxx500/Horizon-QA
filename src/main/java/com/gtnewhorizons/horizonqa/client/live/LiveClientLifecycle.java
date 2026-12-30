package com.gtnewhorizons.horizonqa.client.live;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import net.minecraft.client.Minecraft;

import com.google.gson.JsonObject;
import com.gtnewhorizons.horizonqa.HorizonQAMod;
import com.gtnewhorizons.horizonqa.client.ClientSession;
import com.gtnewhorizons.horizonqa.client.ClientTestRuntime;
import com.gtnewhorizons.horizonqa.client.LwjglInput;
import com.gtnewhorizons.horizonqa.internal.FatalErrors;
import com.gtnewhorizons.horizonqa.live.LiveClient;
import com.gtnewhorizons.horizonqa.live.inspect.CellInspector;
import com.gtnewhorizons.horizonqa.live.inspect.SyncedState;

/** Hands a completed run from the integrated server to the client without waiting on either thread. */
public final class LiveClientLifecycle implements LiveClient {

    private Runnable delayedRead;
    private int ticksRemaining;

    private final Supplier<CompletableFuture<Void>> closeSession;
    private final Runnable interrupt;
    private final Runnable reset;
    private volatile Runnable onIdle;
    private CompletableFuture<Void> closing;
    private long started;

    public LiveClientLifecycle() {
        this(ClientSession::closeActive, ClientSession::interruptCleanup, () -> {
            try {
                if (!ClientTestRuntime.automationOwnsInput()) ClientTestRuntime.setHumanHandoff(false);
                Minecraft.getMinecraft()
                    .displayGuiScreen(null);
            } finally {
                LwjglInput.end();
            }
        });
    }

    LiveClientLifecycle(Supplier<CompletableFuture<Void>> closeSession, Runnable interrupt, Runnable reset) {
        this.closeSession = closeSession;
        this.interrupt = interrupt;
        this.reset = reset;
    }

    @Override
    public CompletableFuture<JsonObject> inspectGui() {
        return submit(0, result -> result.complete(GuiInspection.capture()));
    }

    @Override
    public CompletableFuture<JsonObject> compare(CellInspector target, SyncedState before, SyncedState after) {
        return submit(2, result -> {
            Minecraft mc = Minecraft.getMinecraft();
            result.complete(SyncedState.diff(before, after, new SyncedState(target, mc.theWorld, mc.thePlayer)));
        });
    }

    @Override
    public CompletableFuture<Void> handoff() {
        return submit(0, result -> completeHandoff(result, ClientTestRuntime::setHumanHandoff));
    }

    static void completeHandoff(CompletableFuture<Void> result, Consumer<Boolean> setHumanHandoff) {
        setHumanHandoff.accept(true);
        if (!result.complete(null)) setHumanHandoff.accept(false);
    }

    // Vanilla drains this queue even when a test is paused or its ClientSession has already closed
    private <T> CompletableFuture<T> submit(int ticks, Consumer<CompletableFuture<T>> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Minecraft.getMinecraft()
            .func_152343_a(() -> {
                if (result.isCancelled()) return null;
                Runnable read = () -> {
                    if (result.isCancelled()) return;
                    try {
                        action.accept(result);
                    } catch (Throwable failure) {
                        FatalErrors.rethrow(failure);
                        result.completeExceptionally(failure);
                    }
                };
                if (ticks == 0) read.run();
                else {
                    delayedRead = read;
                    ticksRemaining = ticks;
                }
                return null;
            });
        return result;
    }

    /** Called once on the server thread before admitting another run. */
    public void completeLiveRun(Runnable done) {
        if (onIdle != null) throw new IllegalStateException("Live client cleanup already pending");
        onIdle = done;
    }

    /** Polls at client tick END so frame capture and window restoration can still progress. */
    public void tick(long now) {
        if (delayedRead != null && --ticksRemaining == 0) {
            Runnable read = delayedRead;
            delayedRead = null;
            read.run();
        }
        Runnable done = onIdle;
        if (done == null) return;
        if (closing == null) {
            closing = closeSession.get();
            started = now;
        }
        if (!closing.isDone()) {
            if (now - started < TimeUnit.SECONDS.toNanos(5)) return;
            interrupt.run();
            if (!closing.isDone()) throw new IllegalStateException("Live client cleanup did not release its session");
            HorizonQAMod.LOG.warn("Interrupted live client cleanup after five seconds");
        } else {
            closing.join();
        }
        reset.run();
        closing = null;
        onIdle = null;
        done.run();
    }
}
