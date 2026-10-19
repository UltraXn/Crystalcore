package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.api.CrystalModule;
import com.crystaltides.core.metrics.MetricsEndpoint;
import com.crystaltides.core.metrics.PrometheusFormatter;
import com.crystaltides.core.metrics.ServerMetricsSnapshot;
import com.crystaltides.core.metrics.ServerMetricsSnapshot.WorldStats;
import org.bukkit.Server;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Prometheus exporter (experimental, off by default). It listens on loopback and Prometheus reads it
 * through the frp tunnel; the values are captured on the main thread every 5 seconds.
 */
public class MetricsModule extends CrystalModule {

    static final int MIN_TOKEN_LENGTH = 32;
    private static final long SNAPSHOT_PERIOD_TICKS = 100L;

    private final AtomicReference<ServerMetricsSnapshot> latest = new AtomicReference<>();
    private MetricsEndpoint endpoint;
    private BukkitTask snapshotTask;

    public MetricsModule(CrystalCore plugin) {
        super(plugin, "Metrics");
    }

    @Override
    public void onEnable() {
        if (!plugin.getConfig().getBoolean("metrics.enabled", false)) {
            return;
        }
        String envToken = System.getenv("METRICS_BEARER_TOKEN");
        String token = (envToken != null && !envToken.isBlank())
                ? envToken.trim()
                : plugin.getConfig().getString("metrics.token", "").trim();
        if (token.length() < MIN_TOKEN_LENGTH) {
            plugin.getLogger().severe("[SECURITY] metrics.token is unset or shorter than " + MIN_TOKEN_LENGTH
                    + " characters: refusing to start the Prometheus exporter. Set metrics.token or METRICS_BEARER_TOKEN.");
            return;
        }

        String host = plugin.getConfig().getString("metrics.bind-address", "127.0.0.1");
        int port = plugin.getConfig().getInt("metrics.port", 9225);
        try {
            endpoint = new MetricsEndpoint(new InetSocketAddress(host, port), token, this::render);
            endpoint.start();
        } catch (IOException e) {
            plugin.getLogger().severe("Failed to start the Prometheus exporter on " + host + ":" + port + ": " + e.getMessage());
            endpoint = null;
            return;
        }
        snapshotTask = plugin.getServer().getScheduler()
                .runTaskTimer(plugin, () -> latest.set(capture()), 1L, SNAPSHOT_PERIOD_TICKS);
        super.onEnable();
    }

    @Override
    public void onDisable() {
        if (snapshotTask != null) {
            snapshotTask.cancel();
            snapshotTask = null;
        }
        if (endpoint != null) {
            endpoint.stop();
            endpoint = null;
        }
        latest.set(null);
        super.onDisable();
    }

    private String render() {
        ServerMetricsSnapshot snapshot = latest.get();
        return snapshot == null ? null : PrometheusFormatter.format(snapshot, System.currentTimeMillis());
    }

    private ServerMetricsSnapshot capture() {
        Server server = plugin.getServer();
        List<WorldStats> worlds = server.getWorlds().stream()
                .map(world -> new WorldStats(world.getName(), world.getChunkCount(), world.getEntityCount()))
                .toList();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        return new ServerMetricsSnapshot(server.getTPS()[0], server.getAverageTickTime(),
                server.getOnlinePlayers().size(), server.getMaxPlayers(), worlds,
                heap.getUsed(), heap.getMax(), System.currentTimeMillis());
    }
}
