package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MetricsModuleTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef";

    private final YamlConfiguration config = new YamlConfiguration();
    private CrystalCore plugin;
    private Server server;
    private BukkitScheduler scheduler;
    private BukkitTask task;

    @BeforeEach
    void setUp() {
        plugin = mock(CrystalCore.class);
        server = mock(Server.class);
        scheduler = mock(BukkitScheduler.class);
        task = mock(BukkitTask.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("MetricsModuleTest"));
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        when(scheduler.runTaskTimer(any(Plugin.class), any(Runnable.class), anyLong(), anyLong())).thenReturn(task);
    }

    @Test
    @DisplayName("Apagado por defecto: sin metrics.enabled no abre puerto ni programa tareas")
    void testDisabledByDefault() {
        MetricsModule module = new MetricsModule(plugin);
        module.onEnable();

        assertFalse(module.isEnabled());
        verify(scheduler, never()).runTaskTimer(any(Plugin.class), any(Runnable.class), anyLong(), anyLong());
    }

    @Test
    @DisplayName("Activado con un token corto se niega a arrancar")
    void testRefusesShortToken() {
        config.set("metrics.enabled", true);
        config.set("metrics.token", "corto");
        MetricsModule module = new MetricsModule(plugin);
        module.onEnable();

        assertFalse(module.isEnabled());
        verify(scheduler, never()).runTaskTimer(any(Plugin.class), any(Runnable.class), anyLong(), anyLong());
    }

    @Test
    @DisplayName("Con token válido sirve lo que el hilo principal capturó y libera el puerto al desactivarse")
    void testServesCapturedSnapshot() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        config.set("metrics.enabled", true);
        config.set("metrics.token", TOKEN);
        config.set("metrics.port", port);
        World world = mock(World.class);
        when(world.getName()).thenReturn("world");
        when(world.getChunkCount()).thenReturn(321);
        when(world.getEntityCount()).thenReturn(45);
        when(server.getWorlds()).thenReturn(List.of(world));
        when(server.getTPS()).thenReturn(new double[] {19.5, 19.8, 19.9});
        when(server.getAverageTickTime()).thenReturn(11.25);
        doReturn(List.of()).when(server).getOnlinePlayers();
        when(server.getMaxPlayers()).thenReturn(50);

        MetricsModule module = new MetricsModule(plugin);
        module.onEnable();
        assertTrue(module.isEnabled());

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics"))
                .header("Authorization", "Bearer " + TOKEN).build();
        assertEquals(503, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(),
                "sin snapshot todavía");

        ArgumentCaptor<Runnable> captureTask = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTaskTimer(eq(plugin), captureTask.capture(), eq(1L), eq(100L));
        captureTask.getValue().run();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("crystaltides_tps 19.5\n"));
        assertTrue(response.body().contains("crystaltides_mspt_milliseconds 11.25\n"));
        assertTrue(response.body().contains("crystaltides_players_online 0\n"));
        assertTrue(response.body().contains("crystaltides_world_loaded_chunks{world=\"world\"} 321\n"));
        assertTrue(response.body().contains("crystaltides_world_entities{world=\"world\"} 45\n"));

        module.onDisable();
        verify(task).cancel();
        try (ServerSocket rebind = new ServerSocket(port)) {
            assertEquals(port, rebind.getLocalPort(), "el puerto queda libre tras onDisable");
        }
    }
}
