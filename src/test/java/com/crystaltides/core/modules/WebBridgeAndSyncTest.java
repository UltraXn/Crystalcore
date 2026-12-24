package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.managers.ModuleManager;
import com.crystaltides.core.modules.MarketTradeLedger.Reservation;
import com.crystaltides.core.modules.MarketTradeLedger.Trade;
import com.crystaltides.core.modules.ProfileModule;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebBridgeAndSyncTest {

    @Test
    @DisplayName("Un comando aceptado no se marca ejecutado si el módulo se desactiva antes del main thread")
    void acceptedCommandIsNotLostOnReloadBeforeMainThreadDispatch() throws Exception {
        CrystalCore plugin = mock(CrystalCore.class);
        ModuleManager modules = mock(ModuleManager.class);
        DatabaseModule db = mock(DatabaseModule.class);
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        FileConfiguration config = mock(FileConfiguration.class);
        PluginCommand linkCmd = mock(PluginCommand.class);
        PluginCommand unlinkCmd = mock(PluginCommand.class);
        ConsoleCommandSender console = mock(ConsoleCommandSender.class);

        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.isEnabled()).thenReturn(true);
        when(server.getPluginManager()).thenReturn(pm);
        when(server.getScheduler()).thenReturn(scheduler);
        when(modules.getModule(DatabaseModule.class)).thenReturn(db);
        when(config.getString("webbridge.command-hmac-secret", "")).thenReturn("");
        when(config.getStringList("webbridge.command-allowlist")).thenReturn(List.of("say", "crystalcore"));
        when(config.getString("websocket-url", "ws://localhost:3001")).thenReturn("ws://localhost:3001");
        when(config.getString("websocket-token", "")).thenReturn("");
        when(plugin.getCommand("link")).thenReturn(linkCmd);
        when(plugin.getCommand("unlink")).thenReturn(unlinkCmd);

        Connection conn = mock(Connection.class);
        PreparedStatement selectPs = mock(PreparedStatement.class);
        PreparedStatement updatePs = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(db.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(contains("SELECT id, command"))).thenReturn(selectPs);
        when(conn.prepareStatement(contains("UPDATE web_pending_commands"))).thenReturn(updatePs);
        when(selectPs.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getInt("id")).thenReturn(42);
        when(rs.getString("command")).thenReturn("say hola");
        when(updatePs.executeUpdate()).thenReturn(1);

        List<Runnable> mainTasks = new ArrayList<>();
        List<Runnable> asyncTasks = new ArrayList<>();
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            mainTasks.add(inv.getArgument(1));
            return mock(BukkitTask.class);
        });
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            asyncTasks.add(inv.getArgument(1));
            return mock(BukkitTask.class);
        });
        when(scheduler.runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), anyLong(), anyLong()))
                .thenReturn(mock(BukkitTask.class));

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(pm);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getConsoleSender).thenReturn(console);
            bukkit.when(() -> Bukkit.dispatchCommand(eq(console), eq("say hola"))).thenReturn(true);

            WebBridgeModule bridge = new WebBridgeModule(plugin);
            bridge.onEnable();

            bridge.checkForCommands();
            assertEquals(1, mainTasks.size());
            // Not marked executed yet!
            verify(updatePs, never()).executeUpdate();

            // Simulate /crystalcore reload disabling the module before main-thread tick runs
            bridge.onDisable();
            mainTasks.get(0).run();

            // Neither dispatched nor marked executed
            bukkit.verify(() -> Bukkit.dispatchCommand(any(), anyString()), never());
            verify(updatePs, never()).executeUpdate();
            assertTrue(asyncTasks.isEmpty());
        }
    }

    @Test
    @DisplayName("Un comando aceptado se despacha primero y luego se marca ejecutado; polls solapados no duplican")
    void acceptedCommandDispatchesOnceThenMarksExecuted() throws Exception {
        CrystalCore plugin = mock(CrystalCore.class);
        ModuleManager modules = mock(ModuleManager.class);
        DatabaseModule db = mock(DatabaseModule.class);
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        FileConfiguration config = mock(FileConfiguration.class);
        PluginCommand linkCmd = mock(PluginCommand.class);
        PluginCommand unlinkCmd = mock(PluginCommand.class);
        ConsoleCommandSender console = mock(ConsoleCommandSender.class);

        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.isEnabled()).thenReturn(true);
        when(server.getPluginManager()).thenReturn(pm);
        when(server.getScheduler()).thenReturn(scheduler);
        when(modules.getModule(DatabaseModule.class)).thenReturn(db);
        when(config.getString("webbridge.command-hmac-secret", "")).thenReturn("");
        when(config.getStringList("webbridge.command-allowlist")).thenReturn(List.of("say"));
        when(config.getString("websocket-url", "ws://localhost:3001")).thenReturn("ws://localhost:3001");
        when(config.getString("websocket-token", "")).thenReturn("");
        when(plugin.getCommand("link")).thenReturn(linkCmd);
        when(plugin.getCommand("unlink")).thenReturn(unlinkCmd);

        Connection conn = mock(Connection.class);
        PreparedStatement selectPs = mock(PreparedStatement.class);
        PreparedStatement updatePs = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(db.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(contains("SELECT id, command"))).thenReturn(selectPs);
        when(conn.prepareStatement(contains("UPDATE web_pending_commands"))).thenReturn(updatePs);
        when(selectPs.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false, true, false);
        when(rs.getInt("id")).thenReturn(77);
        when(rs.getString("command")).thenReturn("say hola");
        when(updatePs.executeUpdate()).thenReturn(1);

        List<Runnable> mainTasks = new ArrayList<>();
        List<Runnable> asyncTasks = new ArrayList<>();
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            mainTasks.add(inv.getArgument(1));
            return mock(BukkitTask.class);
        });
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            asyncTasks.add(inv.getArgument(1));
            return mock(BukkitTask.class);
        });
        when(scheduler.runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), anyLong(), anyLong()))
                .thenReturn(mock(BukkitTask.class));

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(pm);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getConsoleSender).thenReturn(console);
            bukkit.when(() -> Bukkit.dispatchCommand(eq(console), eq("say hola"))).thenReturn(true);

            WebBridgeModule bridge = new WebBridgeModule(plugin);
            bridge.onEnable();

            bridge.checkForCommands();
            // Second overlapping poll sees same id=77 while first is still in flight
            bridge.checkForCommands();
            assertEquals(1, mainTasks.size());

            mainTasks.get(0).run();
            // Dispatch ran before DB update was executed
            verify(updatePs, never()).executeUpdate();
            assertEquals(1, asyncTasks.size());
            asyncTasks.get(0).run();
            bukkit.verify(() -> Bukkit.dispatchCommand(eq(console), eq("say hola")), times(1));
            verify(updatePs, times(1)).executeUpdate();
        }
    }

    @Test
    @DisplayName("ProfileModule cancela el task de Redis en onDisable y limpia perfiles cuya fila desaparece")
    void profileModuleCancelsTaskAndClearsMissingRows() throws Exception {
        CrystalCore plugin = mock(CrystalCore.class);
        ModuleManager modules = mock(ModuleManager.class);
        DatabaseModule db = mock(DatabaseModule.class);
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        BukkitTask redisTask = mock(BukkitTask.class);

        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(server.getPluginManager()).thenReturn(pm);
        when(server.getScheduler()).thenReturn(scheduler);
        when(modules.getModule(DatabaseModule.class)).thenReturn(db);
        when(scheduler.runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), anyLong(), anyLong()))
                .thenReturn(redisTask);

        Connection conn = mock(Connection.class);
        PreparedStatement loadPs = mock(PreparedStatement.class);
        PreparedStatement refreshPs = mock(PreparedStatement.class);
        PreparedStatement savePs = mock(PreparedStatement.class);
        ResultSet loadRs = mock(ResultSet.class);
        ResultSet refreshRs = mock(ResultSet.class);

        when(db.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(contains("SELECT discord_id, web_user_id, blocks_mined"))).thenReturn(loadPs);
        when(conn.prepareStatement(contains("SELECT discord_id, web_user_id, gacha_balance"))).thenReturn(refreshPs);
        when(conn.prepareStatement(contains("UPDATE linked_accounts SET blocks_mined"))).thenReturn(savePs);
        when(loadPs.executeQuery()).thenReturn(loadRs);
        when(refreshPs.executeQuery()).thenReturn(refreshRs);

        when(loadRs.next()).thenReturn(true);
        when(loadRs.getString("discord_id")).thenReturn("disc-1");
        when(loadRs.getString("web_user_id")).thenReturn("web-1");
        when(loadRs.getInt("blocks_mined")).thenReturn(5);
        when(loadRs.getInt("kills")).thenReturn(1);
        when(loadRs.getInt("deaths")).thenReturn(0);
        when(loadRs.getLong("gacha_balance")).thenReturn(500L);

        // On refresh, the row is gone (unlinked/deleted)
        when(refreshRs.next()).thenReturn(false);

        ProfileModule profiles = new ProfileModule(plugin);
        profiles.onEnable();
        UUID id = UUID.randomUUID();
        var login = mock(org.bukkit.event.player.AsyncPlayerPreLoginEvent.class);
        when(login.getLoginResult()).thenReturn(org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.ALLOWED);
        when(login.getUniqueId()).thenReturn(id);
        when(login.getName()).thenReturn("Steve");
        profiles.onAsyncLogin(login);
        assertTrue(profiles.getProfile(id).isLinked());
        assertEquals(500L, profiles.getProfile(id).getKillucoins());

        profiles.refreshLinks();
        assertFalse(profiles.getProfile(id).isLinked());
        assertEquals(0L, profiles.getProfile(id).getKillucoins());

        profiles.onDisable();
        verify(redisTask, times(1)).cancel();
    }

    @Test
    @DisplayName("addUnlockedTiers bloquea la fila con FOR UPDATE y guarda JSON array fusionado")
    void addUnlockedTiersLocksRowAndWritesJsonArray() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement selectPs = mock(PreparedStatement.class);
        PreparedStatement updatePs = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);

        when(conn.prepareStatement(contains("FOR UPDATE"))).thenReturn(selectPs);
        when(conn.prepareStatement(contains("UPDATE linked_accounts SET unlocked_tiers"))).thenReturn(updatePs);
        when(selectPs.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString("minecraft_uuid")).thenReturn("00000000-0000-0000-0000-000000000001");
        when(rs.getString("web_user_id")).thenReturn("web-1");
        when(rs.getString("discord_id")).thenReturn(null);
        when(rs.getString("discord_tag")).thenReturn(null);
        when(rs.getLong("balance")).thenReturn(100L);
        when(rs.getString("unlocked_tiers")).thenReturn("[\"tier_oro\"]");

        LinkedBalance lb = new LinkedBalance(() -> conn);
        String merged = lb.addUnlockedTiers(UUID.fromString("00000000-0000-0000-0000-000000000001"), Set.of("tier_bronce"));

        assertEquals("[\"tier_oro\",\"tier_bronce\"]", merged);
        InOrder order = inOrder(conn, selectPs, updatePs);
        order.verify(conn).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        order.verify(conn).setAutoCommit(false);
        order.verify(selectPs).executeQuery();
        ArgumentCaptor<Object> valueCap = ArgumentCaptor.forClass(Object.class);
        order.verify(updatePs).setObject(eq(1), valueCap.capture());
        assertEquals("[\"tier_oro\",\"tier_bronce\"]", valueCap.getValue());
        order.verify(updatePs).executeUpdate();
        order.verify(conn).commit();

        // SQL failure rolls back transaction instead of leaving partial state
        Connection failingConn = mock(Connection.class);
        when(failingConn.prepareStatement(anyString())).thenThrow(new SQLException("boom"));
        assertThrows(SQLException.class, () ->
                new LinkedBalance(() -> failingConn).addUnlockedTiers(UUID.randomUUID(), Set.of("tier_oro")));
        verify(failingConn).rollback();
    }

    @Test
    @DisplayName("MarketTradeLedger.reserve rechaza Long.MIN_VALUE y saldo negativo sin desbordar ni debitar")
    void reservePreventsArithmeticUnderflow() throws Exception {
        for (long[] scenario : new long[][]{{100L, Long.MIN_VALUE}, {-2L, Long.MIN_VALUE}, {-2L, -Long.MAX_VALUE}}) {
            Connection conn = mock(Connection.class);
            PreparedStatement accountPs = mock(PreparedStatement.class);
            PreparedStatement pendingPs = mock(PreparedStatement.class);
            ResultSet accountRs = mock(ResultSet.class);
            ResultSet pendingRs = mock(ResultSet.class);

            when(conn.prepareStatement(contains("FROM linked_accounts"))).thenReturn(accountPs);
            when(conn.prepareStatement(contains("FROM market_trades"))).thenReturn(pendingPs);
            when(accountPs.executeQuery()).thenReturn(accountRs);
            when(pendingPs.executeQuery()).thenReturn(pendingRs);

            when(accountRs.next()).thenReturn(true);
            when(accountRs.getString("web_user_id")).thenReturn("web-1");
            when(accountRs.getString("discord_id")).thenReturn(null);
            when(accountRs.getLong("balance")).thenReturn(scenario[0]);
            when(pendingRs.next()).thenReturn(false);

            MarketTradeLedger ledger = new MarketTradeLedger(new LinkedBalance(() -> conn));
            Trade extreme = new Trade(UUID.randomUUID(), UUID.randomUUID(), "monedas", 1, scenario[1]);
            assertEquals(Reservation.INSUFFICIENT_FUNDS, ledger.reserve(extreme),
                    "Failed for balance=" + scenario[0] + " delta=" + scenario[1]);
            verify(conn, never()).prepareStatement(contains("UPDATE linked_accounts"));
        }
    }

    @Test
    @DisplayName("/crystalcore sync <jugador> programa refreshLinks y rechaza argumentos vacíos")
    void crystalCoreSyncCommandRefreshesProfiles() {
        CrystalCore plugin = mock(CrystalCore.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        ModuleManager modules = mock(ModuleManager.class);
        ProfileModule profiles = mock(ProfileModule.class);
        Server server = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        FileConfiguration config = mock(FileConfiguration.class);
        ConsoleCommandSender console = mock(ConsoleCommandSender.class);
        Command cmd = mock(Command.class);

        try {
            var mmField = CrystalCore.class.getDeclaredField("moduleManager");
            mmField.setAccessible(true);
            mmField.set(plugin, modules);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        org.mockito.Mockito.doReturn(config).when(plugin).getConfig();
        org.mockito.Mockito.doReturn(server).when(plugin).getServer();
        when(server.getScheduler()).thenReturn(scheduler);
        when(config.getString("messages.prefix", "§b§l[CrystalCore] §8» §7")).thenReturn("[CC] ");
        when(config.getString("language", "es")).thenReturn("es");
        when(console.hasPermission("crystalcore.admin")).thenReturn(true);
        when(cmd.getName()).thenReturn("crystalcore");
        when(modules.getModule(ProfileModule.class)).thenReturn(profiles);
        when(profiles.isEnabled()).thenReturn(true);

        List<Runnable> scheduled = new ArrayList<>();
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            scheduled.add(inv.getArgument(1));
            return mock(BukkitTask.class);
        });

        // Missing player arg -> false and nothing scheduled
        assertFalse(plugin.onCommand(console, cmd, "crystalcore", new String[]{"sync"}));
        assertTrue(scheduled.isEmpty());

        // Valid player arg -> true and runs profiles.refreshLinks()
        assertTrue(plugin.onCommand(console, cmd, "crystalcore", new String[]{"sync", "Steve"}));
        assertEquals(1, scheduled.size());
        scheduled.get(0).run();
        verify(profiles, times(1)).refreshLinks();
    }
}
