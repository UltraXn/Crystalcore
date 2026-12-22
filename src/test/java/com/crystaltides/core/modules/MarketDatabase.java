package com.crystaltides.core.modules;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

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
        // As in database/minecraft/migrations/20261215_market_trades.sql of the monorepo.
        execute("""
                CREATE TABLE IF NOT EXISTS market_trades (
                    trade_id CHAR(36) PRIMARY KEY,
                    minecraft_uuid VARCHAR(36) NOT NULL,
                    web_user_id VARCHAR(100),
                    discord_id VARCHAR(20),
                    item_id VARCHAR(16) NOT NULL CHECK (item_id IN ('trigo', 'hierro')),
                    side VARCHAR(4) NOT NULL CHECK (side IN ('buy', 'sell')),
                    units INT NOT NULL CHECK (units BETWEEN 1 AND 2304),
                    kc_delta BIGINT NOT NULL,
                    status VARCHAR(10) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'confirmed', 'reversed')),
                    created_at DATETIME(6) NOT NULL,
                    settled_at DATETIME(6),
                    CONSTRAINT market_trades_delta_matches_side CHECK (
                        (side = 'buy' AND kc_delta < 0) OR (side = 'sell' AND kc_delta > 0)
                    ),
                    INDEX market_trades_pending (minecraft_uuid, status),
                    INDEX market_trades_report (status, settled_at)
                ) ENGINE=InnoDB
                """);
        // Stands for the profiles that the website keeps in Supabase.
        execute("CREATE TABLE IF NOT EXISTS website_profiles (web_user_id VARCHAR(100) PRIMARY KEY, coins BIGINT NOT NULL)");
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
