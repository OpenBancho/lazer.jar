package com.osuserverlist.lazer.handlers.system;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.LinkedHashMap;
import java.util.Map;

/** What this process is using right now, under the names bancho.jar uses for the same numbers. */
public final class SystemStats {

    private SystemStats() {
    }

    public static Map<String, Object> read() {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("java_version", System.getProperty("java.version"));
        stats.put("uptime_ms", ManagementFactory.getRuntimeMXBean().getUptime());
        stats.put("heap_used", heap.getUsed());
        stats.put("heap_committed", heap.getCommitted());
        stats.put("heap_max", heap.getMax());
        stats.put("threads", ManagementFactory.getThreadMXBean().getThreadCount());
        // Below zero while the JVM has no reading yet.
        stats.put("cpu_process", os.getProcessCpuLoad());
        return stats;
    }
}
