package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.api.CrystalModule;
import com.crystaltides.core.modules.MarketTradeLedger.Reservation;
import com.crystaltides.core.modules.MarketTradeLedger.Settlement;
import com.crystaltides.core.modules.MarketTradeLedger.Trade;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitScheduler;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.text.NumberFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.zip.GZIPInputStream;

/**
 * Bolsa de recursos: compra y vende a precio fijo, sin perder ni duplicar KilluCoins u objetos.
 *
 * <p>El saldo está en la base de datos y el inventario en el archivo de datos del jugador, que no se pueden
 * guardar a la vez. Por eso cada operación se registra como pendiente, y al cambiar el inventario se pone en el
 * jugador una marca con su id. El servidor guarda ambas cosas en el mismo archivo y lo reemplaza entero: si el
 * archivo tiene la marca, el cambio se hizo y la operación se confirma; si no, se revierte. Esa regla sirve
 * igual en el momento, tras un corte o al volver a entrar.
 *
 * <p>Depositar y retirar las monedas de Banco es la misma operación, con monedas en lugar de recursos.
 */
public class MarketplaceModule extends CrystalModule {

    public record MarketItem(String id, String nameKey, Material material, int price) {}

    @FunctionalInterface
    private interface DatabaseStep {
        void run() throws SQLException;
    }

    /** Una scoreboard tag y no el PersistentDataContainer: Youer no guarda el de las entidades. */
    private static final String MARK = "crystalcore.trade.";
    /** El recurso de los depósitos y retiradas. Su importe está en kc_delta y siempre cuentan como una unidad. */
    private static final String COINS = "monedas";
    static final int MAX_UNITS = 2304; // Un inventario lleno, y el límite de market_trades.
    private static final int ATTEMPTS = 5;
    private static final long RETRY_TICKS = 100;
    private static final long BANCO_TICKS = 600;

    // Comprar y vender cuestan lo mismo: con precios que variaban, hacerlo en bloque regalaba KC.
    private static final List<MarketItem> CATALOG = List.of(
            new MarketItem("trigo", "wheat", Material.WHEAT, 2),
            new MarketItem("hierro", "iron", Material.IRON_INGOT, 15));

    /** Cuentas con una operación en curso en este servidor. */
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();
    private final MarketTradeLedger ledger;

    public MarketplaceModule(CrystalCore plugin) {
        super(plugin, "Marketplace");
        this.ledger = new MarketTradeLedger(new LinkedBalance(
                () -> plugin.getModuleManager().getModule(DatabaseModule.class).getConnection()));
    }

    public List<MarketItem> getCatalog() {
        return CATALOG;
    }

    /** Busca un recurso por su id o por su nombre en inglés, o null. */
    public MarketItem getItem(String name) {
        return CATALOG.stream()
                .filter(item -> item.id().equalsIgnoreCase(name) || item.nameKey().equalsIgnoreCase(name))
                .findFirst().orElse(null);
    }

    public boolean tradesEnabled() {
        return plugin.getConfig().getBoolean("marketplace.trades-enabled", false);
    }

    /** Depositar y retirar monedas tienen su propia opción, aparte de la Bolsa. */
    public boolean coinsEnabled() {
        return plugin.getConfig().getBoolean("coins.transfers-enabled", false)
                && plugin.getServer().getPluginManager().isPluginEnabled("banco");
    }

    public void trade(Player player, MarketItem item, int units, boolean buy) {
        long total = (long) item.price() * units;
        Trade trade = new Trade(UUID.randomUUID(), player.getUniqueId(), item.id(), units, buy ? -total : total);
        begin(player, trade, rejection(player, trade));
    }

    /** Pasa monedas del inventario al saldo web, o del saldo web al inventario. */
    public void transfer(Player player, long amount, boolean deposit) {
        Trade trade = new Trade(UUID.randomUUID(), player.getUniqueId(), COINS, 1, deposit ? amount : -amount);
        begin(player, trade, coinsRejection(player, amount, trade));
    }

    public void transferAll(Player player, boolean deposit) {
        if (deposit) transferTotal(player, coinsOf(player), true);
        else withBalance(player, balance -> transferTotal(player, balance, false));
    }

