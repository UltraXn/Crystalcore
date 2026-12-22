package com.crystaltides.core.modules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs against a disposable MySQL. CI always provides one through CT_TEST_JDBC. */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class LinkedBalanceTest {

    private static final String BY_ACCOUNT = " FROM linked_accounts WHERE minecraft_uuid = ?";

    private final LinkedBalance balances = new LinkedBalance(LinkedBalanceTest::connect);
    private final String alice = UUID.randomUUID().toString();
    private final String bob = UUID.randomUUID().toString();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(System.getenv("CT_TEST_JDBC"));
    }

    @BeforeEach
    void createTables() throws SQLException {
        execute("""
                CREATE TABLE IF NOT EXISTS linked_accounts (
                    minecraft_uuid VARCHAR(36) PRIMARY KEY, minecraft_name VARCHAR(16),
                    discord_id VARCHAR(20) UNIQUE, discord_tag VARCHAR(100), web_user_id VARCHAR(100) UNIQUE,
                    gacha_balance BIGINT DEFAULT 0, unlocked_tiers TEXT, blocks_mined INT DEFAULT 0)
                """);
        execute(LinkedBalance.CREATE_HANDOFFS);
    }

    @Test
    @DisplayName("Una operación del juego se suma a lo que la web cambió durante la sesión")
    void keepsWebChanges() throws SQLException {
        account(first, alice, 1000);
        execute("UPDATE linked_accounts SET gacha_balance = gacha_balance - 900 WHERE minecraft_uuid = ?", first.toString());

        assertEquals(OptionalLong.empty(), balances.change(first, -500), "esas monedas ya se gastaron en la web");
        assertEquals(OptionalLong.of(160), balances.change(first, 60));
        assertEquals(160, balance(first));
    }

    @Test
    @DisplayName("Dos compras simultáneas no gastan las mismas monedas")
    void serializesPurchases() throws Exception {
        account(first, alice, 100);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CyclicBarrier(2);
            var one = executor.submit(() -> { start.await(); return balances.change(first, -70); });
            var other = executor.submit(() -> { start.await(); return balances.change(first, -70); });
            assertNotEquals(one.get().isPresent(), other.get().isPresent());
        }
        assertEquals(30, balance(first));
    }

    @Test
    @DisplayName("Una cuenta inexistente no recibe monedas")
    void ignoresMissingAccounts() throws SQLException {
        assertEquals(OptionalLong.empty(), balances.change(first, 10));
    }

    @Test
    @DisplayName("El primer vínculo conserva las monedas del juego y pide a la web las del perfil")
    void firstLinkAsksForTheProfile() throws SQLException {
        account(first, null, 40);
        link(alice, first);
        assertEquals(40, balance(first));
        assertEquals("0/true", handoff(alice));
    }

    @Test
    @DisplayName("Volver a vincular la misma cuenta no mueve monedas")
    void relinkingChangesNothing() throws SQLException {
        account(first, alice, 40);
        link(alice, first);
        assertEquals(40, balance(first));
        assertEquals("none", handoff(alice));
    }

    @Test
    @DisplayName("Al cambiar de cuenta, monedas y niveles siguen al usuario y la cuenta anterior queda a cero")
    void balanceFollowsTheWebUser() throws SQLException {
        account(first, alice, 500);
        execute("UPDATE linked_accounts SET unlocked_tiers = '[\"ultra\"]' WHERE minecraft_uuid = ?", first.toString());
        link(alice, second);
        assertEquals(500, balance(second));
        assertEquals("[\"ultra\"]", text("SELECT unlocked_tiers" + BY_ACCOUNT, second.toString()));
        assertEquals(0, balance(first));
        assertEquals("none", handoff(alice));

        link(bob, first);
        assertEquals(0, balance(first), "la cuenta anterior no conserva monedas de otra persona");
    }

    @Test
    @DisplayName("Reclamar la cuenta de otro usuario no hereda sus monedas")
    void previousOwnerKeepsTheirCoins() throws SQLException {
        account(first, alice, 500);
        account(second, bob, 70);
        link(bob, first);
        assertEquals(70, balance(first));
        assertEquals(0, balance(second));
        assertEquals("500/false", handoff(alice));
    }

    @Test
    @DisplayName("Desvincular deja las monedas a la web y volver a vincular las recupera una sola vez")
    void unlinkAndLinkAgain() throws SQLException {
        account(first, alice, 500);
        execute("UPDATE linked_accounts SET blocks_mined = 9 WHERE minecraft_uuid = ?", first.toString());
        assertTrue(balances.unlink(first));
        assertFalse(balances.unlink(first));
        assertEquals(0, balance(first));
        assertEquals("9", text("SELECT blocks_mined" + BY_ACCOUNT, first.toString()));
        assertEquals("500/false", handoff(alice));

        link(alice, second);
        assertEquals(500, balance(second));
        assertEquals("none", handoff(alice));
    }

    @Test
    @DisplayName("El saldo del perfil sigue pendiente aunque el vínculo cambie antes de que la web lo mueva")
    void pendingProfileSurvivesUnlink() throws SQLException {
        link(alice, first);
        balances.change(first, 25);
        balances.unlink(first);
        assertEquals("25/true", handoff(alice));

        link(alice, second);
        assertEquals(25, balance(second));
        assertEquals("0/true", handoff(alice));
    }

    @Test
    @DisplayName("Quitar solo Discord conserva las monedas de la cuenta de Minecraft")
    void discordOnlyAccountKeepsCoins() throws SQLException {
        account(first, null, 40);
        execute("UPDATE linked_accounts SET discord_id = ? WHERE minecraft_uuid = ?",
                first.toString().substring(0, 18), first.toString());
        assertTrue(balances.unlink(first));
        assertEquals(40, balance(first));
    }

    private void link(String webUser, UUID account) throws SQLException {
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);
            LinkedBalance.linkWeb(conn, webUser, account.toString(), "Player");
            conn.commit();
        }
    }

    private void account(UUID id, String webUser, long coins) throws SQLException {
        execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, gacha_balance) VALUES (?, ?, ?)",
                id.toString(), webUser, coins);
    }

    private long balance(UUID id) throws SQLException {
        return Long.parseLong(text("SELECT gacha_balance" + BY_ACCOUNT, id.toString()));
    }

    private String handoff(String webUser) throws SQLException {
        return text("SELECT CONCAT(balance, '/', IF(include_profile, 'true', 'false')) FROM web_balance_handoffs "
                + "WHERE web_user_id = ?", webUser);
    }

    private String text(String sql, String key) throws SQLException {
        try (Connection conn = connect(); var query = conn.prepareStatement(sql)) {
            query.setString(1, key);
            try (var row = query.executeQuery()) {
                return row.next() ? row.getString(1) : "none";
            }
        }
    }

    private void execute(String sql, Object... params) throws SQLException {
        try (Connection conn = connect(); var statement = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) statement.setObject(i + 1, params[i]);
            statement.execute();
        }
    }
}
