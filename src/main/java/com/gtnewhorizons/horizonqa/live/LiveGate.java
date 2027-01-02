package com.gtnewhorizons.horizonqa.live;

import net.minecraft.server.MinecraftServer;

import com.gtnewhorizons.horizonqa.HorizonQAProperties;

/** The server tick path touches no session infrastructure unless live mode was requested. */
public final class LiveGate {

    private static volatile LiveSession activeSession;

    private LiveGate() {}

    static synchronized void attach(LiveSession session) {
        if (activeSession != null) throw new IllegalStateException("Live session already active");
        activeSession = session;
    }

    public static boolean beforeTick(MinecraftServer server) {
        LiveSession session = activeSession;
        return session == null || session.beforeServerTick(server);
    }

    /** Requests a pause from the server test thread. Ordinary runs have no gate to pause. */
    public static void requestBreakpoint(String reason) {
        LiveSession session = activeSession;
        if (session != null) session.requestBreakpoint(reason);
    }

    /** Client scenario clocks stop while the server is parked between ticks. */
    public static boolean isPaused() {
        LiveSession session = activeSession;
        return session != null && session.isPaused();
    }

    /** True only while paused with an open interactive Live scenario. */
    public static boolean isInteractivePaused() {
        LiveSession session = activeSession;
        return session != null && session.isInteractivePaused();
    }

    /** Counts completed ticks, including ticks without an active test runner. */
    public static void onServerTickEnd() {
        LiveSession session = activeSession;
        if (session != null) session.onServerTickEnd();
    }

    /** Number of distinct classes redefined since live startup, or zero in ordinary runs. */
    public static int redefinedClassCount() {
        LiveSession session = activeSession;
        return session == null ? 0 : session.redefinedClassCount();
    }

    public static int limit(int requestedMultiplier) {
        LiveSession session = activeSession;
        return session == null ? requestedMultiplier : session.limitTickMultiplier(requestedMultiplier);
    }

    public static synchronized void shutdown(String reason, String message) {
        LiveSession session = activeSession;
        if (session == null) {
            if (("startup-failed".equals(reason) || "crash".equals(reason)) && HorizonQAProperties.isLiveMode()) {
                LiveSession.closeBeforeStartup(reason, message);
            }
            return;
        }
        if (!session.requestShutdown(reason, message)) return;
        activeSession = null;
        session.close();
    }
}
