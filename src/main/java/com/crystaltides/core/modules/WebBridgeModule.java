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
import org.bukkit.scheduler.BukkitRunnable;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

import java.net.URI;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.scheduler.BukkitTask;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

public class WebBridgeModule extends CrystalModule implements CommandExecutor {

    private static final SecureRandom LINK_RANDOM = new SecureRandom();
    private DatabaseModule databaseModule;
    private ProfileModule profileModule;
    private WebSocketClient wsClient;
    private BukkitTask reconnectTask;
    private final AtomicBoolean isProcessingQueue = new AtomicBoolean(false);
    private volatile boolean shuttingDown = false;
    private volatile WebCommandPolicy commandPolicy;

    public WebBridgeModule(CrystalCore plugin) {
        super(plugin, "WebBridge");
    }

    @Override
    public void onEnable() {
        this.shuttingDown = false;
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
        this.shuttingDown = true;
        if (reconnectTask != null) {
            reconnectTask.cancel();
            reconnectTask = null;
        }
        if (wsClient != null) {
            wsClient.close();
        }
        super.onDisable();
    }

    private static final Set<String> INSECURE_TOKENS = Set.of(
        "changeme",
        "change_me",
        "change_me_to_something_secure",
        "password",
        "secret",
        "default"
    );

    private String resolveWebSocketToken() {
        String envToken = System.getenv("BRIDGE_WS_TOKEN");
        if (envToken != null && !envToken.isBlank()) {
            String trimmed = envToken.trim();
            if (!INSECURE_TOKENS.contains(trimmed.toLowerCase(Locale.ROOT))) {
                return trimmed;
            }
        }
        String configuredToken = plugin.getConfig().getString("websocket-token", "").trim();
        if (!configuredToken.isEmpty() && !INSECURE_TOKENS.contains(configuredToken.toLowerCase(Locale.ROOT))) {
            return configuredToken;
        }
        return "";
    }

    private void scheduleReconnect() {
        if (shuttingDown || !plugin.isEnabled()) {
            return;
        }
        if (reconnectTask != null) {
            reconnectTask.cancel();
        }
        reconnectTask = new BukkitRunnable() {
            @Override
            public void run() {
                reconnectTask = null;
                if (!shuttingDown && plugin.isEnabled()) {
                    connectWebSocket();
                }
            }
        }.runTaskLater(plugin, 100L);
    }

    private void connectWebSocket() {
        String wsUrl = plugin.getConfig().getString("websocket-url", "").trim();
        if (wsUrl.isEmpty()) {
            plugin.getLogger().warning(
                    "⚠️ WebBridge outbound websocket-url not configured; operating in MySQL polling mode only (fail-closed).");
            return;
        }

        URI uri;
        try {
            uri = new URI(wsUrl);
        } catch (Exception e) {
            plugin.getLogger().severe("❌ Invalid WebBridge websocket-url '" + wsUrl + "': " + e.getMessage());
            return;
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("wss") && !scheme.equalsIgnoreCase("ws"))) {
            plugin.getLogger().severe("❌ Unsupported WebBridge WebSocket scheme in url '" + wsUrl
                    + "'. Scheme must be 'wss' (or 'ws' for local testing). Refusing to connect.");
            return;
        }

