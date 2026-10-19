package com.crystaltides.core.metrics;

import com.crystaltides.core.metrics.ServerMetricsSnapshot.WorldStats;

import java.util.function.ToIntFunction;

/** Renders a snapshot in the Prometheus text exposition format (version 0.0.4). */
public final class PrometheusFormatter {

    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private PrometheusFormatter() {
    }

    public static String format(ServerMetricsSnapshot snapshot, long nowMillis) {
        StringBuilder out = new StringBuilder(1024);
        gauge(out, "crystaltides_tps", "Ticks per second, 1 minute average.", snapshot.tps());
        gauge(out, "crystaltides_mspt_milliseconds", "Average milliseconds per tick.", snapshot.msptAverage());
        gauge(out, "crystaltides_players_online", "Players online.", snapshot.onlinePlayers());
        gauge(out, "crystaltides_players_max", "Player slots.", snapshot.maxPlayers());
        perWorld(out, "crystaltides_world_loaded_chunks", "Loaded chunks per world.", snapshot,
                WorldStats::loadedChunks);
        perWorld(out, "crystaltides_world_entities", "Entities per world.", snapshot, WorldStats::entities);
        gauge(out, "crystaltides_jvm_heap_used_bytes", "JVM heap in use.", snapshot.heapUsedBytes());
        gauge(out, "crystaltides_jvm_heap_max_bytes", "JVM heap limit (-1 when undefined).", snapshot.heapMaxBytes());
        gauge(out, "crystaltides_snapshot_age_seconds",
                "Seconds since the main thread last refreshed these values; it keeps growing while the server is frozen.",
                (nowMillis - snapshot.capturedAtMillis()) / 1000.0);
        return out.toString();
    }

    static String escapeLabel(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static void header(StringBuilder out, String name, String help) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(" gauge\n");
    }

    private static void gauge(StringBuilder out, String name, String help, double value) {
        header(out, name, help);
        out.append(name).append(' ').append(value).append('\n');
    }

    private static void gauge(StringBuilder out, String name, String help, long value) {
        header(out, name, help);
        out.append(name).append(' ').append(value).append('\n');
    }

    private static void perWorld(StringBuilder out, String name, String help, ServerMetricsSnapshot snapshot,
            ToIntFunction<WorldStats> value) {
        header(out, name, help);
        for (WorldStats world : snapshot.worlds()) {
            out.append(name).append("{world=\"").append(escapeLabel(world.name())).append("\"} ")
                    .append(value.applyAsInt(world)).append('\n');
        }
    }
}
