package com.gtnewhorizons.horizonqa.client;

import java.awt.Point;
import java.io.File;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import net.minecraft.client.gui.GuiScreen;

import org.lwjgl.input.Keyboard;

import com.gtnewhorizons.horizonqa.api.client.ClientTest;
import com.gtnewhorizons.horizonqa.client.ClientTaskQueue.Phase;
import com.gtnewhorizons.horizonqa.internal.FatalErrors;
import com.sbancuz.offscreen.api.OffscreenAPI;
import com.sbancuz.offscreen.window.Window;

/** Observes a borrowed window for the lifetime of a single scenario */
final class OffscreenWindowDriver implements WindowDriver {

    private final Window window;
    private final int id;
    private final FrameCapture capture;
    private final ClientTaskQueue operations;
    private final Runnable unsubscribe;
    private long frames;
    private int heldButton = -1;
    private boolean shiftHeld;
    private boolean dragging;
    private GuiScreen gestureScreen;
    private CompletableFuture<Void> input;
    private CompletableFuture<Void> resize;
    private Point requestedSize;
    private CompletableFuture<File> screenshot;
    private String checkpoint;

    OffscreenWindowDriver(int id, FrameCapture capture, ClientTaskQueue operations) {
        this.window = OffscreenAPI.getWindow(id);
        if (window == null || !window.isOpen()) throw new IllegalArgumentException("No Offscreen window with ID " + id);
        this.id = id;
        this.capture = capture;
        this.operations = operations;
        unsubscribe = subscribe();
    }

