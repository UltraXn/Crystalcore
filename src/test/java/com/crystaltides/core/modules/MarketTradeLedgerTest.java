package com.crystaltides.core.modules;

import com.crystaltides.core.modules.MarketTradeLedger.Reservation;
import com.crystaltides.core.modules.MarketTradeLedger.Settlement;
import com.crystaltides.core.modules.MarketTradeLedger.Trade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The KilluCoins of the trades against a real database, with other changes at the same time. */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class MarketTradeLedgerTest {

    // The isolation that the server sets by default must not matter.
    private final LinkedBalance balances = new LinkedBalance(() -> {
        Connection conn = MarketDatabase.connect();
        conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        return conn;
    });
    private final MarketTradeLedger ledger = new MarketTradeLedger(balances);
    private final UUID account = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final String alice = UUID.randomUUID().toString();
    private final String discord = alice.substring(0, 18);

    @BeforeEach
    void createTables() throws SQLException {
        MarketDatabase.createTables();
    }

    @Test
    @DisplayName("Dos órdenes a la vez de la misma cuenta: solo se registra y se cobra una")
    void onlyOneTradeIsPending() throws Exception {
        for (int round = 0; round < 10; round++) {
            UUID buyer = UUID.randomUUID();
            MarketDatabase.account(buyer, UUID.randomUUID().toString(), null, 100);
            List<Reservation> results = together(() -> ledger.reserve(purchase(buyer)), () -> ledger.reserve(purchase(buyer)));
            assertTrue(results.containsAll(List.of(Reservation.ACCEPTED, Reservation.PENDING)), results.toString());
            assertEquals(40, MarketDatabase.balance(buyer));
        }
    }

    @Test
    @DisplayName("Resolver otra vez, o al revés, no mueve monedas de nuevo")
    void settlesOnce() throws SQLException {
        MarketDatabase.account(account, alice, null, 100);
        Trade purchase = purchase(account);
        assertNull(ledger.settle(purchase, Settlement.REVERSED), "nunca se registró");
        assertEquals(100, MarketDatabase.balance(account));

        ledger.reserve(purchase);
        assertEquals(purchase, ledger.pending(account));
        for (Settlement again : List.of(Settlement.REVERSED, Settlement.REVERSED, Settlement.CONFIRMED)) {
            assertEquals(Settlement.REVERSED, ledger.settle(purchase, again));
            assertEquals(100, MarketDatabase.balance(account));
        }
        assertNull(ledger.pending(account));

        Trade sale = sale(account);
        ledger.reserve(sale);
        assertEquals(100, MarketDatabase.balance(account), "una venta no se paga hasta confirmarse");
        for (Settlement again : List.of(Settlement.CONFIRMED, Settlement.CONFIRMED, Settlement.REVERSED)) {
            assertEquals(Settlement.CONFIRMED, ledger.settle(sale, again));
            assertEquals(160, MarketDatabase.balance(account));
        }
    }

    @Test
    @DisplayName("Sin usuario web, el abono sigue a su Discord y, si lo quitó, a la cuenta de Minecraft")
    void discordOnlyTrades() throws SQLException {
        MarketDatabase.account(account, null, discord, 100);
        Trade moved = sale(account);
        ledger.reserve(moved);
        MarketDatabase.execute("UPDATE linked_accounts SET discord_id = NULL WHERE minecraft_uuid = ?", account.toString());
        MarketDatabase.account(other, null, discord, 5);
        ledger.settle(moved, Settlement.CONFIRMED);
        assertEquals(65, MarketDatabase.balance(other));
        assertEquals(100, MarketDatabase.balance(account));

        Trade unlinked = purchase(other);
        ledger.reserve(unlinked);
        balances.unlink(other);
        ledger.settle(unlinked, Settlement.REVERSED);
        assertEquals(65, MarketDatabase.balance(other));
    }

    @Test
    @DisplayName("El abono que espera a un cambio de cuenta sin terminar encuentra la cuenta nueva")
    void waitsForAChangeOfAccount() throws Exception {
        // On both sides of the previous row, since the search goes through the index.
        for (String side : List.of("0", "f")) {
            UUID previous = UUID.fromString("7" + UUID.randomUUID().toString().substring(1));
            UUID destination = UUID.fromString(side + UUID.randomUUID().toString().substring(1));
            String seller = UUID.randomUUID().toString();
            MarketDatabase.account(previous, seller, null, 100);
            MarketDatabase.profile(seller, 7000); // Already counted in the row: nobody can add it again.
            Trade sale = sale(previous);
            ledger.reserve(sale);
            try (var executor = Executors.newSingleThreadExecutor(); Connection website = MarketDatabase.connect()) {
                website.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                website.setAutoCommit(false);
                LinkedBalance.update(website, "UPDATE linked_accounts SET minecraft_name = 'Player' WHERE web_user_id = ?", seller);
                Future<Settlement> settling = executor.submit(() -> ledger.settle(sale, Settlement.CONFIRMED));
                Thread.sleep(300); // The payment is already waiting for the row when the seller leaves it.
                LinkedBalance.linkWeb(website, seller, destination.toString(), "Player");
                website.commit();
                assertEquals(Settlement.CONFIRMED, settling.get());
            }
            assertEquals("none", MarketDatabase.handoff(seller));
            assertEquals(160, MarketDatabase.balance(destination));
            assertEquals(0, MarketDatabase.balance(previous));
        }
    }

    @Test
    @DisplayName("Resolver a la vez que la cuenta cambia de dueño conserva las monedas de cada uno")
    void settlesWhileTheOwnerChanges() throws Exception {
        for (int round = 0; round < 20; round++) {
            UUID traded = UUID.randomUUID();
            String seller = UUID.randomUUID().toString();
            String claimant = UUID.randomUUID().toString();
            MarketDatabase.account(traded, seller, null, 100);
            MarketDatabase.account(UUID.randomUUID(), claimant, null, 70);
            Trade sale = sale(traded);
            ledger.reserve(sale);
            // Half of the times another user claims the account, and the other half the seller moves to another one.
            boolean claimed = round % 2 == 0;
            together(() -> ledger.settle(sale, Settlement.CONFIRMED), () -> balances.transaction(conn -> {
                LinkedBalance.linkWeb(conn, claimed ? claimant : seller,
                        (claimed ? traded : UUID.randomUUID()).toString(), "Player");
                return null;
            }));
            assertEquals(160, MarketDatabase.coins(seller), "ronda " + round);
            assertEquals(70, MarketDatabase.coins(claimant), "ronda " + round);
        }
    }

    private static Trade purchase(UUID account) {
        return new Trade(UUID.randomUUID(), account, "trigo", 30, -60);
    }

    private static Trade sale(UUID account) {
        return new Trade(UUID.randomUUID(), account, "hierro", 4, 60);
    }

    @SafeVarargs
    private static <T> List<T> together(Callable<? extends T>... operations) throws Exception {
        try (var executor = Executors.newFixedThreadPool(operations.length)) {
            var start = new CyclicBarrier(operations.length);
            List<Future<T>> running = new ArrayList<>();
            for (Callable<? extends T> operation : operations) {
                running.add(executor.submit(() -> {
                    start.await();
                    return operation.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> result : running) results.add(result.get());
            return results;
        }
    }
}
