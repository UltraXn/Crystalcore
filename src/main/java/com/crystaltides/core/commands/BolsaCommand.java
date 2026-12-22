package com.crystaltides.core.commands;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.modules.MarketplaceModule;
import com.crystaltides.core.modules.MarketplaceModule.MarketItem;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class BolsaCommand implements CommandExecutor, TabCompleter {

    private final CrystalCore plugin;

    public BolsaCommand(CrystalCore plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            reply(sender, "players-only", NamedTextColor.RED);
            return true;
        }

        MarketplaceModule market = plugin.getModuleManager().getModule(MarketplaceModule.class);
        if (market == null || !market.isEnabled()) {
            reply(player, "unavailable", NamedTextColor.RED);
            return true;
        }

        if (args.length == 0 || "ver".equalsIgnoreCase(args[0]) || "list".equalsIgnoreCase(args[0])) {
            displayMarketOverview(player, market);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "sell", "vender" -> handleTrade(player, market, args, false);
            case "buy", "comprar" -> handleTrade(player, market, args, true);
            default -> reply(player, "usage", NamedTextColor.YELLOW);
        }

        return true;
    }

    private void reply(CommandSender sender, String key, NamedTextColor color) {
        sender.sendMessage(Component.text(plugin.marketText(sender, key), color));
    }

    private void handleTrade(Player player, MarketplaceModule market, String[] args, boolean buy) {
        if (!market.tradesEnabled()) {
            reply(player, "paused", NamedTextColor.RED);
            return;
        }
        if (args.length < 2) {
            reply(player, "usage", NamedTextColor.YELLOW);
            return;
        }
        MarketItem item = market.getItem(args[1]);
        if (item == null) {
            reply(player, "invalid-item", NamedTextColor.RED);
            return;
        }
        market.trade(player, item, parseUnits(args), buy);
    }

    /** 0 si no es un número, que la Bolsa rechaza como cualquier otra cantidad imposible. */
    private static int parseUnits(String[] args) {
        if (args.length < 3) return 1;
        try {
            return Integer.parseInt(args[2]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void displayMarketOverview(Player player, MarketplaceModule market) {
        boolean enabled = market.tradesEnabled();
        player.sendMessage(Component.text("══════════ ", NamedTextColor.DARK_AQUA)
                .append(Component.text(plugin.marketText(player, "title"), NamedTextColor.GOLD, TextDecoration.BOLD))
                .append(Component.text(" ══════════", NamedTextColor.DARK_AQUA)));
        reply(player, enabled ? "fixed-prices" : "paused", NamedTextColor.GRAY);

        for (MarketItem item : market.getCatalog()) {
            Component line = Component.text("• ", NamedTextColor.DARK_GRAY)
                    .append(Component.text(plugin.marketText(player, item.nameKey()) + " ", NamedTextColor.WHITE, TextDecoration.BOLD))
                    .append(Component.text("[" + item.price() + " KC] ", NamedTextColor.GOLD));
            if (enabled) {
                line = line.append(button(player, "sell", item, NamedTextColor.GREEN))
                        .append(Component.space())
                        .append(button(player, "buy", item, NamedTextColor.AQUA));
            }
            player.sendMessage(line);
        }
        player.sendMessage(Component.text("═══════════════════════════════════════════", NamedTextColor.DARK_AQUA));
    }

    private Component button(Player player, String action, MarketItem item, NamedTextColor color) {
        return Component.text("[" + plugin.marketText(player, action) + "]", color, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand("/bolsa " + action + " " + item.id() + " 1"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> suggestions = new ArrayList<>();
        MarketplaceModule market = plugin.getModuleManager().getModule(MarketplaceModule.class);
        boolean enabled = market != null && market.tradesEnabled();
        if (args.length == 1) {
            suggestions.add("ver");
            if (enabled) suggestions.addAll(List.of("comprar", "vender"));
        } else if (args.length == 2 && enabled) {
            market.getCatalog().forEach(item -> suggestions.add(item.id()));
        } else if (args.length == 3 && enabled) {
            suggestions.addAll(List.of("1", "16", "64"));
        }
        return suggestions;
    }
}
