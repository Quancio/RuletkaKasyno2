package pl.serwer.ruletka;

import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class RuletkaPlugin extends JavaPlugin implements Listener, CommandExecutor {

    private static final int[] WHEEL_ORDER = {
            0, 32, 15, 19, 4, 21, 2, 25, 17, 34, 6, 27, 13, 36, 11, 30, 8, 23, 10,
            5, 24, 16, 33, 1, 20, 14, 31, 9, 22, 18, 29, 7, 28, 12, 35, 3, 26
    };

    private static final Set<Integer> RED_NUMBERS = Set.of(
            1, 3, 5, 7, 9, 12, 14, 16, 18, 19, 21, 23, 25, 27, 30, 32, 34, 36
    );

    private static final Set<Integer> DOZEN_1 = Set.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
    private static final Set<Integer> DOZEN_2 = Set.of(13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24);
    private static final Set<Integer> DOZEN_3 = Set.of(25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36);

    private final Map<String, RouletteTable> tables = new LinkedHashMap<>();
    private final Map<UUID, Long> internalBalances = new ConcurrentHashMap<>();
    private final Map<UUID, String> openBetGuiTable = new ConcurrentHashMap<>();
    private final Map<UUID, Long> playerStakeCents = new ConcurrentHashMap<>();

    private File dataFile;
    private FileConfiguration dataConfig;
    private Object vaultEconomy;
    private Method vaultHasMethod;
    private Method vaultWithdrawMethod;
    private Method vaultDepositMethod;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        setupDataFile();
        loadBalances();
        setupVaultIfAvailable();
        loadTables();

        Bukkit.getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("ruletka")).setExecutor(this);

        getLogger().info("RuletkaKasyno v3 wlaczona! Tryb waluty: " + getCurrencyMode());
    }

    @Override
    public void onDisable() {
        for (RouletteTable table : tables.values()) {
            table.cleanupVisuals(false);
        }
        saveBalances();
    }

    private void setupDataFile() {
        dataFile = new File(getDataFolder(), "data.yml");
        if (!dataFile.exists()) {
            dataFile.getParentFile().mkdirs();
            try {
                dataFile.createNewFile();
            } catch (IOException e) {
                getLogger().warning("Nie udalo sie utworzyc data.yml: " + e.getMessage());
            }
        }
        dataConfig = YamlConfiguration.loadConfiguration(dataFile);
    }

    private void loadBalances() {
        ConfigurationSection sec = dataConfig.getConfigurationSection("balances");
        if (sec == null) return;
        for (String key : sec.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(key);
                long val = sec.getLong(key, 10000L);
                internalBalances.put(uuid, val);
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void saveBalances() {
        if (dataConfig == null || dataFile == null) return;
        dataConfig.set("balances", null);
        for (Map.Entry<UUID, Long> entry : internalBalances.entrySet()) {
            dataConfig.set("balances." + entry.getKey(), entry.getValue());
        }
        try {
            dataConfig.save(dataFile);
        } catch (IOException e) {
            getLogger().warning("Nie udalo sie zapisac data.yml: " + e.getMessage());
        }
    }

    private void setupVaultIfAvailable() {
        if (!"VAULT".equalsIgnoreCase(getConfig().getString("waluta.tryb", "INTERNAL"))) {
            return;
        }
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) {
            getLogger().warning("Tryb VAULT wlaczony, ale brak pluginu Vault. Przelaczam na INTERNAL.");
            getConfig().set("waluta.tryb", "INTERNAL");
            return;
        }
        try {
            Class<?> economyClass = Class.forName("net.milkbowl.vault.economy.Economy");
            RegisteredServiceProvider<?> rsp = Bukkit.getServicesManager().getRegistration(economyClass);
            if (rsp != null && rsp.getProvider() != null) {
                vaultEconomy = rsp.getProvider();
                vaultHasMethod = economyClass.getMethod("has", OfflinePlayer.class, double.class);
                vaultWithdrawMethod = economyClass.getMethod("withdrawPlayer", OfflinePlayer.class, double.class);
                vaultDepositMethod = economyClass.getMethod("depositPlayer", OfflinePlayer.class, double.class);
                getLogger().info("Polaczono z ekonomia Vault!");
            } else {
                getLogger().warning("Nie znaleziono dostawcy ekonomii w Vault. Przelaczam na INTERNAL.");
                getConfig().set("waluta.tryb", "INTERNAL");
            }
        } catch (Exception e) {
            getLogger().warning("Blad integracji Vault: " + e.getMessage() + ". Przelaczam na INTERNAL.");
            getConfig().set("waluta.tryb", "INTERNAL");
        }
    }

    private String getCurrencyMode() {
        return getConfig().getString("waluta.tryb", "INTERNAL").toUpperCase(Locale.ROOT);
    }

    private double getVaultMultiplier() {
        return getConfig().getDouble("waluta.mnoznik-vault", 0.01);
    }

    public long getBalanceCents(Player player) {
        if ("VAULT".equals(getCurrencyMode()) && vaultEconomy != null) {
            try {
                Method getBal = vaultEconomy.getClass().getMethod("getBalance", OfflinePlayer.class);
                double bal = ((Number) getBal.invoke(vaultEconomy, player)).doubleValue();
                double mult = getVaultMultiplier();
                return mult > 0 ? Math.round(bal / mult) : Math.round(bal * 100.0);
            } catch (Exception ignored) {
            }
        }
        return internalBalances.computeIfAbsent(player.getUniqueId(), k -> 10000L);
    }

    public boolean hasFundsCents(Player player, long amountCents) {
        if (amountCents <= 0) return true;
        if ("VAULT".equals(getCurrencyMode()) && vaultEconomy != null) {
            try {
                double amountVault = amountCents * getVaultMultiplier();
                return (boolean) vaultHasMethod.invoke(vaultEconomy, player, amountVault);
            } catch (Exception e) {
                return false;
            }
        }
        return getBalanceCents(player) >= amountCents;
    }

    public boolean withdrawCents(Player player, long amountCents) {
        if (amountCents <= 0) return true;
        if (!hasFundsCents(player, amountCents)) return false;
        if ("VAULT".equals(getCurrencyMode()) && vaultEconomy != null) {
            try {
                double amountVault = amountCents * getVaultMultiplier();
                Object resp = vaultWithdrawMethod.invoke(vaultEconomy, player, amountVault);
                Method successMethod = resp.getClass().getMethod("transactionSuccess");
                return (boolean) successMethod.invoke(resp);
            } catch (Exception e) {
                return false;
            }
        }
        long current = getBalanceCents(player);
        internalBalances.put(player.getUniqueId(), current - amountCents);
        return true;
    }

    public void depositCents(Player player, long amountCents) {
        if (amountCents <= 0) return;
        if ("VAULT".equals(getCurrencyMode()) && vaultEconomy != null) {
            try {
                double amountVault = amountCents * getVaultMultiplier();
                vaultDepositMethod.invoke(vaultEconomy, player, amountVault);
                return;
            } catch (Exception ignored) {
            }
        }
        long current = getBalanceCents(player);
        internalBalances.put(player.getUniqueId(), current + amountCents);
    }

    public String formatMoney(long cents) {
        boolean usd = getConfig().getBoolean("waluta.format-dolarowy", true);
        long abs = Math.abs(cents);
        long dollars = abs / 100;
        long rem = abs % 100;
        String sign = cents < 0 ? "-" : "";
        if (usd) {
            return String.format("%s$%,d.%02d", sign, dollars, rem);
        }
        return String.format("%s%,d.%02d USD", sign, dollars, rem);
    }

    private void loadTables() {
        for (RouletteTable old : tables.values()) {
            old.cleanupVisuals(false);
        }
        tables.clear();

        ConfigurationSection sec = dataConfig.getConfigurationSection("tables");
        if (sec == null) return;
        for (String name : sec.getKeys(false)) {
            String worldName = sec.getString(name + ".world");
            World w = worldName != null ? Bukkit.getWorld(worldName) : null;
            if (w == null) continue;
            double x = sec.getDouble(name + ".x");
            double y = sec.getDouble(name + ".y");
            double z = sec.getDouble(name + ".z");
            float yaw = (float) sec.getDouble(name + ".yaw", 0.0);
            Location loc = new Location(w, x, y, z, yaw, 0f);
            RouletteTable table = new RouletteTable(name, loc);
            table.spawnVisuals();
            tables.put(name.toLowerCase(Locale.ROOT), table);
        }
    }

    private void saveTable(RouletteTable table) {
        String path = "tables." + table.name;
        dataConfig.set(path + ".world", table.center.getWorld().getName());
        dataConfig.set(path + ".x", table.center.getX());
        dataConfig.set(path + ".y", table.center.getY());
        dataConfig.set(path + ".z", table.center.getZ());
        dataConfig.set(path + ".yaw", table.center.getYaw());
        try {
            dataConfig.save(dataFile);
        } catch (IOException e) {
            getLogger().warning("Nie udalo sie zapisac stolu: " + e.getMessage());
        }
    }

    private void deleteTableConfig(String name) {
        dataConfig.set("tables." + name, null);
        try {
            dataConfig.save(dataFile);
        } catch (IOException e) {
            getLogger().warning("Nie udalo sie usunac stolu: " + e.getMessage());
        }
    }

    private RouletteTable findNearestTable(Location loc, double maxDist) {
        RouletteTable best = null;
        double bestDist = maxDist * maxDist;
        for (RouletteTable t : tables.values()) {
            if (!t.center.getWorld().equals(loc.getWorld())) continue;
            double d = t.center.distanceSquared(loc);
            if (d <= bestDist) {
                bestDist = d;
                best = t;
            }
        }
        return best;
    }

    private String getPocketColorName(int pocket) {
        if (pocket == 0) return ChatColor.GREEN + "ZIELONE (0)";
        if (RED_NUMBERS.contains(pocket)) return ChatColor.RED + "CZERWONE (" + pocket + ")";
        return ChatColor.DARK_GRAY + "" + ChatColor.BOLD + "CZARNE (" + pocket + ")";
    }

    private boolean isRed(int pocket) {
        return pocket != 0 && RED_NUMBERS.contains(pocket);
    }

    private void openGuiForPlayer(Player p, RouletteTable table) {
        if (!playerStakeCents.containsKey(p.getUniqueId())) {
            long minStake = getConfig().getLong("stol.minimalny-zaklad", 100L);
            playerStakeCents.put(p.getUniqueId(), Math.max(100L, minStake));
        }
        openBettingGui(p, table);
    }

    @EventHandler
    public void onTableOrDealerEntityInteract(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Entity clicked = event.getRightClicked();
        for (RouletteTable table : tables.values()) {
            if (table.isPartOfTable(clicked)) {
                event.setCancelled(true);
                openGuiForPlayer(event.getPlayer(), table);
                return;
            }
        }
    }

    @EventHandler
    public void onTableAreaInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_BLOCK && action != Action.RIGHT_CLICK_AIR) return;

        Player p = event.getPlayer();
        RouletteTable near = findNearestTable(p.getLocation(), 3.2);
        if (near != null) {
            if (action == Action.RIGHT_CLICK_BLOCK && event.getClickedBlock() != null) {
                double blockDistSq = event.getClickedBlock().getLocation().add(0.5, 0.5, 0.5).distanceSquared(near.center);
                if (blockDistSq > 9.5) return;
            }
            event.setCancelled(true);
            openGuiForPlayer(p, near);
        }
    }

    public void openBettingGui(Player player, RouletteTable table) {
        long stake = playerStakeCents.computeIfAbsent(player.getUniqueId(), k -> 100L);
        long bal = getBalanceCents(player);
        String status = table.spinning ? ChatColor.RED + "KRĘCENIE..." :
                (table.roundActive ? ChatColor.GREEN + "OBSTAWIANIE (" + table.secondsLeft + "s)" : ChatColor.YELLOW + "GOTOWY");

        Inventory inv = Bukkit.createInventory(null, 54,
                ChatColor.DARK_RED + "" + ChatColor.BOLD + "RULETKA: " + table.name + ChatColor.DARK_GRAY + " | " + status);

        ItemStack glass = makeItem(Material.GRAY_STAINED_GLASS_PANE, " ", List.of(), 0);
        for (int i = 0; i < 54; i++) {
            inv.setItem(i, glass);
        }

        inv.setItem(0, makeItem(Material.GOLD_INGOT, ChatColor.GOLD + "Stawka: $1.00",
                List.of(ChatColor.GRAY + "Kliknij, aby ustawic stawke na $1.00"), 0));
        inv.setItem(1, makeItem(Material.GOLD_BLOCK, ChatColor.GOLD + "Stawka: $5.00",
                List.of(ChatColor.GRAY + "Kliknij, aby ustawic stawke na $5.00"), 0));
        inv.setItem(2, makeItem(Material.EMERALD, ChatColor.GREEN + "Stawka: $25.00",
                List.of(ChatColor.GRAY + "Kliknij, aby ustawic stawke na $25.00"), 0));
        inv.setItem(3, makeItem(Material.DIAMOND, ChatColor.AQUA + "Stawka: $100.00",
                List.of(ChatColor.GRAY + "Kliknij, aby ustawic stawke na $100.00"), 0));

        inv.setItem(4, makeItem(Material.PLAYER_HEAD,
                ChatColor.YELLOW + "Twoje saldo: " + ChatColor.GREEN + formatMoney(bal),
                List.of(
                        ChatColor.GRAY + "Wybrana stawka: " + ChatColor.GOLD + formatMoney(stake),
                        ChatColor.GRAY + "Twoje zaklady w tej rundzie: " + ChatColor.AQUA + formatMoney(table.getPlayerTotalBet(player.getUniqueId())),
                        ChatColor.GRAY + "Ostatni wynik: " + (table.lastPocket == null ? ChatColor.GRAY + "brak" : getPocketColorName(table.lastPocket))
                ), 0));

        inv.setItem(5, makeItem(Material.BLAZE_POWDER, ChatColor.GOLD + "Podwoj stawke (x2)",
                List.of(ChatColor.GRAY + "Obecna: " + formatMoney(stake)), 0));
        inv.setItem(6, makeItem(Material.BARRIER, ChatColor.RED + "Resetuj stawke ($1.00)",
                List.of(ChatColor.GRAY + "Przywraca domyslna stawke $1.00"), 0));

        if (player.hasPermission("ruletka.admin") || player.isOp()) {
            inv.setItem(8, makeItem(Material.CLOCK, ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "KRĘĆ TERAZ",
                    List.of(ChatColor.GRAY + "Natychmiast puszcza kulke w ruch"), 0));
        }

        inv.setItem(9, makeItem(Material.RED_WOOL, ChatColor.RED + "" + ChatColor.BOLD + "CZERWONE (2x)",
                List.of(ChatColor.GRAY + "Wygrana przy liczbach czerwonych", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(10, makeItem(Material.BLACK_WOOL, ChatColor.DARK_GRAY + "" + ChatColor.BOLD + "CZARNE (2x)",
                List.of(ChatColor.GRAY + "Wygrana przy liczbach czarnych", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(11, makeItem(Material.LIME_WOOL, ChatColor.GREEN + "" + ChatColor.BOLD + "ZIELONE 0 (36x)",
                List.of(ChatColor.GRAY + "Wygrana tylko gdy wypadnie 0", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(12, makeItem(Material.LIGHT_BLUE_CONCRETE, ChatColor.AQUA + "" + ChatColor.BOLD + "PARZYSTE (2x)",
                List.of(ChatColor.GRAY + "Liczby 2..36 parzyste", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(13, makeItem(Material.ORANGE_CONCRETE, ChatColor.GOLD + "" + ChatColor.BOLD + "NIEPARZYSTE (2x)",
                List.of(ChatColor.GRAY + "Liczby 1..35 nieparzyste", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(14, makeItem(Material.YELLOW_CONCRETE, ChatColor.YELLOW + "" + ChatColor.BOLD + "NISKIE 1-18 (2x)",
                List.of(ChatColor.GRAY + "Liczby od 1 do 18", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(15, makeItem(Material.PURPLE_CONCRETE, ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "WYSOKIE 19-36 (2x)",
                List.of(ChatColor.GRAY + "Liczby od 19 do 36", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));

        inv.setItem(18, makeItem(Material.WHITE_BANNER, ChatColor.WHITE + "" + ChatColor.BOLD + "1. TUZIN 1-12 (3x)",
                List.of(ChatColor.GRAY + "Liczby 1-12", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(19, makeItem(Material.WHITE_BANNER, ChatColor.WHITE + "" + ChatColor.BOLD + "2. TUZIN 13-24 (3x)",
                List.of(ChatColor.GRAY + "Liczby 13-24", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));
        inv.setItem(20, makeItem(Material.WHITE_BANNER, ChatColor.WHITE + "" + ChatColor.BOLD + "3. TUZIN 25-36 (3x)",
                List.of(ChatColor.GRAY + "Liczby 25-36", ChatColor.YELLOW + "Stawka: " + formatMoney(stake)), 0));

        List<Integer> quickNums = new ArrayList<>();
        quickNums.add(0);
        for (int n = 1; n <= 26; n++) quickNums.add(n);

        for (int i = 0; i < quickNums.size(); i++) {
            int num = quickNums.get(i);
            int slot = 27 + i;
            Material mat = num == 0 ? Material.LIME_DYE : (isRed(num) ? Material.RED_DYE : Material.INK_SAC);
            ChatColor col = num == 0 ? ChatColor.GREEN : (isRed(num) ? ChatColor.RED : ChatColor.GRAY);
            inv.setItem(slot, makeItem(mat, col + "" + ChatColor.BOLD + "NUMER " + num + " (36x)",
                    List.of(
                            ChatColor.GRAY + "Postaw na dokladny numer " + num,
                            ChatColor.YELLOW + "Stawka: " + formatMoney(stake)
                    ), 0));
        }

        openBetGuiTable.put(player.getUniqueId(), table.name.toLowerCase(Locale.ROOT));
        player.openInventory(inv);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        String tableKey = openBetGuiTable.get(player.getUniqueId());
        if (tableKey == null) return;

        if (!event.getView().getTitle().startsWith(ChatColor.DARK_RED + "" + ChatColor.BOLD + "RULETKA:")) return;
        event.setCancelled(true);

        if (event.getClickedInventory() == null || !event.getClickedInventory().equals(event.getView().getTopInventory())) {
            return;
        }

        RouletteTable table = tables.get(tableKey);
        if (table == null) {
            player.closeInventory();
            return;
        }

        int slot = event.getSlot();
        long maxStake = getConfig().getLong("stol.maksymalny-zaklad", 100000L);

        if (slot == 0) {
            playerStakeCents.put(player.getUniqueId(), 100L);
            openBettingGui(player, table);
            return;
        }
        if (slot == 1) {
            playerStakeCents.put(player.getUniqueId(), 500L);
            openBettingGui(player, table);
            return;
        }
        if (slot == 2) {
            playerStakeCents.put(player.getUniqueId(), 2500L);
            openBettingGui(player, table);
            return;
        }
        if (slot == 3) {
            playerStakeCents.put(player.getUniqueId(), 10000L);
            openBettingGui(player, table);
            return;
        }
        if (slot == 5) {
            long cur = playerStakeCents.computeIfAbsent(player.getUniqueId(), k -> 100L);
            playerStakeCents.put(player.getUniqueId(), Math.min(maxStake, cur * 2L));
            openBettingGui(player, table);
            return;
        }
        if (slot == 6) {
            playerStakeCents.put(player.getUniqueId(), 100L);
            openBettingGui(player, table);
            return;
        }
        if (slot == 8 && (player.hasPermission("ruletka.admin") || player.isOp())) {
            player.closeInventory();
            if (!table.spinning) {
                table.startSpin();
            }
            return;
        }

        BetChoice choice = mapSlotToBet(slot);
        if (choice == null) return;

        long stake = playerStakeCents.computeIfAbsent(player.getUniqueId(), k -> 100L);
        long minStake = getConfig().getLong("stol.minimalny-zaklad", 100L);

        if (stake < minStake) {
            player.sendMessage(ChatColor.RED + "Minimalny zaklad na tym stole to " + formatMoney(minStake) + ".");
            return;
        }
        if (stake > maxStake) {
            player.sendMessage(ChatColor.RED + "Maksymalny zaklad na tym stole to " + formatMoney(maxStake) + ".");
            return;
        }

        if (table.spinning) {
            player.sendMessage(ChatColor.RED + "Kulka wlasnie sie kreci! Poczekaj na wynik rundy.");
            return;
        }

        if (!withdrawCents(player, stake)) {
            player.sendMessage(ChatColor.RED + "Nie masz wystarczajacych srodkow (" + formatMoney(stake) + ").");
            return;
        }

        table.placeBet(player, choice, stake);
        player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.3f);
        player.sendMessage(ChatColor.GOLD + "[Ruletka] " + ChatColor.GREEN + "Postawiono " +
                ChatColor.YELLOW + formatMoney(stake) + ChatColor.GREEN + " na " +
                ChatColor.WHITE + choice.label + ChatColor.GREEN + ".");
        openBettingGui(player, table);
    }

    private BetChoice mapSlotToBet(int slot) {
        return switch (slot) {
            case 9 -> new BetChoice(BetType.RED, 0, "CZERWONE");
            case 10 -> new BetChoice(BetType.BLACK, 0, "CZARNE");
            case 11 -> new BetChoice(BetType.NUMBER, 0, "NUMER 0");
            case 12 -> new BetChoice(BetType.EVEN, 0, "PARZYSTE");
            case 13 -> new BetChoice(BetType.ODD, 0, "NIEPARZYSTE");
            case 14 -> new BetChoice(BetType.LOW, 0, "NISKIE (1-18)");
            case 15 -> new BetChoice(BetType.HIGH, 0, "WYSOKIE (19-36)");
            case 18 -> new BetChoice(BetType.DOZEN_1, 0, "1. TUZIN (1-12)");
            case 19 -> new BetChoice(BetType.DOZEN_2, 0, "2. TUZIN (13-24)");
            case 20 -> new BetChoice(BetType.DOZEN_3, 0, "3. TUZIN (25-36)");
            default -> {
                if (slot >= 27 && slot <= 53) {
                    int idx = slot - 27;
                    int num = idx == 0 ? 0 : idx;
                    yield new BetChoice(BetType.NUMBER, num, "NUMER " + num);
                }
                yield null;
            }
        };
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        openBetGuiTable.remove(event.getPlayer().getUniqueId());
    }

    private void applyCustomModelData(ItemMeta meta, int customModelData) {
        if (meta == null || customModelData <= 0) return;
        try {
            Method getCmdComp = meta.getClass().getMethod("getCustomModelDataComponent");
            Object comp = getCmdComp.invoke(meta);
            if (comp != null) {
                Method setFloats = comp.getClass().getMethod("setFloats", List.class);
                setFloats.invoke(comp, List.of((float) customModelData));
                Method setCmdComp = meta.getClass().getMethod("setCustomModelDataComponent", comp.getClass());
                setCmdComp.invoke(meta, comp);
            }
        } catch (Throwable ignored) {
        }
        try {
            meta.setCustomModelData(customModelData);
        } catch (Throwable ignored) {
        }
    }

    private ItemStack makeItem(Material mat, String name, List<String> lore, int customModelData) {
        ItemStack stack = new ItemStack(mat);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            if (!lore.isEmpty()) {
                meta.setLore(lore);
            }
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            applyCustomModelData(meta, customModelData);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("ruletka")) return true;

        if (!sender.hasPermission("ruletka.admin") && !sender.isOp()) {
            sender.sendMessage(ChatColor.RED + "Brak uprawnien do tej komendy.");
            return true;
        }

        if (args.length == 0) {
            sender.sendMessage(ChatColor.GOLD + "=== RULETKA KASYNO ===");
            sender.sendMessage(ChatColor.YELLOW + "/ruletka stworz <nazwa>" + ChatColor.GRAY + " - tworzy stol kasynowy z krupierem i kolem");
            sender.sendMessage(ChatColor.YELLOW + "/ruletka usun <nazwa>" + ChatColor.GRAY + " - usuwa stol");
            sender.sendMessage(ChatColor.YELLOW + "/ruletka krec [nazwa]" + ChatColor.GRAY + " - natychmiast puszcza kulke w ruch");
            sender.sendMessage(ChatColor.YELLOW + "/ruletka lista" + ChatColor.GRAY + " - lista stolow");
            sender.sendMessage(ChatColor.YELLOW + "/ruletka reload" + ChatColor.GRAY + " - przeladowuje konfiguracje i stoly");
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("stworz")) {
            if (!(sender instanceof Player p)) {
                sender.sendMessage(ChatColor.RED + "Ta komenda jest dostepna tylko dla gracza.");
                return true;
            }
            if (args.length < 2) {
                sender.sendMessage(ChatColor.RED + "Podaj nazwe stolu: /ruletka stworz <nazwa>");
                return true;
            }
            String rawName = args[1];
            String key = rawName.toLowerCase(Locale.ROOT);
            if (tables.containsKey(key)) {
                sender.sendMessage(ChatColor.RED + "Stol o nazwie " + rawName + " juz istnieje.");
                return true;
            }
            Location loc = p.getLocation().clone();
            RouletteTable table = new RouletteTable(rawName, loc);
            table.spawnVisuals();
            tables.put(key, table);
            saveTable(table);
            p.sendMessage(ChatColor.GREEN + "Utworzono stol kasynowy " + ChatColor.GOLD + rawName + ChatColor.GREEN + " — kliknij PPM w stol lub krupiera, aby zagrac!");
            return true;
        }

        if (sub.equals("usun")) {
            if (args.length < 2) {
                sender.sendMessage(ChatColor.RED + "Podaj nazwe stolu: /ruletka usun <nazwa>");
                return true;
            }
            String key = args[1].toLowerCase(Locale.ROOT);
            RouletteTable table = tables.remove(key);
            if (table == null) {
                sender.sendMessage(ChatColor.RED + "Nie znaleziono stolu " + args[1] + ".");
                return true;
            }
            table.cleanupVisuals(true);
            deleteTableConfig(table.name);
            sender.sendMessage(ChatColor.GREEN + "Usunieto stol " + table.name + ".");
            return true;
        }

        if (sub.equals("krec")) {
            RouletteTable target = null;
            if (args.length >= 2) {
                target = tables.get(args[1].toLowerCase(Locale.ROOT));
            } else if (sender instanceof Player p) {
                target = findNearestTable(p.getLocation(), 12.0);
                if (target == null && !tables.isEmpty()) {
                    target = tables.values().iterator().next();
                }
            } else if (!tables.isEmpty()) {
                target = tables.values().iterator().next();
            }

            if (target == null) {
                sender.sendMessage(ChatColor.RED + "Nie znaleziono stolu ruletki.");
                return true;
            }
            if (target.spinning) {
                sender.sendMessage(ChatColor.YELLOW + "Kulka na stole " + target.name + " juz sie kreci.");
                return true;
            }
            target.startSpin();
            sender.sendMessage(ChatColor.GREEN + "Krupier puszcza kulke na stole " + ChatColor.GOLD + target.name + ChatColor.GREEN + "!");
            return true;
        }

        if (sub.equals("lista")) {
            if (tables.isEmpty()) {
                sender.sendMessage(ChatColor.YELLOW + "Brak utworzonych stolow ruletki.");
                return true;
            }
            sender.sendMessage(ChatColor.GOLD + "Stoly ruletki: " + ChatColor.WHITE + String.join(", ", tables.keySet()));
            return true;
        }

        if (sub.equals("reload")) {
            reloadConfig();
            setupVaultIfAvailable();
            loadTables();
            sender.sendMessage(ChatColor.GREEN + "Przeladowano konfiguracje i stoly ruletki.");
            return true;
        }

        sender.sendMessage(ChatColor.RED + "Nieznana podkomenda. Wpisz /ruletka");
        return true;
    }

    private enum BetType {
        NUMBER, RED, BLACK, EVEN, ODD, LOW, HIGH, DOZEN_1, DOZEN_2, DOZEN_3
    }

    private record BetChoice(BetType type, int number, String label) {
        boolean wins(int pocket) {
            return switch (type) {
                case NUMBER -> pocket == number;
                case RED -> pocket != 0 && RED_NUMBERS.contains(pocket);
                case BLACK -> pocket != 0 && !RED_NUMBERS.contains(pocket);
                case EVEN -> pocket != 0 && pocket % 2 == 0;
                case ODD -> pocket != 0 && pocket % 2 == 1;
                case LOW -> pocket >= 1 && pocket <= 18;
                case HIGH -> pocket >= 19 && pocket <= 36;
                case DOZEN_1 -> DOZEN_1.contains(pocket);
                case DOZEN_2 -> DOZEN_2.contains(pocket);
                case DOZEN_3 -> DOZEN_3.contains(pocket);
            };
        }

        int payoutMultiplier() {
            return switch (type) {
                case NUMBER -> 36;
                case RED, BLACK, EVEN, ODD, LOW, HIGH -> 2;
                case DOZEN_1, DOZEN_2, DOZEN_3 -> 3;
            };
        }
    }

    private record PlacedBet(UUID playerId, String playerName, BetChoice choice, long amountCents) {
    }

    private class RouletteTable {
        final String name;
        final Location center;
        final List<PlacedBet> bets = new ArrayList<>();

        private Villager dealer;
        private ArmorStand wheelStand;
        private ItemDisplay tableDisplay;
        private ItemDisplay ballDisplay;
        private TextDisplay statusDisplay;

        private BukkitTask bettingTask;
        private BukkitTask spinTask;
        private boolean roundActive = false;
        private boolean spinning = false;
        private int secondsLeft = 0;
        private Integer lastPocket = null;

        RouletteTable(String name, Location center) {
            this.name = name;
            this.center = center.clone();
        }

        boolean isPartOfTable(Entity entity) {
            if (entity == null) return false;
            UUID id = entity.getUniqueId();
            return (dealer != null && dealer.getUniqueId().equals(id))
                    || (tableDisplay != null && tableDisplay.getUniqueId().equals(id))
                    || (wheelStand != null && wheelStand.getUniqueId().equals(id))
                    || (ballDisplay != null && ballDisplay.getUniqueId().equals(id));
        }

        long getPlayerTotalBet(UUID uuid) {
            long sum = 0;
            for (PlacedBet b : bets) {
                if (b.playerId.equals(uuid)) {
                    sum += b.amountCents;
                }
            }
            return sum;
        }

        void placeBet(Player p, BetChoice choice, long amountCents) {
            bets.add(new PlacedBet(p.getUniqueId(), p.getName(), choice, amountCents));
            if (!roundActive && !spinning) {
                startBettingCountdown();
            }
            updateStatusText();
        }

        void spawnVisuals() {
            cleanupVisuals(false);
            World w = center.getWorld();
            if (w == null) return;

            int tableCmd = getConfig().getInt("stol.custom-model-data-stolu", 1004);
            Location tableLoc = new Location(w, center.getX(), center.getY() + 0.05, center.getZ(), 0f, 0f);
            tableDisplay = w.spawn(tableLoc, ItemDisplay.class, td -> {
                td.setItemStack(makeItem(Material.PAPER, ChatColor.GREEN + "Stol Ruletki", List.of(), tableCmd));
                td.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
                td.setBillboard(Display.Billboard.FIXED);
                td.setTransformation(new Transformation(
                        new Vector3f(0f, 0f, 0f),
                        new AxisAngle4f(),
                        new Vector3f(1.1f, 1.1f, 1.1f),
                        new AxisAngle4f()
                ));
            });

            Location dealerLoc = center.clone().add(0, 0, -1.7);
            dealerLoc.setYaw(center.getYaw());
            dealer = w.spawn(dealerLoc, Villager.class, v -> {
                v.setAI(false);
                v.setSilent(true);
                v.setInvulnerable(true);
                v.setCollidable(false);
                v.setCustomName(ChatColor.GOLD + "" + ChatColor.BOLD + "KRUPER " + ChatColor.YELLOW + "[" + name + "]");
                v.setCustomNameVisible(true);
                v.setProfession(Villager.Profession.NITWIT);
                int cmd = getConfig().getInt("stol.custom-model-data-krupiera", 1001);
                if (cmd > 0 && v.getEquipment() != null) {
                    ItemStack helm = makeItem(Material.LEATHER_HELMET, ChatColor.GOLD + "Czapka Krupiera", List.of(), cmd);
                    v.getEquipment().setHelmet(helm);
                }
            });

            int wheelCmd = getConfig().getInt("stol.custom-model-data-kola", 1003);
            Location wheelLoc = center.clone().add(-0.55, 0.12, 0.25);
            wheelStand = w.spawn(wheelLoc, ArmorStand.class, as -> {
                as.setVisible(false);
                as.setGravity(false);
                as.setInvulnerable(true);
                as.setMarker(true);
                as.setSmall(true);
                as.setHelmet(makeItem(Material.CARVED_PUMPKIN, ChatColor.GOLD + "Kolo Ruletki", List.of(), wheelCmd));
            });

            int ballCmd = getConfig().getInt("stol.custom-model-data-kulki", 1002);
            Location ballLoc = center.clone().add(-0.55, 1.18, 0.25);
            ballDisplay = w.spawn(ballLoc, ItemDisplay.class, id -> {
                id.setItemStack(makeItem(Material.SNOWBALL, ChatColor.WHITE + "Kulka Ruletki", List.of(), ballCmd));
                id.setTransformation(new Transformation(
                        new Vector3f(0f, 0f, 0f),
                        new AxisAngle4f(),
                        new Vector3f(0.45f, 0.45f, 0.45f),
                        new AxisAngle4f()
                ));
            });

            Location textLoc = center.clone().add(0, 2.25, 0);
            statusDisplay = w.spawn(textLoc, TextDisplay.class, td -> {
                td.setBillboard(Display.Billboard.CENTER);
                td.setShadowed(true);
            });
            updateStatusText();
        }

        void cleanupVisuals(boolean removeEntities) {
            if (bettingTask != null) {
                bettingTask.cancel();
                bettingTask = null;
            }
            if (spinTask != null) {
                spinTask.cancel();
                spinTask = null;
            }
            if (!removeEntities) return;
            if (dealer != null && dealer.isValid()) dealer.remove();
            if (wheelStand != null && wheelStand.isValid()) wheelStand.remove();
            if (tableDisplay != null && tableDisplay.isValid()) tableDisplay.remove();
            if (ballDisplay != null && ballDisplay.isValid()) ballDisplay.remove();
            if (statusDisplay != null && statusDisplay.isValid()) statusDisplay.remove();
        }

        private void updateStatusText() {
            if (statusDisplay == null || !statusDisplay.isValid()) return;
            long totalPool = 0;
            for (PlacedBet b : bets) totalPool += b.amountCents;

            String line1 = ChatColor.GOLD + "" + ChatColor.BOLD + "RULETKA: " + ChatColor.WHITE + name;
            String line2;
            if (spinning) {
                line2 = ChatColor.RED + "" + ChatColor.BOLD + "KULKA W RUCHU...";
            } else if (roundActive) {
                line2 = ChatColor.GREEN + "Obstawianie: " + ChatColor.YELLOW + secondsLeft + "s";
            } else {
                line2 = ChatColor.AQUA + "PPM na stol lub krupiera, aby zagrac";
            }
            String line3 = ChatColor.GRAY + "Pula: " + ChatColor.GREEN + formatMoney(totalPool) +
                    (lastPocket != null ? ChatColor.GRAY + " | Ostatnio: " + getPocketColorName(lastPocket) : "");
            statusDisplay.setText(line1 + "\n" + line2 + "\n" + line3);
        }

        void startBettingCountdown() {
            if (spinning) return;
            roundActive = true;
            secondsLeft = Math.max(5, getConfig().getInt("stol.czas-obstawiania-sekundy", 15));
            if (bettingTask != null) bettingTask.cancel();

            bettingTask = Bukkit.getScheduler().runTaskTimer(RuletkaPlugin.this, () -> {
                if (spinning) {
                    if (bettingTask != null) bettingTask.cancel();
                    return;
                }
                if (secondsLeft <= 0) {
                    if (bettingTask != null) bettingTask.cancel();
                    roundActive = false;
                    startSpin();
                    return;
                }
                if (secondsLeft == 10 || secondsLeft == 5 || secondsLeft <= 3) {
                    broadcastNearTable(ChatColor.GOLD + "[Ruletka " + name + "] " + ChatColor.YELLOW +
                            "Koniec obstawiania za " + secondsLeft + "s!");
                }
                updateStatusText();
                secondsLeft--;
            }, 0L, 20L);
        }

        void startSpin() {
            if (spinning) return;
            if (bettingTask != null) {
                bettingTask.cancel();
                bettingTask = null;
            }
            roundActive = false;
            spinning = true;
            updateStatusText();

            Random rnd = new Random();
            int targetIndex = rnd.nextInt(WHEEL_ORDER.length);
            int winningPocket = WHEEL_ORDER[targetIndex];

            Location wheelOrigin = center.clone().add(-0.55, 0.12, 0.25);
            double radius = 1.05;
            double totalAngle = (Math.PI * 12.0) + (targetIndex * ((Math.PI * 2.0) / WHEEL_ORDER.length));
            int durationTicks = 110;

            if (dealer != null && dealer.isValid()) {
                dealer.swingMainHand();
            }

            broadcastNearTable(ChatColor.GOLD + "[Ruletka " + name + "] " + ChatColor.YELLOW +
                    "Krupier puszcza kulke...");

            final int[] tick = {0};
            spinTask = Bukkit.getScheduler().runTaskTimer(RuletkaPlugin.this, () -> {
                if (tick[0] >= durationTicks) {
                    if (spinTask != null) spinTask.cancel();
                    finishSpin(winningPocket, targetIndex, wheelOrigin, radius);
                    return;
                }

                double progress = (double) tick[0] / (double) durationTicks;
                double eased = 1.0 - Math.pow(1.0 - progress, 2.6);
                double angle = eased * totalAngle;
                double currentRadius = radius * (1.0 - 0.35 * Math.pow(progress, 2.0));
                double yOffset = 1.08 - (0.10 * progress) + Math.abs(Math.sin(progress * Math.PI * 6.0)) * (0.06 * (1.0 - progress));

                if (ballDisplay != null && ballDisplay.isValid()) {
                    Location nextPos = wheelOrigin.clone().add(
                            Math.cos(angle) * currentRadius,
                            yOffset,
                            Math.sin(angle) * currentRadius
                    );
                    ballDisplay.teleport(nextPos);
                }

                if (wheelStand != null && wheelStand.isValid()) {
                    wheelStand.setRotation((float) Math.toDegrees(-angle * 0.4), 0f);
                }

                if (tick[0] % 4 == 0) {
                    float pitch = (float) (0.85 + 0.65 * progress);
                    playSoundNearTable(Sound.BLOCK_NOTE_BLOCK_HAT, 0.7f, pitch);
                }

                tick[0]++;
            }, 0L, 1L);
        }

        private void finishSpin(int winningPocket, int targetIndex, Location wheelOrigin, double radius) {
            spinning = false;
            lastPocket = winningPocket;

            double finalAngle = targetIndex * ((Math.PI * 2.0) / WHEEL_ORDER.length);
            if (ballDisplay != null && ballDisplay.isValid()) {
                Location finalPos = wheelOrigin.clone().add(
                        Math.cos(finalAngle) * (radius * 0.65),
                        0.98,
                        Math.sin(finalAngle) * (radius * 0.65)
                );
                ballDisplay.teleport(finalPos);
            }

            playSoundNearTable(Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.2f);
            String pocketDesc = getPocketColorName(winningPocket);
            broadcastNearTable(ChatColor.GOLD + "[Ruletka " + name + "] " + ChatColor.WHITE +
                    "Wypadlo: " + pocketDesc + ChatColor.WHITE + "!");

            Map<UUID, Long> winningsByPlayer = new LinkedHashMap<>();
            for (PlacedBet bet : bets) {
                if (bet.choice.wins(winningPocket)) {
                    long win = bet.amountCents * bet.choice.payoutMultiplier();
                    winningsByPlayer.merge(bet.playerId, win, Long::sum);
                }
            }

            for (Map.Entry<UUID, Long> entry : winningsByPlayer.entrySet()) {
                Player winner = Bukkit.getPlayer(entry.getKey());
                long totalWin = entry.getValue();
                if (winner != null && winner.isOnline()) {
                    depositCents(winner, totalWin);
                    winner.sendMessage(ChatColor.GOLD + "[Ruletka] " + ChatColor.GREEN +
                            "Gratulacje! Wygrales " + ChatColor.YELLOW + formatMoney(totalWin) + ChatColor.GREEN + "!");
                    winner.playSound(winner.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.9f, 1.1f);
                } else {
                    long cur = internalBalances.getOrDefault(entry.getKey(), 0L);
                    internalBalances.put(entry.getKey(), cur + totalWin);
                }
            }
            saveBalances();

            bets.clear();
            updateStatusText();
        }

        private void broadcastNearTable(String msg) {
            double rad = getConfig().getDouble("stol.promien-krupiera", 12.0);
            double radSq = rad * rad;
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (!p.getWorld().equals(center.getWorld())) continue;
                if (p.getLocation().distanceSquared(center) <= radSq) {
                    p.sendMessage(msg);
                }
            }
        }

        private void playSoundNearTable(Sound sound, float vol, float pitch) {
            double rad = getConfig().getDouble("stol.promien-krupiera", 12.0);
            double radSq = rad * rad;
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (!p.getWorld().equals(center.getWorld())) continue;
                if (p.getLocation().distanceSquared(center) <= radSq) {
                    p.playSound(p.getLocation(), sound, vol, pitch);
                }
            }
        }
    }
}
