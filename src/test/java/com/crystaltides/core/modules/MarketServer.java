package com.crystaltides.core.modules;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.managers.ModuleManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * A server with one player for the market tests: Bukkit is simulated and the KilluCoins are in a real database.
 * The player starts with 1000 coins of the web user Alice and 100 wheat. Bob has 70 coins on another account.
 *
 * <p>It copies what the recovery of a trade depends on: the server replaces the player's data file whole, only
 * logs a failed save, and gives a new Player object to whoever comes back. Tasks wait in a queue so that a test
 * can interrupt a trade between any two of them.
 */
final class MarketServer implements AutoCloseable {

    /** What goes wrong with a commit: it never arrives, or it does and its answer is lost. */
    enum Fault { REJECTED, UNANSWERED }

    static final int COINS = 1000;
    static final int WHEAT = 100;

    final String alice = UUID.randomUUID().toString();
    final String bob = UUID.randomUUID().toString();
    final UUID account = UUID.randomUUID();
    final YamlConfiguration config = new YamlConfiguration();
    final ProfileModule profiles = mock(ProfileModule.class);
    final List<String> messages = new ArrayList<>();
    final Deque<Runnable> tasks = new ArrayDeque<>();
    MarketplaceModule market;
    Player player;
    /** Items of the player that are now on the ground. */
    int dropped;
    boolean saving = true;
    boolean databaseDown;

    private final CrystalCore plugin = mock(CrystalCore.class);
    private final MockedStatic<ItemStack> items = mockStatic(ItemStack.class, CALLS_REAL_METHODS);
    private final Map<UUID, Player> online = new HashMap<>();
    private final Path file;
    private Body body;
    private int savedDrops;
    private int commits;
    private int faultyCommit;
    private Fault fault;
    private boolean staysDown;

    /** What the server keeps in memory of the player. It outlives their death, as in Youer and Paper. */
    private static final class Body {
        ItemStack[] slots = new ItemStack[36];
        final Set<String> tags = new HashSet<>();
        boolean dead;
    }

    private static final class Stack extends ItemStack {
        private Material type;
        private int amount;

        Stack(Material type, int amount) {
            this.type = type;
            this.amount = amount;
        }

        @Override public Material getType() { return type; }
        @Override public int getAmount() { return amount; }
        @Override public void setAmount(int amount) { this.amount = amount; }
        @Override public int getMaxStackSize() { return 64; }
        @Override public boolean isEmpty() { return amount <= 0; }
        @Override public boolean isSimilar(ItemStack other) { return other != null && other.getType() == type; }
        @Override public ItemStack clone() { return new Stack(type, amount); }
    }

    MarketServer(Path world) throws IOException, SQLException {
        MarketDatabase.account(account, alice, null, COINS);
        MarketDatabase.account(UUID.randomUUID(), bob, null, 70);
        file = Files.createDirectories(world.resolve("playerdata")).resolve(account + ".dat");
        items.when(() -> ItemStack.of(any(Material.class), anyInt()))
                .thenAnswer(call -> new Stack(call.getArgument(0), call.getArgument(1)));
        config.set("marketplace.trades-enabled", true);

        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        Answer<Object> enqueue = call -> {
            tasks.add(call.getArgument(1));
            return null;
        };
        when(scheduler.runTask(any(Plugin.class), any(Runnable.class))).thenAnswer(enqueue);
        when(scheduler.runTaskAsynchronously(any(Plugin.class), any(Runnable.class))).thenAnswer(enqueue);
        when(scheduler.runTaskLater(any(Plugin.class), any(Runnable.class), anyLong())).thenAnswer(enqueue);
        World overworld = mock(World.class);
        when(overworld.getWorldFolder()).thenReturn(world.toFile());
        Server server = mock(Server.class);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getWorlds()).thenReturn(List.of(overworld));
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        when(server.getPlayer(any(UUID.class))).thenAnswer(call -> online.get(call.<UUID>getArgument(0)));