    // WindowObserver and WindowFrame are public in Offscreen #9 but absent from the published compile classpath
    private Runnable subscribe() {
        try {
            Class<?> type = Class.forName("com.sbancuz.offscreen.api.WindowObserver");
            Class<?> frame = Class.forName("com.sbancuz.offscreen.api.WindowFrame");
            var remove = Window.class.getMethod("removeObserver", type);
            Object observer = Proxy
                .newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "toString":
                            return description();
                        case "onInputHandled":
                            inputHandled();
                            break;
                        case "onClosed":
                            inputHandled();
                            failPending(new IllegalStateException(description() + " closed"));
                            break;
                        case "onGuiError":
                            Throwable failure = (Throwable) args[0];
                            ClientSession.failActive(failure);
                            failPending(failure);
                            break;
                        case "onFrameReady":
                            frameReady(frame, args[0]);
                            break;
                    }
                    return null;
                });
            Window.class.getMethod("addObserver", type)
                .invoke(window, observer);
            return () -> {
                try {
                    remove.invoke(window, observer);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Cannot detach from " + description(), e);
                }
            };
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Offscreen window testing requires the WindowObserver API", e);
        }
    }

    private void frameReady(Class<?> type, Object frame) {
        frames++;
        try {
            if (resize != null && SdlInput.logicalSize(id)
                .equals(requestedSize)) {
                resize.complete(null);
                resize = null;
            }
            if (screenshot == null) return;
            int width = (Integer) type.getMethod("width")
                .invoke(frame);
            int height = (Integer) type.getMethod("height")
                .invoke(frame);
            int[] pixels = (int[]) type.getMethod("readPixels")
                .invoke(frame);
            var write = capture.capture(checkpoint, width, height, pixels);
            CompletableFuture<File> request = screenshot;
            screenshot = null;
            write.whenComplete((file, error) -> {
                if (error == null) request.complete(file);
                else request.completeExceptionally(error);
            });
        } catch (Throwable error) {
            failPending(error);
            FatalErrors.rethrow(error);
        }
    }

    public String description() {
        return "Offscreen window " + id;
    }

    public boolean isOpen() {
        return window.isOpen();
    }

    private void requireOpen() {
        if (!isOpen()) throw new IllegalStateException(description() + " is closed");
    }

    public GuiScreen screen() {
        requireOpen();
        var ui = window.getCurrentUI();
        return ui == null ? null : ui.getGuiScreen();
    }

    public long renderedFrames() {
        requireOpen();
        return frames;
    }

    public <T> T observe(Supplier<T> observation) {
        requireOpen();
        // Keep retryable assertion failures out of Offscreen's GUI error handler
        CompletableFuture<T> result = new CompletableFuture<>();
        if (!window.runInScope(ui -> {
            try {
                result.complete(observation.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        })) return observation.get();
        if (!result.isDone()) throw new IllegalStateException("Could not enter " + description());
        try {
            return result.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof Error error) throw error;
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            throw e;
        }
    }

    private Point coordinates(GuiScreen screen, int x, int y) {
        requireOpen();
        int height = window.getPixelHeight();
        return new Point(
            LwjglInput.guiPixel(x, screen.width, window.getPixelWidth()),
            height - 1 - LwjglInput.guiPixel(screen.height - 1 - y, screen.height, height));
    }

    public void move(GuiScreen screen, int x, int y) {
        Point p = coordinates(screen, x, y);
        SdlInput.move(id, p.x, p.y, false);
    }

    public void scroll(GuiScreen screen, int x, int y, int delta) {
        move(screen, x, y);
        SdlInput.scroll(id, delta);
    }

    public void key(GuiScreen screen, int key, char character, boolean down) {
        requireOpen();
        SdlInput.key(id, key, character, down);
    }

    public void shift(GuiScreen screen, boolean down) {
        if (down) gestureScreen = screen;
        shiftHeld = down;
        key(screen, Keyboard.KEY_LSHIFT, '\0', down);
    }

    public void beginClick(GuiScreen screen, int x, int y, int button) {
        press(screen, x, y, button, false);
    }

    public void beginDrag(GuiScreen screen, int x, int y, int button) {
        press(screen, x, y, button, true);
    }

    private void press(GuiScreen screen, int x, int y, int button, boolean drag) {
        if (heldButton >= 0) throw new IllegalStateException("A mouse button is already held in " + description());
        heldButton = button;
        gestureScreen = screen;
        dragging = drag;
        move(screen, x, y);
        SdlInput.button(id, button, true);
    }

    public boolean hasActiveClick() {
        return !dragging && gestureScreen != null && isOpen() && gestureScreen == screen();
    }

    // The host tracks held input for the window, so a replacement screen also needs the release
    public CompletableFuture<Void> finishGesture() {
        CompletableFuture<Void> buttonReleased = CompletableFuture.completedFuture(null);
        if (heldButton >= 0 && isOpen()) {
            SdlInput.button(id, heldButton, false);
            buttonReleased = inputConsumed();
        }
        return buttonReleased.thenCompose(ignored -> {
            if (!shiftHeld || !isOpen()) return CompletableFuture.completedFuture(null);
            shift(gestureScreen, false);
            return inputConsumed();
        })
            .whenComplete((ignored, error) -> release());
    }

    public void cancelGesture() {
        release();
    }

    public void dragMove(GuiScreen screen, int x, int y) {
        move(screen, x, y);
    }

    public boolean isDragging() {
        return dragging && isOpen();
    }

    public void release() {
        heldButton = -1;
        shiftHeld = false;
        dragging = false;
        gestureScreen = null;
        SdlInput.release(id);
    }

    public CompletableFuture<Void> inputConsumed() {
        if (!isOpen()) return CompletableFuture.completedFuture(null);
        input = new CompletableFuture<>();
        return input;
    }

    private void inputHandled() {
        // Completing a press can synchronously queue its release for the next input tick
        CompletableFuture<Void> handled = input;
        input = null;
        if (handled != null) handled.complete(null);
    }

    public CompletableFuture<Void> resize(ClientTest owner, int width, int height) {
        return operations.submitAsync(Phase.END, () -> true, () -> {
            requireOpen();
            requestedSize = new Point(width, height);
            window.resize(width, height);
            resize = new CompletableFuture<>();
            return resize;
        });
    }

    public CompletableFuture<File> capture(ClientTest owner, String name) {
        FrameCapture.validateCheckpoint(name);
        return operations.submitAsync(Phase.END, () -> true, () -> {
            requireOpen();
            checkpoint = name;
            screenshot = new CompletableFuture<>();
            return screenshot;
        });
    }

    public void close() {
        if (isOpen()) window.close();
    }

    public void detach() {
        try {
            unsubscribe.run();
        } finally {
            failPending(new IllegalStateException(description() + " no longer belongs to the test"));
            release();
        }
    }

    private void failPending(Throwable error) {
        if (input != null) input.completeExceptionally(error);
        if (resize != null) resize.completeExceptionally(error);
        if (screenshot != null) screenshot.completeExceptionally(error);
        input = null;
        resize = null;
        screenshot = null;
    }
}
