package com.gtnewhorizons.horizonqa.live.reload;

import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;

import org.objectweb.asm.ClassReader;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;

/** Only the system loader's copy of the agent receives Instrumentation from premain. */
public final class AgentBridge {

    private static final Class<?> AGENT = loadAgent();

    private AgentBridge() {}

    private static Class<?> loadAgent() {
        try {
            return ClassLoader.getSystemClassLoader()
                .loadClass("com.gtnewhorizons.horizonqa.live.agent.LiveAgent");
        } catch (ClassNotFoundException absent) {
            return null;
        }
    }

    public static boolean isAttached() {
        return AGENT != null && (boolean) invoke("isAttached");
    }

    public static boolean isRedefineClassesSupported() {
        return AGENT != null && (boolean) invoke("isRedefineClassesSupported");
    }

    public static boolean isEnhancedRedefinitionEnabled() {
        try {
            HotSpotDiagnosticMXBean bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            if (bean == null) return false;
            VMOption option = bean.getVMOption("AllowEnhancedClassRedefinition");
            return option != null && Boolean.parseBoolean(option.getValue());
        } catch (IllegalArgumentException | UnsupportedOperationException | LinkageError unavailable) {
            return false;
        }
    }

    public static void watch(String binaryName) {
        if (AGENT != null) {
            invoke("watch", binaryName);
        }
    }

    public static byte[] definedBytes(String binaryName) {
        return AGENT == null ? null : (byte[]) invoke("definedBytes", binaryName);
    }

    public static void checkName(String name, byte[] bytes) {
        // JBR 17 can crash during enhanced redefinition if the replacement names another class
        String replacement = new ClassReader(bytes).getClassName()
            .replace('/', '.');
        if (!replacement.equals(name)) {
            throw new IllegalArgumentException("Cannot redefine " + name + " with " + replacement);
        }
    }

    public static void redefine(Map<Class<?>, byte[]> batch) {
        if (!isAttached()) {
            throw new IllegalStateException("Live agent is not attached");
        }
        Class<?>[] classes = new Class<?>[batch.size()];
        byte[][] bytecodes = new byte[batch.size()][];
        int i = 0;
        for (Map.Entry<Class<?>, byte[]> entry : batch.entrySet()) {
            classes[i] = entry.getKey();
            bytecodes[i] = entry.getValue();
            checkName(classes[i].getName(), bytecodes[i]);
            i++;
        }
        invoke("redefine", classes, bytecodes);
    }

    private static Object invoke(String method, Object... args) {
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i].getClass();
        }
        try {
            return AGENT.getMethod(method, types)
                .invoke(null, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Live agent failed to " + method, cause);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot invoke live agent method " + method, e);
        }
    }
}
