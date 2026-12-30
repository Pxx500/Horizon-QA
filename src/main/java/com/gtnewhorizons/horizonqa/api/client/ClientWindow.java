package com.gtnewhorizons.horizonqa.api.client;

import java.awt.Point;
import java.awt.Rectangle;
import java.io.File;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

import net.minecraft.client.gui.GuiScreen;

import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.Display;

import com.gtnewhorizons.horizonqa.client.ClientSession;
import com.gtnewhorizons.horizonqa.client.ClientTaskQueue;
import com.gtnewhorizons.horizonqa.client.ClientTaskQueue.Phase;
import com.gtnewhorizons.horizonqa.client.LwjglInput;
import com.gtnewhorizons.horizonqa.client.WindowDriver;

/** One window in a test. Operations share the owning test's queue and retain this window's identity */
public final class ClientWindow {

    private final ClientTest owner;
    private final ClientTaskQueue operations;
    private final WindowDriver driver;
    private String waitingForInput = "";

    ClientWindow(ClientTest owner, ClientTaskQueue operations, WindowDriver driver) {
        this.owner = owner;
        this.operations = operations;
        this.driver = driver;
    }

    /** Runs an observation in this window's GUI context on the client thread */
    public CompletableFuture<Void> run(Consumer<ClientWindow> action) {
        Objects.requireNonNull(action, "action");
        return operations.submit(Phase.END, () -> driver.observe(() -> {
            action.accept(this);
            return null;
        }));
    }

    /** Returns this window's screen. Use inside an awaited client operation */
    public GuiScreen screen() {
        owner.requireClientThread();
        return driver.screen();
    }

    /**
     * Returns the current screen as the expected type.
     *
     * @throws AssertionError if the window has no screen or the screen has a different type
     */
    public <T extends GuiScreen> T screen(Class<T> type) {
        GuiScreen screen = screen();
        if (!type.isInstance(screen)) throw new AssertionError(
            "Expected " + type.getName()
                + " in "
                + driver.description()
                + ", last screen: "
                + (screen == null ? "<none>"
                    : screen.getClass()
                        .getName()));
        return type.cast(screen);
    }

    /** Returns whether the original window still exists, without rebinding to a replacement */
    public boolean isOpen() {
        owner.requireClientThread();
        return driver.isOpen();
    }

    /**
     * Resizes through the native event path and waits for this window's completed frame.
     * Use framebuffer pixels for the main window and logical SDL units for a hosted window.
     *
     * @throws IllegalArgumentException if either dimension is nonpositive
     */
    public CompletableFuture<Void> resize(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Window dimensions must be positive");
        return driver.resize(owner, width, height);
    }

    /** Captures a completed frame of this window */
    public CompletableFuture<File> capture(String checkpoint) {
        return driver.capture(owner, checkpoint);
    }

    /** Closes a test-owned additional window. The main Minecraft window cannot be closed here */
    public CompletableFuture<Void> close() {
        return operations.submit(Phase.END, () -> {
            driver.close();
            return null;
        });
    }

    void addDiagnostic(Consumer<String> output) {
        if (!waitingForInput.isEmpty()) output.accept(driver.description() + ": " + waitingForInput);
    }

    private GuiScreen requireScreen() {
        GuiScreen screen = screen();
        if (screen == null) throw new AssertionError("Expected a screen in " + driver.description());
        return screen;
    }

    /**
     * Moves the virtual pointer to a live target without pressing a button or scrolling.
     * Waits for this window's normal rendered frame and the target's readiness, repositioning when it changes.
     * The pointer stays on the target after completion. The enclosing sequence step bounds the wait
     */
    public CompletableFuture<Void> hover(ClientTarget target) {
        return atTarget(target, point -> CompletableFuture.completedFuture(null));
    }

    /**
     * Positions the pointer and awaits a rendered, ready target. Holds the button through a subsequent frame
     * so controls can poll it while drawing. In the main window only the original screen receives the
     * release, even if resized. A hosted window delivers it to its current screen.
     * Cancelling the future clears held input on the client thread before the next queued operation
     */
    public CompletableFuture<Void> click(int button, ClientTarget target) {
        return click(button, target, false);
    }

