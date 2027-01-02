package com.gtnewhorizons.horizonqa.client;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.gtnewhorizons.horizonqa.internal.FatalErrors;

/** Serial client work with a test lifetime and explicit tick/frame dispatch. No Minecraft class loading */
public final class ClientTaskQueue {

    public enum Phase {
        START,
        END,
        FRAME
    }

    private final Deque<Task<?>> pending = new ArrayDeque<>();
    private boolean closed;
    private boolean executing;
    private CompletableFuture<?> inFlight;

    /** True only when no client task is queued, actively dispatching or awaiting completion. */
    public synchronized boolean isIdle() {
        return !executing && pending.isEmpty() && (inFlight == null || inFlight.isDone());
    }

    public synchronized <T> CompletableFuture<T> submit(Phase phase, Callable<T> action) {
        return submitWhenReady(phase, () -> true, action);
    }

    public <T> CompletableFuture<T> submitWhenReady(Phase phase, BooleanSupplier ready, Callable<T> action) {
        return submitAsync(phase, ready, () -> CompletableFuture.completedFuture(action.call()));
    }

    /** Keeps subsequent actions queued until the host has consumed the entire gesture, including release. */
    public <T> CompletableFuture<T> submitAsync(Phase phase, BooleanSupplier ready,
        Callable<CompletableFuture<T>> action) {
        return submitAsync(phase, ready, action, () -> {});
    }

    /**
     * While the queue is open, cancellation before the action starts runs cleanup on the client thread before the next
     * task. An action that has started completes its own work first.
     */
    public synchronized <T> CompletableFuture<T> submitAsync(Phase phase, BooleanSupplier ready,
        Callable<CompletableFuture<T>> action, Runnable onCancel) {
        Task<T> task = new Task<>(phase, ready, action, onCancel);
        if (closed) task.reject();
        else pending.add(task);
        return task.result;
    }

    /** Invalidates unclaimed work. A claimed action may finish, so teardown must run on its client thread */
    public synchronized void close() {
        closed = true;
        while (!pending.isEmpty()) pending.remove()
            .reject();
    }

    public void dispatch(Phase phase) {
        Task<?> task;
        synchronized (this) {
            if (inFlight != null && !inFlight.isDone()) return;
            inFlight = null;
            task = pending.peek();
            if (closed || task == null || task.phase != phase) return;
            pending.remove();
            executing = true;
        }
        boolean requeue = false;
        try {
            requeue = !task.execute();
        } finally {
            synchronized (this) {
                executing = false;
                if (requeue) {
                    if (closed) task.reject();
                    else pending.addFirst(task);
                }
            }
        }
    }

    private final class Task<T> {

        final Phase phase;
        final BooleanSupplier ready;
        final Callable<CompletableFuture<T>> action;
        final Runnable onCancel;
        final CompletableFuture<T> result = new CompletableFuture<>();

        Task(Phase phase, BooleanSupplier ready, Callable<CompletableFuture<T>> action, Runnable onCancel) {
            this.onCancel = onCancel;
            this.phase = phase;
            this.ready = ready;
            this.action = action;
        }

        void reject() {
            result.completeExceptionally(new IllegalStateException("Client test has ended"));
        }

        boolean execute() {
            try {
                if (!result.isCancelled() && !ready.getAsBoolean()) return false;
                if (!result.isCancelled()) {
                    start();
                    return true;
                }
            } catch (Throwable error) {
                result.completeExceptionally(error);
                FatalErrors.rethrow(error);
                return true;
            }
            onCancel.run();
            return true;
        }

        private void start() throws Exception {
            CompletableFuture<T> completion = action.call();
            synchronized (ClientTaskQueue.this) {
                inFlight = completion;
            }
            completion.whenComplete((value, error) -> {
                if (error == null) result.complete(value);
                else result.completeExceptionally(error);
            });
        }
    }
}
