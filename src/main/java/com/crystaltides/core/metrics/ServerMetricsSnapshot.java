package com.crystaltides.core.metrics;

import java.util.List;

/**
 * Server state read on the main thread. The exporter only formats the latest snapshot, so a
 * scrape never calls the Bukkit API from the HTTP thread.
 */
public record ServerMetricsSnapshot(
        double tps,
        double msptAverage,
        int onlinePlayers,
        int maxPlayers,
        List<WorldStats> worlds,
        long heapUsedBytes,
        long heapMaxBytes,
        long capturedAtMillis) {

    public ServerMetricsSnapshot {
        worlds = List.copyOf(worlds);
    }

    public record WorldStats(String name, int loadedChunks, int entities) {
    }
}
