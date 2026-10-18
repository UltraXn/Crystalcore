package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.api.CrystalModule;
import com.crystaltides.core.network.CrystalWebSocketServer;

import java.util.Locale;
import java.util.Set;

public class WebSocketModule extends CrystalModule {

    private static final Set<String> INSECURE_PLACEHOLDERS = Set.of(
        "changeme",
        "change_me",
        "change_me_to_something_secure",
        "password",
        "secret",
        "default",
        "admin"
    );

    private CrystalWebSocketServer server;

    public WebSocketModule(CrystalCore plugin) {
        super(plugin, "WebSocket");
    }

    @Override
    public void onEnable() {
        int port = plugin.getConfig().getInt("websocket.port", 8887);
        String envSecret = System.getenv("WEBSOCKET_SECRET_TOKEN");
        String secret = (envSecret != null && !envSecret.isBlank())
                ? envSecret.trim()
                : plugin.getConfig().getString("websocket.secret-token", "").trim();

        if (secret.isBlank() || INSECURE_PLACEHOLDERS.contains(secret.toLowerCase(Locale.ROOT))) {
            plugin.getLogger().severe("§c[SECURITY] WebSocket secret-token is unset or uses an insecure placeholder! "
                    + "Refusing to start inbound WebSocket server on port " + port + ". Set a strong secret in config.yml or WEBSOCKET_SECRET_TOKEN.");
            return;
        }

        try {
            server = new CrystalWebSocketServer(plugin, port, secret);
            server.start();
        } catch (Exception e) {
            plugin.getLogger().severe("§cFailed to start inbound WebSocket server on port " + port + ": " + e.getMessage());
            return;
        }

        super.onEnable();
    }

    @Override
    public void onDisable() {
        if (server != null) {
            try {
                server.stop();
                plugin.getLogger().info("WebSocket Server stopped.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                plugin.getSLF4JLogger().error("Error al detener el servidor WebSocket", e);
            }
        }
        super.onDisable();
    }

    public CrystalWebSocketServer getServer() {
        return server;
    }
}
