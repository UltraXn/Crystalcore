package com.crystaltides.core.modules;

import org.bukkit.Bukkit;

import com.crystaltides.core.CrystalCore;
import com.crystaltides.core.api.CrystalModule;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;

import java.sql.SQLException;
import java.util.*;
import java.util.logging.Level;

public class GachaModule extends CrystalModule {

    private DatabaseModule databaseModule;
    private final Map<Integer, String> modelDataToTier = new HashMap<>();

    public GachaModule(CrystalCore plugin) {
        super(plugin, "GachaScanner");
    }

    @Override
    public void onEnable() {
        this.databaseModule = plugin.getModuleManager().getModule(DatabaseModule.class);
        if (databaseModule == null) {
            plugin.getLogger().severe("GachaModule requires DatabaseModule!");
            return;
        }

        loadConfig();
        super.onEnable();
    }

    public void loadConfig() {
        modelDataToTier.clear();
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("gacha.items");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                try {
                    int modelData = Integer.parseInt(key);
                    String tier = section.getString(key);
                    modelDataToTier.put(modelData, tier);
                } catch (NumberFormatException e) {
                    plugin.getLogger().warning("Invalid CustomModelData in config: " + key);
                }
            }
        }
        plugin.getLogger().log(Level.INFO, "Loaded {0} gacha items mappings.", modelDataToTier.size());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        // Run scan with a slight delay to ensure inventory is fully loaded/handled
        plugin.getServer().getScheduler().runTaskLaterAsynchronously(plugin, () -> scanAndSync(event.getPlayer()), 40L);
    }

    public void scanAndSync(Player player) {
        if (!isEnabled())
            return;

        // Inventory access MUST be on the main thread
        if (!Bukkit.isPrimaryThread()) {
            Bukkit.getScheduler().runTask(plugin, () -> performScan(player));
        } else {
            performScan(player);
        }
    }

    private void performScan(Player player) {
        Set<String> foundTiers = new HashSet<>();

        // Scan Inventory (Main Thread)
        for (ItemStack item : player.getInventory().getContents()) {
            if (item != null && item.getType() != Material.AIR && item.hasItemMeta()
                    && item.getItemMeta().hasCustomModelData()) {
                int modelData = item.getItemMeta().getCustomModelData();
                if (modelDataToTier.containsKey(modelData)) {
                    foundTiers.add(modelDataToTier.get(modelData));
                }
            }
        }

        if (!foundTiers.isEmpty()) {
            // Update Database (Async Thread)
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> updateDatabase(player.getUniqueId(), foundTiers));
        }
    }

    private void updateDatabase(UUID uuid, Set<String> newTiers) {
        if (databaseModule == null) return;
        try {
            String updatedJson = new LinkedBalance(databaseModule::getConnection).addUnlockedTiers(uuid, newTiers);
            if (updatedJson != null) {
                plugin.getLogger().log(Level.INFO, "Updated tiers for {0}: {1}", new Object[]{uuid, updatedJson});
            }
        } catch (SQLException e) {
            plugin.getLogger().warning("Error syncing Gacha tiers: " + e.getMessage());
        }
    }
}
