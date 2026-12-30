package com.gtnewhorizons.horizonqa.live.profile;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;

/** Optional HotSpot extension. Never enable tracking or fail when the extension is absent. */
final class AllocationCounter {

    private static final ThreadMXBean BEAN = ManagementFactory.getThreadMXBean();

    private AllocationCounter() {}

    static Long read() {
        return read(BEAN);
    }

    static Long read(ThreadMXBean bean) {
        try {
            if (!(bean instanceof com.sun.management.ThreadMXBean sun)) return null;
            if (!sun.isThreadAllocatedMemorySupported() || !sun.isThreadAllocatedMemoryEnabled()) return null;
            long bytes = sun.getThreadAllocatedBytes(
                Thread.currentThread()
                    .getId());
            return bytes < 0 ? null : bytes;
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }
}
