package com.crystaltides.core.modules;

import com.crystaltides.core.modules.MarketServer.Fault;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Whole trades: the KilluCoins in a real database, the inventory and the data file in MarketServer. */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class MarketplaceTradeTest {

    private static final int COINS = MarketServer.COINS;
    private static final int WHEAT = MarketServer.WHEAT;
    private static final int WHEAT_PRICE = 2;
    private static final int CASH = MarketServer.CASH;

    @TempDir
    private Path world;
    private MarketServer server;

    @FunctionalInterface
    private interface Event {
        void happen(MarketServer server) throws SQLException;
    }

    /** What the player does, and what is recorded if it is confirmed. */
    private enum Operation {
        BUY("buy 10 trigo -20 confirmed", server -> server.trade(true, 10)),
        SELL("sell 10 trigo 20 confirmed", server -> server.trade(false, 10)),
        DEPOSIT("sell 1 monedas 45 confirmed", server -> server.market.transfer(server.player, 45, true)),
        WITHDRAW("buy 1 monedas -345 confirmed", server -> server.market.transfer(server.player, 345, false));

        private final String receipt;
        private final Event start;

        Operation(String receipt, Event start) {
            this.receipt = receipt;
            this.start = start;
        }
    }

    /** One way of interrupting an operation. {@code commit} is the one that fails, or 0. */
    private record Interruption(Operation operation, String event, int commit, Fault fault) {}

    @BeforeEach
    void setUp() throws Exception {
        MarketDatabase.createTables();
        server = new MarketServer(world);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    // --- Without failures ---

    @Test
    @DisplayName("Comprar cobra y entrega, y vender retira y paga")
    void buysAndSells() throws SQLException {
        server.trade(true, 30);
        server.drain();
        assertHas(COINS - 60, WHEAT + 30);
        server.trade(false, 130);
        server.drain();
        assertHas(COINS - 60 + 260, 0);
        assertEquals("buy 30 trigo -60 confirmed, sell 130 trigo 260 confirmed", MarketDatabase.trades(server.account));
        assertEquals(List.of("bought", "sold"), server.messages);
        verify(server.profiles, atLeastOnce()).refreshLinks();
        // Only refreshLinks knows whose balance the account shows now.
        verify(server.profiles, never()).getProfile(server.account);
    }

    @Test
    @DisplayName("Sin saldo, sin objetos, sin espacio o con una cantidad imposible no cambia nada")
    void rejectsWhatThePlayerCannotAfford() throws SQLException {
        server.trade(true, 501);
        server.drain();
        server.trade(false, WHEAT + 1);
        server.drain();
        server.trade(true, 0);
        server.trade(true, 2305);
        server.fill(Material.STONE);
        server.trade(true, 29); // Only 28 fit on top of the second stack.
        server.drain();
        assertEquals(List.of("insufficient-funds", "inventory", "invalid-amount", "invalid-amount", "inventory"), server.messages);
        assertEquals(COINS, MarketDatabase.balance(server.account));
        assertEquals("none", MarketDatabase.trades(server.account));
    }

    @Test
    @DisplayName("Una cuenta sin web ni Discord no puede operar, y con solo Discord sí")
    void needsALink() throws SQLException {
        MarketDatabase.execute("UPDATE linked_accounts SET web_user_id = NULL WHERE minecraft_uuid = ?", server.account.toString());
        server.trade(false, 10);
        server.drain();
        assertEquals(List.of("not-linked"), server.messages);
        assertHeld(WHEAT);

        MarketDatabase.execute("UPDATE linked_accounts SET discord_id = ? WHERE minecraft_uuid = ?",
                server.alice.substring(0, 18), server.account.toString());
        server.trade(false, 10);
        server.drain();
        assertEquals(COINS + 20, MarketDatabase.balance(server.account));
        assertHeld(WHEAT - 10);
    }

    @Test
    @DisplayName("Una segunda orden espera a que termine la primera")
    void oneTradeAtATime() throws SQLException {
        server.trade(true, 10);
        server.trade(false, 10);
        server.step();
        server.trade(true, 10);
        server.drain();
        assertEquals(List.of("busy", "busy", "bought"), server.messages);
        assertHas(COINS - 20, WHEAT + 10);
    }

    @Test
    @DisplayName("Lo gastado en la web antes de cobrar cuenta, y lo gastado después se conserva")
    void sharesTheBalanceWithTheWebsite() throws SQLException {
        server.trade(true, 100);
        spend(900);
        server.drain();
        assertEquals(List.of("insufficient-funds"), server.messages);
        assertHas(100, WHEAT);

        server.trade(false, 10);
        server.step();
        spend(100);
        server.drain();
        assertHas(20, WHEAT - 10);
    }

    @Test
    @DisplayName("Comprar y vender en bucle no genera monedas")
    void tradingInCirclesEarnsNothing() throws SQLException {
        for (int units : new int[] {1, 64, 400, 3}) {
            server.trade(true, units);
            server.drain();
            server.trade(false, units);
            server.drain();
        }
        assertHas(COINS, WHEAT);
        assertEquals(8, server.messages.size());
    }

    @Test
    @DisplayName("En pausa no se opera, pero lo pendiente se resuelve")
    void pauseStillSettles() throws SQLException {
        server.trade(false, 10);
        server.step();
        server.step();
        server.crash();
        server.config.set("marketplace.trades-enabled", false);
        server.join();
        server.drain();
        server.trade(false, 10);
        assertEquals(List.of("sold", "paused"), server.messages);
        assertHas(COINS + 20, WHEAT - 10);
    }

    // --- Changes of owner ---

    @Test
    @DisplayName("Si la cuenta cambia de dueño antes de cobrar, paga quien es dueño al cobrar")
    void ownerChangesBeforeTheCharge() throws SQLException {
        server.trade(true, 10);
        server.claimedByBob();
        server.drain();
        assertEquals(COINS, MarketDatabase.coins(server.alice));
        assertEquals(70 - 20, MarketDatabase.coins(server.bob));
        assertHeld(WHEAT + 10);
    }

    @Test
    @DisplayName("El abono de una venta sigue a quien vendió, con y sin traspaso previo")
    void saleFollowsTheSeller() throws SQLException {
        server.trade(false, 10);
        server.step();
        server.step();
        server.claimedByBob();
        server.drain();
        assertEquals((COINS + 20) + "/false", MarketDatabase.handoff(server.alice), "se suma al traspaso que ya existía");
        assertEquals(COINS + 20, MarketDatabase.coins(server.alice));
        assertEquals(70, MarketDatabase.coins(server.bob));
    }

    @Test
    @DisplayName("El reembolso no borra el saldo que ya estaba en el perfil web")
    void refundKeepsTheWebsiteProfile() throws SQLException {
        server.trade(true, 10);
        server.step();
        server.quit();
        server.claimedByBob();
        MarketDatabase.settleOnWebsite(server.alice); // Her other coins are in her profile now.
        server.drain();
        assertEquals("20/true", MarketDatabase.handoff(server.alice));
        assertEquals(COINS, MarketDatabase.coins(server.alice));
        assertEquals(70, MarketDatabase.coins(server.bob));
        server.join();
        assertHeld(WHEAT);
    }

    @Test
    @DisplayName("El reembolso va a la fila nueva de quien compró si vinculó otra cuenta")
    void refundFollowsTheUserToAnotherAccount() throws SQLException {
        server.trade(true, 10);
        server.step();
        server.quit();
        server.link(server.alice, UUID.randomUUID());
        server.drain();
        assertEquals("none", MarketDatabase.handoff(server.alice));
        assertEquals(COINS, MarketDatabase.coins(server.alice));
        assertEquals(0, MarketDatabase.balance(server.account));
    }

    // --- Failures ---

    @Test
    @DisplayName("Desconectarse tras una venta rechazada no pierde los objetos")
    void rejectedSaleKeepsTheItems() throws SQLException {
        MarketDatabase.execute("UPDATE linked_accounts SET web_user_id = NULL WHERE minecraft_uuid = ?", server.account.toString());
        server.trade(false, 10);
        server.quit();
        server.drain();
        server.join();
        server.drain();
        assertHeld(WHEAT);
        assertEquals("none", MarketDatabase.trades(server.account));
    }

    @Test
    @DisplayName("Salir y volver a entrar mientras se registra la orden la revierte, sin tocar al jugador nuevo")
    void reconnectsWhileReserving() throws SQLException {
        Player previous = server.player;
        server.trade(true, 10);
        server.quit();
        server.join();
        server.drain();
        assertTrue(previous.isOnline(), "Bukkit responde por el jugador, no por esta instancia");
        verify(previous, never()).addScoreboardTag(anyString());
        assertEquals("buy 10 trigo -20 reversed", MarketDatabase.trades(server.account));
        assertHas(COINS, WHEAT);
        assertEquals(List.of("not-done"), server.messages);
    }

    @Test
    @DisplayName("Un jugador muerto no recibe la compra y recupera sus monedas")
    void deadPlayersAreRefunded() throws SQLException {
        server.trade(true, 10);
        server.step();
        server.die(true);
        server.drain();
        server.respawn();
        assertHas(COINS, WHEAT);
    }

    @Test
    @DisplayName("Una respuesta perdida o un corte breve se resuelven solos, sin volver a entrar")
    void lostAnswersSettleThemselves() throws SQLException {
        server.breakCommit(1, Fault.UNANSWERED, false); // Charged, but the plugin does not know.
        server.trade(true, 10);
        server.drain();
        assertHas(COINS, WHEAT);

        server.breakCommit(2, Fault.UNANSWERED, false); // Paid, but the plugin does not know.
        server.trade(false, 10);
        server.drain();
        assertHas(COINS + 20, WHEAT - 10);

        server.trade(false, 10);
        server.step();
        server.databaseDown = true;
        server.step();
        server.step();
        server.databaseDown = false;
        server.drain();
        assertHas(COINS + 40, WHEAT - 20);
        assertEquals(List.of("not-done", "sold", "sold"), server.messages);
        assertEquals("buy 10 trigo -20 reversed, sell 10 trigo 20 confirmed, sell 10 trigo 20 confirmed",
                MarketDatabase.trades(server.account));
    }

    @Test
    @DisplayName("Con la base caída, la venta entregada se paga al volver a entrar, una sola vez")
    void saleIsPaidAfterAnOutage() throws SQLException {
        server.trade(false, 10);
        server.step();
        server.databaseDown = true;
        server.drain();
        assertEquals(List.of("delayed"), server.messages);
        assertEquals("sell 10 trigo 20 pending", MarketDatabase.trades(server.account));

        server.databaseDown = false;
        for (int time = 0; time < 3; time++) {
            server.quit();
            server.join();
            server.drain();
            assertHas(COINS + 20, WHEAT - 10);
        }
        assertEquals(List.of("delayed", "sold"), server.messages);
    }

    @Test
    @DisplayName("Una compra cobrada y no entregada se devuelve al volver a entrar, una sola vez")
    void purchaseIsRefundedAfterACrash() throws SQLException {
        server.trade(true, 10);
        server.step();
        server.crash();
        assertEquals(COINS - 20, MarketDatabase.balance(server.account));
        for (int time = 0; time < 3; time++) {
            server.join();
            server.drain();
            assertHas(COINS, WHEAT);
            server.quit();
        }
        assertEquals(List.of("not-done"), server.messages);
    }

    @Test
    @DisplayName("Una orden nueva resuelve primero la que quedó pendiente, sin volver a entrar")
    void nextTradeSettlesThePendingOne() throws SQLException {
        server.trade(false, 10);
        server.step();
        server.databaseDown = true;
        server.drain();
        server.databaseDown = false;
        server.trade(false, 50);
        server.drain();
        assertEquals(List.of("delayed", "pending", "sold"), server.messages);
        assertHas(COINS + 20, WHEAT - 10);
    }

    @Test
    @DisplayName("Un guardado que falla no confirma nada hasta que el archivo tiene el cambio")
    void unsavedInventoryIsNotConfirmed() throws SQLException {
        server.saving = false;
        server.trade(false, 10);
        server.drain();
        assertEquals("sell 10 trigo 20 pending", MarketDatabase.trades(server.account));
        assertEquals(COINS, MarketDatabase.balance(server.account));

        server.crash(); // Without the save, the items are back.
        server.saving = true;
        server.join();
        server.drain();
        assertEquals("sell 10 trigo 20 reversed", MarketDatabase.trades(server.account));
        assertHas(COINS, WHEAT);
    }

    @Test
    @DisplayName("Sin la migración de la Bolsa, entrar y operar no cobran ni dejan nada pendiente")
    void worksWithoutTheMigration() throws SQLException {
        MarketDatabase.execute("DROP TABLE market_trades");
        try {
            server.quit();
            server.join();
            server.drain();
            server.trade(true, 10);
            server.drain();
            assertEquals(List.of("not-done"), server.messages);
            assertHas(COINS, WHEAT);
        } finally {
            MarketDatabase.createTables();
        }
    }

    /**
     * Interrupts every operation before and after each of its steps with everything that can happen there, alone
     * and with each commit failing. Whatever happens, once the player is back nothing is pending and their web
     * balance, their wheat and their coins are worth the same as before.
     */
    @Test
    @DisplayName("Ningún corte en ningún paso pierde ni duplica monedas u objetos")
    void neverLosesNorDuplicates() throws Exception {
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        List<Future<Integer>> runs = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(12)) {
            for (Operation operation : Operation.values()) {
                for (String event : EVENTS.keySet()) {
                    runs.add(executor.submit(() -> playEveryStep(new Interruption(operation, event, 0, null), failures)));
                    for (int commit : new int[] {1, 2}) {
                        for (Fault fault : Fault.values()) {
                            var interruption = new Interruption(operation, event, commit, fault);
                            runs.add(executor.submit(() -> playEveryStep(interruption, failures)));
                        }
                    }
                }
            }
        }
        int played = 0;
        for (Future<Integer> run : runs) played += run.get();
        assertEquals(List.of(), failures, failures.size() + " fallos de " + played);
        assertTrue(played > 2000, "casos: " + played);
    }

    private static final Map<String, Event> EVENTS = new LinkedHashMap<>();

    static {
        EVENTS.put("nada", server -> { });
        EVENTS.put("sale", MarketServer::quit);
        EVENTS.put("sale sin guardarse", server -> { server.saving = false; server.quit(); });
        EVENTS.put("vuelve a entrar", server -> { server.quit(); server.join(); });
        EVENTS.put("vuelve a entrar sin haberse guardado", server -> { server.saving = false; server.quit(); server.join(); });
        EVENTS.put("el servidor se cae", server -> { server.crash(); server.join(); });
        EVENTS.put("el servidor se reinicia", server -> { server.stop(); server.join(); });
        EVENTS.put("muere", server -> server.die(false));
        EVENTS.put("muere y reaparece", server -> { server.die(false); server.respawn(); });
        EVENTS.put("muere con keepInventory y reaparece", server -> { server.die(true); server.respawn(); });
        EVENTS.put("el disco falla", server -> server.saving = false);
        EVENTS.put("la base se cae", server -> server.databaseDown = true);
        EVENTS.put("la base y el servidor se caen", server -> { server.databaseDown = true; server.crash(); server.join(); });
        EVENTS.put("la base se cae, reaparece y sale", server -> {
            server.databaseDown = true;
            server.die(false);
            server.respawn();
            server.quit();
        });
        EVENTS.put("se pausa", server -> {
            server.config.set("marketplace.trades-enabled", false);
            server.config.set("coins.transfers-enabled", false);
        });
        EVENTS.put("Banco no atiende su cola", server -> server.bancoRuns = false);
        EVENTS.put("se desvincula", MarketServer::unlink);
        EVENTS.put("se desvincula y la web lo mueve al perfil", server -> {
            server.unlink();
            MarketDatabase.settleOnWebsite(server.alice);
        });
        EVENTS.put("otra persona reclama la cuenta", MarketServer::claimedByBob);
        EVENTS.put("vincula otra cuenta de Minecraft", server -> server.link(server.alice, UUID.randomUUID()));
    }

    /** Plays the trade again with the interruption one step later, until there is no step left. */
    private int playEveryStep(Interruption interruption, List<String> failures) throws Exception {
        for (int step = 0; ; step++) {
            try (MarketServer played = new MarketServer(world)) {
                if (!play(played, interruption, step)) return step;
                String problem = problem(played, interruption.operation(), step);
                if (problem != null) failures.add(interruption + " tras el paso " + step + ": " + problem);
            }
        }
    }

    /** False when the trade has fewer steps, so there is nothing to interrupt. */
    private static boolean play(MarketServer server, Interruption interruption, int step) throws SQLException {
        if (interruption.commit() > 0) {
            server.breakCommit(interruption.commit(), interruption.fault(), "nada".equals(interruption.event()));
        }
        interruption.operation().start.happen(server);
        for (int done = 0; done < step; done++) {
            if (!server.step()) return false;
        }
        EVENTS.get(interruption.event()).happen(server);
        server.drain();

        // Everything works again and the player comes back, twice.
        server.repair();
        for (int time = 0; time < 2; time++) {
            server.quit();
            server.join();
            server.drain();
        }
        return true;
    }

    private static String problem(MarketServer server, Operation operation, int step) throws SQLException {
        int wheat = server.wheat();
        long cash = server.cash();
        long balance = MarketDatabase.coins(server.alice);
        // Whoever owns the account when the trade is reserved pays or is paid: Bob, only before the first step.
        long bobs = MarketDatabase.coins(server.bob) - 70;
        String trades = MarketDatabase.trades(server.account);
        boolean moved = wheat != WHEAT || cash != CASH;
        boolean worthTheSame = balance + bobs + wheat * WHEAT_PRICE + cash == COINS + WHEAT * WHEAT_PRICE + CASH;
        if (worthTheSame && !trades.contains("pending") && moved == trades.equals(operation.receipt)
                && (bobs == 0 || step == 0)) return null;
        return balance + " KC, " + bobs + " KC de Bob, " + wheat + " de trigo, " + cash + " en monedas, " + trades;
    }

    // --- Helpers ---

    private void spend(long coins) throws SQLException {
        MarketDatabase.execute("UPDATE linked_accounts SET gacha_balance = gacha_balance - ? WHERE web_user_id = ?",
                coins, server.alice);
    }

    private void assertHas(long coins, int wheat) throws SQLException {
        assertEquals(coins, MarketDatabase.coins(server.alice));
        assertHeld(wheat);
    }

    private void assertHeld(int wheat) {
        assertEquals(wheat, server.wheat());
    }
}
