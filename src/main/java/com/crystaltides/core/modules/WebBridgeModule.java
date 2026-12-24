package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.api.CrystalModule;
import com.crystaltides.core.bridge.WebCommandPolicy;
import com.crystaltides.core.profile.CrystalProfile;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

import java.net.URI;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

public class WebBridgeModule extends CrystalModule implements CommandExecutor {

    private static final SecureRandom LINK_RANDOM = new SecureRandom();
    private DatabaseModule databaseModule;
    private ProfileModule profileModule;
    private volatile WebSocketClient wsClient;
    private volatile WebCommandPolicy commandPolicy;
    private BukkitTask cleanupTask;
    private BukkitTask commandQueueTask;
    private volatile BukkitTask reconnectTask;
    private final Set<Integer> inFlightCommands = ConcurrentHashMap.newKeySet();

    public WebBridgeModule(CrystalCore plugin) {
        super(plugin, "WebBridge");
    }

    @Override
    public void onEnable() {
        super.onEnable();
        this.databaseModule = plugin.getModuleManager().getModule(DatabaseModule.class);
        this.profileModule = plugin.getModuleManager().getModule(ProfileModule.class);
        String commandSecret = System.getenv("WEBBRIDGE_COMMAND_SECRET");
        if (commandSecret == null || commandSecret.isEmpty()) {
            commandSecret = plugin.getConfig().getString("webbridge.command-hmac-secret", "");
        }
        commandPolicy = new WebCommandPolicy(
                Set.copyOf(plugin.getConfig().getStringList("webbridge.command-allowlist")), commandSecret);

        plugin.getCommand("link").setExecutor(this);
        plugin.getCommand("unlink").setExecutor(this);

        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new CrystalCoreExpansion(plugin).register();
        }

