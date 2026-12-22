package com.crystaltides.core.commands;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.modules.MarketplaceModule;
import com.crystaltides.core.modules.MarketplaceModule.MarketItem;
import com.crystaltides.core.managers.ModuleManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class BolsaCommandTest {

    private CrystalCore plugin;
    private ModuleManager moduleManager;
    private MarketplaceModule market;
    private BolsaCommand command;
    private Command mockCmd;

    @BeforeEach
    void setUp() {
        plugin = mock(CrystalCore.class);
        moduleManager = mock(ModuleManager.class);
        market = mock(MarketplaceModule.class);
        mockCmd = mock(Command.class);

        when(plugin.getModuleManager()).thenReturn(moduleManager);
        when(plugin.marketText(any(CommandSender.class), anyString())).thenAnswer(call -> call.getArgument(1));
        when(moduleManager.getModule(MarketplaceModule.class)).thenReturn(market);
        when(market.isEnabled()).thenReturn(true);

        command = new BolsaCommand(plugin);
    }

    @Test
    @DisplayName("Rechaza ejecución si el sender no es un jugador")
    void testNonPlayerSender() {
        CommandSender sender = mock(CommandSender.class);
        boolean result = command.onCommand(sender, mockCmd, "bolsa", new String[0]);

        assertTrue(result);
        verify(sender).sendMessage(Component.text("players-only", NamedTextColor.RED));
    }

    @Test
    @DisplayName("Muestra mensaje si el módulo de mercado está deshabilitado")
    void testMarketDisabled() {
        when(market.isEnabled()).thenReturn(false);
        Player player = mock(Player.class);

        boolean result = command.onCommand(player, mockCmd, "bolsa", new String[0]);

        assertTrue(result);
        verify(player).sendMessage(any(Component.class));
    }

    @Test
    @DisplayName("Muestra catálogo cuando no se pasan argumentos")
    void testOverviewWithoutArgs() {
        Player player = mock(Player.class);
        boolean result = command.onCommand(player, mockCmd, "bolsa", new String[0]);

        assertTrue(result);
        verify(player, atLeastOnce()).sendMessage(any(Component.class));
    }

    @Test
    @DisplayName("Maneja subcomando desconocido mostrando mensaje de uso")
    void testUnknownSubcommand() {
        Player player = mock(Player.class);
        boolean result = command.onCommand(player, mockCmd, "bolsa", new String[]{"desconocido"});

        assertTrue(result);
        verify(player).sendMessage(any(Component.class));
    }

    @Test
    @DisplayName("En pausa, comprar y vender solo muestran el aviso")
    void testTradesArePaused() {
        for (String action : new String[]{"buy", "sell", "comprar", "vender"}) {
            Player player = mock(Player.class);
            command.onCommand(player, mockCmd, "bolsa", new String[]{action});
            command.onCommand(player, mockCmd, "bolsa", new String[]{action, "trigo", "5"});
            verify(player, times(2)).sendMessage(Component.text("paused", NamedTextColor.RED));
            verifyNoMoreInteractions(ignoreStubs(player));
        }
        verify(market, never()).trade(any(), any(), anyInt(), anyBoolean());
        assertEquals(List.of("ver"), command.onTabComplete(mock(Player.class), mockCmd, "bolsa", new String[]{""}));
    }

    @Test
    @DisplayName("Activa, comprar y vender pasan el recurso y la cantidad")
    void testTrades() {
        Player player = mock(Player.class);
        MarketItem wheat = new MarketItem("trigo", "wheat", Material.WHEAT, 2);
        when(market.tradesEnabled()).thenReturn(true);
        when(market.getItem("trigo")).thenReturn(wheat);

        command.onCommand(player, mockCmd, "bolsa", new String[]{"comprar", "trigo", "5"});
        verify(market).trade(player, wheat, 5, true);
        command.onCommand(player, mockCmd, "bolsa", new String[]{"sell", "trigo"});
        verify(market).trade(player, wheat, 1, false);
        command.onCommand(player, mockCmd, "bolsa", new String[]{"sell", "trigo", "muchos"});
        verify(market).trade(player, wheat, 0, false);

        command.onCommand(player, mockCmd, "bolsa", new String[]{"buy"});
        verify(player).sendMessage(Component.text("usage", NamedTextColor.YELLOW));
        command.onCommand(player, mockCmd, "bolsa", new String[]{"buy", "diamante", "5"});
        verify(player).sendMessage(Component.text("invalid-item", NamedTextColor.RED));
        verifyNoMoreInteractions(ignoreStubs(player));
    }

    @Test
    @DisplayName("El piloto vende trigo a 2 KC y hierro a 15 KC, y nada más")
    void testCatalog() {
        MarketplaceModule real = new MarketplaceModule(plugin);
        assertEquals(List.of(new MarketItem("trigo", "wheat", Material.WHEAT, 2),
                new MarketItem("hierro", "iron", Material.IRON_INGOT, 15)), real.getCatalog());
        assertEquals("trigo", real.getItem("Wheat").id());
        assertNull(real.getItem("diamante"));
    }

    @Test
    @DisplayName("Todo viene en pausa, y los textos están completos en español y en inglés")
    void testBundledConfig() throws Exception {
        YamlConfiguration config = YamlConfiguration.loadConfiguration(
                Files.newBufferedReader(Path.of("src/main/resources/config.yml")));
        assertFalse(config.getBoolean("marketplace.trades-enabled", true));
        assertFalse(config.getBoolean("coins.transfers-enabled", true));
        Set<String> spanish = config.getConfigurationSection("messages.marketplace.es").getKeys(false);
        assertEquals(spanish, config.getConfigurationSection("messages.marketplace.en").getKeys(false));

        StringBuilder code = new StringBuilder();
        for (String file : new String[]{"commands/BolsaCommand", "commands/CoinsCommand", "modules/MarketplaceModule"}) {
            code.append(Files.readString(Path.of("src/main/java/com/crystaltides/core/" + file + ".java")));
        }
        for (String key : spanish) assertTrue(code.indexOf('"' + key + '"') >= 0, key + " no se usa");
        var used = Pattern.compile("(?:marketText|reply|tell|finish|onDatabase|amountText)\\([^\"]*\"([a-z-]+)\"|(?:return|[?:]) \"([a-z-]+)\"")
                .matcher(code).results().map(match -> match.group(1) != null ? match.group(1) : match.group(2)).toList();
        assertTrue(used.size() > 30);
        for (String key : used) assertTrue(spanish.contains(key), key + " no tiene texto");
    }
}
