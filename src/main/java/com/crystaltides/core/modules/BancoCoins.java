package com.crystaltides.core.modules;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import ovh.mythmc.banco.api.Banco;
import ovh.mythmc.banco.api.accounts.Account;
import ovh.mythmc.banco.api.accounts.Transaction;
import ovh.mythmc.banco.api.items.BancoItem;
import ovh.mythmc.banco.api.scheduler.BancoScheduler;
import ovh.mythmc.banco.api.scheduler.ExecutionOrder;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * The coins of the Banco plugin that a player carries in their inventory.
 *
 * <p>Banco's item registry, read from its settings, decides what a coin is and how much it is worth: it compares
 * the whole item, with a hidden identifier that an anvil cannot write. The inventory is changed here and not
 * through Banco's accounts, which do it some ticks later, when a trade cannot put its mark at the same time.
 *
 * <p>Only this class uses Banco's classes, which are missing when the plugin is.
 */
final class BancoCoins {

    /** More valuable coins are ignored: a full inventory of them would be worth more than any web balance. */
    private static final BigDecimal MAX_VALUE =
            BigDecimal.valueOf(MarketTradeLedger.MAX_BALANCE / MarketplaceModule.MAX_UNITS);

    private record Coin(BancoItem item, long value) {

        long count(ItemStack[] contents) {
            return Arrays.stream(contents).filter(stack -> stack != null && item.match(stack))
                    .mapToLong(ItemStack::getAmount).sum();
        }

        ItemStack[] exchange(ItemStack[] contents, long count, boolean add) {
            return MarketplaceModule.exchange(contents, item::match, item.asItemStack(), count, add);
        }
    }

    private BancoCoins() {}

    /** With ASYNC, Banco changes inventories outside the main thread, where they can change under its feet. */
    static boolean isSafe() {
        return Banco.get().getSettings().get().getTaskExecutionOrder() == ExecutionOrder.SYNC;
    }

    static boolean areAllowedIn(String world) {
        return !Banco.get().getSettings().get().getCurrency().getBlacklistedWorlds().contains(world);
    }

    static long value(ItemStack[] contents) {
        return coins().stream().mapToLong(coin -> coin.count(contents) * coin.value()).sum();
    }

    /** The contents with {@code amount} less in coins, giving change if needed, or null if it is not possible. */
    static ItemStack[] take(ItemStack[] contents, long amount) {
        List<Coin> coins = coins();
        ItemStack[] result = contents;
        long left = amount;
        for (Coin coin : coins) {
            long count = Math.min(left / coin.value(), coin.count(result));
            result = coin.exchange(result, count, false);
            left -= count * coin.value();
        }
        if (left == 0) return result;
        // Any coin still there is worth more than what is left.
        for (Coin coin : coins.reversed()) {
            if (coin.count(result) > 0) return give(coin.exchange(result, 1, false), coin.value() - left);
        }
        return null;
    }

    /** The contents with {@code amount} more in as few coins as possible, or null if they do not fit. */
    static ItemStack[] give(ItemStack[] contents, long amount) {
        ItemStack[] result = contents;
        long left = amount;
        for (Coin coin : coins()) {
            result = coin.exchange(result, left / coin.value(), true);
            if (result == null) return null;
            left %= coin.value();
        }
        return left == 0 ? result : null;
    }

    /**
     * Runs a change of the player's coins after everything that Banco has queued. When a player joins, Banco
     * queues a transaction that leaves them with the coins they had at that moment: what they moved before it
     * runs would be created again, or lost.
     */
    static void queue(Player player, Runnable change) {
        Account account = new Account(player.getUniqueId(), player.getName(), BigDecimal.ZERO, BigDecimal.ZERO);
        BancoScheduler.get().queueTransaction(new Transaction(account, Transaction.Operation.DEPOSIT, BigDecimal.ZERO) {
            @Override
            public void transact() {
                change.run();
            }
        });
    }

    /** From the most valuable. Coins that are not worth a whole number of KC cannot go to the web balance. */
    private static List<Coin> coins() {
        return Banco.get().getItemRegistry().get().stream()
                .filter(item -> item.value().signum() > 0 && item.value().compareTo(MAX_VALUE) <= 0
                        && item.value().stripTrailingZeros().scale() <= 0)
                .map(item -> new Coin(item, item.value().longValueExact()))
                .sorted(Comparator.comparingLong(Coin::value).reversed()).toList();
    }
}
