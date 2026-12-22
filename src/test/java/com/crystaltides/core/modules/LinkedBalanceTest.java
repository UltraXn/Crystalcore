package com.crystaltides.core.modules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        execute("UPDATE linked_accounts SET gacha_balance = 25 WHERE minecraft_uuid = ?", first.toString());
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

    @Test
    @DisplayName("Repetir el vínculo con otra capitalización del UUID no duplica monedas")
    void ignoresUuidCase() throws SQLException {
        execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, gacha_balance) VALUES (?, ?, 250)",
                first.toString().toUpperCase(Locale.ROOT), alice);
        link(alice, first);
        link(alice, first);
        assertEquals(250, balance(first));
        assertEquals("none", handoff(alice));
    }

    @Test
    @DisplayName("Al reclamar la cuenta de otro usuario, cada uno conserva su Discord")
    void discordFollowsTheWebUser() throws SQLException {
        account(first, alice, 0);
        account(second, bob, 0);
        String discord = alice.substring(0, 18);
        execute("UPDATE linked_accounts SET discord_id = ? WHERE minecraft_uuid = ?", discord, first.toString());
        execute("UPDATE linked_accounts SET discord_id = ? WHERE minecraft_uuid = ?", bob.substring(0, 18), second.toString());
        link(alice, second);
        assertEquals(discord, text("SELECT discord_id" + BY_ACCOUNT, second.toString()));
        assertNull(text("SELECT discord_id" + BY_ACCOUNT, first.toString()));
    }

    @Test
    @DisplayName("Dos usuarios que reclaman a la vez la misma cuenta nueva conservan sus monedas")
    void concurrentClaimsKeepEveryCoin() throws Exception {
        LinkedBalance readCommitted = new LinkedBalance(() -> {
            Connection conn = connect();
            conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            return conn;
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 25; round++) {
                String one = UUID.randomUUID().toString();
                String other = UUID.randomUUID().toString();
                account(UUID.randomUUID(), one, 250);
                account(UUID.randomUUID(), other, 70);
                String claimed = UUID.randomUUID().toString();
                var start = new CyclicBarrier(2);
                var results = List.of(one, other).stream().map(user -> executor.submit(() -> {
                    start.await();
                    return readCommitted.transaction(conn -> {
                        LinkedBalance.linkWeb(conn, user, claimed, "Player");
                        return null;
                    });
                })).toList();
                for (var result : results) result.get();
                assertEquals(250, coins(one));
                assertEquals(70, coins(other));
            }
        }
    }

    @Test
    @DisplayName("Dos códigos del mismo usuario canjeados a la vez conservan saldo, niveles y Discord")
    void concurrentLinksOfTheSameUser() throws Exception {
        String busy = "a" + UUID.randomUUID().toString().substring(1);
        String existing = "b" + UUID.randomUUID().toString().substring(1);
        String missing = "c" + UUID.randomUUID().toString().substring(1);
        for (String destination : List.of(busy, existing, missing)) {
            execute("DELETE FROM linked_accounts");
            execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, discord_id, gacha_balance, unlocked_tiers) "
                    + "VALUES (?, ?, '111', 500, '[\"ultra\"]')", "f" + first.toString().substring(1), alice);
            execute("INSERT INTO linked_accounts (minecraft_uuid) VALUES (?)", busy);
            execute("INSERT INTO linked_accounts (minecraft_uuid, gacha_balance) VALUES (?, 20)", existing);
            try (var executor = Executors.newFixedThreadPool(2); Connection blocker = connect()) {
                blocker.setAutoCommit(false);
                try (var lock = blocker.prepareStatement("SELECT 1 FROM linked_accounts WHERE minecraft_uuid = ? FOR UPDATE")) {
                    lock.setString(1, busy);
                    lock.executeQuery();
                }
                var one = executor.submit(() -> link(alice, busy));
                Thread.sleep(300); // The first link holds the user's row and waits for the account.
                var other = executor.submit(() -> link(alice, destination));
                Thread.sleep(300);
                blocker.commit();
                one.get();
                other.get();
            }
            assertEquals(destination.equals(existing) ? "520/111/[\"ultra\"]" : "500/111/[\"ultra\"]",
                    text("SELECT CONCAT_WS('/', gacha_balance, discord_id, unlocked_tiers) FROM linked_accounts "
                            + "WHERE web_user_id = ?", alice), destination);
            assertEquals("none", handoff(alice));
        }
    }

    private long coins(String webUser) throws SQLException {
        String linked = text("SELECT gacha_balance FROM linked_accounts WHERE web_user_id = ?", webUser);
        String pending = text("SELECT balance FROM web_balance_handoffs WHERE web_user_id = ?", webUser);
        return ("none".equals(linked) ? 0 : Long.parseLong(linked)) + ("none".equals(pending) ? 0 : Long.parseLong(pending));
    }

    private void link(String webUser, UUID account) throws SQLException {
        link(webUser, account.toString());
    }

    private Void link(String webUser, String account) throws SQLException {
        return balances.transaction(conn -> {
            LinkedBalance.linkWeb(conn, webUser, account, "Player");
            return null;
        });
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
