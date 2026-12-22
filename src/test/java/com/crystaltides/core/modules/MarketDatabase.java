package com.crystaltides.core.modules;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** The tables of the market in their own schema, and what the website does with them. */
final class MarketDatabase {

    private static final HikariDataSource POOL = pool();

    private MarketDatabase() {}

    private static HikariDataSource pool() {
        String url = System.getenv("CT_TEST_JDBC");
        try (Connection conn = DriverManager.getConnection(url); var statement = conn.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS crystalcore_market");
        } catch (SQLException error) {
            throw new IllegalStateException(error);
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setCatalog("crystalcore_market");
        config.setMaximumPoolSize(20);
        return new HikariDataSource(config);
    }

    static Connection connect() throws SQLException {
        return POOL.getConnection();
    }

    static void createTables() throws SQLException {
        execute("CREATE TABLE IF NOT EXISTS linked_accounts (minecraft_uuid VARCHAR(36) PRIMARY KEY, "
                + "minecraft_name VARCHAR(16), discord_id VARCHAR(20) UNIQUE, discord_tag VARCHAR(100), "
                + "web_user_id VARCHAR(100) UNIQUE, gacha_balance BIGINT DEFAULT 0, unlocked_tiers TEXT)");
        execute(LinkedBalance.CREATE_HANDOFFS);
        if ("none".equals(text("SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                "market_trades"))) {
            try (Connection conn = connect()) {
                migrate(conn, "20261215_market_trades.sql");
                migrate(conn, "20261222_market_trades_coins.sql");
            }
        }
        // Stands for the profiles that the website keeps in Supabase.
        execute("CREATE TABLE IF NOT EXISTS website_profiles (web_user_id VARCHAR(100) PRIMARY KEY, coins BIGINT NOT NULL)");
    }

    /** Applies a migration of the website, copied in src/test/resources/market. */
    static void migrate(Connection conn, String file) throws SQLException {
        String sql;
        try (var in = MarketDatabase.class.getResourceAsStream("/market/" + file)) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        for (String statement : sql.split(";\\s*\\R")) {
            if (statement.isBlank()) continue;
            try (var step = conn.createStatement()) {
                step.execute(statement);
            }
        }
    }

    static void account(UUID minecraft, String webUser, String discord, long coins) throws SQLException {
        execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, discord_id, gacha_balance) VALUES (?, ?, ?, ?)",
                minecraft.toString(), webUser, discord, coins);
    }

    static void profile(String webUser, long coins) throws SQLException {
        execute("REPLACE INTO website_profiles VALUES (?, ?)", webUser, coins);
    }

    /** settleBalance of the website: moves what a change of link left pending for the user. */
    static void settleOnWebsite(String webUser) throws SQLException {
        String pending = text("SELECT balance FROM web_balance_handoffs WHERE web_user_id = ?", webUser);
        if ("none".equals(pending)) return;
        long coins = Long.parseLong(pending);
        if ("1".equals(text("SELECT include_profile FROM web_balance_handoffs WHERE web_user_id = ?", webUser))) {
            coins += number("SELECT coins FROM website_profiles WHERE web_user_id = ?", webUser);
        }
        if ("none".equals(text("SELECT 1 FROM linked_accounts WHERE web_user_id = ?", webUser))) {
            profile(webUser, coins);
        } else {
            execute("UPDATE linked_accounts SET gacha_balance = gacha_balance + ? WHERE web_user_id = ?", coins, webUser);
        }
        execute("DELETE FROM web_balance_handoffs WHERE web_user_id = ?", webUser);
    }

    /** What the user sees on the website, which is all they have. */
    static long coins(String webUser) throws SQLException {
        settleOnWebsite(webUser);
        String linked = text("SELECT gacha_balance FROM linked_accounts WHERE web_user_id = ?", webUser);
        return "none".equals(linked) ? number("SELECT coins FROM website_profiles WHERE web_user_id = ?", webUser)
                : Long.parseLong(linked);
    }

    static long balance(UUID minecraft) throws SQLException {
        return number("SELECT gacha_balance FROM linked_accounts WHERE minecraft_uuid = ?", minecraft.toString());
    }

    static String handoff(String webUser) throws SQLException {
        return text("SELECT CONCAT(balance, '/', IF(include_profile, 'true', 'false')) FROM web_balance_handoffs "
                + "WHERE web_user_id = ?", webUser);
    }

    /** How the trades of the account ended, in order. */
    static String trades(UUID minecraft) throws SQLException {
        return text("SELECT COALESCE(GROUP_CONCAT(CONCAT(side, ' ', units, ' ', item_id, ' ', kc_delta, ' ', status) "
                + "ORDER BY created_at SEPARATOR ', '), 'none') FROM market_trades WHERE minecraft_uuid = ?", minecraft.toString());
    }

    private static long number(String sql, String key) throws SQLException {
        String value = text(sql, key);
        return "none".equals(value) ? 0 : Long.parseLong(value);
    }

    static String text(String sql, String key) throws SQLException {
        try (Connection conn = connect(); var query = conn.prepareStatement(sql)) {
            query.setString(1, key);
            try (var row = query.executeQuery()) {
                return row.next() ? row.getString(1) : "none";
            }
        }
    }

    static void execute(String sql, Object... params) throws SQLException {
        try (Connection conn = connect(); var statement = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) statement.setObject(i + 1, params[i]);
            statement.execute();
        }
    }
}