    private void transferTotal(Player player, long total, boolean deposit) {
        if (total > 0) transfer(player, total, deposit);
        else reject(player, deposit ? "coins-missing" : "insufficient-funds");
    }

    /** Muestra por separado el saldo web y, si se pueden depositar, las monedas del inventario. */
    public void showBalance(Player player) {
        withBalance(player, balance -> {
            player.sendMessage(Component.text(amountText(player, "balance-web", balance), NamedTextColor.AQUA));
            if (coinsEnabled()) {
                player.sendMessage(Component.text(amountText(player, "balance-coins", coinsOf(player)), NamedTextColor.GOLD));
            }
        });
    }

    private void withBalance(Player player, LongConsumer action) {
        UUID account = player.getUniqueId();
        scheduler().runTaskAsynchronously(plugin, () -> {
            try {
                long balance = ledger.balance(account);
                scheduler().runTask(plugin, () -> {
                    if (plugin.getServer().getPlayer(account) == player) {
                        action.accept(balance);
                    }
                });
            } catch (SQLException error) {
                plugin.getLogger().log(Level.WARNING, "No se pudo leer el saldo web de " + account, error);
                tell(account, "unavailable", null);
            }
        });
    }

    private static long coinsOf(Player player) {
        return BancoCoins.value(player.getInventory().getStorageContents());
    }

    private void begin(Player player, Trade trade, String rejection) {
        String problem = rejection == null && !busy.add(trade.account()) ? "busy" : rejection;
        if (problem != null) reject(player, problem);
        else scheduler().runTaskAsynchronously(plugin, () -> reserve(player, trade));
    }

    private void reject(Player player, String message) {
        player.sendMessage(Component.text(plugin.marketText(player, message), NamedTextColor.RED));
    }

    private String rejection(Player player, Trade trade) {
        if (!tradesEnabled()) return "paused";
        if (trade.units() < 1 || trade.units() > MAX_UNITS) return "invalid-amount";
        if (inventoryAfter(player, trade) == null) return "inventory";
        return canBeSaved(trade.account()) ? null : "unavailable";
    }

    private String coinsRejection(Player player, long amount, Trade trade) {
        if (!coinsEnabled()) return "coins-paused";
        if (!BancoCoins.isSafe()) {
            plugin.getLogger().warning("Depositar y retirar monedas necesita taskExecutionOrder: SYNC en plugins/banco/settings.yml");
            return "unavailable";
        }
        if (!BancoCoins.areAllowedIn(player.getWorld().getName())) return "coins-world";
        if (amount < 1 || amount > MarketTradeLedger.MAX_BALANCE) return "coins-amount";
        if (trade.delta() > coinsOf(player)) return "coins-missing";
        if (inventoryAfter(player, trade) == null) return "coins-space";
        return canBeSaved(trade.account()) ? null : "unavailable";
    }

    /** Sin el archivo de los jugadores donde se espera, ninguna operación podría confirmarse. */
    private boolean canBeSaved(UUID account) {
        return Files.isDirectory(dataFile(account).getParent());
    }