    /**
     * Like {@link #click(int, ClientTarget)}, with Shift held through mouse release. The target is resolved
     * and checked again with Shift held before mouse-down, since Shift can change the layout. If Shift opens a
     * different screen, the gesture ends without sending the mouse press to that screen
     */
    public CompletableFuture<Void> shiftClick(int button, ClientTarget target) {
        return click(button, target, true);
    }

    /**
     * Sends one wheel event after the same target positioning and readiness checks as
     * {@link #click(int, ClientTarget)}.
     * The nonzero delta uses raw LWJGL wheel units, normally +120 for one upward notch and -120 for one downward notch.
     * The main window receives the exact signed value once, without splitting it into repeated events.
     * Hosted windows receive SDL notches, subject to the host's wheel settings.
     *
     * @throws IllegalArgumentException if the wheel delta is zero
     */
    public CompletableFuture<Void> scroll(int wheelDelta, ClientTarget target) {
        if (wheelDelta == 0) throw new IllegalArgumentException("Wheel delta must be nonzero");
        return atTarget(target, point -> {
            try {
                driver.scroll(requireScreen(), point.x, point.y, wheelDelta);
                return driver.inputConsumed()
                    .whenComplete((ignored, error) -> driver.release());
            } catch (RuntimeException | Error error) {
                driver.release();
                throw error;
            }
        });
    }

    private CompletableFuture<Void> click(int button, ClientTarget target, boolean shift) {
        if (button < 0) throw new IllegalArgumentException("Mouse button must be nonnegative");
        Click click = new Click(button, target, shift);
        return operations.submitAsync(Phase.END, click::readyToRelease, this::finishGesture, this::cancelGesture);
    }

    /**
     * Drags from a live target to a screen-coordinate endpoint along a straight path.
     * Resolves the endpoint once immediately before pressing, without requiring a clickable endpoint.
     * Each of the positive number of movement frames is rendered with the button held before its motion event.
     * Releases at the endpoint. A screen change, resize or handler failure aborts the gesture and clears input.
     * Cancellation releases a held drag before the next queued operation. Test teardown also releases held input.
     * Await completion before submitting another input operation.
     *
     * @throws IllegalArgumentException if the button is negative or the frame count is nonpositive
     */
    public CompletableFuture<Void> drag(int button, ClientTarget start, Function<ClientWindow, Point> end, int frames) {
        if (button < 0) throw new IllegalArgumentException("Mouse button must be nonnegative");
        if (frames <= 0) throw new IllegalArgumentException("Drag frames must be positive");
        Drag drag = new Drag(button, start, Objects.requireNonNull(end, "end"), frames);
        return operations.submitAsync(Phase.END, drag::advance, this::finishGesture, this::cancelGesture);
    }

    private CompletableFuture<Void> atTarget(ClientTarget liveTarget, Function<Point, CompletableFuture<Void>> action) {
        DynamicTarget target = new DynamicTarget(liveTarget);
        return operations
            .submitAsync(Phase.END, () -> driver.observe(target::ready), () -> action.apply(target.positioned.point));
    }

    private PositionedTarget position(GuiScreen screen, Point point) {
        validatePoint(screen, point.x, point.y);
        driver.move(screen, point.x, point.y);
        return new PositionedTarget(screen, point);
    }

    private static void validatePoint(GuiScreen screen, int x, int y) {
        if (x < 0 || y < 0 || x >= screen.width || y >= screen.height) {
            throw new IllegalArgumentException("Click lies outside the active screen: " + x + "," + y);
        }
    }

    /** Dispatches Escape press/release through the real screen keyboard lifecycle */
    public CompletableFuture<Void> escape() {
        return key(Keyboard.KEY_ESCAPE, '\0');
    }

