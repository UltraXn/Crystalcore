package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.managers.ModuleManager;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** /link and /unlink against a real database. The scheduler runs every task at once. */
@EnabledIfEnvironmentVariable(named = "CT_TEST_JDBC", matches = "jdbc:mysql:.*")
class LinkCommandTest {

    private final UUID id = UUID.randomUUID();
    private final Player player = mock(Player.class);
    private final ProfileModule profiles = mock(ProfileModule.class);
    private WebBridgeModule bridge;
    private MockedStatic<Bukkit> bukkit;

    private static Connection connect() throws SQLException {
        Connection conn = DriverManager.getConnection(System.getenv("CT_TEST_JDBC"));
        try (var statement = conn.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS crystalcore_commands");
        }
        conn.setCatalog("crystalcore_commands");
        return conn;
    }

    @BeforeEach
    void setUp() throws Exception {
        execute("CREATE TABLE IF NOT EXISTS linked_accounts (minecraft_uuid VARCHAR(36) PRIMARY KEY, "
                + "minecraft_name VARCHAR(16), discord_id VARCHAR(20) UNIQUE, discord_tag VARCHAR(100), "
                + "web_user_id VARCHAR(100) UNIQUE, gacha_balance BIGINT DEFAULT 0, unlocked_tiers TEXT)");
        execute("CREATE TABLE IF NOT EXISTS universal_links (code VARCHAR(10) PRIMARY KEY, source VARCHAR(20), "
                + "source_id VARCHAR(100), expires_at BIGINT)");
        execute("DELETE FROM universal_links");
        execute(LinkedBalance.CREATE_HANDOFFS);

        DatabaseModule database = mock(DatabaseModule.class);
        when(database.getConnection()).thenAnswer(call -> connect());
        ModuleManager modules = mock(ModuleManager.class);
        when(modules.getModule(ProfileModule.class)).thenReturn(profiles);
        CrystalCore plugin = mock(CrystalCore.class);
        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        bridge = new WebBridgeModule(plugin);
        var field = WebBridgeModule.class.getDeclaredField("databaseModule");
        field.setAccessible(true);
        field.set(bridge, database);

        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("Player");
        when(profiles.isEnabled()).thenReturn(true);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(scheduler.runTaskAsynchronously(any(Plugin.class), any(Runnable.class))).thenAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        });
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    @Test
    @DisplayName("Vincular y desvincular responden aunque el módulo de perfiles esté desactivado")
    void worksWithoutProfiles() throws SQLException {
        when(profiles.isEnabled()).thenReturn(false);
        code(UUID.randomUUID().toString());
        run("link", "ABC123");
        verify(player).sendMessage(contains("vinculada con web"));
        run("unlink");
        verify(player).sendMessage(contains("desvinculada"));
        verify(profiles, never()).refreshLinks();
    }

    @Test
    @DisplayName("Solo se releen los perfiles cuando cambia un vínculo")
    void refreshesOnlyAfterAChange() throws SQLException {
        run("link", "NOPE");
        run("unlink");
        verify(profiles, never()).refreshLinks();

        code(UUID.randomUUID().toString());
        run("link", "ABC123");
        run("unlink");
        verify(profiles, times(2)).refreshLinks();
    }

    @Test
    @DisplayName("Un saldo imposible de sumar no cambia nada y se avisa al jugador")
    void reportsOverflow() throws SQLException {
        String user = UUID.randomUUID().toString();
        execute("INSERT INTO linked_accounts (minecraft_uuid, web_user_id, gacha_balance) VALUES ('"
                + UUID.randomUUID() + "', '" + user + "', " + Long.MAX_VALUE + ")");
        execute("INSERT INTO linked_accounts (minecraft_uuid, gacha_balance) VALUES ('" + id + "', 1)");
        code(user);
        run("link", "ABC123");
        verify(player).sendMessage(contains("Error"));
        verify(profiles, never()).refreshLinks();
        assertEquals(Long.MAX_VALUE, number("SELECT gacha_balance FROM linked_accounts WHERE web_user_id = '" + user + "'"));
        assertEquals(1, number("SELECT gacha_balance FROM linked_accounts WHERE minecraft_uuid = '" + id
                + "' AND web_user_id IS NULL"));
        assertEquals(1, number("SELECT COUNT(*) FROM universal_links WHERE code = 'ABC123'"));
    }

    private void run(String name, String... args) {
        Command command = mock(Command.class);
        when(command.getName()).thenReturn(name);
        bridge.onCommand(player, command, name, args);
    }

    private static void code(String webUser) throws SQLException {
        execute("INSERT INTO universal_links VALUES ('ABC123', 'web', '" + webUser + "', " + Long.MAX_VALUE + ")");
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