        DatabaseModule database = mock(DatabaseModule.class);
        when(database.isEnabled()).thenReturn(true);
        when(database.getConnection()).thenAnswer(call -> connect());
        when(profiles.isEnabled()).thenReturn(true);
        ModuleManager modules = mock(ModuleManager.class);
        when(modules.getModule(DatabaseModule.class)).thenReturn(database);
        when(modules.getModule(ProfileModule.class)).thenReturn(profiles);
        Logger silent = Logger.getAnonymousLogger();
        silent.setLevel(Level.OFF);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getModuleManager()).thenReturn(modules);
        when(plugin.getLogger()).thenReturn(silent);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.marketText(any(CommandSender.class), anyString())).thenAnswer(call -> call.getArgument(1));

        body = new Body();
        body.slots[0] = new ItemStack(Material.WHEAT, 64);
        body.slots[1] = new ItemStack(Material.WHEAT, WHEAT - 64);
        save();
        start();
        join();
        drain();
        messages.clear();
    }

    // --- The server ---

    void start() {
        market = new MarketplaceModule(plugin);
        market.onEnable();
    }

    /** The process dies: whatever was not in the player's file is gone. */
    void crash() {
        tasks.clear();
        online.clear();
        start();
    }

    /** A normal stop: plugins are disabled first, so their tasks never run, and then players are saved. */
    void stop() {
        tasks.clear();
        quit();
        start();
    }

    /** Runs the next task. False if there was none. */
    boolean step() {
        Runnable task = tasks.poll();
        if (task != null) task.run();
        return task != null;
    }

    void drain() {
        for (int ran = 0; step(); ran++) {
            if (ran > 100) throw new AssertionError("The market never stops retrying");
        }
    }

    /** Everything works from now on. */
    void repair() {
        databaseDown = false;
        staysDown = false;
        saving = true;
    }

    // --- The player ---

    void trade(boolean buy, int units) {
        market.trade(player, market.getItem("trigo"), units, buy);
    }

    void join() {
        load();
        Body joined = body;
        player = mock(Player.class);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(player.getUniqueId()).thenReturn(account);
        when(player.isOnline()).thenAnswer(call -> online.containsKey(account));
        when(player.isDead()).thenAnswer(call -> joined.dead);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getMaxStackSize()).thenReturn(64);
        when(inventory.getStorageContents()).thenAnswer(call -> joined.slots.clone());
        doAnswer(call -> joined.slots = call.<ItemStack[]>getArgument(0).clone())
                .when(inventory).setStorageContents(any());
        when(player.getScoreboardTags()).thenReturn(joined.tags);
        when(player.addScoreboardTag(anyString())).thenAnswer(call -> joined.tags.add(call.getArgument(0)));
        when(player.removeScoreboardTag(anyString())).thenAnswer(call -> joined.tags.remove(call.<String>getArgument(0)));
        doAnswer(call -> {
            save(joined);
            return null;
        }).when(player).saveData();
        doAnswer(call -> messages.add(((TextComponent) call.getArgument(0)).content()))
                .when(player).sendMessage(any(Component.class));
        online.put(account, player);
        PlayerJoinEvent event = mock(PlayerJoinEvent.class);
        when(event.getPlayer()).thenReturn(player);
        market.onJoin(event);
    }

    void quit() {
        if (online.remove(account) != null) save();
    }

    void die(boolean keepInventory) {
        if (!online.containsKey(account)) return;
        body.dead = true;
        if (keepInventory) return;
        dropped += held();
        body.slots = new ItemStack[36];
    }

    void respawn() {
        body.dead = false;
    }

    int held() {
        return Arrays.stream(body.slots).filter(stack -> stack != null).mapToInt(ItemStack::getAmount).sum();
    }

    /** Fills every slot with something else. */
    void fill(Material material) {
        for (int slot = 0; slot < 36; slot++) {
            if (body.slots[slot] == null) body.slots[slot] = new ItemStack(material, 64);
        }
    }

    private void save() {
        save(body);
    }

    private void save(Body saved) {
        if (!saving) return;
        StringBuilder text = new StringBuilder(String.join(" ", saved.tags)).append('\n');
        for (ItemStack stack : saved.slots) {
            text.append(stack == null ? "-" : stack.getType() + " " + stack.getAmount()).append('\n');
        }
        try {
            Path written = file.resolveSibling(account + ".new");
            try (var out = new GZIPOutputStream(Files.newOutputStream(written))) {
                out.write(text.toString().getBytes(StandardCharsets.UTF_8));
            }
            Files.move(written, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        savedDrops = dropped;
    }

    private void load() {
        body = new Body();
        dropped = savedDrops;
        try (var in = new GZIPInputStream(Files.newInputStream(file))) {
            String[] lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n");
            if (!lines[0].isBlank()) body.tags.addAll(List.of(lines[0].split(" ")));
            for (int slot = 0; slot < 36; slot++) {
                String[] stack = lines[slot + 1].split(" ");
                if (stack.length == 2) body.slots[slot] = new ItemStack(Material.valueOf(stack[0]), Integer.parseInt(stack[1]));
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // --- The database ---

    void unlink() throws SQLException {
        new LinkedBalance(MarketDatabase::connect).unlink(account);
    }

    void claimedByBob() throws SQLException {
        link(bob, account);
    }

    void link(String webUser, UUID minecraft) throws SQLException {
        new LinkedBalance(MarketDatabase::connect).transaction(conn -> {
            LinkedBalance.linkWeb(conn, webUser, minecraft.toString(), "Player");
            return null;
        });
    }

    /** Breaks the given commit of the market, counting from now. The database may stay down after it. */
    void breakCommit(int number, Fault kind, boolean stays) {
        faultyCommit = commits + number;
        fault = kind;
        staysDown = stays;
    }

    private Connection connect() throws SQLException {
        if (databaseDown) throw new SQLException("Connection refused", "08001");
        Connection real = MarketDatabase.connect();
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            if ("commit".equals(method.getName()) && ++commits == faultyCommit) {
                if (fault == Fault.UNANSWERED) real.commit();
                databaseDown = staysDown;
                throw new SQLException("Communications link failure", "08S01");
            }
            try {
                return method.invoke(real, args);
            } catch (InvocationTargetException error) {
                throw error.getCause();
            }
        });
    }

    @Override
    public void close() {
        items.close();
    }
}
