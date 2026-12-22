package com.crystaltides.core.modules;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The migration of the coins over a market_trades that already has trades. */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class MarketMigrationTest {

    private Connection conn;

    @BeforeEach
    void createOldTable() throws SQLException {
        conn = DriverManager.getConnection(System.getenv("CT_TEST_JDBC"));
        execute("DROP DATABASE IF EXISTS crystalcore_migration");
        execute("CREATE DATABASE crystalcore_migration");
        conn.setCatalog("crystalcore_migration");
        MarketDatabase.migrate(conn, "20261215_market_trades.sql");
        insert("trigo", "sell", 2000, 4000, "confirmed");
        insert("hierro", "buy", 10, -150, "confirmed");
        insert("trigo", "buy", 1, -2, "pending");
        assertThrows(SQLException.class, () -> insert("monedas", "sell", 1, 10_000_000_000L, "confirmed"));
    }

    @AfterEach
    void close() throws SQLException {
        conn.close();
    }

    @Test
    @DisplayName("Conserva las operaciones y las demás reglas, y solo añade las monedas")
    void onlyAddsTheCoins() throws SQLException {
        String before = text("SELECT GROUP_CONCAT(CONCAT_WS('/', trade_id, item_id, side, units, kc_delta, status, created_at) "
                + "ORDER BY trade_id) FROM market_trades");
        String report = report();
        migrate();
        assertEquals(before, text("SELECT GROUP_CONCAT(CONCAT_WS('/', trade_id, item_id, side, units, kc_delta, status, created_at) "
                + "ORDER BY trade_id) FROM market_trades"));
        insert("monedas", "sell", 1, 10_000_000_000L, "confirmed");
        insert("monedas", "buy", 1, -45, "confirmed");
        insert("hierro", "sell", 2304, 34560, "pending");
        assertThrows(SQLException.class, () -> insert("oro", "sell", 1, 35, "pending"));
        assertThrows(SQLException.class, () -> insert("trigo", "sell", 2305, 4610, "pending"));
        assertThrows(SQLException.class, () -> insert("monedas", "sell", 1, -45, "pending"));
        assertThrows(SQLException.class, () -> insert("monedas", "sell", 1, 45, "other"));
        assertThrows(SQLException.class, () -> insert(null, "sell", 1, 45, "pending"));
        assertEquals(report, report(), "los depósitos no cuentan como comercio");
    }

    @Test
    @DisplayName("Aplicarla otra vez no cambia nada")
    void canBeAppliedAgain() throws SQLException {
        migrate();
        String table = text("SHOW CREATE TABLE market_trades");
        try {
            migrate();
        } catch (SQLException alreadyApplied) {
            assertTrue(conn.getMetaData().getDatabaseProductName().contains("MySQL"), alreadyApplied.toString());
        }
        assertEquals(table, text("SHOW CREATE TABLE market_trades"));
        assertDoesNotThrow(() -> insert("monedas", "sell", 1, 45, "pending"));
        assertThrows(SQLException.class, () -> insert("oro", "sell", 1, 35, "pending"));
    }

    /** The query of marketReportService, which then looks for these two resources only. */
    private String report() throws SQLException {
        return text("SELECT GROUP_CONCAT(CONCAT_WS('/', item_id, side, trades, units, kc) ORDER BY item_id, side) FROM ("
                + "SELECT item_id, side, COUNT(*) AS trades, SUM(units) AS units, SUM(ABS(kc_delta)) AS kc FROM market_trades "
                + "WHERE status = 'confirmed' GROUP BY item_id, side) totals WHERE item_id IN ('trigo', 'hierro')");
    }

    private void migrate() throws SQLException {
        MarketDatabase.migrate(conn, "20261222_market_trades_coins.sql");
    }

    private void insert(String item, String side, int units, long delta, String status) throws SQLException {
        LinkedBalance.update(conn, "INSERT INTO market_trades (trade_id, minecraft_uuid, item_id, side, units, kc_delta, status, "
                + "created_at) VALUES (?, 'account', ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))",
                UUID.randomUUID().toString(), item, side, units, delta, status);
    }

    private void execute(String sql) throws SQLException {
        try (var statement = conn.createStatement()) {
            statement.execute(sql);
        }
    }

    private String text(String sql) throws SQLException {
        try (var statement = conn.createStatement(); var row = statement.executeQuery(sql)) {
            assertTrue(row.next());
            return row.getString(row.getMetaData().getColumnCount());
        }
    }
}
