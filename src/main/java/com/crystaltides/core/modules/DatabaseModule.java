package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.api.CrystalModule;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public class DatabaseModule extends CrystalModule {

    private HikariDataSource dataSource;

    public DatabaseModule(CrystalCore plugin) {
        super(plugin, "Database");
    }

    @Override
    public void onEnable() {
        if (setupDatabase()) {
            super.onEnable();
            Bukkit.getScheduler().runTaskAsynchronously(plugin, this::verifyTables);
        } else {
            plugin.getLogger().severe("Disabling DatabaseModule due to connection errors.");
        }
    }

    @Override
    public void onDisable() {
        closeDatabase();
        super.onDisable();
    }

    public Connection getConnection() throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("Database source is closed or null.");
        }
        return dataSource.getConnection();
    }

    private boolean setupDatabase() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://" + plugin.getConfig().getString("database.host", "127.0.0.1") + ":"
                + plugin.getConfig().getString("database.port", "3306") + "/" + plugin.getConfig().getString("database.name", "crystaltides"));
        config.setUsername(plugin.getConfig().getString("database.user", "crystaltides"));
        config.setPassword(plugin.getConfig().getString("database.password", ""));

        config.setPoolName(plugin.getConfig().getString("database.pool.pool-name", "CrystalCore-HikariPool"));
        config.setMaximumPoolSize(plugin.getConfig().getInt("database.pool.maximum-pool-size", 10));
        config.setMinimumIdle(plugin.getConfig().getInt("database.pool.minimum-idle", 2));
        config.setConnectionTimeout(plugin.getConfig().getLong("database.pool.connection-timeout", 30000L));
        config.setMaxLifetime(plugin.getConfig().getLong("database.pool.max-lifetime", 1800000L));
        config.setKeepaliveTime(plugin.getConfig().getLong("database.pool.keepalive-time", 60000L));
        config.setLeakDetectionThreshold(plugin.getConfig().getLong("database.pool.leak-detection-threshold", 60000L));
        // Do not block the main thread waiting for an initial DB connection at startup/reload
        config.setInitializationFailTimeout(-1L);

        ConfigurationSection props = plugin.getConfig().getConfigurationSection("database.properties");
        if (props != null) {
            for (String key : props.getKeys(false)) {
                Object val = props.get(key);
                if (val != null) {
                    config.addDataSourceProperty(key, String.valueOf(val));
                }
            }
        } else {
            config.addDataSourceProperty("cachePrepStmts", "true");
            config.addDataSourceProperty("prepStmtCacheSize", "250");
            config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        }

        try {
            dataSource = new HikariDataSource(config);
            plugin.getLogger().info("Database connection pool initialized.");
            return true;
        } catch (Exception e) {
            plugin.getLogger().severe("Could not initialize database pool: " + e.getMessage());
            return false;
        }
    }

    private void verifyTables() {
        try (Connection conn = getConnection()) {
            // Universal Verification Table
            try (PreparedStatement ps = conn.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS universal_links (" +
                            "code VARCHAR(10) PRIMARY KEY, " +
                            "source VARCHAR(20) NOT NULL, " +
                            "source_id VARCHAR(100) NOT NULL, " +
                            "player_name VARCHAR(16), " +
                            "avatar_url VARCHAR(512), " +
                            "expires_at BIGINT NOT NULL, " +
                            "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP);")) {
                ps.execute();
            }

            // Unified Linked Accounts Table
            try (PreparedStatement ps = conn.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS linked_accounts (" +
                            "minecraft_uuid VARCHAR(36) PRIMARY KEY, " +
                            "minecraft_name VARCHAR(16), " +
                            "discord_id VARCHAR(20) UNIQUE, " +
                            "discord_tag VARCHAR(100), " +
                            "web_user_id VARCHAR(100) UNIQUE, " +
                            "gacha_balance BIGINT DEFAULT 0, " +
                            "unlocked_tiers TEXT, " +
                            "blocks_mined INT DEFAULT 0, " +
                            "blocks_placed INT DEFAULT 0, " +
                            "kills INT DEFAULT 0, " +
                            "mob_kills INT DEFAULT 0, " +
                            "deaths INT DEFAULT 0, " +
                            "playtime_seconds BIGINT DEFAULT 0, " +
                            "streak_days INT DEFAULT 1, " +
                            "language VARCHAR(8) DEFAULT 'es', " +
                            "last_seen BIGINT DEFAULT 0, " +
                            "linked_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP);")) {
                ps.execute();
            }

            // Coins that a link change leaves for the website to move (see LinkedBalance)
            try (PreparedStatement ps = conn.prepareStatement(LinkedBalance.CREATE_HANDOFFS)) {
                ps.execute();
            }

            // Secure Queue Table
            try (PreparedStatement ps = conn.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS web_pending_commands (" +
                            "id INT AUTO_INCREMENT PRIMARY KEY, " +
                            "command VARCHAR(512) NOT NULL, " +
                            "executed BOOLEAN DEFAULT FALSE, " +
                            "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, " +
                            "executed_at TIMESTAMP NULL);")) {
                ps.execute();
            }

            // Player Reports Table
            try (PreparedStatement ps = conn.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS player_reports (" +
                            "id INT AUTO_INCREMENT PRIMARY KEY, " +
                            "reporter_uuid VARCHAR(36) NOT NULL, " +
                            "reporter_name VARCHAR(16) NOT NULL, " +
                            "target_name VARCHAR(16) NOT NULL, " +
                            "reason VARCHAR(512) NOT NULL, " +
                            "server_id VARCHAR(32) NOT NULL, " +
                            "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP);")) {
                ps.execute();
            }

            plugin.getLogger().info("Database tables verified.");
        } catch (SQLException e) {
            plugin.getLogger().severe("Could not verify database tables! " + e.getMessage());
        }
    }

    private void closeDatabase() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}
