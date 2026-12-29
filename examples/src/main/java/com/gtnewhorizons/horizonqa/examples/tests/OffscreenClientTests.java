package com.gtnewhorizons.horizonqa.examples.tests;

import java.awt.Point;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;

import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import com.gtnewhorizons.horizonqa.api.GameTestHelper;
import com.gtnewhorizons.horizonqa.api.annotation.GameTest;
import com.gtnewhorizons.horizonqa.api.annotation.GameTestHolder;
import com.gtnewhorizons.horizonqa.api.client.ClientTarget;
import com.gtnewhorizons.horizonqa.api.client.ClientTest;
import com.gtnewhorizons.horizonqa.api.client.ClientWindow;
import com.gtnewhorizons.horizonqa.examples.ExamplesMod;
import com.sbancuz.offscreen.api.OffscreenAPI;

/** Exercises a real secondary SDL window while the main screen remains active. */
@GameTestHolder(value = ExamplesMod.MODID, clientOnly = true, requiredMods = "offscreen")
public final class OffscreenClientTests {

    private OffscreenClientTests() {}

    /** Verifies scoped input, release and capture of the hosted framebuffer. */
    @GameTest(timeoutTicks = 600)
    public static void hostedInputAndCapture(GameTestHelper helper) {
        AtomicReference<ClientWindow> extra = new AtomicReference<>();
        ClientTarget target = ClientTarget.point("top left", w -> new Point(20, 20), w -> w.screen() instanceof Probe);
        ClientTest.scenario(helper)
            .client("open and bind an auxiliary window", c -> {
                Minecraft.getMinecraft()
                    .displayGuiScreen(new Probe());
                var window = OffscreenAPI.open(Probe::new);
                if (window == null) throw new AssertionError("Offscreen could not open a window");
                c.afterTest(() -> { if (window.isOpen()) OffscreenAPI.close(window); });
                extra.set(c.offscreenWindow(window.getId()));
            })
            .async(
                "resize the hosted window",
                c -> extra.get()
                    .resize(800, 600))
            .async(
                "click with Shift",
                c -> extra.get()
                    .shiftClick(0, target))
            .async(
                "type in the hosted window",
                c -> extra.get()
                    .key(Keyboard.KEY_A, 'a'))
            .async(
                "check input after release",
                c -> extra.get()
                    .run(w -> {
                        Probe probe = w.screen(Probe.class);
                        if (probe != Minecraft.getMinecraft().currentScreen || probe.presses != 1
                            || probe.releases != 1
                            || !probe.typed
                            || GuiScreen.isShiftKeyDown()
                            || Mouse.isButtonDown(0)
                            || Keyboard.isKeyDown(Keyboard.KEY_A)) {
                            throw new AssertionError("Hosted input was not scoped, handled and released");
                        }
                    }))
            .async(
                "drag in the hosted window",
                c -> extra.get()
                    .drag(0, target, w -> new Point(60, 40), 3))
            .async(
                "scroll in the hosted window",
                c -> extra.get()
                    .scroll(120, target))
            .async(
                "verify drag and scroll",
                c -> extra.get()
                    .run(w -> {
                        Probe probe = w.screen(Probe.class);
                        if (!probe.dragged || !probe.scrolled || probe.releases != 2 || Mouse.isButtonDown(0)) {
                            throw new AssertionError(
                                "dragged=" + probe.dragged
                                    + ", scrolled="
                                    + probe.scrolled
                                    + ", releases="
                                    + probe.releases);
                        }
                    }))
            .async(
                "check the hosted image",
                c -> extra.get()
                    .capture("hosted")
                    .thenAccept(OffscreenClientTests::checkPixels))
            .async(
                "close the hosted window",
                c -> extra.get()
                    .close())
            .client("verify the original screen", c -> {
                Probe main = c.screen(Probe.class);
                if (extra.get()
                    .isOpen() || main.presses != 0
                    || main.typed) throw new AssertionError("Input leaked to the main window");
            })
            .succeed();
    }

    private static void checkPixels(File file) {
        try {
            var image = ImageIO.read(file);
            int x = image.getWidth() / 2;
            int y = image.getHeight() / 4;
            if (image.getRGB(x, y) != 0xFFFF0000 || image.getRGB(x, 3 * y) != 0xFF0000FF) {
                throw new AssertionError("Expected red above blue in the hosted frame");
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static final class Probe extends GuiScreen {

        private int presses;
        private int releases;
        private boolean typed;
        private boolean dragged;
        private boolean scrolled;

        @Override
        public void drawScreen(int mouseX, int mouseY, float partialTicks) {
            if (!typed) {
                drawRect(0, 0, width, height, 0xFF000000);
                return;
            }
            drawRect(0, 0, width, height / 2, 0xFFFF0000);
            drawRect(0, height / 2, width, height, 0xFF0000FF);
        }

        @Override
        protected void mouseClicked(int x, int y, int button) {
            if (button != 0 || x != 20 || y != 20 || isShiftKeyDown() != (presses == 0))
                throw new AssertionError("Unexpected click at " + x + "," + y);
            presses++;
        }

        @Override
        protected void mouseMovedOrUp(int x, int y, int button) {
            if (button == 0 && isShiftKeyDown() == (releases == 0)) releases++;
        }

        @Override
        public void handleMouseInput() {
            if (Mouse.getEventDWheel() > 0) scrolled = true;
            super.handleMouseInput();
        }

        @Override
        protected void mouseClickMove(int x, int y, int button, long elapsed) {
            dragged |= x == 60 && y == 40 && Mouse.isButtonDown(button);
        }

        @Override
        protected void keyTyped(char character, int key) {
            if (key == Keyboard.KEY_A) typed = character == 'a' && Keyboard.isKeyDown(key);
        }

        @Override
        public boolean doesGuiPauseGame() {
            return false;
        }
    }
}
