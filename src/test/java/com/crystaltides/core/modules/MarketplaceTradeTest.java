package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.managers.ModuleManager;
import com.crystaltides.core.modules.MarketplaceModule.MarketItem;
import com.crystaltides.core.profile.CrystalProfile;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Trades against a real balance. The scheduler runs every task at once. */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class MarketplaceTradeTest {

    private final UUID id = UUID.randomUUID();
    private final String payer = UUID.randomUUID().toString();
    private final Player player = mock(Player.class);
    private final PlayerInventory inventory = mock(PlayerInventory.class);
    private final DatabaseModule database = mock(DatabaseModule.class);
    private final MarketItem diamond = new MarketItem("diamante", "Diamante", Material.DIAMOND, 100, 30, 350);
    private MarketplaceModule market;
    private CrystalProfile profile;
    private MockedStatic<Bukkit> bukkit;
    private MockedConstruction<ItemStack> stacks;

    private static Connection connect() throws SQLException {
        Connection conn = DriverManager.getConnection(System.getenv("CT_TEST_JDBC"));
        try (var statement = conn.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS crystalcore_market");
        }
        conn.setCatalog("crystalcore_market");
        return conn;
    }

    @BeforeEach
    void setUp() throws SQLException {
        execute("CREATE TABLE IF NOT EXISTS linked_accounts (minecraft_uuid VARCHAR(36) PRIMARY KEY, "
                + "minecraft_name VARCHAR(16), web_user_id VARCHAR(100) UNIQUE, gacha_balance BIGINT DEFAULT 0, unlocked_tiers TEXT)");
        execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, gacha_balance) VALUES ('" + id + "', '" + payer + "', 250)");
        execute(LinkedBalance.CREATE_HANDOFFS);

        profile = new CrystalProfile(id, "Player");
        profile.setLinked(true);
        profile.setWebUserId(payer);
        profile.setKillucoins(9999); // Outdated on purpose: the website spent the difference.
        ProfileModule profiles = mock(ProfileModule.class);
        when(profiles.getProfile(id)).thenReturn(profile);
        when(database.getConnection()).thenAnswer(call -> connect());
        ModuleManager modules = mock(ModuleManager.class);
        when(modules.getModule(ProfileModule.class)).thenReturn(profiles);
        when(modules.getModule(DatabaseModule.class)).thenReturn(database);
        CrystalCore plugin = mock(CrystalCore.class);
        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        market = new MarketplaceModule(plugin);

        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getMaxStackSize()).thenReturn(64);
        when(inventory.addItem(any(ItemStack.class))).thenReturn(new HashMap<>());

        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(scheduler.runTask(any(Plugin.class), any(Runnable.class))).thenAnswer(call -> run(call.getArgument(1)));
        when(scheduler.runTaskAsynchronously(any(Plugin.class), any(Runnable.class))).thenAnswer(call -> run(call.getArgument(1)));
        stacks = mockConstruction(ItemStack.class, (stack, context) -> when(stack.getMaxStackSize()).thenReturn(64));
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
        stacks.close();
    }

    @Test
    @DisplayName("La compra descuenta del saldo guardado y entrega los objetos")
    void buys() throws SQLException {
        contents((ItemStack) null);
        market.buyItem(player, diamond, 2);
        assertEquals(50, balance());
        assertEquals(50, profile.getKillucoins());
        verify(inventory).addItem(any(ItemStack.class));
    }

    @Test
    @DisplayName("No se compra con monedas que la web ya gastó")
    void rejectsSpentCoins() throws SQLException {
        contents((ItemStack) null);
        market.buyItem(player, diamond, 3);
        assertEquals(250, balance());
        verify(inventory, never()).addItem(any(ItemStack.class));
    }

    @Test
    @DisplayName("Si el jugador se fue antes de la entrega, recupera sus monedas")
    void refundsUndelivered() throws SQLException {
        contents((ItemStack) null);
        when(player.isOnline()).thenReturn(false);
        market.buyItem(player, diamond, 2);
        assertEquals(250, balance());
        verify(inventory, never()).addItem(any(ItemStack.class));
    }

    @Test
    @DisplayName("La venta retira los objetos y suma sobre el saldo guardado")
    void sells() throws SQLException {
        contents(diamonds(5));
        market.sellItem(player, diamond, 5);
        assertEquals(750, balance());
        verify(inventory).setItem(0, null);
        verify(inventory, never()).addItem(any(ItemStack.class));
    }

    @Test
    @DisplayName("Si la base de datos falla, la venta devuelve los objetos y permite reintentar")
    void returnsItemsWhenTheSaleFails() throws SQLException {
        contents(diamonds(5));
        when(database.getConnection()).thenThrow(new SQLException("down"));
        market.sellItem(player, diamond, 5);
        assertEquals(250, balance());
        verify(inventory).addItem(any(ItemStack.class));
        assertTrue(market.sellItem(player, diamond, 5));
    }

    @Test
    @DisplayName("Si otra persona vincula la cuenta antes del reembolso, los KC vuelven a quien pagó")
    void refundsThePayerAfterARelink() throws SQLException {
        contents((ItemStack) null);
        String other = UUID.randomUUID().toString();
        when(player.isOnline()).thenAnswer(call -> {
            link(other);
            return false;
        });
        market.buyItem(player, diamond, 2);
        assertEquals(0, balance());
        assertEquals(250, number("SELECT balance FROM web_balance_handoffs WHERE web_user_id = '" + payer + "'"));
    }

    @Test
    @DisplayName("Si la cuenta cambió de dueño en la web, la venta no le paga y el siguiente intento usa el vínculo actual")
    void sellsOnlyForTheCurrentOwner() throws SQLException {
        contents(diamonds(5));
        String other = UUID.randomUUID().toString();
        link(other);
        market.sellItem(player, diamond, 5);
        assertEquals(0, balance());
        verify(inventory).addItem(any(ItemStack.class));

        assertEquals(other, profile.getWebUserId());
        market.sellItem(player, diamond, 5);
        assertEquals(500, balance());
    }

    private void link(String webUser) throws SQLException {
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);
            LinkedBalance.linkWeb(conn, webUser, id.toString(), "Player");
            conn.commit();
        }
    }

    private static Object run(Runnable task) {
        task.run();
        return null;
    }

    private void contents(ItemStack... items) {
        when(inventory.getStorageContents()).thenReturn(items);
    }

    private static ItemStack diamonds(int amount) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(Material.DIAMOND);
        when(stack.getAmount()).thenReturn(amount);
        return stack;
    }

    private long balance() throws SQLException {
        return number("SELECT gacha_balance FROM linked_accounts WHERE minecraft_uuid = '" + id + "'");
    }

    private static long number(String sql) throws SQLException {
        try (Connection conn = connect(); var statement = conn.createStatement(); var row = statement.executeQuery(sql)) {
            assertTrue(row.next());
            return row.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection conn = connect(); var statement = conn.createStatement()) {
            statement.execute(sql);
        }
    }
}
