package com.crystaltides.core.commands;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.modules.MarketplaceModule;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;

/** /saldo, /depositar y /retirar: el saldo web y las monedas de Banco. */
public class CoinsCommand implements CommandExecutor, TabCompleter {

    private final CrystalCore plugin;

    public CoinsCommand(CrystalCore plugin) {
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
        if ("saldo".equals(command.getName())) {
            market.showBalance(player);
            return true;
        }
        if (!market.coinsEnabled()) {
            reply(player, "coins-paused", NamedTextColor.RED);
            return true;
        }
        boolean deposit = "depositar".equals(command.getName());
        if (args.length != 1) {
            reply(player, deposit ? "deposit-usage" : "withdraw-usage", NamedTextColor.YELLOW);
        } else if (List.of("todo", "all").contains(args[0].toLowerCase(Locale.ROOT))) {
            market.transferAll(player, deposit);
        } else {
            market.transfer(player, parseAmount(args[0]), deposit);
        }
        return true;
    }

    private void reply(CommandSender sender, String key, NamedTextColor color) {
        sender.sendMessage(Component.text(plugin.marketText(sender, key), color));
    }

    /** 0 si no son solo cifras: «1.000» y «1,5» no significan lo mismo para todos. */
    private static long parseAmount(String text) {
        try {
            return text.matches("\\d+") ? Long.parseLong(text) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1 || "saldo".equals(command.getName())) return List.of();
        boolean english = Locale.ENGLISH.getLanguage().equalsIgnoreCase(plugin.getPlayerLanguage(sender));
        return english ? List.of("all") : List.of("todo");
    }
}