        startCleanupTask();
        startCommandQueueTask();
        connectWebSocket();
    }

    @Override
    public void onDisable() {
        // Flip enabled=false first so WebSocket onClose does not schedule a reconnect during reload.
        super.onDisable();
        if (cleanupTask != null) {
            cleanupTask.cancel();
            cleanupTask = null;
        }
        if (commandQueueTask != null) {
            commandQueueTask.cancel();
            commandQueueTask = null;
        }
        BukkitTask pendingReconnect = reconnectTask;
        if (pendingReconnect != null) {
            pendingReconnect.cancel();
            reconnectTask = null;
        }
        WebSocketClient client = wsClient;
        wsClient = null;
        if (client != null) {
            client.close();
        }
        inFlightCommands.clear();
    }

    private void connectWebSocket() {
        try {
            // Default to local dev server, should be configurable
            String wsUrl = plugin.getConfig().getString("websocket-url", "ws://localhost:3001");
            URI uri = new URI(wsUrl);

            // The web-server only accepts the bridge with this token (BRIDGE_WS_TOKEN there).
            // Without it, commands still arrive through the 10-second queue poll.
            String wsToken = plugin.getConfig().getString("websocket-token", "");
            if (wsToken.isEmpty()) {
                plugin.getLogger().warning("websocket-token is empty: Web Bridge will rely on queue polling only.");
                return;
            }
            Map<String, String> headers = Map.of("Authorization", "Bearer " + wsToken);

            wsClient = new WebSocketClient(uri, headers) {
                @Override
                public void onOpen(ServerHandshake handshakedata) {
                    plugin.getLogger().info("✅ Connected to Web Bridge via WebSocket!");
                    this.send("ping"); // Handshake/Auth could go here
                }

                @Override
                public void onMessage(String message) {
                    // Check for command refresh signal
                    if (message.contains("REFRESH_COMMANDS")) {
                        // Use main thread scheduler to ensure sync if needed,
                        // though checkForCommands runs async DB queries.
                        // We run it async immediately.
                        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> checkForCommands());
                    } else if ("pong".equals(message)) {
                        plugin.getLogger().fine(() -> "WebSocket heartbeat acknowledged (pong)");
                    }
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    plugin.getLogger().warning(() -> "❌ WebSocket closed: " + reason);
                    if (!isEnabled() || !plugin.isEnabled()) {
                        return;
                    }
                    // Simple reconnect logic with delay
                    reconnectTask = new BukkitRunnable() {
                        @Override
                        public void run() {
                            if (isEnabled() && plugin.isEnabled()) {
                                connectWebSocket();
                            }
                        }
                    }.runTaskLater(plugin, 100L); // 5 seconds
                }

                @Override
                public void onError(Exception ex) {
                    plugin.getLogger().warning("WebSocket Error: " + ex.getMessage());
                }
            };

            wsClient.connect();
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to connect WebSocket", e);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player)) {
            sender.sendMessage("§cSolo jugadores.");
            return true;
        }

        Player player = (Player) sender;
        if (command.getName().equalsIgnoreCase("link")) {
            if (args.length == 1) {
                handleLinkCode(player, args[0]);
            } else {
                handleLinkRequest(player);
            }
            return true;
        }

        if (command.getName().equalsIgnoreCase("unlink")) {
            handleUnlink(player);
            return true;
        }
        return false;
    }

    private void refreshProfiles() {
        ProfileModule pm = profileModule != null ? profileModule : plugin.getModuleManager().getModule(ProfileModule.class);
        if (pm != null && pm.isEnabled()) pm.refreshLinks();
    }

    private record LinkResult(boolean linked, String message) {}

    private void handleLinkCode(Player player, String code) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                LinkResult result = new LinkedBalance(databaseModule::getConnection)
                        .transaction(conn -> redeemLinkCode(conn, player, code));
                if (result.linked()) refreshProfiles();
                player.sendMessage(result.message());
            } catch (SQLException | ArithmeticException e) {
                player.sendMessage("§cError de base de datos durante el enlace.");
                plugin.getLogger().log(Level.WARNING, "Error durante enlace de cuenta para " + player.getName(), e);
            }
        });
    }

    private LinkResult redeemLinkCode(Connection conn, Player player, String code) throws SQLException {
        String source;
        String sourceId;
        try (PreparedStatement stmt = conn
                .prepareStatement("SELECT source, source_id, expires_at FROM universal_links WHERE code = ? FOR UPDATE")) {
            stmt.setString(1, code.toUpperCase(Locale.ROOT));
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) return new LinkResult(false, "§cCódigo inválido.");
                if (System.currentTimeMillis() > rs.getLong("expires_at")) {
                    return new LinkResult(false, "§cCódigo expirado.");
                }
                source = rs.getString("source");
                sourceId = rs.getString("source_id");
            }
        }
        if (sourceId == null || !(SOURCE_WEB.equalsIgnoreCase(source) || SOURCE_DISCORD.equalsIgnoreCase(source))) {
            return new LinkResult(false, "§cCódigo inválido.");
        }

        if (SOURCE_WEB.equalsIgnoreCase(source)) {
            LinkedBalance.linkWeb(conn, sourceId, player.getUniqueId().toString(), player.getName());
        } else {
            linkDiscord(conn, sourceId, player.getUniqueId().toString(), player.getName());
        }
        cleanUpAfterLink(conn, code);
        return new LinkResult(true, "§a¡Cuenta vinculada con " + source + " exitosamente!");
    }

    private static final String SOURCE_DISCORD = "discord";
    private static final String SOURCE_WEB = "web";

    private void linkDiscord(Connection conn, String discordId, String uuidStr, String playerName) throws SQLException {
        try (PreparedStatement clean = conn.prepareStatement(
                "UPDATE linked_accounts SET discord_id = NULL, discord_tag = NULL WHERE discord_id = ?")) {
            clean.setString(1, discordId);
            clean.executeUpdate();
        }
        try (PreparedStatement clean = conn.prepareStatement(
                "UPDATE linked_accounts SET discord_id = NULL, discord_tag = NULL WHERE minecraft_uuid = ?")) {
            clean.setString(1, uuidStr);
            clean.executeUpdate();
        }
        try (PreparedStatement insert = conn.prepareStatement(
                "INSERT INTO linked_accounts (minecraft_uuid, minecraft_name, discord_id) VALUES (?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE minecraft_name = ?, discord_id = ?")) {
            insert.setString(1, uuidStr);
            insert.setString(2, playerName);
            insert.setString(3, discordId);
            insert.setString(4, playerName);
            insert.setString(5, discordId);
            insert.executeUpdate();
        }
    }

    private void cleanUpAfterLink(Connection conn, String code) throws SQLException {
        try (PreparedStatement cleanupEmpty = conn.prepareStatement(
                "DELETE FROM linked_accounts WHERE minecraft_uuid IS NULL AND discord_id IS NULL AND web_user_id IS NULL")) {
            cleanupEmpty.executeUpdate();
        }

        try (PreparedStatement cleanupCode = conn
                .prepareStatement("DELETE FROM universal_links WHERE code = ?")) {
            cleanupCode.setString(1, code.toUpperCase(Locale.ROOT));
            cleanupCode.executeUpdate();
        }
    }

    private void handleLinkRequest(Player player) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
            StringBuilder code = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                code.append(chars.charAt(LINK_RANDOM.nextInt(chars.length())));
            }

            long expiresAt = System.currentTimeMillis() + (15 * 60 * 1000); // 15 min

            try (Connection conn = databaseModule.getConnection();
                    PreparedStatement stmt = conn.prepareStatement(
                            "INSERT INTO universal_links (code, source, source_id, player_name, expires_at) VALUES (?, ?, ?, ?, ?)")) {
                stmt.setString(1, code.toString());
                stmt.setString(2, "minecraft");
                stmt.setString(3, player.getUniqueId().toString());
                stmt.setString(4, player.getName());
                stmt.setLong(5, expiresAt);
                stmt.executeUpdate();

                String codeStr = code.toString();
                Component message = Component.text("[CrystalCore] ", NamedTextColor.AQUA)
                        .append(Component.text("Tu código de vinculación es: ", NamedTextColor.GRAY))
                        .append(Component.text(codeStr, NamedTextColor.YELLOW, TextDecoration.BOLD)
                                .clickEvent(ClickEvent.copyToClipboard(codeStr))
                                .hoverEvent(HoverEvent.showText(
                                        Component.text("¡Haz clic para copiar el código!", NamedTextColor.GREEN))));

                player.sendMessage(message);
                player.sendMessage(Component.text("Úsalo en Discord (/link) o en la Web para conectar tus cuentas.",
                        NamedTextColor.GRAY));
                player.sendMessage(Component.text("(Expira en 15 minutos)", NamedTextColor.DARK_GRAY));
            } catch (SQLException e) {
                player.sendMessage("§cError al generar código de vinculación.");
                plugin.getLogger().log(Level.WARNING, "Error generando código de vinculación", e);
            }
        });
    }

    private void handleUnlink(Player player) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> performUnlink(player));
    }

    private void performUnlink(Player player) {
        try {
            if (new LinkedBalance(databaseModule::getConnection).unlink(player.getUniqueId())) {
                refreshProfiles();
                player.sendMessage("§aCuenta desvinculada.");
            } else {
                player.sendMessage("§cNo tienes una cuenta vinculada.");
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Error al desvincular cuenta", e);
        }
    }

    private void startCleanupTask() {
        long interval = 20L * 60 * 30; // 30 minutes
        cleanupTask = new BukkitRunnable() {
            @Override
            public void run() {
                try (Connection conn = databaseModule.getConnection();
                        PreparedStatement stmt = conn
                                .prepareStatement("DELETE FROM universal_links WHERE expires_at < ?")) {
                    stmt.setLong(1, System.currentTimeMillis());
                    stmt.executeUpdate();
                } catch (SQLException ignored) {
                    // Ignore if db is closing during shutdown
                }
            }
        }.runTaskTimerAsynchronously(plugin, interval, interval);
    }

    private void startCommandQueueTask() {
        // Reduced polling frequency significantly since we use WebSockets (Backup
        // polling)
        // 200 ticks = 10 seconds (vs 2s before)
        commandQueueTask = new BukkitRunnable() {
            @Override
            public void run() {
                checkForCommands();
            }
        }.runTaskTimerAsynchronously(plugin, 100L, 200L);
    }

    void checkForCommands() {
        if (databaseModule == null || !isEnabled()) {
            return;
        }
        try (Connection conn = databaseModule.getConnection();
                PreparedStatement psSelection = conn.prepareStatement(
                        "SELECT id, command FROM web_pending_commands WHERE executed = FALSE ORDER BY created_at ASC LIMIT 5");
                ResultSet rs = psSelection.executeQuery()) {

            while (rs.next()) {
                int id = rs.getInt("id");
                var command = commandPolicy.authorize(rs.getString("command"));
                if (command.isEmpty()) {
                    if (claimCommand(conn, id)) {
                        plugin.getLogger().warning("Rejected web queue entry #" + id);
                    }
                    continue;
                }
                if (!inFlightCommands.add(id)) {
                    continue;
                }
                String acceptedCommand = command.get();
                try {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!isEnabled()) {
                            inFlightCommands.remove(id);
                            return;
                        }
                        try {
                            if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), acceptedCommand)) {
                                plugin.getLogger().warning("Unable to dispatch web queue entry #" + id);
                            }
                        } catch (RuntimeException exception) {
                            plugin.getLogger().warning("Dispatch failed for web queue entry #" + id
                                    + " (" + exception.getClass().getSimpleName() + ")");
                        }
                        markExecuted(id);
                    });
                } catch (IllegalPluginAccessException e) {
                    inFlightCommands.remove(id);
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Error querying command queue", e);
        }
    }

    private void markExecuted(int id) {
        Runnable persist = () -> {
            try (Connection conn = databaseModule.getConnection()) {
                claimCommand(conn, id);
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING, "Failed to mark web queue entry #" + id + " as executed", e);
            } finally {
                inFlightCommands.remove(id);
            }
        };
        try {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, persist);
        } catch (IllegalPluginAccessException e) {
            persist.run();
        }
    }

    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        final Player player = event.getPlayer();
        final String playerName = player.getName();
        final String messageText = event.getMessage();

        String skinName = playerName;
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                // 1. Check for custom texture URL (Skindex / MineSkin / custom URLs)
                String textureUrl = me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(player, "%skinrestorer_skin_url%");
                if (textureUrl != null && !textureUrl.isEmpty() && !textureUrl.startsWith("%")) {
                    int lastSlash = textureUrl.lastIndexOf('/');
                    if (lastSlash != -1 && lastSlash < textureUrl.length() - 1) {
                        skinName = textureUrl.substring(lastSlash + 1);
                    }
                } else {
                    // 2. Fallback to skin name
                    String parsed = me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(player, "%skinrestorer_skin%");
                    if (parsed != null && !parsed.isEmpty() && !parsed.startsWith("%")) {
                        skinName = parsed;
                    }
                }
            } catch (Exception ignored) {
                // Fallback to playerName if PAPI/SkinRestorer is unavailable
            }
        }

        final String avatarSkin = skinName;

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () ->
            sendChatToDiscordBridge(playerName, avatarSkin, messageText)
        );
    }

    private void sendChatToDiscordBridge(String playerName, String avatarSkin, String messageText) {
        String webhookUrl = plugin.getConfig().getString("discord-chat-webhook-url", "");
        String bridgeUrl = plugin.getConfig().getString("discord-bridge-url", "http://localhost:3002/chat/bridge");

        String jsonPayload;
        String targetUrl;

        if (webhookUrl != null && !webhookUrl.trim().isEmpty()) {
            targetUrl = webhookUrl.trim();
            jsonPayload = String.format(
                "{\"username\": \"%s\", \"avatar_url\": \"https://mc-heads.net/avatar/%s\", \"content\": \"%s\"}",
                escapeJson(playerName),
                escapeJson(avatarSkin),
                escapeJson(messageText)
            );
        } else {
            targetUrl = bridgeUrl;
            jsonPayload = String.format(
                "{\"username\": \"%s\", \"message\": \"%s\"}",
                escapeJson(playerName),
                escapeJson(messageText)
            );
        }

        try {
            URL url = new java.net.URI(targetUrl).toURL();
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; utf-8");
            conn.setRequestProperty("User-Agent", "CrystalCore-Minecraft");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setDoOutput(true);

            try (OutputStream os = conn.getOutputStream()) {
                byte[] input = jsonPayload.getBytes(StandardCharsets.UTF_8);
                os.write(input, 0, input.length);
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                plugin.getLogger().warning(() -> "Failed to send chat bridge payload: HTTP " + code);
            }
        } catch (Exception e) {
            plugin.getLogger().warning(() -> "Error forwarding chat to Discord: " + e.getMessage());
        }
    }

    private String escapeJson(String input) {
        if (input == null) return "";
        return input.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\b", "\\b")
                    .replace("\f", "\\f")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t");
    }

    private boolean claimCommand(Connection conn, int id) throws SQLException {
        try (PreparedStatement psClaim = conn.prepareStatement(
                "UPDATE web_pending_commands SET executed = TRUE, executed_at = CURRENT_TIMESTAMP WHERE id = ? AND executed = FALSE")) {
            psClaim.setInt(1, id);
            return psClaim.executeUpdate() == 1;
        }
    }

    // Inner class for PAPI
    public static class CrystalCoreExpansion extends me.clip.placeholderapi.expansion.PlaceholderExpansion {
        private final CrystalCore plugin;

        public CrystalCoreExpansion(CrystalCore plugin) {
            this.plugin = plugin;
        }

        @Override
        public String getIdentifier() {
            return "crystalcore";
        }

        @Override
        public String getAuthor() {
            return "UltraXn";
        }

        @Override
        public String getVersion() {
            return "1.0";
        }

        @Override
        public boolean persist() {
            return true;
        }

        @Override
        public String onPlaceholderRequest(Player player, String identifier) {
            if (player == null)
                return "";
            if ("status".equals(identifier)) {
                ProfileModule pm = plugin.getModuleManager().getModule(ProfileModule.class);
                if (pm != null) {
                    CrystalProfile profile = pm.getProfile(player.getUniqueId());
                    if (profile != null)
                        return profile.isLinked() ? "§aLinked" : "§cUnlinked";
                }
                return "§cLoading";
            }
            return null;
        }
    }
}
