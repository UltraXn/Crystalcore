package com.crystaltides.core.commands;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.managers.ModuleManager;
import com.crystaltides.core.modules.MarketplaceModule;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CoinsCommandTest {

    private final CrystalCore plugin = mock(CrystalCore.class);
    private final MarketplaceModule market = mock(MarketplaceModule.class);
    private final Player player = mock(Player.class);
    private final CoinsCommand command = new CoinsCommand(plugin);

    @BeforeEach
    void setUp() {
        ModuleManager modules = mock(ModuleManager.class);
        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.marketText(any(CommandSender.class), anyString())).thenAnswer(call -> call.getArgument(1));
        when(modules.getModule(MarketplaceModule.class)).thenReturn(market);
        when(market.isEnabled()).thenReturn(true);
        when(market.coinsEnabled()).thenReturn(true);
    }

    @Test
    @DisplayName("Pasa la cantidad o todo, y solo acepta cifras")
    void transfers() {
        run("depositar", "250");
        verify(market).transfer(player, 250, true);
        run("retirar", "10000000000");
        verify(market).transfer(player, 10_000_000_000L, false);
        run("depositar", "TODO");
        verify(market).transferAll(player, true);
        run("retirar", "all");
        verify(market).transferAll(player, false);
        for (String amount : new String[] {"1.000", "1,5", "-3", "1e3", "99999999999999999999", "muchas"}) {
            run("retirar", amount);
        }
        verify(market, times(6)).transfer(player, 0, false);
        verify(player, never()).sendMessage(any(Component.class));
        run("depositar");
        verify(player).sendMessage(Component.text("deposit-usage", NamedTextColor.YELLOW));
        run("retirar", "1", "2");
        verify(player).sendMessage(Component.text("withdraw-usage", NamedTextColor.YELLOW));
    }

    @Test
    @DisplayName("En pausa solo se puede ver el saldo")
    void paused() {
        when(market.coinsEnabled()).thenReturn(false);
        run("depositar", "250");
        run("retirar", "todo");
        verify(player, times(2)).sendMessage(Component.text("coins-paused", NamedTextColor.RED));
        run("saldo");
        verify(market).showBalance(player);
        verify(market, never()).transfer(any(), anyLong(), anyBoolean());
        verify(market, never()).transferAll(any(), anyBoolean());
    }

    @Test
    @DisplayName("/money muestra /saldo cuando las monedas están activas y cae al perfil cuando están pausadas")
    void moneyShowsBothBalances() {
        var profiles = mock(com.crystaltides.core.modules.ProfileModule.class);
        var profile = new com.crystaltides.core.profile.CrystalProfile(java.util.UUID.randomUUID(), "Steve");
        profile.setKillucoins(320L);
        when(player.getUniqueId()).thenReturn(profile.getUuid());
        when(plugin.getModuleManager().getModule(com.crystaltides.core.modules.ProfileModule.class)).thenReturn(profiles);
        when(profiles.getProfile(profile.getUuid())).thenReturn(profile);

        new MoneyCommand(plugin).onCommand(player, mock(Command.class), "money", new String[0]);
        verify(market, times(1)).showBalance(player);

        clearInvocations(market);
        when(market.coinsEnabled()).thenReturn(false);
        new MoneyCommand(plugin).onCommand(player, mock(Command.class), "money", new String[0]);
        verify(market, never()).showBalance(player);
        verify(player).sendMessage("§b[Banco] §7Tienes: §e320 Killucoins!");
    }

    @Test
    @DisplayName("Sugiere todo en español y all en inglés solo donde sirve")
    void suggestsEverything() {
        assertEquals(List.of("todo"), command.onTabComplete(player, named("depositar"), "depositar", new String[] {""}));
        when(plugin.getPlayerLanguage(player)).thenReturn("en");
        assertEquals(List.of("all"), command.onTabComplete(player, named("depositar"), "depositar", new String[] {""}));
        assertEquals(List.of(), command.onTabComplete(player, named("saldo"), "saldo", new String[] {""}));
    }

    private void run(String name, String... args) {
        command.onCommand(player, named(name), name, args);
    }

    private static Command named(String name) {
        Command command = mock(Command.class);
        when(command.getName()).thenReturn(name);
        return command;
    }
}