    /**
     * Queues a single key press and release through the active screen's normal input handling.
     * Uses a nonzero LWJGL keycode and the supplied typed character, or '\0' for a non-text key.
     * The consumer owns GUI focus. Completion confirms dispatch and input cleanup, not text acceptance.
     * Hosted windows require the native layout's character for printable keys.
     * Requires an active screen and preserves the original handler failure while releasing held input
     */
    public CompletableFuture<Void> key(int keyCode, char character) {
        LwjglInput.validateKey(keyCode);
        return operations.submitAsync(Phase.END, () -> true, () -> dispatchKey(keyCode, character));
    }

    private CompletableFuture<Void> dispatchKey(int keyCode, char character) {
        GuiScreen screen = requireScreen();
        try {
            driver.key(screen, keyCode, character, true);
            return driver.inputConsumed()
                .thenCompose(ignored -> releaseInput(next -> driver.key(next, keyCode, '\0', false)))
                .whenComplete((ignored, error) -> driver.release());
        } catch (RuntimeException | Error error) {
            driver.release();
            throw error;
        }
    }

    private CompletableFuture<Void> releaseInput(Consumer<GuiScreen> release) {
        GuiScreen next = driver.isOpen() ? screen() : null;
        if (next == null) return CompletableFuture.completedFuture(null);
        release.accept(next);
        return driver.inputConsumed();
    }

    private void cancelGesture() {
        // A step timeout can cancel the future before teardown collects the pending input diagnostic.
        String reason = waitingForInput;
        waitingForInput = "";
        driver.cancelGesture();
        if (!reason.isEmpty()) ClientSession.recordLifecycleDiagnostic(driver.description() + ": cancelled " + reason);
    }

    private CompletableFuture<Void> finishGesture() {
        waitingForInput = "";
        try {
            return driver.finishGesture();
        } catch (RuntimeException | Error error) {
            driver.release();
            throw error;
        }
    }

    private final class Click {

        private final int button;
        private final DynamicTarget target;
        private final boolean shift;
        private CompletableFuture<Void> input = CompletableFuture.completedFuture(null);
        private PositionedTarget pressed;
        private boolean shiftPressed;

        private Click(int button, ClientTarget target, boolean shift) {
            this.button = button;
            this.target = new DynamicTarget(target);
            this.shift = shift;
        }

        private boolean readyToRelease() {
            try {
                if (pressed == null && !pressAtTarget()) return false;
                if (!input.isDone()) return target.waiting("awaiting input dispatch");
                input.join();
                return !driver.hasActiveClick() || pressed.hasRendered()
                    || target.waiting("awaiting rendered frame with button down at " + pressed.point);
            } catch (RuntimeException | Error error) {
                driver.release();
                throw error;
            }
        }

        /** Returns true after pressing the button, or when Shift already ended the gesture. */
        private boolean pressAtTarget() {
            if (!input.isDone()) return target.waiting("awaiting Shift dispatch");
            input.join();
            if (shiftPressed && !driver.hasActiveClick()) return true;
            if (!driver.observe(target::ready)) return false;
            GuiScreen screen = target.positioned.screen;
            Point point = target.positioned.point;
            if (shift && !shiftPressed) {
                shiftPressed = true;
                driver.shift(screen, true);
                input = driver.inputConsumed();
                if (input.isDone() && !driver.hasActiveClick()) return true;
                // Shift can request a native resize before Minecraft observes the new dimensions.
                target.positioned = null;
                return target.waiting("resolving target with Shift held");
            }
            if (shift && !driver.observe(GuiScreen::isShiftKeyDown))
                throw new IllegalStateException("Shift released before click");
            pressed = new PositionedTarget(screen, point);
            driver.beginClick(screen, point.x, point.y, button);
            // A hosted window handles the press later. Hold the button through a frame drawn after that
            input = driver.inputConsumed()
                .thenRun(() -> { if (driver.hasActiveClick()) pressed = new PositionedTarget(screen, point); });
            return true;
        }
    }

    private final class Drag {

        private final int button;
        private final DynamicTarget target;
        private final Function<ClientWindow, Point> endpoint;
        private final int frames;
        private CompletableFuture<Void> pressed;
        private PositionedTarget origin;
        private Point end;
        private Point point;
        private int step;
        private long positionedFrame;