    /** Resuelve lo que quedó pendiente, también con la Bolsa en pausa. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UUID account = event.getPlayer().getUniqueId();
        // Si sigue en curso una operación de la sesión anterior, se resuelve sola.
        if (busy.add(account)) resume(account);
    }

    private void resume(UUID account) {
        onDatabase(account, null, 1, () -> {
            Trade trade = ledger.pending(account);
            if (trade == null) busy.remove(account);
            else scheduler().runTask(plugin, () -> resolve(trade, 1));
        });
    }

    private void reserve(Player player, Trade trade) {
        Reservation reservation;
        try {
            reservation = ledger.reserve(trade);
        } catch (SQLException error) {
            plugin.getLogger().log(Level.WARNING, "No se pudo registrar la operación de la Bolsa " + trade.id(), error);
            // Pudo registrarse aunque la respuesta se perdiera: sin entregar nada, resolverla la revierte.
            scheduler().runTask(plugin, () -> resolve(trade, 1));
            return;
        }
        switch (reservation) {
            case ACCEPTED -> scheduler().runTask(plugin, () -> {
                if (isCoins(trade)) deliverAfterBanco(player, trade);
                else deliver(player, trade);
            });
            case PENDING -> {
                tell(trade.account(), "pending", null);
                resume(trade.account());
            }
            case NOT_LINKED -> finish(trade.account(), "not-linked", null);
            case INSUFFICIENT_FUNDS -> finish(trade.account(), "insufficient-funds", null);
            case BALANCE_LIMIT -> finish(trade.account(), "balance-limit", null);
        }
    }

    /** Entrega cuando Banco haya hecho lo que tenía en cola. Si no llega el turno, se revierte sin entregar. */
    private void deliverAfterBanco(Player player, Trade trade) {
        AtomicBoolean decided = new AtomicBoolean();
        scheduler().runTaskLater(plugin, () -> {
            if (decided.compareAndSet(false, true)) resolve(trade, 1);
        }, BANCO_TICKS);
        BancoCoins.queue(player, () -> {
            // Banco vacía su cola al apagarse, cuando este plugin puede haber terminado ya.
            boolean ready = plugin.isEnabled() && plugin.getServer().isPrimaryThread();
            if (ready && decided.compareAndSet(false, true)) deliver(player, trade);
        });
    }

    private void deliver(Player player, Trade trade) {
        if (canReceive(player, trade)) changeInventory(player, trade);
        resolve(trade, 1);
    }

    private boolean canReceive(Player player, Trade trade) {
        if (!isEnabled()) return false;
        boolean enabled = isCoins(trade)
                ? coinsEnabled() && BancoCoins.isSafe() && BancoCoins.areAllowedIn(player.getWorld().getName())
                : tradesEnabled();
        // Quien salió y volvió a entrar tiene otro Player, y el antiguo ya no es de nadie aunque diga estar conectado.
        return enabled && plugin.getServer().getPlayer(trade.account()) == player && !player.isDead();
    }

    /** Cambia el inventario y pone la marca, o no hace nada y la operación se revertirá. */
    private void changeInventory(Player player, Trade trade) {
        ItemStack[] contents = inventoryAfter(player, trade);
        if (contents == null) return;
        for (String tag : Set.copyOf(player.getScoreboardTags())) {
            if (tag.startsWith(MARK)) player.removeScoreboardTag(tag);
        }
        if (player.addScoreboardTag(MARK + trade.id())) player.getInventory().setStorageContents(contents);
    }

    private void resolve(Trade trade, int attempt) {
        Settlement outcome = outcome(trade);
        if (outcome != null) {
            onDatabase(trade.account(), "delayed", 1, () -> settle(trade, outcome));
        } else if (attempt < ATTEMPTS) {
            scheduler().runTaskLater(plugin, () -> resolve(trade, attempt + 1), RETRY_TICKS);
        } else {
            finish(trade.account(), "delayed", null);
        }
    }