        String host = uri.getHost();
        if ("ws".equalsIgnoreCase(scheme)) {
            boolean isLocal = host != null && (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1"));
            if (!isLocal) {
                plugin.getLogger().severe("❌ Insecure WebSocket connection (ws://) not permitted for remote host '" + host
                        + "' in production. Use wss://. Refusing to connect.");
                return;
            }
        }

        String wsToken = resolveWebSocketToken();
        if (wsToken.isEmpty()) {
            plugin.getLogger().warning(
                    "⚠️ WebBridge WebSocket token (BRIDGE_WS_TOKEN / websocket-token) not configured or using insecure placeholder; operating in MySQL polling mode only.");
            return;
        }

        try {
            Map<String, String> headers = Map.of("Authorization", "Bearer " + wsToken);

            wsClient = new WebSocketClient(uri, headers) {
                @Override
                public void onOpen(ServerHandshake handshakedata) {
                    plugin.getLogger().info("✅ Connected to Web Bridge via WebSocket!");
                    wsClient.send("ping");
                }

                @Override
                public void onMessage(String message) {
                    if (message != null && message.contains("REFRESH_COMMANDS")) {
                        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> checkForCommands());
                    }
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    plugin.getLogger().warning(() -> "❌ WebSocket closed (" + code + "): " + reason);
                    // Fail-closed on auth/policy rejection (HTTP 401/403 in reason or WS codes 1008/4001/4003) - do not spam reconnect
                    boolean isAuthFailure = code == 1008 || code == 4001 || code == 4003 ||
                            (reason != null && (reason.contains("401") || reason.contains("403")
                                    || reason.toLowerCase(Locale.ROOT).contains("unauthorized")));

                    if (isAuthFailure) {
                        plugin.getLogger().severe("❌ WebBridge WebSocket connection rejected by remote due to authentication/policy violation (code "
                                + code + ", reason: " + reason + "). Reconnection halted.");
                        return;
                    }
                    scheduleReconnect();
                }

                @Override
                public void onError(Exception ex) {
                    plugin.getLogger().warning(() -> "WebBridge WebSocket Error: " + ex.getMessage());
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

    private void handleLinkCode(Player player, String code) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try (Connection conn = databaseModule.getConnection()) {
                conn.setAutoCommit(false);
                String source;
                String sourceId;

                try (PreparedStatement stmt = conn
                        .prepareStatement("SELECT source, source_id, expires_at FROM universal_links WHERE code = ? FOR UPDATE")) {
                    stmt.setString(1, code.toUpperCase(Locale.ROOT));
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            if (System.currentTimeMillis() > rs.getLong("expires_at")) {
                                conn.rollback();
                                player.sendMessage("§cCódigo expirado.");
                                return;
                            }
                            source = rs.getString("source");
                            sourceId = rs.getString("source_id");
                        } else {
                            conn.rollback();
                            player.sendMessage("§cCódigo inválido.");
                            return;
                        }
                    }
                }

                if (sourceId != null && (SOURCE_WEB.equalsIgnoreCase(source) || SOURCE_DISCORD.equalsIgnoreCase(source))) {
                    processLinkAttempt(player, conn, source, sourceId, code);
                    conn.commit();
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        updateProfileOnLink(player, source, sourceId);
                        player.sendMessage("§a¡Cuenta vinculada con " + source + " exitosamente!");
                    });
                } else {
                    conn.rollback();
                    player.sendMessage("§cCódigo inválido.");
                }
            } catch (SQLException e) {
                player.sendMessage("§cError de base de datos durante el enlace.");
                plugin.getLogger().log(Level.WARNING, "Error durante enlace de cuenta para {0}", player.getName());
            }
        });
    }

    private static final String SOURCE_DISCORD = "discord";
    private static final String SOURCE_WEB = "web";

    private void processLinkAttempt(Player player, Connection conn, String source, String sourceId, String code)
            throws SQLException {

        String uuidStr = player.getUniqueId().toString();
        String playerName = player.getName();

        cleanPreviousLinks(conn, source, sourceId, uuidStr);
        executeLinkInsert(conn, source, sourceId, code, uuidStr, playerName);
    }

    private void cleanPreviousLinks(Connection conn, String source, String sourceId, String uuidStr) throws SQLException {
        if (SOURCE_DISCORD.equalsIgnoreCase(source)) {
            try (PreparedStatement clean = conn.prepareStatement(
                    "UPDATE linked_accounts SET discord_id = NULL, discord_tag = NULL WHERE discord_id = ?")) {
                clean.setString(1, sourceId);
                clean.executeUpdate();
            }
            try (PreparedStatement clean = conn.prepareStatement(
                    "UPDATE linked_accounts SET discord_id = NULL, discord_tag = NULL WHERE minecraft_uuid = ?")) {
                clean.setString(1, uuidStr);
                clean.executeUpdate();
            }
        } else if (SOURCE_WEB.equalsIgnoreCase(source)) {
            try (PreparedStatement clean = conn
                    .prepareStatement("UPDATE linked_accounts SET web_user_id = NULL WHERE web_user_id = ?")) {
                clean.setString(1, sourceId);
                clean.executeUpdate();
            }
            try (PreparedStatement clean = conn
                    .prepareStatement("UPDATE linked_accounts SET web_user_id = NULL WHERE minecraft_uuid = ?")) {
                clean.setString(1, uuidStr);
                clean.executeUpdate();
            }
        }
    }

    private String getLinkInsertQuery(String source) {
        if (SOURCE_DISCORD.equalsIgnoreCase(source)) {
            return "INSERT INTO linked_accounts (minecraft_uuid, minecraft_name, discord_id) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE minecraft_name = ?, discord_id = ?";
        }
        if (SOURCE_WEB.equalsIgnoreCase(source)) {
            return "INSERT INTO linked_accounts (minecraft_uuid, minecraft_name, web_user_id) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE minecraft_name = ?, web_user_id = ?";
        }
        return "";
    }

    private void updateProfileOnLink(Player player, String source, String sourceId) {
        ProfileModule pm = profileModule != null ? profileModule : plugin.getModuleManager().getModule(ProfileModule.class);
        if (pm == null) return;
        CrystalProfile profile = pm.getProfile(player.getUniqueId());
        if (profile == null) return;

        profile.setLinked(true);
        if (SOURCE_DISCORD.equalsIgnoreCase(source)) {
            profile.setDiscordId(sourceId);
        } else if (SOURCE_WEB.equalsIgnoreCase(source)) {
            profile.setWebUserId(sourceId);
        }
    }

    private void executeLinkInsert(Connection conn, String source, String sourceId, String code,
            String uuidStr, String playerName) throws SQLException {
        String query = getLinkInsertQuery(source);
        if (query.isEmpty()) {
            return;
        }

        try (PreparedStatement insert = conn.prepareStatement(query)) {
            insert.setString(1, uuidStr);
            insert.setString(2, playerName);
            insert.setString(3, sourceId);
            insert.setString(4, playerName);
            insert.setString(5, sourceId);
            insert.executeUpdate();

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

    private void updateProfileOnUnlink(Player player) {
        ProfileModule pm = profileModule != null ? profileModule : plugin.getModuleManager().getModule(ProfileModule.class);
        if (pm == null) return;
        CrystalProfile profile = pm.getProfile(player.getUniqueId());
        if (profile == null) return;

        profile.setLinked(false);
        profile.setDiscordId(null);
        profile.setWebUserId(null);
    }

    private void handleUnlink(Player player) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> performUnlink(player));
    }

    private void performUnlink(Player player) {
        try (Connection conn = databaseModule.getConnection();
                PreparedStatement stmt = conn
                        .prepareStatement("DELETE FROM linked_accounts WHERE minecraft_uuid = ?")) {
            stmt.setString(1, player.getUniqueId().toString());
            boolean unlinked = stmt.executeUpdate() > 0;
            if (unlinked) {
                Bukkit.getScheduler().runTask(plugin, () -> updateProfileOnUnlink(player));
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
        trackTask(new BukkitRunnable() {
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
        }.runTaskTimerAsynchronously(plugin, interval, interval));
    }

    private void startCommandQueueTask() {
        // Reduced polling frequency significantly since we use WebSockets (Backup
        // polling)
        // 200 ticks = 10 seconds (vs 2s before)
        trackTask(new BukkitRunnable() {
            @Override
            public void run() {
                checkForCommands();
            }
        }.runTaskTimerAsynchronously(plugin, 100L, 200L));
    }

    private boolean claimCommand(Connection conn, int id) throws SQLException {
        try (PreparedStatement psClaim = conn.prepareStatement(
                "UPDATE web_pending_commands SET executed = TRUE, executed_at = CURRENT_TIMESTAMP WHERE id = ? AND executed = FALSE")) {
            psClaim.setInt(1, id);
            return psClaim.executeUpdate() == 1;
        }
    }

    private void checkForCommands() {
        if (databaseModule == null || shuttingDown || !isEnabled()) {
            return;
        }
        if (!isProcessingQueue.compareAndSet(false, true)) {
            return;
        }
        try (Connection conn = databaseModule.getConnection();
                PreparedStatement psSelection = conn.prepareStatement(
                        "SELECT id, command FROM web_pending_commands WHERE executed = FALSE ORDER BY created_at ASC LIMIT 5");
                ResultSet rs = psSelection.executeQuery()) {

            while (rs.next()) {
                int id = rs.getInt("id");
                var command = commandPolicy.authorize(rs.getString("command"));
                if (claimCommand(conn, id)) {
                    if (command.isEmpty()) {
                        plugin.getLogger().warning("Rejected web queue entry #" + id);
                        continue;
                    }
                    String acceptedCommand = command.get();
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (shuttingDown || !isEnabled()) return;
                        try {
                            if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), acceptedCommand)) {
                                plugin.getLogger().warning("Unable to dispatch web queue entry #" + id);
                            }
                        } catch (RuntimeException exception) {
                            plugin.getLogger().warning("Dispatch failed for web queue entry #" + id
                                    + " (" + exception.getClass().getSimpleName() + ")");
                        }
                    });
                }
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Error querying command queue", e);
        } finally {
            isProcessingQueue.set(false);
        }
    }

    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        String webhookUrl = plugin.getConfig().getString("discord-chat-webhook-url", "").trim();
        String bridgeUrl = plugin.getConfig().getString("discord-bridge-url", "").trim();
        if (webhookUrl.isEmpty() && bridgeUrl.isEmpty()) {
            return;
        }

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
        String webhookUrl = plugin.getConfig().getString("discord-chat-webhook-url", "").trim();
        String bridgeUrl = plugin.getConfig().getString("discord-bridge-url", "").trim();

        if (webhookUrl.isEmpty() && bridgeUrl.isEmpty()) {
            return;
        }

        String jsonPayload;
        String targetUrl;

        if (!webhookUrl.isEmpty()) {
            targetUrl = webhookUrl;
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
