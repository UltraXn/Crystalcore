package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.managers.ModuleManager;
import org.bukkit.Server;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A whole session of a player whose balance changes on the website while they are online. */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class ProfileSaveTest {

    // Its own schema: this table needs more columns than the one of LinkedBalanceTest.
    private static Connection connect() throws SQLException {
        Connection conn = DriverManager.getConnection(System.getenv("CT_TEST_JDBC"));
        try (var statement = conn.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS crystalcore_profiles");
        }
        conn.setCatalog("crystalcore_profiles");
        return conn;
    }

    @BeforeEach
    void createTable() throws SQLException {
        execute("""
                CREATE TABLE IF NOT EXISTS linked_accounts (
                    minecraft_uuid VARCHAR(36) PRIMARY KEY, discord_id VARCHAR(20), web_user_id VARCHAR(100),
                    blocks_mined INT DEFAULT 0, kills INT DEFAULT 0, deaths INT DEFAULT 0, last_seen BIGINT,
                    gacha_balance BIGINT DEFAULT 0)
                """);
    }

    @Test
    @DisplayName("Salir del servidor no devuelve las monedas gastadas en la web")
    void quittingKeepsTheWebBalance() throws Exception {
        UUID player = UUID.randomUUID();
        execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, gacha_balance) VALUES (?, 'web-user', 1000)", player);

        BancoModule banco = mock(BancoModule.class);
        when(banco.isEnabled()).thenReturn(true);
        ProfileModule profiles = profiles(banco);
        profiles.onAsyncLogin(login(player));
        assertTrue(profiles.getProfile(player).isLinked());
        verify(banco, never()).syncProfile(profiles.getProfile(player));

        execute("UPDATE linked_accounts SET gacha_balance = 100 WHERE minecraft_uuid = ?", player);
        profiles.getProfile(player).addBlockMined();
        profiles.onDisable();

        assertEquals("100/1", stored(player));
    }

    @Test
    @DisplayName("Una fila sin vínculos no cuenta como cuenta vinculada")
    void rowWithoutLinksIsNotLinked() throws Exception {
        UUID player = UUID.randomUUID();
        execute("INSERT INTO linked_accounts (minecraft_uuid) VALUES (?)", player);
        ProfileModule profiles = profiles(null);
        profiles.onAsyncLogin(login(player));
        assertFalse(profiles.getProfile(player).isLinked());
    }

    @Test
    @DisplayName("Un cambio de vínculo actualiza también la cuenta anterior del usuario")
    void refreshesEveryAffectedProfile() throws Exception {
        UUID previous = UUID.randomUUID();
        UUID current = UUID.randomUUID();
        String user = UUID.randomUUID().toString();
        execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, discord_id, gacha_balance) VALUES (?, ?, '111', 500)", previous, user);
        execute("INSERT INTO linked_accounts (minecraft_uuid) VALUES (?)", current);
        ProfileModule profiles = profiles(null);
        profiles.onAsyncLogin(login(previous));
        profiles.onAsyncLogin(login(current));
        profiles.getProfile(current).addBlockMined();

        execute("UPDATE linked_accounts SET web_user_id = NULL, discord_id = NULL, gacha_balance = 0 WHERE minecraft_uuid = ?", previous);
        execute("UPDATE linked_accounts SET web_user_id = ?, discord_id = '111', gacha_balance = 500 WHERE minecraft_uuid = ?", user, current);
        profiles.refreshLinks();

        assertFalse(profiles.getProfile(previous).isLinked());
        assertEquals(0, profiles.getProfile(previous).getKillucoins());
        assertEquals(500, profiles.getProfile(current).getKillucoins());
        assertEquals("111", profiles.getProfile(current).getDiscordId());
        assertEquals(1, profiles.getProfile(current).getBlocksMined());
    }

    private static AsyncPlayerPreLoginEvent login(UUID player) {
        AsyncPlayerPreLoginEvent login = mock(AsyncPlayerPreLoginEvent.class);
        when(login.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);
        when(login.getUniqueId()).thenReturn(player);
        when(login.getName()).thenReturn("Player");
        return login;
    }

    private static ProfileModule profiles(BancoModule banco) throws SQLException {
        CrystalCore plugin = mock(CrystalCore.class);
        ModuleManager modules = mock(ModuleManager.class);
        DatabaseModule database = mock(DatabaseModule.class);
        Server server = mock(Server.class);
        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        when(server.getScheduler()).thenReturn(mock(BukkitScheduler.class));
        when(modules.getModule(DatabaseModule.class)).thenReturn(database);
        when(modules.getModule(BancoModule.class)).thenReturn(banco);
        when(database.getConnection()).thenAnswer(call -> connect());
        ProfileModule profiles = new ProfileModule(plugin);
        profiles.onEnable();
        return profiles;
    }

    private static String stored(UUID player) throws SQLException {
        try (Connection conn = connect(); var query = conn.prepareStatement(
                "SELECT CONCAT(gacha_balance, '/', blocks_mined) FROM linked_accounts WHERE minecraft_uuid = ?")) {
            query.setString(1, player.toString());
            try (var row = query.executeQuery()) {
                assertTrue(row.next());
                return row.getString(1);
            }
        }
    }

    private static void execute(String sql, Object... params) throws SQLException {
        try (Connection conn = connect(); var statement = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) statement.setString(i + 1, params[i].toString());
            statement.execute();
        }
    }
}