    /** Lo que demuestra el archivo del jugador, o null si todavía no se ha podido guardar el cambio. */
    private Settlement outcome(Trade trade) {
        String mark = MARK + trade.id();
        try {
            if (isSaved(trade.account(), mark)) return Settlement.CONFIRMED;
            Player player = plugin.getServer().getPlayer(trade.account());
            if (player == null || !player.getScoreboardTags().contains(mark)) return Settlement.REVERSED;
            // El servidor solo deja un aviso en el registro si no puede guardar.
            player.saveData();
            if (isSaved(trade.account(), mark)) return Settlement.CONFIRMED;
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "No se pudo leer el archivo del jugador " + trade.account(), error);
        }
        return null;
    }

    private boolean isSaved(UUID account, String mark) throws IOException {
        Path file = dataFile(account);
        if (Files.notExists(file)) return false;
        try (InputStream data = new GZIPInputStream(Files.newInputStream(file))) {
            return new String(data.readAllBytes(), StandardCharsets.ISO_8859_1).contains(mark);
        }
    }

    private Path dataFile(UUID account) {
        return plugin.getServer().getWorlds().getFirst().getWorldFolder().toPath()
                .resolve("playerdata").resolve(account + ".dat");
    }

    private void settle(Trade trade, Settlement outcome) throws SQLException {
        Settlement settled = ledger.settle(trade, outcome);
        if (settled != null && settled != outcome) {
            plugin.getLogger().severe("La operación de la Bolsa " + trade.id() + " ya estaba " + settled
                    + ", pero el inventario del jugador indica " + outcome);
        }
        ProfileModule profiles = plugin.getModuleManager().getModule(ProfileModule.class);
        if (profiles != null && profiles.isEnabled()) profiles.refreshLinks();
        if (settled == Settlement.CONFIRMED) finish(trade.account(), receiptText(trade), trade);
        else finish(trade.account(), "not-done", null);
    }

    /**
     * Ejecuta un paso fuera del hilo principal y lo repite si la base falla. Si no lo consigue, la operación
     * sigue pendiente hasta que el jugador vuelva a entrar o a operar.
     */
    private void onDatabase(UUID account, String failure, int attempt, DatabaseStep step) {
        scheduler().runTaskAsynchronously(plugin, () -> {
            try {
                step.run();
            } catch (SQLException error) {
                plugin.getLogger().warning("La base falló al resolver la Bolsa de " + account + ": " + error.getMessage());
                if (attempt == ATTEMPTS) finish(account, failure, null);
                else scheduler().runTaskLater(plugin, () -> onDatabase(account, failure, attempt + 1, step), RETRY_TICKS);
            }
        });
    }

    private void finish(UUID account, String message, Trade receipt) {
        busy.remove(account);
        if (message != null) tell(account, message, receipt);
    }

    private static boolean isCoins(Trade trade) {
        return COINS.equals(trade.item());
    }

    private static String receiptText(Trade trade) {
        if (isCoins(trade)) return trade.delta() > 0 ? "deposited" : "withdrawn";
        return trade.delta() < 0 ? "bought" : "sold";
    }

    /** {@code receipt} es la operación que se detalla en el mensaje, o null. */
    private void tell(UUID account, String message, Trade receipt) {
        scheduler().runTask(plugin, () -> {
            Player player = plugin.getServer().getPlayer(account);
            if (player == null) return;
            if (receipt == null) {
                reject(player, message);
                return;
            }
            MarketItem item = getItem(receipt.item());
            String text = amountText(player, message, Math.abs(receipt.delta()))
                    .replace("{units}", String.valueOf(receipt.units()))
                    .replace("{item}", item == null ? "" : plugin.marketText(player, item.nameKey()));
            player.sendMessage(Component.text(text, NamedTextColor.GREEN));
        });
    }

    private String amountText(Player player, String message, long amount) {
        return plugin.marketText(player, message).replace("{kc}", NumberFormat.getInstance(Locale.US).format(amount));
    }

    private BukkitScheduler scheduler() {
        return plugin.getServer().getScheduler();
    }

    /** El inventario tras la operación, o null si faltan objetos o espacio. */
    private ItemStack[] inventoryAfter(Player player, Trade trade) {
        ItemStack[] contents = player.getInventory().getStorageContents();
        if (isCoins(trade)) {
            return trade.delta() > 0 ? BancoCoins.take(contents, trade.delta()) : BancoCoins.give(contents, -trade.delta());
        }
        ItemStack product = new ItemStack(getItem(trade.item()).material());
        return exchange(contents, product::isSimilar, product, trade.units(), trade.delta() < 0);
    }

    /** Una copia con esas unidades de más o de menos, o null si faltan objetos o espacio. */
    static ItemStack[] exchange(ItemStack[] contents, Predicate<ItemStack> matches, ItemStack product, long units, boolean add) {
        ItemStack[] result = contents.clone();
        long left = units;
        for (int i = 0; i < result.length && left > 0; i++) {
            int before = result[i] == null ? 0 : result[i].getAmount();
            if (before > 0 && !matches.test(result[i])) continue;
            long after = add ? Math.max(before, Math.min(product.getMaxStackSize(), before + left)) : Math.max(0, before - left);
            result[i] = after == 0 ? null : product.asQuantity((int) after);
            left -= Math.abs(after - before);
        }
        return left == 0 ? result : null;
    }
}
