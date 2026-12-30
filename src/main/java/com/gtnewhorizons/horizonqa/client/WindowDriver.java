package com.gtnewhorizons.horizonqa.client;

import java.io.File;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import net.minecraft.client.gui.GuiScreen;

import com.gtnewhorizons.horizonqa.api.client.ClientTest;

/** Runtime-specific window operations behind the shared client gesture lifecycle */
public interface WindowDriver {

    String description();

    boolean isOpen();

    GuiScreen screen();

    long renderedFrames();

    <T> T observe(Supplier<T> observation);

    void move(GuiScreen screen, int x, int y);

    void scroll(GuiScreen screen, int x, int y, int delta);

    void key(GuiScreen screen, int key, char character, boolean down);

    void shift(GuiScreen screen, boolean down);

    void beginClick(GuiScreen screen, int x, int y, int button);

    /** Reports whether the pressed button or Shift still belongs to the current screen */
    boolean hasActiveClick();

    void beginDrag(GuiScreen screen, int x, int y, int button);

    void dragMove(GuiScreen screen, int x, int y);

    boolean isDragging();

    /** Releases the button before Shift and completes once the window has handled both */
    CompletableFuture<Void> finishGesture();

    /** Clears an unfinished gesture before the next queued operation */
    void cancelGesture();

    void release();

    default void detach() {
        release();
    }

    /** Completes once the window has handled the input dispatched so far */
    CompletableFuture<Void> inputConsumed();

    CompletableFuture<Void> resize(ClientTest owner, int width, int height);

    CompletableFuture<File> capture(ClientTest owner, String checkpoint);

    void close();
}
