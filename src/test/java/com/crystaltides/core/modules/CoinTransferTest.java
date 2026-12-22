package com.crystaltides.core.modules;

import com.crystaltides.core.modules.MarketServer.Fault;
import org.bukkit.Material;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import ovh.mythmc.banco.api.configuration.sections.CurrencyConfig;
import ovh.mythmc.banco.api.scheduler.ExecutionOrder;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Deposits and withdrawals of the coins of Banco. MarketplaceTradeTest interrupts them at every step, with the
 * trades of the Bolsa.
 */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class CoinTransferTest {

    private static final long BALANCE = MarketServer.COINS;
    private static final long CASH = MarketServer.CASH;

    @TempDir
    private Path world;
    private MarketServer server;

    @BeforeEach
    void setUp() throws Exception {
        MarketDatabase.createTables();
        server = new MarketServer(world);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    @DisplayName("Depositar y retirar mueven la cantidad exacta, con cambio si hace falta")
    void movesTheExactAmount() throws SQLException {
        transfer(45, true);
        server.drain();
        assertHas(BALANCE + 45, CASH - 45);
        transfer(345, false);
        server.drain();
        assertHas(BALANCE - 300, CASH + 300);
        assertEquals("sell 1 monedas 45 confirmed, buy 1 monedas -345 confirmed", MarketDatabase.trades(server.account));
        assertEquals(List.of("deposited", "withdrawn"), server.messages);
        verify(server.profiles, atLeastOnce()).refreshLinks();
    }

    @Test
    @DisplayName("Depositar todo y retirar todo, ida y vuelta, dejan lo mismo")
    void movesEverything() throws SQLException {
        server.market.transferAll(server.player, true);
        server.drain();
        assertHas(BALANCE + CASH, 0);
        server.market.transferAll(server.player, false);
        server.drain();
        assertHas(0, BALANCE + CASH);
        server.market.transferAll(server.player, false);
        server.drain();
        server.market.transferAll(server.player, true);
        server.drain();
        server.market.transferAll(server.player, true);
        assertHas(BALANCE + CASH, 0);
        assertEquals(List.of("deposited", "withdrawn", "insufficient-funds", "deposited", "coins-missing"), server.messages);
    }

    @Test
    @DisplayName("El saldo muestra por separado la web y las monedas")
    void showsBothBalances() throws SQLException {
        MarketDatabase.execute("UPDATE linked_accounts SET gacha_balance = 1234567 WHERE web_user_id = ?", server.alice);
        server.market.showBalance(server.player);
        server.drain();
        server.config.set("coins.transfers-enabled", false);
        server.market.showBalance(server.player);
        server.drain();
        assertEquals(List.of("balance-web 1,234,567", "balance-coins 130", "balance-web 1,234,567"), server.messages);
    }

    @Test
    @DisplayName("Sin monedas, sin saldo, sin espacio, sin vínculo o por encima del límite no se mueve nada")
    void rejectsImpossibleTransfers() throws SQLException {
        transfer(131, true);
        transfer(0, true);
        transfer(-5, false);
        transfer(1001, false);
        server.drain();
        MarketDatabase.execute("UPDATE linked_accounts SET gacha_balance = ? WHERE web_user_id = ?",
                MarketTradeLedger.MAX_BALANCE - 129, server.alice);
        transfer(130, true);
        server.drain();
        MarketDatabase.execute("UPDATE linked_accounts SET gacha_balance = ?, web_user_id = NULL WHERE web_user_id = ?",
                BALANCE, server.alice);
        transfer(10, true);
        server.drain();
        server.fill(Material.STONE);
        transfer(3400, false); // 34 coins of silver and 0 of copper fit; 99 of copper do not.
        transfer(99, false);
        server.drain();
        assertEquals(List.of("coins-missing", "coins-amount", "coins-amount", "insufficient-funds", "balance-limit",
                "not-linked", "coins-space", "not-linked"), server.messages);
        assertEquals(CASH, server.cash());
        assertEquals(BALANCE, MarketDatabase.balance(server.account));
        assertEquals("none", MarketDatabase.trades(server.account));
    }

    @Test
    @DisplayName("En pausa, sin SYNC en Banco o en un mundo sin economía no se mueve nada")
    void needsBancoReady() throws SQLException {
        try {
            doReturn(ExecutionOrder.ASYNC).when(FakeBanco.SETTINGS).getTaskExecutionOrder();
            transfer(10, true);
            reset(FakeBanco.SETTINGS);
            CurrencyConfig currency = mock(CurrencyConfig.class);
            when(currency.getBlacklistedWorlds()).thenReturn(List.of("world"));
            doReturn(currency).when(FakeBanco.SETTINGS).getCurrency();
            transfer(10, true);
        } finally {
            reset(FakeBanco.SETTINGS);
        }
        server.config.set("coins.transfers-enabled", false);
        transfer(10, true);
        server.drain();
        assertEquals(List.of("unavailable", "coins-world", "coins-paused"), server.messages);
        assertHas(BALANCE, CASH);
        server.trade(true, 1);
        server.drain();
        assertEquals("bought", server.messages.getLast(), "la Bolsa tiene su propia opción");
    }

    @Test
    @DisplayName("Lo que Banco repone al entrar no vuelve a crear lo depositado ni borra lo retirado")
    void waitsForWhatBancoRestoresOnJoin() throws SQLException {
        for (boolean deposit : new boolean[] {true, false}) {
            long cash = server.cash();
            long balance = MarketDatabase.balance(server.account);
            server.quit();
            server.join();
            stepUntil(server.tasks::isEmpty);
            transfer(100, deposit);
            stepUntil(server.tasks::isEmpty);
            assertEquals(2, server.banco.size(), "Banco todavía no ha repuesto las monedas");
            server.drain();
            assertHas(balance + (deposit ? 100 : -100), cash - (deposit ? 100 : -100));
        }
    }

    @Test
    @DisplayName("Si Banco no atiende su cola, la operación se revierte y ya no se entrega tarde")
    void lateBancoDeliversNothing() throws SQLException {
        server.bancoRuns = false;
        transfer(100, false);
        server.drain();
        assertHas(BALANCE, CASH);
        server.bancoRuns = true;
        server.drain();
        assertHas(BALANCE, CASH);
        assertEquals(List.of("not-done"), server.messages);
        assertEquals("buy 1 monedas -100 reversed", MarketDatabase.trades(server.account));
    }

    @Test
    @DisplayName("Si Banco vacía su cola al apagarse o en otro hilo, no se entrega nada y se devuelve al volver")
    void deliversNothingWhileStopping() throws SQLException {
        for (boolean stopping : new boolean[] {true, false}) {
            transfer(100, false);
            stepUntil(() -> !server.banco.isEmpty());
            server.pluginEnabled = !stopping;
            server.mainThread = stopping;
            server.banco.remove().run();
            assertEquals(CASH, server.cash());
            server.pluginEnabled = true;
            server.mainThread = true;
            server.crash();
            assertEquals(BALANCE - 100, MarketDatabase.balance(server.account));
            server.join();
            server.drain();
            assertHas(BALANCE, CASH);
        }
    }

    @Test
    @DisplayName("Con la base caída, el depósito entregado se abona al volver, a quien lo hizo y una sola vez")
    void depositIsPaidOnceToWhoMadeIt() throws SQLException {
        transfer(130, true);
        stepUntil(() -> server.cash() == 0);
        server.databaseDown = true;
        server.drain();
        server.claimedByBob();
        MarketDatabase.settleOnWebsite(server.alice);
        server.databaseDown = false;
        for (int time = 0; time < 3; time++) {
            server.quit();
            server.join();
            server.drain();
            assertEquals(BALANCE + 130, MarketDatabase.coins(server.alice));
            assertEquals(70, MarketDatabase.coins(server.bob));
            assertEquals(0, server.cash());
        }
        assertEquals(List.of("delayed", "deposited"), server.messages);
    }

    @Test
    @DisplayName("Una retirada cobrada y no entregada se devuelve, aunque se pierda la respuesta")
    void withdrawalIsRefunded() throws SQLException {
        server.breakCommit(1, Fault.UNANSWERED, false);
        transfer(100, false);
        server.drain();
        assertHas(BALANCE, CASH);
        transfer(100, false);
        server.step();
        server.crash();
        assertEquals(BALANCE - 100, MarketDatabase.balance(server.account));
        server.join();
        server.drain();
        assertHas(BALANCE, CASH);
    }

    @Test
    @DisplayName("Sin la migración de las monedas, depositar no mueve nada y la Bolsa sigue funcionando")
    void needsItsMigration() throws SQLException {
        MarketDatabase.execute("DROP TABLE market_trades");
        try {
            try (Connection conn = MarketDatabase.connect()) {
                MarketDatabase.migrate(conn, "20261215_market_trades.sql");
            }
            transfer(100, true);
            server.drain();
            transfer(100, false);
            server.drain();
            assertHas(BALANCE, CASH);
            server.trade(false, 10);
            server.drain();
            assertEquals(List.of("not-done", "not-done", "sold"), server.messages);
        } finally {
            MarketDatabase.execute("DROP TABLE market_trades");
            MarketDatabase.createTables();
        }
    }

    private void transfer(long amount, boolean deposit) {
        server.market.transfer(server.player, amount, deposit);
    }

    /** Fails if there is nothing else to run and it has not happened. */
    private void stepUntil(BooleanSupplier happened) {
        while (!happened.getAsBoolean()) assertTrue(server.step(), "no ha ocurrido");
    }

    private void assertHas(long balance, long cash) throws SQLException {
        assertEquals(balance, MarketDatabase.coins(server.alice), "saldo web");
        assertEquals(cash, server.cash(), "monedas");
    }
}