        private Drag(int button, ClientTarget start, Function<ClientWindow, Point> endpoint, int frames) {
            this.button = button;
            this.target = new DynamicTarget(start);
            this.endpoint = endpoint;
            this.frames = frames;
        }

        private void begin() {
            origin = target.positioned;
            end = new Point(
                Objects.requireNonNull(driver.observe(() -> endpoint.apply(ClientWindow.this)), "Drag endpoint"));
            validatePoint(origin.screen, end.x, end.y);
            driver.beginDrag(origin.screen, origin.point.x, origin.point.y, button);
            pressed = driver.inputConsumed();
        }

        private boolean advance() {
            try {
                if (origin == null) {
                    if (!driver.observe(target::ready)) return false;
                    begin();
                }
                if (!pressed.isDone()) return target.waiting("awaiting input dispatch");
                pressed.join();
                checkScreen();
                if (point == null) {
                    positionNextFrame();
                    return false;
                }
                if (driver.renderedFrames() <= positionedFrame) return false;
                driver.dragMove(origin.screen, point.x, point.y);
                checkScreen();
                if (step == frames) return true;
                positionNextFrame();
                return false;
            } catch (RuntimeException | Error error) {
                driver.release();
                throw error;
            }
        }

        private void checkScreen() {
            if (!origin.matches(screen()) || !driver.isDragging()) {
                throw new IllegalStateException("Screen changed during drag");
            }
        }

        private void positionNextFrame() {
            step++;
            double progress = (double) step / frames;
            point = new Point(
                origin.point.x + (int) Math.round((end.x - origin.point.x) * progress),
                origin.point.y + (int) Math.round((end.y - origin.point.y) * progress));
            driver.move(origin.screen, point.x, point.y);
            positionedFrame = driver.renderedFrames();
            target.waiting("drag frame " + step + "/" + frames + " at " + point);
        }
    }

    private final class DynamicTarget {

        private final ClientTarget liveTarget;
        private PositionedTarget positioned;
        private Object identity;

        private DynamicTarget(ClientTarget liveTarget) {
            this.liveTarget = Objects.requireNonNull(liveTarget, "target");
        }

        private boolean ready() {
            waiting("resolving target");
            GuiScreen screen = screen();
            ClickTarget target = screen == null ? null : liveTarget.resolver.apply(ClientWindow.this);
            if (target == null) {
                positioned = null;
                return waiting("target unavailable");
            }
            Rectangle visible = target.bounds.intersection(new Rectangle(0, 0, screen.width, screen.height));
            if (visible.isEmpty()) {
                positioned = null;
                return waiting("target outside screen or empty, bounds=" + target.bounds);
            }
            if (positioned == null || !positioned.matches(screen)
                || !Objects.equals(identity, target.identity)
                || !visible.contains(positioned.point)) {
                Point point = new Point(visible.x + visible.width / 2, visible.y + visible.height / 2);
                positioned = position(screen, point);
                identity = target.identity;
            }
            if (!positioned.hasRendered()) return waiting("awaiting rendered frame at " + positioned.point);
            if (target.isReady()) {
                waitingForInput = "";
                return true;
            }
            return waiting(
                "hit-test not ready at " + positioned.point
                    + ", bounds="
                    + visible
                    + ", mainDisplayActive="
                    + Display.isActive());
        }

        private boolean waiting(String reason) {
            waitingForInput = "waitingForInput=" + liveTarget.description + ", " + reason;
            return false;
        }
    }

    private final class PositionedTarget {

        final long frame = driver.renderedFrames();
        final GuiScreen screen;
        final Point point;
        final int width;
        final int height;

        PositionedTarget(GuiScreen screen, Point point) {
            this.screen = screen;
            this.point = new Point(point);
            this.width = screen.width;
            this.height = screen.height;
        }

        private boolean hasRendered() {
            return driver.renderedFrames() > frame;
        }

        private boolean matches(GuiScreen current) {
            return screen == current && width == current.width && height == current.height;
        }
    }

}
