package com.gtnewhorizons.horizonqa.client;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.lwjgl.opengl.Display;

import com.gtnewhorizons.horizonqa.HorizonQAProperties;
import com.gtnewhorizons.horizonqa.HorizonQAProperties.WindowMode;

/** Controls main window visibility and size through the active native backend. */
public final class LwjglWindow {

    private LwjglWindow() {}

    /** Register before Forge creates the display, while SDL can still suppress initial activation. */
    public static void prepare() {
        if (managesVisibility()) SdlInput.prepareWindow(background());
    }

    static void setHumanHandoff(boolean human) {
        if (!managesVisibility()) return;
        if (human) SdlInput.presentWindow(background());
        else SdlInput.withdrawWindow(background());
    }

    private static boolean managesVisibility() {
        return HorizonQAProperties.clientWindowMode() != WindowMode.NORMAL && LwjglInput.usesSdl();
    }

    private static boolean background() {
        return HorizonQAProperties.clientWindowMode() == WindowMode.BACKGROUND;
    }

    public static void validateSize(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Window dimensions must be positive");
    }

    static int logicalSizeForPixels(int requested, int logical, int pixels) {
        if (requested <= 0 || logical <= 0 || pixels <= 0) {
            throw new IllegalArgumentException("Window dimensions must be positive");
        }
        long scaled = (long) requested * logical;
        if (scaled % pixels != 0 || scaled / pixels > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                "Requested framebuffer dimension " + requested
                    + " cannot be represented exactly at pixel scale "
                    + pixels
                    + "/"
                    + logical);
        }
        return (int) (scaled / pixels);
    }

    private static void requireResizableWindow() {
        if (!Display.isCreated() || Display.isFullscreen() || Display.getParent() != null || !Display.isResizable()) {
            throw new IllegalStateException(
                "Window resize requires a created, resizable, windowed Display without an AWT parent");
        }
    }

    public static void resize(int width, int height) {
        validateSize(width, height);
        if (LwjglInput.usesSdl()) {
            requireResizableWindow();
            SdlInput.resizeMainFramebuffer(width, height);
            return;
        }
        try {
            Class<?> lockClass = Class.forName("org.lwjgl.opengl.GlobalLock");
            synchronized (FieldUtils.readDeclaredStaticField(lockClass, "lock", true)) {
                requireResizableWindow();
                Method implementation = Display.class.getDeclaredMethod("getImplementation");
                implementation.setAccessible(true);
                Object backend = implementation.invoke(null);
                Method reshape = Class.forName("org.lwjgl.opengl.DisplayImplementation")
                    .getDeclaredMethod("reshape", int.class, int.class, int.class, int.class);
                reshape.setAccessible(true);
                reshape.invoke(backend, Display.getX(), Display.getY(), width, height);
            }
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Native window resize failed", cause);
        } catch (ReflectiveOperationException | IllegalArgumentException e) {
            throw new IllegalStateException("Unsupported LWJGL 2 window layout", e);
        }
    }
}
