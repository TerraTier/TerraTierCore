package com.terratier.core;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

public final class TerraTierCorePlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private static final String REGION_REWARD_PERMISSION = "terratier.core.regionrewards";
    private static final String ADMIN_PERMISSION = "terratier.core.admin";
    private static final String TERRATIER_CURRENCY_API_CLASS = "com.terratier.currency.api.TerraTierCurrencyApi";
    private static final String COINS_CURRENCY_ID = "coins";
    private static final LegacyComponentSerializer LEGACY_MESSAGES = LegacyComponentSerializer.legacyAmpersand();

    private final Map<String, RegionReward> regionRewards = new HashMap<>();
    private final Map<UUID, Map<String, Integer>> cooldowns = new HashMap<>();

    private CurrencyService currencyService;
    private int currentTick;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadRegionRewards();
        currencyService = CurrencyService.load(this);

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, () -> currentTick++, 1L, 1L);

        PluginCommand command = getCommand("ttcore");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        }

        if (currencyService.isAvailable()) {
            getLogger().info("Connected to TerraTierCurrency.");
        } else {
            getLogger().warning("TerraTierCurrency API was not found. Region rewards will not pay until it is available.");
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }

        Player player = event.getPlayer();
        if (!player.hasPermission(REGION_REWARD_PERMISSION)) {
            return;
        }

        RegionReward reward = findReward(player.getLocation());
        if (reward == null) {
            return;
        }

        if (!currencyService.isAvailable() && !currencyService.tryReload(this)) {
            sendConfiguredMessage(player, "messages.currency-unavailable", Map.of());
            return;
        }

        int remainingTicks = getRemainingCooldownTicks(player.getUniqueId(), reward.regionId());
        if (remainingTicks > 0) {
            return;
        }

        if (!currencyService.addCoins(player.getUniqueId(), reward.coins())) {
            sendConfiguredMessage(player, "messages.currency-unavailable", Map.of());
            return;
        }

        setCooldown(player.getUniqueId(), reward.regionId(), currentTick + reward.cooldownTicks());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage(LEGACY_MESSAGES.deserialize("&cYou do not have permission to use this command."));
            return true;
        }

        if (args.length == 3 && args[0].equalsIgnoreCase("set")) {
            return setRegionReward(sender, args[1], args[2]);
        }

        sender.sendMessage(LEGACY_MESSAGES.deserialize("&eUsage: /" + label + " set <region> <amount>"));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            return List.of();
        }

        if (args.length == 1) {
            return List.of("set").stream()
                    .filter(value -> value.startsWith(args[0].toLowerCase(Locale.ROOT)))
                    .toList();
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("set")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return regionRewards.keySet().stream()
                    .filter(regionId -> regionId.startsWith(prefix))
                    .sorted()
                    .toList();
        }

        return List.of();
    }

    private boolean setRegionReward(CommandSender sender, String regionId, String amountInput) {
        double coins;
        try {
            coins = Double.parseDouble(amountInput);
        } catch (NumberFormatException exception) {
            sender.sendMessage(LEGACY_MESSAGES.deserialize("&cAmount must be a number."));
            return true;
        }

        if (coins <= 0.0) {
            sender.sendMessage(LEGACY_MESSAGES.deserialize("&cAmount must be greater than 0."));
            return true;
        }

        String normalizedRegionId = normalizeRegionId(regionId);
        int cooldownTicks = getConfig().getInt(
                "regions." + normalizedRegionId + ".cooldown-ticks",
                getConfig().getInt("default-cooldown-ticks", 4)
        );

        getConfig().set("regions." + normalizedRegionId + ".coins", coins);
        getConfig().set("regions." + normalizedRegionId + ".cooldown-ticks", Math.max(0, cooldownTicks));
        saveConfig();
        loadRegionRewards();

        sendConfiguredMessage(sender, "messages.set-region", Map.of(
                "region", normalizedRegionId,
                "amount", formatAmount(coins),
                "ticks", Integer.toString(Math.max(0, cooldownTicks))
        ));
        return true;
    }

    private void loadRegionRewards() {
        regionRewards.clear();

        ConfigurationSection regionsSection = getConfig().getConfigurationSection("regions");
        if (regionsSection == null) {
            getLogger().warning("No region rewards are configured.");
            return;
        }

        for (String regionId : regionsSection.getKeys(false)) {
            ConfigurationSection regionSection = regionsSection.getConfigurationSection(regionId);
            if (regionSection == null) {
                continue;
            }

            double coins = regionSection.getDouble("coins", 0.0);
            if (coins <= 0.0) {
                getLogger().warning("Skipping region '" + regionId + "' because coins must be greater than 0.");
                continue;
            }

            int cooldownTicks = regionSection.contains("cooldown-ticks")
                    ? Math.max(0, regionSection.getInt("cooldown-ticks"))
                    : Math.max(0, getConfig().getInt("default-cooldown-ticks", 4));
            String normalizedRegionId = normalizeRegionId(regionId);
            regionRewards.put(normalizedRegionId, new RegionReward(normalizedRegionId, coins, cooldownTicks));
        }

        getLogger().info("Loaded " + regionRewards.size() + " region reward(s).");
    }

    private RegionReward findReward(Location location) {
        ApplicableRegionSet applicableRegions = WorldGuard.getInstance()
                .getPlatform()
                .getRegionContainer()
                .createQuery()
                .getApplicableRegions(BukkitAdapter.adapt(location));

        for (ProtectedRegion region : applicableRegions) {
            RegionReward reward = regionRewards.get(normalizeRegionId(region.getId()));
            if (reward != null) {
                return reward;
            }
        }

        return null;
    }

    private int getRemainingCooldownTicks(UUID playerId, String regionId) {
        Map<String, Integer> playerCooldowns = cooldowns.get(playerId);
        if (playerCooldowns == null) {
            return 0;
        }

        int expiresAt = playerCooldowns.getOrDefault(regionId, 0);
        return Math.max(0, expiresAt - currentTick);
    }

    private void setCooldown(UUID playerId, String regionId, int expiresAt) {
        if (expiresAt <= currentTick) {
            return;
        }

        cooldowns.computeIfAbsent(playerId, ignored -> new HashMap<>()).put(regionId, expiresAt);
    }

    private void sendConfiguredMessage(CommandSender sender, String path, Map<String, String> placeholders) {
        String message = getConfig().getString(path, "");
        if (message.isBlank()) {
            return;
        }

        for (Map.Entry<String, String> placeholder : placeholders.entrySet()) {
            message = message.replace("{" + placeholder.getKey() + "}", placeholder.getValue());
        }

        sender.sendMessage(LEGACY_MESSAGES.deserialize(message));
    }

    private String formatAmount(double amount) {
        if (amount == Math.rint(amount)) {
            return Long.toString((long) amount);
        }
        return Double.toString(amount);
    }

    private String normalizeRegionId(String regionId) {
        return regionId.toLowerCase(Locale.ROOT);
    }

    private record RegionReward(String regionId, double coins, int cooldownTicks) {
    }

    private static final class CurrencyService {
        private Object api;
        private Method addBalance;

        static CurrencyService load(JavaPlugin plugin) {
            CurrencyService service = new CurrencyService();
            service.tryReload(plugin);
            return service;
        }

        boolean tryReload(JavaPlugin plugin) {
            try {
                Class<?> apiClass = Class.forName(TERRATIER_CURRENCY_API_CLASS);
                RegisteredServiceProvider<?> provider = plugin.getServer()
                        .getServicesManager()
                        .getRegistration(apiClass);

                if (provider == null) {
                    return false;
                }

                api = provider.getProvider();
                addBalance = apiClass.getMethod("addBalance", UUID.class, String.class, double.class);
                return true;
            } catch (ClassNotFoundException exception) {
                return false;
            } catch (NoSuchMethodException exception) {
                plugin.getLogger().log(Level.SEVERE, "TerraTierCurrency API is missing addBalance(UUID, String, double).", exception);
                return false;
            }
        }

        boolean isAvailable() {
            return api != null && addBalance != null;
        }

        boolean addCoins(UUID playerId, double amount) {
            if (!isAvailable()) {
                return false;
            }

            try {
                addBalance.invoke(api, playerId, COINS_CURRENCY_ID, amount);
                return true;
            } catch (IllegalAccessException | InvocationTargetException exception) {
                return false;
            }
        }
    }
}
