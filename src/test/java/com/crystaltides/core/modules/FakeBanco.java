package com.crystaltides.core.modules;

import com.crystaltides.core.modules.MarketServer.Stack;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.mockito.MockedStatic;
import ovh.mythmc.banco.api.Banco;
import ovh.mythmc.banco.api.BancoSupplier;
import ovh.mythmc.banco.api.accounts.Account;
import ovh.mythmc.banco.api.accounts.AccountDatabase;
import ovh.mythmc.banco.api.accounts.AccountManager;
import ovh.mythmc.banco.api.accounts.Transaction;
import ovh.mythmc.banco.api.configuration.BancoSettings;
import ovh.mythmc.banco.api.configuration.BancoSettingsProvider;
import ovh.mythmc.banco.api.items.BancoItem;
import ovh.mythmc.banco.api.items.BancoItemRegistry;
import ovh.mythmc.banco.api.scheduler.BancoScheduler;
import ovh.mythmc.banco.api.storage.BancoInventory;
import ovh.mythmc.banco.api.storage.BancoStorageRegistry;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Banco 1.1.1 on the servers of the tests. Its registry, its transactions and its storages are the real classes;
 * its queue runs on the server of each player, in order and on the main thread, as with SYNC.
 */
final class FakeBanco {

    static final BancoSettings SETTINGS = spy(new BancoSettings());

    private static final Map<UUID, MarketServer> SERVERS = new ConcurrentHashMap<>();

    /** With the values of the server's settings.yml. */
    private record Coin(String name, BigDecimal value) implements BancoItem {

        Coin(String name, String value) {
            this(name, new BigDecimal(value));
        }

        @Override
        public ItemStack asItemStack(int amount) {
            return new Stack(Material.GOLD_NUGGET, amount, name);
        }
    }

    static {
        Banco banco = mock(Banco.class);
        BancoSettingsProvider provider = mock(BancoSettingsProvider.class);
        when(provider.get()).thenReturn(SETTINGS);
        when(banco.getSettings()).thenReturn(provider);
        when(banco.getItemRegistry()).thenReturn(BancoItemRegistry.instance);
        when(banco.getStorageRegistry()).thenReturn(BancoStorageRegistry.instance);
        AccountManager accounts = mock(AccountManager.class);
        AccountDatabase database = mock(AccountDatabase.class);
        when(accounts.getDatabase()).thenReturn(database);
        when(accounts.amount(any(UUID.class))).thenAnswer(call -> BigDecimal.valueOf(
                BancoCoins.value(SERVERS.get(call.<UUID>getArgument(0)).slots())));
        when(banco.getAccountManager()).thenReturn(accounts);
        BancoSupplier.set(banco);
        BancoItemRegistry.instance.register(new Coin("copper", "1"), new Coin("silver", "100"), new Coin("gold", "10000"),
                new Coin("emerald", "1000000"), new Coin("diamond", "100000000"), new Coin("iridium", "10000000000"));
        BancoStorageRegistry.instance.registerStorage(new BancoInventory() {
            @Override
            public String friendlyName() {
                return "PLAYER_INVENTORY";
            }

            @Override
            public Inventory inventory(UUID account) {
                return SERVERS.get(account).player.getInventory();
            }
        });
        BancoScheduler.set(new BancoScheduler() {
            @Override
            public void run(Runnable task) {
                task.run();
            }

            @Override
            public void runAsync(Runnable task) {
                throw new AssertionError("The tests use SYNC");
            }

            @Override
            public void queueTransaction(Transaction transaction) {
                SERVERS.get(transaction.account().getUuid()).banco.add(transaction::transact);
            }
        });
    }

    private FakeBanco() {}

    static void connect(MarketServer server, MockedStatic<Bukkit> bukkit) {
        SERVERS.put(server.account, server);
        OfflinePlayer player = mock(OfflinePlayer.class);
        when(player.isOnline()).thenAnswer(call -> server.player.isOnline());
        bukkit.when(() -> Bukkit.getOfflinePlayer(server.account)).thenReturn(player);
    }

    static void disconnect(UUID account) {
        SERVERS.remove(account);
    }

    /** What its PlayerListener and updateTransactions do when a player joins. */
    static void onJoin(UUID account) {
        Account joined = new Account(account, "Player", BigDecimal.ZERO, BigDecimal.ZERO);
        new Transaction(joined, Transaction.Operation.SET, joined.amount()).queue();
    }

    static ItemStack coin(long value, int amount) {
        return BancoItemRegistry.instance.get().stream().filter(item -> item.value().longValue() == value)
                .findFirst().orElseThrow().asItemStack(amount);
    }

    static String describe(ItemStack stack) {
        return stack instanceof Stack ? stack.toString() : stack.getType() + " " + stack.getAmount() + " ";
    }
}
