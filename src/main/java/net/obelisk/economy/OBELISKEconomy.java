
package net.obelisk.economy;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;

public final class OBELISKEconomy extends JavaPlugin implements Listener {

    private Connection db;
    private NamespacedKey banknoteKey;
    private NamespacedKey marketWandKey;
    private final Map<UUID, Location[]> marketSelections = new HashMap<>();

    private static final long STARTING_BALANCE = 100;
    private static final long INITIAL_TREASURY = 500_000;
    private static final long NETHERITE_BUY_PRICE = 120;
    private static final long NETHERITE_SELL_PRICE = 100;
    private static final int DAILY_NETHERITE_SELL_LIMIT = 2;
    private static final long MARKET_RENT_ES = 100; // weekly rent; adjust here
    private static final long MARKET_RENT_PERIOD_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final int MAX_PHYSICAL_TRANSACTION = 64;

    private static final int[] MENU_AMOUNTS = {1, 8, 16, 32, 64};

    @Override
    public void onEnable() {
        try {
            if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
                throw new IllegalStateException("Could not create plugin folder");
            }

            Class.forName("org.sqlite.JDBC");

            db = DriverManager.getConnection(
                "jdbc:sqlite:" + new File(getDataFolder(), "economy.db").getAbsolutePath()
            );

            banknoteKey = new NamespacedKey(this, "banknote_id");
            marketWandKey = new NamespacedKey(this, "market_wand");

            try (Statement s = db.createStatement()) {
                s.executeUpdate("CREATE TABLE IF NOT EXISTS accounts (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, balance INTEGER NOT NULL CHECK(balance >= 0))");

                s.executeUpdate("CREATE TABLE IF NOT EXISTS tokens (serial TEXT PRIMARY KEY, status TEXT NOT NULL, owner TEXT NOT NULL)");

                s.executeUpdate("CREATE TABLE IF NOT EXISTS transactions (id INTEGER PRIMARY KEY AUTOINCREMENT, time TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, actor TEXT NOT NULL, target TEXT NOT NULL, amount INTEGER NOT NULL, type TEXT NOT NULL)");

                s.executeUpdate("CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)");

                s.executeUpdate("CREATE TABLE IF NOT EXISTS daily_netherite_sales (uuid TEXT NOT NULL, sale_date TEXT NOT NULL, amount INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(uuid, sale_date))");

                s.executeUpdate("CREATE TABLE IF NOT EXISTS banknotes (id TEXT PRIMARY KEY, amount INTEGER NOT NULL CHECK(amount > 0), issuer_uuid TEXT NOT NULL, issuer_name TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ISSUED', created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, redeemed_by TEXT, redeemed_at TEXT)");
            }

            try (PreparedStatement p = db.prepareStatement(
                "INSERT OR IGNORE INTO settings(key,value) VALUES('treasury',?)"
            )) {
                p.setLong(1, INITIAL_TREASURY);
                p.executeUpdate();
            }

            createMarketTables();
            Bukkit.getPluginManager().registerEvents(this, this);
            startAuctionTimer();
            startMarketTimer();

            getLogger().info("OBELISK Economy enabled with physical banknotes.");

        } catch (Exception e) {
            getLogger().severe("Could not start economy database: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        try {
            Set<TradeSession> sessions = new HashSet<>(activeTrades.values());
            for (TradeSession session : sessions) {
                cancelTrade(session, "Server is stopping; trade cancelled and items returned.");
            }
            if (db != null && !db.isClosed()) {
                db.close();
            }
        } catch (SQLException ignored) {}
    }

    // ------------------------- BALANCES -------------------------

    private long balance(UUID id, String name) throws SQLException {
        try (PreparedStatement p = db.prepareStatement(
            "INSERT OR IGNORE INTO accounts(uuid,name,balance) VALUES(?,?,?)"
        )) {
            p.setString(1, id.toString());
            p.setString(2, name);
            p.setLong(3, STARTING_BALANCE);
            p.executeUpdate();
        }

        try (PreparedStatement p = db.prepareStatement(
            "UPDATE accounts SET name=? WHERE uuid=?"
        )) {
            p.setString(1, name);
            p.setString(2, id.toString());
            p.executeUpdate();
        }

        try (PreparedStatement p = db.prepareStatement(
            "SELECT balance FROM accounts WHERE uuid=?"
        )) {
            p.setString(1, id.toString());

            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getLong(1) : 0;
            }
        }
    }

    private void setBalance(UUID id, String name, long value) throws SQLException {
        if (value < 0) {
            throw new IllegalArgumentException("Negative balance");
        }

        try (PreparedStatement p = db.prepareStatement(
            "INSERT INTO accounts(uuid,name,balance) VALUES(?,?,?) " +
            "ON CONFLICT(uuid) DO UPDATE SET name=excluded.name,balance=excluded.balance"
        )) {
            p.setString(1, id.toString());
            p.setString(2, name);
            p.setLong(3, value);
            p.executeUpdate();
        }
    }

    // ------------------------- TREASURY -------------------------

    private long treasury() throws SQLException {
        try (PreparedStatement p = db.prepareStatement(
            "SELECT value FROM settings WHERE key='treasury'"
        ); ResultSet r = p.executeQuery()) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    private void treasury(long value) throws SQLException {
        if (value < 0) {
            throw new IllegalArgumentException("Negative treasury");
        }

        try (PreparedStatement p = db.prepareStatement(
            "UPDATE settings SET value=? WHERE key='treasury'"
        )) {
            p.setLong(1, value);
            p.executeUpdate();
        }
    }

    // ------------------------- DAILY NETHERITE LIMIT -------------------------

    private int netheriteSoldToday(UUID playerId) throws SQLException {
        String today = LocalDate.now().toString();

        try (PreparedStatement p = db.prepareStatement(
            "SELECT amount FROM daily_netherite_sales WHERE uuid=? AND sale_date=?"
        )) {
            p.setString(1, playerId.toString());
            p.setString(2, today);

            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getInt(1) : 0;
            }
        }
    }

    private void recordNetheriteSale(UUID playerId, int amount) throws SQLException {
        String today = LocalDate.now().toString();

        try (PreparedStatement p = db.prepareStatement(
            "INSERT INTO daily_netherite_sales(uuid,sale_date,amount) VALUES(?,?,?) " +
            "ON CONFLICT(uuid,sale_date) DO UPDATE SET amount=amount+excluded.amount"
        )) {
            p.setString(1, playerId.toString());
            p.setString(2, today);
            p.setInt(3, amount);
            p.executeUpdate();
        }
    }

    // ------------------------- TRANSACTIONS -------------------------

    private void log(String actor, String target, long amount, String type)
        throws SQLException {

        try (PreparedStatement p = db.prepareStatement(
            "INSERT INTO transactions(actor,target,amount,type) VALUES(?,?,?,?)"
        )) {
            p.setString(1, actor);
            p.setString(2, target);
            p.setLong(3, amount);
            p.setString(4, type);
            p.executeUpdate();
        }
    }

    private void msg(CommandSender sender, String message) {
        sender.sendMessage("§8[§bOBELISK§8] §f" + message);
    }

    // ------------------------- INVENTORY HELPERS -------------------------

    private ItemStack[] inventorySnapshot(PlayerInventory inv) {
        ItemStack[] contents = inv.getStorageContents();
        ItemStack[] copy = new ItemStack[contents.length];

        for (int i = 0; i < contents.length; i++) {
            copy[i] = contents[i] == null ? null : contents[i].clone();
        }

        return copy;
    }

    private void restoreInventory(PlayerInventory inv, ItemStack[] snapshot) {
        inv.setStorageContents(snapshot);
    }

    private boolean canFit(PlayerInventory inv, Material material, int amount) {
        int capacity = 0;

        for (ItemStack item : inv.getStorageContents()) {
            if (item == null || item.getType().isAir()) {
                capacity += material.getMaxStackSize();
            } else if (item.getType() == material) {
                capacity += item.getMaxStackSize() - item.getAmount();
            }
        }

        return capacity >= amount;
    }

    private boolean hasEmptyStorageSlot(PlayerInventory inv) {
        for (ItemStack item : inv.getStorageContents()) {
            if (item == null || item.getType().isAir()) {
                return true;
            }
        }

        return false;
    }

    private void removeItems(PlayerInventory inv, Material material, int amount) {
        int remaining = amount;

        for (int i = 0; i < inv.getStorageContents().length && remaining > 0; i++) {
            ItemStack item = inv.getItem(i);

            if (item == null || item.getType() != material) {
                continue;
            }

            int take = Math.min(remaining, item.getAmount());

            if (take == item.getAmount()) {
                inv.setItem(i, null);
            } else {
                item.setAmount(item.getAmount() - take);
            }

            remaining -= take;
        }

        if (remaining > 0) {
            throw new IllegalStateException("Not enough items");
        }
    }

    // ------------------------- BANKNOTE SYSTEM -------------------------

    private ItemStack createBanknoteItem(String id, long amount) {
        ItemStack note = new ItemStack(Material.PAPER);
        ItemMeta meta = note.getItemMeta();

        meta.setDisplayName("§b§lOBELISK Banknote");

        meta.setLore(Arrays.asList(
            "§7Value: §b" + amount + " ES",
            "§7Serial: §f" + id.substring(0, 8),
            "",
            "§eRedeemable at the Central Bank",
            "§8Official OBELISK currency"
        ));

        meta.getPersistentDataContainer().set(
            banknoteKey,
            PersistentDataType.STRING,
            id
        );

        note.setItemMeta(meta);
        return note;
    }

    private boolean createBanknote(Player player, long amount) throws Exception {
        if (amount <= 0 || amount > 1_000_000_000L) {
            msg(player, "Enter an amount between 1 and 1,000,000,000 ES.");
            return true;
        }

        PlayerInventory inv = player.getInventory();

        if (!hasEmptyStorageSlot(inv)) {
            msg(player, "Make at least one empty inventory slot first.");
            return true;
        }

        long currentBalance = balance(player.getUniqueId(), player.getName());

        if (currentBalance < amount) {
            msg(player, "You don't have enough ES. Required: " + amount + " ES.");
            return true;
        }

        String id = UUID.randomUUID().toString();
        ItemStack[] snapshot = inventorySnapshot(inv);

        db.setAutoCommit(false);

        try {
            setBalance(
                player.getUniqueId(),
                player.getName(),
                currentBalance - amount
            );

            try (PreparedStatement p = db.prepareStatement(
                "INSERT INTO banknotes(id,amount,issuer_uuid,issuer_name,status) " +
                "VALUES(?,?,?,?,'ISSUED')"
            )) {
                p.setString(1, id);
                p.setLong(2, amount);
                p.setString(3, player.getUniqueId().toString());
                p.setString(4, player.getName());
                p.executeUpdate();
            }

            Map<Integer, ItemStack> leftovers =
                inv.addItem(createBanknoteItem(id, amount));

            if (!leftovers.isEmpty()) {
                throw new IllegalStateException("Could not add banknote to inventory");
            }

            log(player.getName(), "Physical Banknote", amount, "NOTE_CREATE");

            db.commit();

        } catch (Exception e) {
            db.rollback();
            restoreInventory(inv, snapshot);
            throw e;

        } finally {
            db.setAutoCommit(true);
        }

        msg(player, "Created a banknote worth " + amount + " ES.");
        msg(player, "You can trade it or redeem it at the Central Bank.");

        return true;
    }

    private boolean redeemBanknotes(Player player) throws Exception {
        PlayerInventory inv = player.getInventory();

        // Collect note IDs and their inventory slots.
        Map<String, List<Integer>> notes = new LinkedHashMap<>();

        ItemStack[] contents = inv.getStorageContents();

        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];

            if (item == null || item.getType() != Material.PAPER) {
                continue;
            }

            ItemMeta meta = item.getItemMeta();

            if (meta == null) {
                continue;
            }

            String id = meta.getPersistentDataContainer().get(
                banknoteKey,
                PersistentDataType.STRING
            );

            if (id != null) {
                notes.computeIfAbsent(id, k -> new ArrayList<>()).add(i);
            }
        }

        if (notes.isEmpty()) {
            msg(player, "You don't have any OBELISK banknotes.");
            return true;
        }

        long total = 0;
        List<Integer> slotsToRemove = new ArrayList<>();

        ItemStack[] snapshot = inventorySnapshot(inv);

        db.setAutoCommit(false);

        try {
            for (Map.Entry<String, List<Integer>> entry : notes.entrySet()) {
                String id = entry.getKey();

                long amount = 0;
                boolean valid = false;

                try (PreparedStatement p = db.prepareStatement(
                    "SELECT amount,status FROM banknotes WHERE id=?"
                )) {
                    p.setString(1, id);

                    try (ResultSet r = p.executeQuery()) {
                        if (r.next() && r.getString("status").equals("ISSUED")) {
                            amount = r.getLong("amount");
                            valid = true;
                        }
                    }
                }

                if (!valid) {
                    continue;
                }

                // Only one redemption can succeed for each unique note ID.
                try (PreparedStatement p = db.prepareStatement(
                    "UPDATE banknotes SET status='REDEEMED',redeemed_by=?,redeemed_at=CURRENT_TIMESTAMP " +
                    "WHERE id=? AND status='ISSUED'"
                )) {
                    p.setString(1, player.getUniqueId().toString());
                    p.setString(2, id);

                    if (p.executeUpdate() == 1) {
                        total = Math.addExact(total, amount);
                        slotsToRemove.addAll(entry.getValue());
                    }
                }
            }

            if (total == 0) {
                db.rollback();
                msg(player, "You don't have any valid, unused OBELISK banknotes.");
                return true;
            }

            long oldBalance = balance(player.getUniqueId(), player.getName());

            setBalance(
                player.getUniqueId(),
                player.getName(),
                Math.addExact(oldBalance, total)
            );

            for (int slot : slotsToRemove) {
                inv.setItem(slot, null);
            }

            log(player.getName(), "Digital ES", total, "NOTE_REDEEM");

            db.commit();

        } catch (Exception e) {
            db.rollback();
            restoreInventory(inv, snapshot);
            throw e;

        } finally {
            db.setAutoCommit(true);
        }

        msg(player, "Successfully redeemed banknotes for " + total + " ES.");
        msg(player, "Your new balance: " +
            balance(player.getUniqueId(), player.getName()) + " ES.");

        return true;
    }

    // ------------------------- BANK MENUS -------------------------

    private static class BankMenuHolder implements InventoryHolder {
        private Inventory inventory;
        private final String menuType;

        private BankMenuHolder(String menuType) {
            this.menuType = menuType;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private ItemStack menuItem(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();

        meta.setDisplayName("§b" + name);
        meta.setLore(Arrays.asList(lore));

        item.setItemMeta(meta);
        return item;
    }

    private void openBankMenu(Player player) {
        try {
            BankMenuHolder holder = new BankMenuHolder("MAIN");
            Inventory inv = Bukkit.createInventory(holder, 27, "§8OBELISK Central Bank");
            holder.inventory = inv;

            long currentBalance = balance(player.getUniqueId(), player.getName());

            inv.setItem(4, menuItem(Material.EMERALD, "Your Balance",
                "§7Current balance: §b" + currentBalance + " ES"));

            inv.setItem(10, menuItem(Material.CHEST, "Deposit Echo Shards",
                "§7Choose how many ordinary Echo Shards to deposit."));

            inv.setItem(11, menuItem(Material.HOPPER, "Withdraw Echo Shards",
                "§7Choose how many ordinary Echo Shards to withdraw."));

            inv.setItem(13, menuItem(Material.NETHERITE_INGOT, "Buy Netherite",
                "§7Price: §b" + NETHERITE_BUY_PRICE + " ES each",
                "§7Click to buy one ingot."));

            inv.setItem(15, menuItem(Material.GOLD_INGOT, "Sell Netherite",
                "§7Price: §b" + NETHERITE_SELL_PRICE + " ES each",
                "§7Daily limit: §e" + DAILY_NETHERITE_SELL_LIMIT + " ingots per player",
                "§7Click to sell one ingot."));

            inv.setItem(16, menuItem(Material.PAPER, "Redeem Banknotes",
                "§7Redeem all valid banknotes in your inventory.",
                "§eClick to redeem."));

            inv.setItem(17, menuItem(Material.WRITABLE_BOOK, "Create Banknote",
                "§7Convert your ES into a physical Paper note.",
                "§7Choose the amount."));

            inv.setItem(20, menuItem(Material.CHEST, "Auction House",
                "§7Browse listings and place bids.",
                "§eClick to open /ah."));
            inv.setItem(21, menuItem(Material.EMERALD, "Player Trading",
                "§7Trade items and ES with players.",
                "§eUse /trade <player>."));
            inv.setItem(22, menuItem(Material.BOOK, "My History",
                "§7View your own latest transactions."));
            inv.setItem(23, menuItem(Material.BARREL, "Player Market",
                "§7Browse player-owned market stalls.",
                "§eClick to open the market."));

            if (player.hasPermission("obelisk.admin")) {
                inv.setItem(24, menuItem(Material.WRITABLE_BOOK, "Global History",
                    "§7View the latest transactions from everyone.",
                    "§cAdmin only."));
            }

            player.openInventory(inv);

        } catch (Exception e) {
            getLogger().warning("Could not open bank menu: " + e.getMessage());
            msg(player, "Could not open the bank menu.");
        }
    }

    private void openAmountMenu(Player player, String action) {
        String title = action.equals("deposit")
            ? "§8Deposit Echo Shards"
            : "§8Withdraw Echo Shards";

        BankMenuHolder holder = new BankMenuHolder(action.toUpperCase(Locale.ROOT));
        Inventory inv = Bukkit.createInventory(holder, 27, title);
        holder.inventory = inv;

        for (int i = 0; i < MENU_AMOUNTS.length; i++) {
            int amount = MENU_AMOUNTS[i];

            inv.setItem(10 + i, menuItem(
                action.equals("deposit") ? Material.ECHO_SHARD : Material.CHEST,
                amount + " ES",
                "§7Click to " + action + " " + amount + " Echo Shards."
            ));
        }

        inv.setItem(22, menuItem(Material.ARROW, "Back",
            "§7Return to the bank."));

        player.openInventory(inv);
    }

    private void openNoteAmountMenu(Player player) {
        BankMenuHolder holder = new BankMenuHolder("NOTE_CREATE");
        Inventory inv = Bukkit.createInventory(holder, 27, "§8Create Banknote");
        holder.inventory = inv;

        int[] amounts = {10, 50, 100, 500, 1000};

        for (int i = 0; i < amounts.length; i++) {
            int amount = amounts[i];

            inv.setItem(10 + i, menuItem(
                Material.PAPER,
                amount + " ES Banknote",
                "§7Convert " + amount + " ES into a physical note.",
                "§eClick to create."
            ));
        }

        inv.setItem(22, menuItem(Material.ARROW, "Back",
            "§7Return to the bank."));

        player.openInventory(inv);
    }

    @EventHandler
    public void onBankMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getInventory().getHolder() instanceof BankMenuHolder holder)) return;

        event.setCancelled(true);

        if (event.getClickedInventory() != event.getView().getTopInventory()) return;

        int slot = event.getRawSlot();

        switch (holder.menuType) {
            case "MAIN":
                switch (slot) {
                    case 4 -> openBankMenu(player);

                    case 10 -> openAmountMenu(player, "deposit");

                    case 11 -> openAmountMenu(player, "withdraw");

                    case 13 -> {
                        player.closeInventory();
                        player.performCommand("es exchange buy 1");
                    }

                    case 15 -> {
                        player.closeInventory();
                        player.performCommand("es exchange sell 1");
                    }

                    case 16 -> {
                        player.closeInventory();

                        try {
                            redeemBanknotes(player);
                        } catch (Exception e) {
                            getLogger().warning("Banknote redemption error: " + e.getMessage());
                            msg(player, "Could not redeem your banknotes.");
                        }
                    }

                    case 17 -> openNoteAmountMenu(player);

                    case 20 -> openAuctionMenu(player, 0, false);

                    case 21 -> {
                        player.closeInventory();
                        msg(player, "Use /trade <player> to request a trade.");
                    }

                    case 22 -> {
                        player.closeInventory();
                        player.performCommand("es history");
                    }

                    case 23 -> openMarketMenu(player, 0);

                    case 24 -> {
                        if (!player.hasPermission("obelisk.admin")) {
                            msg(player, "No permission.");
                            return;
                        }

                        player.closeInventory();
                        player.performCommand("es history global");
                    }

                    default -> {}
                }
                break;

            case "DEPOSIT":
            case "WITHDRAW":
                if (slot == 22) {
                    openBankMenu(player);
                    return;
                }

                if (slot >= 10 && slot <= 14) {
                    int amount = MENU_AMOUNTS[slot - 10];
                    String action = holder.menuType.toLowerCase(Locale.ROOT);

                    player.closeInventory();
                    player.performCommand("es " + action + " " + amount);
                }
                break;

            case "NOTE_CREATE":
                if (slot == 22) {
                    openBankMenu(player);
                    return;
                }

                if (slot >= 10 && slot <= 14) {
                    int[] amounts = {10, 50, 100, 500, 1000};
                    long amount = amounts[slot - 10];

                    player.closeInventory();

                    try {
                        createBanknote(player, amount);
                    } catch (Exception e) {
                        getLogger().warning("Banknote creation error: " + e.getMessage());
                        msg(player, "Could not create your banknote.");
                    }
                }
                break;

            default:
                break;
        }
    }

    // ------------------------- COMMANDS -------------------------

    @Override
    public boolean onCommand(
        CommandSender sender,
        Command command,
        String label,
        String[] args
    ) {
        try {
            if (command.getName().equalsIgnoreCase("balance")) {
                if (!(sender instanceof Player player)) {
                    msg(sender, "Players only.");
                    return true;
                }

                msg(sender, "Your balance: §b"
                    + balance(player.getUniqueId(), player.getName()) + " ES");

                return true;
            }

            if (command.getName().equalsIgnoreCase("pay")) {
                if (!(sender instanceof Player from)) {
                    msg(sender, "Players only.");
                    return true;
                }

                if (args.length != 2) {
                    msg(sender, "Usage: /pay <player> <amount>");
                    return true;
                }

                Player to = Bukkit.getPlayerExact(args[0]);

                if (to == null) {
                    msg(sender, "That player must be online.");
                    return true;
                }

                long amount = Long.parseLong(args[1]);

                if (amount <= 0 || amount > 1_000_000_000L) {
                    msg(sender, "Enter a valid positive whole number.");
                    return true;
                }

                if (from.getUniqueId().equals(to.getUniqueId())) {
                    msg(sender, "You cannot pay yourself.");
                    return true;
                }

                long fromBalance = balance(from.getUniqueId(), from.getName());
                long fee = (amount + 99) / 100;
                long total = Math.addExact(amount, fee);

                if (fromBalance < total) {
                    msg(sender, "Not enough ES. Amount plus 1% fee: " + total + " ES.");
                    return true;
                }

                db.setAutoCommit(false);

                try {
                    setBalance(from.getUniqueId(), from.getName(), fromBalance - total);

                    long toBalance = balance(to.getUniqueId(), to.getName());

                    setBalance(to.getUniqueId(), to.getName(),
                        Math.addExact(toBalance, amount));

                    treasury(Math.addExact(treasury(), fee));

                    log(from.getName(), to.getName(), amount, "PLAYER_TRANSFER");
                    log(from.getName(), "Central Bank", fee, "TRANSFER_FEE");

                    db.commit();

                } catch (Exception e) {
                    db.rollback();
                    throw e;

                } finally {
                    db.setAutoCommit(true);
                }

                msg(from, "Sent " + amount + " ES to " + to.getName()
                    + ". Fee: " + fee + " ES.");

                msg(to, "Received " + amount + " ES from " + from.getName() + ".");

                return true;
            }

            if (command.getName().equalsIgnoreCase("trade")) {
                return tradeCommand(sender, args);
            }

            if (command.getName().equalsIgnoreCase("ah")) {
                return auctionCommand(sender, args);
            }

            if (command.getName().equalsIgnoreCase("market")) {
                return marketCommand(sender, args);
            }

            if (command.getName().equalsIgnoreCase("mailbox")) {
                if (!(sender instanceof Player player)) {
                    msg(sender, "Players only.");
                    return true;
                }
                deliverItemMail(player);
                return true;
            }

            if (command.getName().equalsIgnoreCase("es")) {
                return bankCommand(sender, args);
            }

        } catch (NumberFormatException e) {
            msg(sender, "Use a whole number for the amount.");

        } catch (Exception e) {
            getLogger().warning("Command error: " + e.getMessage());
            msg(sender, "An economy error occurred. Please contact an administrator.");
        }

        return true;
    }

    private boolean bankCommand(CommandSender sender, String[] args) throws Exception {
        if (args.length == 0) {
            msg(sender, "Commands: /es menu, /es deposit <amount>, /es withdraw <amount>, /es exchange, /es note create <amount>, /es note redeem, /es treasury, /es history [global], /es admin");
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("menu")) {
            if (!(sender instanceof Player player)) {
                msg(sender, "Players only.");
                return true;
            }

            openBankMenu(player);
            return true;
        }

        // ------------------------- BANKNOTE COMMANDS -------------------------

        if (sub.equals("note")) {
            if (!(sender instanceof Player player)) {
                msg(sender, "Players only.");
                return true;
            }

            if (args.length == 3 && args[1].equalsIgnoreCase("create")) {
                long amount = Long.parseLong(args[2]);
                return createBanknote(player, amount);
            }

            if (args.length == 2 && args[1].equalsIgnoreCase("redeem")) {
                return redeemBanknotes(player);
            }

            msg(sender, "Usage: /es note create <amount>");
            msg(sender, "Or: /es note redeem");
            return true;
        }

        if (sub.equals("treasury")) {
            msg(sender, "Central Bank treasury: §b" + treasury() + " ES");
            return true;
        }

        if (sub.equals("exchange")) {
            return exchangeCommand(sender, args);
        }

        if (sub.equals("deposit") || sub.equals("withdraw")) {
            if (!(sender instanceof Player player)) {
                msg(sender, "Players only.");
                return true;
            }

            if (args.length != 2) {
                msg(sender, "Usage: /es " + sub + " <amount>");
                return true;
            }

            int amount = Integer.parseInt(args[1]);

            if (amount < 1 || amount > MAX_PHYSICAL_TRANSACTION) {
                msg(sender, "Choose an amount from 1 to 64 ES per transaction.");
                return true;
            }

            PlayerInventory inv = player.getInventory();
            ItemStack[] snapshot = inventorySnapshot(inv);

            if (sub.equals("withdraw")) {
                long currentBalance = balance(player.getUniqueId(), player.getName());

                if (currentBalance < amount) {
                    msg(sender, "Insufficient ES.");
                    return true;
                }

                if (!canFit(inv, Material.ECHO_SHARD, amount)) {
                    msg(sender, "Make room in your inventory first.");
                    return true;
                }

                db.setAutoCommit(false);

                try {
                    setBalance(player.getUniqueId(), player.getName(),
                        currentBalance - amount);

                    Map<Integer, ItemStack> leftovers =
                        inv.addItem(new ItemStack(Material.ECHO_SHARD, amount));

                    if (!leftovers.isEmpty()) {
                        throw new IllegalStateException("Inventory full");
                    }

                    log(player.getName(), "Physical ES", amount, "WITHDRAW");

                    db.commit();

                } catch (Exception e) {
                    db.rollback();
                    restoreInventory(inv, snapshot);
                    throw e;

                } finally {
                    db.setAutoCommit(true);
                }

                msg(sender, "Withdrew " + amount + " ES as ordinary Echo Shards.");
                return true;
            }

            int found = 0;

            for (ItemStack item : inv.getStorageContents()) {
                if (item != null && item.getType() == Material.ECHO_SHARD) {
                    found += item.getAmount();
                }
            }

            if (found < amount) {
                msg(sender, "You only have " + found + " Echo Shards.");
                return true;
            }

            db.setAutoCommit(false);

            try {
                removeItems(inv, Material.ECHO_SHARD, amount);

                long oldBalance = balance(player.getUniqueId(), player.getName());

                setBalance(player.getUniqueId(), player.getName(),
                    Math.addExact(oldBalance, amount));

                log(player.getName(), "Digital ES", amount, "DEPOSIT");

                db.commit();

            } catch (Exception e) {
                db.rollback();
                restoreInventory(inv, snapshot);
                throw e;

            } finally {
                db.setAutoCommit(true);
            }

            msg(sender, "Deposited " + amount
                + " ordinary Echo Shards for " + amount + " ES.");

            return true;
        }

        // ------------------------- TRANSACTION HISTORY -------------------------

        if (sub.equals("history")) {
            boolean global = args.length >= 2
                && args[1].equalsIgnoreCase("global");

            if (args.length > 2 || (args.length == 2 && !global)) {
                msg(sender, "Usage: /es history [global]");
                return true;
            }

            if (global && !sender.hasPermission("obelisk.admin")) {
                msg(sender, "No permission. Global history is admin-only.");
                return true;
            }

            if (!global && !(sender instanceof Player)) {
                msg(sender, "Players only. Use /es history global for global history.");
                return true;
            }

            String sql;

            if (global) {
                sql = "SELECT time,actor,target,amount,type " +
                      "FROM transactions ORDER BY id DESC LIMIT 10";
            } else {
                sql = "SELECT time,actor,target,amount,type " +
                      "FROM transactions WHERE actor=? OR target=? " +
                      "ORDER BY id DESC LIMIT 10";
            }

            try (PreparedStatement p = db.prepareStatement(sql)) {
                if (!global) {
                    String playerName = ((Player) sender).getName();

                    p.setString(1, playerName);
                    p.setString(2, playerName);
                }

                try (ResultSet r = p.executeQuery()) {
                    msg(sender, global
                        ? "§eGlobal transaction history:"
                        : "§eYour transaction history:");

                    boolean found = false;

                    while (r.next()) {
                        found = true;

                        msg(sender,
                            r.getString("time") + " | "
                            + r.getString("actor") + " -> "
                            + r.getString("target") + " | "
                            + r.getLong("amount") + " ES | "
                            + r.getString("type")
                        );
                    }

                    if (!found) {
                        msg(sender, "No transactions found.");
                    }
                }
            }

            return true;
        }

        if (sub.equals("admin")) {
            return adminCommand(sender, args);
        }

        msg(sender, "Unknown command. Use /es for help.");
        return true;
    }

    // ------------------------- NETHERITE EXCHANGE -------------------------

    private boolean exchangeCommand(CommandSender sender, String[] args)
        throws Exception {

        if (!(sender instanceof Player player)) {
            msg(sender, "Players only.");
            return true;
        }

        if (args.length != 3) {
            msg(sender, "Usage: /es exchange <buy|sell> <amount>");
            return true;
        }

        String action = args[1].toLowerCase(Locale.ROOT);

        if (!action.equals("buy") && !action.equals("sell")) {
            msg(sender, "Use buy or sell.");
            return true;
        }

        int amount = Integer.parseInt(args[2]);

        if (amount < 1 || amount > 64) {
            msg(sender, "Choose an amount from 1 to 64.");
            return true;
        }

        long price = Math.multiplyExact(
            (long) amount,
            action.equals("buy")
                ? NETHERITE_BUY_PRICE
                : NETHERITE_SELL_PRICE
        );

        PlayerInventory inv = player.getInventory();
        ItemStack[] snapshot = inventorySnapshot(inv);

        if (action.equals("buy")) {
            long currentBalance = balance(player.getUniqueId(), player.getName());

            if (currentBalance < price) {
                msg(sender, "Not enough ES. Cost: " + price + " ES.");
                return true;
            }

            if (!canFit(inv, Material.NETHERITE_INGOT, amount)) {
                msg(sender, "Make room in your inventory first.");
                return true;
            }

            db.setAutoCommit(false);

            try {
                setBalance(player.getUniqueId(), player.getName(),
                    currentBalance - price);

                treasury(Math.addExact(treasury(), price));

                Map<Integer, ItemStack> leftovers =
                    inv.addItem(new ItemStack(Material.NETHERITE_INGOT, amount));

                if (!leftovers.isEmpty()) {
                    throw new IllegalStateException("Inventory full");
                }

                log(player.getName(), "Central Bank", price, "NETHERITE_BUY");

                db.commit();

            } catch (Exception e) {
                db.rollback();
                restoreInventory(inv, snapshot);
                throw e;

            } finally {
                db.setAutoCommit(true);
            }

            msg(sender, "Bought " + amount
                + " Netherite Ingots for " + price + " ES.");

            return true;
        }

        int soldToday = netheriteSoldToday(player.getUniqueId());
        int remainingToday = DAILY_NETHERITE_SELL_LIMIT - soldToday;

        if (remainingToday <= 0) {
            msg(sender, "You have reached today's limit of "
                + DAILY_NETHERITE_SELL_LIMIT
                + " Netherite Ingots. Try again after midnight server time.");
            return true;
        }

        if (amount > remainingToday) {
            msg(sender, "You can sell only " + remainingToday
                + " more Netherite Ingot(s) today. Daily limit: "
                + DAILY_NETHERITE_SELL_LIMIT + ".");
            return true;
        }

        int found = 0;

        for (ItemStack item : inv.getStorageContents()) {
            if (item != null && item.getType() == Material.NETHERITE_INGOT) {
                found += item.getAmount();
            }
        }

        if (found < amount) {
            msg(sender, "You don't have enough Netherite Ingots.");
            return true;
        }

        long currentTreasury = treasury();

        if (currentTreasury < price) {
            msg(sender, "The Central Bank does not have enough ES to buy these ingots.");
            return true;
        }

        db.setAutoCommit(false);

        try {
            removeItems(inv, Material.NETHERITE_INGOT, amount);

            long currentBalance = balance(player.getUniqueId(), player.getName());

            setBalance(player.getUniqueId(), player.getName(),
                Math.addExact(currentBalance, price));

            treasury(currentTreasury - price);

            recordNetheriteSale(player.getUniqueId(), amount);

            log(player.getName(), "Central Bank", price, "NETHERITE_SELL");

            db.commit();

        } catch (Exception e) {
            db.rollback();
            restoreInventory(inv, snapshot);
            throw e;

        } finally {
            db.setAutoCommit(true);
        }

        msg(sender, "Sold " + amount + " Netherite Ingots for "
            + price + " ES. Daily limit used: "
            + (soldToday + amount) + "/" + DAILY_NETHERITE_SELL_LIMIT + ".");

        return true;
    }

    // ------------------------- ADMIN COMMANDS -------------------------

    private boolean adminCommand(CommandSender sender, String[] args)
        throws Exception {

        if (!sender.hasPermission("obelisk.admin")) {
            msg(sender, "No permission.");
            return true;
        }

        if (args.length >= 2 && args[1].equalsIgnoreCase("treasury")) {
            if (args.length != 4) {
                msg(sender, "Usage: /es admin treasury <add|remove|set> <amount>");
                return true;
            }

            String action = args[2].toLowerCase(Locale.ROOT);
            long amount = Long.parseLong(args[3]);

            if (amount < 0) {
                msg(sender, "Amount cannot be negative.");
                return true;
            }

            long old = treasury();
            long next;

            switch (action) {
                case "add" -> next = Math.addExact(old, amount);

                case "remove" -> {
                    if (amount > old) {
                        msg(sender, "The treasury does not have that much ES.");
                        return true;
                    }

                    next = old - amount;
                }

                case "set" -> next = amount;

                default -> {
                    msg(sender, "Use add, remove, or set.");
                    return true;
                }
            }

            db.setAutoCommit(false);

            try {
                treasury(next);

                log(sender.getName(), "Central Bank",
                    Math.abs(next - old),
                    "ADMIN_TREASURY_" + action.toUpperCase(Locale.ROOT));

                db.commit();

            } catch (Exception e) {
                db.rollback();
                throw e;

            } finally {
                db.setAutoCommit(true);
            }

            msg(sender, "Central Bank treasury updated: " + next + " ES.");
            return true;
        }

        if (args.length != 4) {
            msg(sender, "Usage: /es admin <set|add|remove> <player> <amount>");
            msg(sender, "Or: /es admin treasury <add|remove|set> <amount>");
            return true;
        }

        String action = args[1].toLowerCase(Locale.ROOT);

        if (!action.equals("set")
            && !action.equals("add")
            && !action.equals("remove")) {

            msg(sender, "Use set, add, or remove.");
            return true;
        }

        OfflinePlayer target = Bukkit.getOfflinePlayer(args[2]);

        if (!target.hasPlayedBefore() && !target.isOnline()) {
            msg(sender, "That player has not joined before.");
            return true;
        }

        long amount = Long.parseLong(args[3]);

        if (amount < 0) {
            msg(sender, "Amount cannot be negative.");
            return true;
        }

        String name = target.getName() == null
            ? args[2]
            : target.getName();

        long old = balance(target.getUniqueId(), name);

        long next = switch (action) {
            case "set" -> amount;
            case "add" -> Math.addExact(old, amount);
            case "remove" -> Math.max(0, old - amount);
            default -> old;
        };

        setBalance(target.getUniqueId(), name, next);

        log(sender.getName(), name, Math.abs(next - old),
            "ADMIN_" + action.toUpperCase(Locale.ROOT));

        msg(sender, "Updated " + name + " balance to " + next + " ES.");

        return true;
    }

    private static final class AuctionHolder implements InventoryHolder {
        final int page;
        final boolean mine;
        final Map<Integer, Long> listingIds = new HashMap<>();
        Inventory inventory;

        AuctionHolder(int page, boolean mine) {
            this.page = page;
            this.mine = mine;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    // ========================= TRADING + AUCTION HOUSE =========================

    private static final long AUCTION_DURATION_MS = 24L * 60L * 60L * 1000L;
    private static final long ANTI_SNIPE_MS = 2L * 60L * 1000L;
    private static final int AUCTION_PAGE_SIZE = 28;
    private static final int[] AUCTION_SLOTS = {
        10,11,12,13,14,15,16,19,20,21,22,23,24,25,
        28,29,30,31,32,33,34,37,38,39,40,41,42,43
    };

    private final Map<UUID, TradeSession> activeTrades = new HashMap<>();
    private final Map<UUID, UUID> tradeRequests = new HashMap<>();

    private static final class TradeSession {
        final Player first;
        final Player second;
        final ItemStack[][] items = new ItemStack[2][7];
        final long[] es = new long[2];
        final boolean[] confirmed = new boolean[2];
        final Inventory[] views = new Inventory[2];

        TradeSession(Player first, Player second) {
            this.first = first;
            this.second = second;
        }

        int side(Player player) {
            return first.getUniqueId().equals(player.getUniqueId()) ? 0 : 1;
        }

        Player player(int side) {
            return side == 0 ? first : second;
        }
    }

    private static final class TradeHolder implements InventoryHolder {
        final TradeSession session;
        final int side;
        Inventory inventory;

        TradeHolder(TradeSession session, int side) {
            this.session = session;
            this.side = side;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    // ------------------------- PLAYER MARKET -------------------------

    private static final class MarketOffer {
        final String stallId;
        final ItemStack item;
        final long price;
        final int stock;
        MarketOffer(String stallId, ItemStack item, long price, int stock) {
            this.stallId = stallId; this.item = item.clone(); this.price = price; this.stock = stock;
        }
    }

    private static final class MarketHolder implements InventoryHolder {
        final int page;
        final Map<Integer, MarketOffer> offers = new HashMap<>();
        Inventory inventory;
        MarketHolder(int page) { this.page = page; }
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class MarketQuantityHolder implements InventoryHolder {
        final String stallId;
        final ItemStack item;
        final long unitPrice;
        final Map<Integer, Integer> quantities = new HashMap<>();
        Inventory inventory;
        MarketQuantityHolder(String stallId, ItemStack item, long unitPrice) {
            this.stallId = stallId; this.item = item.clone(); this.unitPrice = unitPrice;
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class MarketRentHolder implements InventoryHolder {
        final int page;
        final Map<Integer, String> stallIds = new HashMap<>();
        Inventory inventory;
        MarketRentHolder(int page) { this.page = page; }
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class MarketConfirmHolder implements InventoryHolder {
        final String stallId;
        Inventory inventory;
        MarketConfirmHolder(String stallId) { this.stallId = stallId; }
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class MarketStallHolder implements InventoryHolder {
        final String stallId;
        final boolean ownerMenu;
        final Map<Integer, Long> stockIds = new HashMap<>();
        final Map<Integer, MarketOffer> offers = new HashMap<>();
        Inventory inventory;
        MarketStallHolder(String stallId, boolean ownerMenu) {
            this.stallId = stallId;
            this.ownerMenu = ownerMenu;
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class MarketPriceHolder implements InventoryHolder {
        final String stallId;
        final Map<Integer, Long> prices = new HashMap<>();
        Inventory inventory;
        MarketPriceHolder(String stallId) { this.stallId = stallId; }
        @Override public Inventory getInventory() { return inventory; }
    }

    @EventHandler
    public void onMarketWandUse(PlayerInteractEvent event) {
        ItemStack held = event.getItem();
        if (held == null || !held.hasItemMeta() || marketWandKey == null) return;
        if (!held.getItemMeta().getPersistentDataContainer().has(marketWandKey, PersistentDataType.BYTE)) return;
        if (!event.getPlayer().hasPermission("obelisk.admin")) { event.setCancelled(true); return; }
        if (event.getClickedBlock() == null) return;
        Action action = event.getAction();
        if (action != Action.LEFT_CLICK_BLOCK && action != Action.RIGHT_CLICK_BLOCK) return;
        event.setCancelled(true);
        UUID uuid = event.getPlayer().getUniqueId();
        Location[] corners = marketSelections.computeIfAbsent(uuid, ignored -> new Location[2]);
        int index = action == Action.LEFT_CLICK_BLOCK ? 0 : 1;
        corners[index] = event.getClickedBlock().getLocation();
        msg(event.getPlayer(), (index == 0 ? "Corner 1" : "Corner 2") + " selected: " +
            corners[index].getBlockX() + ", " + corners[index].getBlockY() + ", " + corners[index].getBlockZ());
        if (corners[0] != null && corners[1] != null) msg(event.getPlayer(), "Now assign it with /market setarea <id>.");
    }

    private boolean mayBuildInMarketArea(Player player, Location location) throws SQLException {
        if (player.hasPermission("obelisk.admin")) return true;
        try (PreparedStatement q = db.prepareStatement(
            "SELECT s.owner_uuid,s.status,s.expires_at FROM market_areas a " +
            "JOIN market_stalls s ON s.stall_id=a.stall_id WHERE a.world=? " +
            "AND ? BETWEEN a.min_x AND a.max_x AND ? BETWEEN a.min_y AND a.max_y " +
            "AND ? BETWEEN a.min_z AND a.max_z LIMIT 1")) {
            q.setString(1, location.getWorld().getName());
            q.setInt(2, location.getBlockX()); q.setInt(3, location.getBlockY()); q.setInt(4, location.getBlockZ());
            try (ResultSet r = q.executeQuery()) {
                if (!r.next()) return true;
                return "RENTED".equals(r.getString("status"))
                    && r.getLong("expires_at") > System.currentTimeMillis()
                    && player.getUniqueId().toString().equals(r.getString("owner_uuid"));
            }
        }
    }

    private String marketStallAt(Location location) throws SQLException {
        if (location == null || location.getWorld() == null) return null;
        try (PreparedStatement q = db.prepareStatement(
            "SELECT stall_id FROM market_areas WHERE world=? " +
            "AND ? BETWEEN min_x AND max_x AND ? BETWEEN min_y AND max_y " +
            "AND ? BETWEEN min_z AND max_z LIMIT 1")) {
            q.setString(1, location.getWorld().getName());
            q.setInt(2, location.getBlockX()); q.setInt(3, location.getBlockY()); q.setInt(4, location.getBlockZ());
            try (ResultSet r = q.executeQuery()) { return r.next() ? r.getString(1) : null; }
        }
    }

    @EventHandler
    public void onMarketAreaBreak(BlockBreakEvent event) {
        try {
            String stallId = marketStallAt(event.getBlock().getLocation());
            if (stallId != null && isRegisteredMarketChest(stallId, event.getBlock().getLocation())) {
                event.setCancelled(true);
                msg(event.getPlayer(), "This is the registered market stock chest. Release the stall before removing it.");
                return;
            }
        } catch (SQLException e) { event.setCancelled(true); getLogger().warning("Market chest protection check failed: " + e.getMessage()); return; }
        ItemStack held = event.getPlayer().getInventory().getItemInMainHand();
        if (held.hasItemMeta() && marketWandKey != null
            && held.getItemMeta().getPersistentDataContainer().has(marketWandKey, PersistentDataType.BYTE)) {
            event.setCancelled(true); return;
        }
        try {
            if (!mayBuildInMarketArea(event.getPlayer(), event.getBlock().getLocation())) {
                event.setCancelled(true); msg(event.getPlayer(), "You cannot break blocks in this market stall.");
            }
        } catch (SQLException e) { event.setCancelled(true); getLogger().warning("Market area check failed: " + e.getMessage()); }
    }

    @EventHandler
    public void onMarketAreaPlace(BlockPlaceEvent event) {
        try {
            if (!mayBuildInMarketArea(event.getPlayer(), event.getBlock().getLocation())) {
                event.setCancelled(true); msg(event.getPlayer(), "You cannot place blocks in this market stall.");
            }
        } catch (SQLException e) { event.setCancelled(true); getLogger().warning("Market area check failed: " + e.getMessage()); }
    }

    @EventHandler
    public void onMarketAreaInteract(PlayerInteractEvent event) {
        if (event.getClickedBlock() == null) return;
        ItemStack held = event.getItem();
        if (held != null && held.hasItemMeta() && marketWandKey != null
            && held.getItemMeta().getPersistentDataContainer().has(marketWandKey, PersistentDataType.BYTE)) return;
        try {
            Location clicked = event.getClickedBlock().getLocation();
            String stallId = marketStallAt(clicked);
            if (stallId == null) return;
            boolean rightClick = event.getAction() == Action.RIGHT_CLICK_BLOCK;
            Material type = event.getClickedBlock().getType();
            boolean shopChest = type == Material.CHEST || type == Material.TRAPPED_CHEST || type == Material.BARREL;
            if (rightClick && shopChest) {
                if (isActiveStallOwner(event.getPlayer(), stallId)) {
                    String registered = getMarketChestLocationKey(stallId);
                    String clickedKey = locationKey(clicked);
                    if (registered == null) {
                        saveMarketChest(stallId, clicked);
                        msg(event.getPlayer(), "This is now your stall's stock chest. Add/remove stock normally; set prices with /market stock <price> while holding one sample item.");
                        return; // let the owner open the physical container
                    }
                    if (registered.equals(clickedKey)) return; // owner uses the actual chest normally
                    event.setCancelled(true);
                    msg(event.getPlayer(), "This stall already has a registered stock chest.");
                    return;
                }
                if (isRegisteredMarketChest(stallId, clicked)) {
                    event.setCancelled(true);
                    openStallShop(event.getPlayer(), stallId);
                } else {
                    event.setCancelled(true);
                    msg(event.getPlayer(), "This stall's stock chest has not been configured yet.");
                }
                return;
            }
            if (!mayBuildInMarketArea(event.getPlayer(), clicked)) {
                event.setCancelled(true);
                msg(event.getPlayer(), "You cannot use blocks in this market stall.");
            }
        } catch (SQLException e) {
            event.setCancelled(true);
            getLogger().warning("Market area interaction check failed: " + e.getMessage());
        }
    }

    private boolean isActiveStallOwner(Player player, String stallId) throws SQLException {
        try (PreparedStatement q = db.prepareStatement(
            "SELECT 1 FROM market_stalls WHERE stall_id=? AND owner_uuid=? AND status='RENTED' AND expires_at>?")) {
            q.setString(1, stallId); q.setString(2, player.getUniqueId().toString());
            q.setLong(3, System.currentTimeMillis());
            try (ResultSet r = q.executeQuery()) { return r.next(); }
        }
    }

    private void startMarketTimer() {
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            try { expireMarketRentals(); }
            catch (Exception e) { getLogger().warning("Market rental expiry failed: " + e.getMessage()); }
        }, 20L, 20L * 60L);
    }

    private void expireMarketRentals() throws Exception {
        List<String> expired = new ArrayList<>();
        try (PreparedStatement q = db.prepareStatement(
            "SELECT stall_id FROM market_stalls WHERE status='RENTED' AND expires_at<=?")) {
            q.setLong(1, System.currentTimeMillis());
            try (ResultSet r = q.executeQuery()) { while (r.next()) expired.add(r.getString(1)); }
        }
        for (String stall : expired) releaseStallToMailbox(stall, "Stall rental expired");
    }

    private void releaseStallToMailbox(String stallId, String reason) throws Exception {
        Inventory releaseChestInventory = null;
        ItemStack[] releaseChestSnapshot = null;
        db.setAutoCommit(false);
        try {
            String owner;
            try (PreparedStatement q = db.prepareStatement(
                "SELECT owner_uuid FROM market_stalls WHERE stall_id=? AND status='RENTED'")) {
                q.setString(1, stallId);
                try (ResultSet r = q.executeQuery()) {
                    if (!r.next()) { db.rollback(); return; }
                    owner = r.getString(1);
                }
            }
            Location chestLocation = getMarketChestLocation(stallId);
            if (chestLocation != null && chestLocation.getWorld() != null) {
                chestLocation.getChunk().load();
            }
            if (chestLocation != null && chestLocation.getWorld() != null
                && chestLocation.getBlock().getState() instanceof Container container) {
                releaseChestInventory = container.getInventory();
                releaseChestSnapshot = cloneContents(releaseChestInventory.getContents());
                for (ItemStack stack : releaseChestSnapshot) {
                    if (stack != null && !stack.getType().isAir()) addItemMail(UUID.fromString(owner), stack.clone(), reason);
                }
                releaseChestInventory.clear();
            }
            try (PreparedStatement q = db.prepareStatement("SELECT item FROM market_stock WHERE stall_id=?")) {
                q.setString(1, stallId);
                try (ResultSet r = q.executeQuery()) {
                    while (r.next()) addItemMail(UUID.fromString(owner), deserializeItem(r.getBytes(1)), reason);
                }
            }
            try (PreparedStatement d = db.prepareStatement("DELETE FROM market_stock WHERE stall_id=?")) {
                d.setString(1, stallId); d.executeUpdate();
            }
            try (PreparedStatement d = db.prepareStatement("DELETE FROM market_prices WHERE stall_id=?")) {
                d.setString(1, stallId); d.executeUpdate();
            }
            try (PreparedStatement d = db.prepareStatement("DELETE FROM market_chests WHERE stall_id=?")) {
                d.setString(1, stallId); d.executeUpdate();
            }
            try (PreparedStatement u = db.prepareStatement(
                "UPDATE market_stalls SET owner_uuid=NULL,owner_name=NULL,expires_at=0,status='AVAILABLE' WHERE stall_id=?")) {
                u.setString(1, stallId); u.executeUpdate();
            }
            db.commit();
            Player ownerPlayer = Bukkit.getPlayer(UUID.fromString(owner));
            if (ownerPlayer != null) msg(ownerPlayer, "Stall " + stallId + " has been released. Unsold stock is in your mailbox.");
        } catch (Exception e) {
            db.rollback();
            if (releaseChestInventory != null && releaseChestSnapshot != null) releaseChestInventory.setContents(releaseChestSnapshot);
            throw e;
        } finally { db.setAutoCommit(true); }
    }

    private boolean marketCommand(CommandSender sender, String[] args) throws Exception {
        if (!(sender instanceof Player player)) {
            if (args.length == 2 && args[0].equalsIgnoreCase("create")) {
                if (!sender.hasPermission("obelisk.admin")) { msg(sender, "No permission."); return true; }
                String id = args[1].toUpperCase(Locale.ROOT);
                try (PreparedStatement p = db.prepareStatement(
                    "INSERT OR IGNORE INTO market_stalls(stall_id,status) VALUES(?,'AVAILABLE')")) {
                    p.setString(1, id); p.executeUpdate();
                }
                msg(sender, "Market stall " + id + " is available."); return true;
            }
            msg(sender, "Players only."); return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("browse")) {
            openMarketMenu(player, 0); return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("rent")) {
            if (args.length == 1) openMarketRentMenu(player);
            else if (args.length == 2) openMarketRentConfirm(player, args[1].toUpperCase(Locale.ROOT));
            else msg(player, "Usage: /market rent [stall-id]");
            return true;
        }
        if (sub.equals("my") || sub.equals("mystall")) { openMyStall(player); return true; }

        if (sub.equals("wand")) {
            if (!player.hasPermission("obelisk.admin")) { msg(player, "No permission."); return true; }
            ItemStack wand = new ItemStack(Material.GOLDEN_AXE);
            ItemMeta wandMeta = wand.getItemMeta();
            wandMeta.setDisplayName("§6OBELISK Market Wand");
            wandMeta.setLore(Arrays.asList("§7Left-click: first corner", "§7Right-click: second corner", "§7Then use /market setarea <id>"));
            wandMeta.getPersistentDataContainer().set(marketWandKey, PersistentDataType.BYTE, (byte) 1);
            wand.setItemMeta(wandMeta);
            Map<Integer, ItemStack> leftovers = player.getInventory().addItem(wand);
            for (ItemStack leftover : leftovers.values()) player.getWorld().dropItemNaturally(player.getLocation(), leftover);
            msg(player, "Market Wand given. Select two corners of a stall area.");
            return true;
        }

        if (sub.equals("setarea") && args.length == 2) {
            if (!player.hasPermission("obelisk.admin")) { msg(player, "No permission."); return true; }
            Location[] corners = marketSelections.get(player.getUniqueId());
            if (corners == null || corners[0] == null || corners[1] == null) {
                msg(player, "Select both corners first with /market wand."); return true;
            }
            if (!corners[0].getWorld().equals(corners[1].getWorld())) {
                msg(player, "Both corners must be in the same world."); return true;
            }
            String id = args[1].toUpperCase(Locale.ROOT);
            try (PreparedStatement exists = db.prepareStatement("SELECT 1 FROM market_stalls WHERE stall_id=?")) {
                exists.setString(1, id);
                try (ResultSet rs = exists.executeQuery()) {
                    if (!rs.next()) { msg(player, "That stall does not exist. Create it with /market create " + id + "."); return true; }
                }
            }
            int minX = Math.min(corners[0].getBlockX(), corners[1].getBlockX());
            int minY = Math.min(corners[0].getBlockY(), corners[1].getBlockY());
            int minZ = Math.min(corners[0].getBlockZ(), corners[1].getBlockZ());
            int maxX = Math.max(corners[0].getBlockX(), corners[1].getBlockX());
            int maxY = Math.max(corners[0].getBlockY(), corners[1].getBlockY());
            int maxZ = Math.max(corners[0].getBlockZ(), corners[1].getBlockZ());
            try (PreparedStatement q = db.prepareStatement(
                "SELECT stall_id,min_x,min_y,min_z,max_x,max_y,max_z FROM market_areas WHERE world=? AND stall_id<>?")) {
                q.setString(1, corners[0].getWorld().getName()); q.setString(2, id);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) {
                        boolean overlaps = minX <= rs.getInt("max_x") && maxX >= rs.getInt("min_x")
                            && minY <= rs.getInt("max_y") && maxY >= rs.getInt("min_y")
                            && minZ <= rs.getInt("max_z") && maxZ >= rs.getInt("min_z");
                        if (overlaps) { msg(player, "This area overlaps stall " + rs.getString("stall_id") + ". Choose another area."); return true; }
                    }
                }
            }
            try (PreparedStatement up = db.prepareStatement(
                "INSERT INTO market_areas(stall_id,world,min_x,min_y,min_z,max_x,max_y,max_z) VALUES(?,?,?,?,?,?,?,?) " +
                "ON CONFLICT(stall_id) DO UPDATE SET world=excluded.world,min_x=excluded.min_x,min_y=excluded.min_y,min_z=excluded.min_z,max_x=excluded.max_x,max_y=excluded.max_y,max_z=excluded.max_z")) {
                up.setString(1, id); up.setString(2, corners[0].getWorld().getName());
                up.setInt(3,minX); up.setInt(4,minY); up.setInt(5,minZ); up.setInt(6,maxX); up.setInt(7,maxY); up.setInt(8,maxZ); up.executeUpdate();
            }
            marketSelections.remove(player.getUniqueId());
            msg(player, "Physical area assigned to market stall " + id + "."); return true;
        }

        if (sub.equals("create") && args.length == 2) {
            if (!player.hasPermission("obelisk.admin")) { msg(player, "No permission."); return true; }
            String id = args[1].toUpperCase(Locale.ROOT);
            try (PreparedStatement p = db.prepareStatement(
                "INSERT OR IGNORE INTO market_stalls(stall_id,status) VALUES(?,'AVAILABLE')")) {
                p.setString(1, id); p.executeUpdate();
            }
            msg(player, "Stall " + id + " created (or already exists)."); return true;
        }

        if (sub.equals("stalls")) { openMarketRentMenu(player); return true; }

        if (sub.equals("stock") && args.length == 2) {
            long price = Long.parseLong(args[1]);
            if (price < 1 || price > 1_000_000_000L) { msg(player, "Enter a valid price."); return true; }
            String stall = getOwnedActiveStall(player);
            if (stall == null) { msg(player, "You need an active rented stall first. Use /market rent."); return true; }
            stockHeldItem(player, stall, price);
            return true;
        }

        if (sub.equals("release")) {
            String stall = getOwnedActiveStall(player);
            if (stall == null) { msg(player, "You do not have an active rented stall."); return true; }
            releaseStallToMailbox(stall, "Market stall released");
            msg(player, "Your stall has been released. Unsold stock has been sent to your mailbox."); return true;
        }
        if (sub.equals("help")) {
            msg(player, "/market | /market rent | /market my | /market stock <price> | /market release");
            msg(player, "Right-click a chest/barrel inside your stall once to register it. Stock it normally; hold one sample item and use /market stock <price> to set its unit price.");
            msg(player, "Admin: /market create <id> | /market wand | /market setarea <id>. Rent: " + MARKET_RENT_ES + " ES for 7 days.");
            return true;
        }
        msg(player, "Use /market help."); return true;
    }

    private void openMarketRentMenu(Player player) { openMarketRentMenu(player, 0); }

    private void openMarketRentMenu(Player player, int page) {
        try {
            expireMarketRentals();
            MarketRentHolder holder = new MarketRentHolder(Math.max(0, page));
            Inventory inv = Bukkit.createInventory(holder, 54, "§8OBELISK Stall Rentals");
            holder.inventory = inv;
            try (PreparedStatement q = db.prepareStatement(
                "SELECT stall_id,status,owner_name,expires_at FROM market_stalls ORDER BY stall_id LIMIT 45 OFFSET ?")) {
                q.setInt(1, holder.page * 45);
                try (ResultSet r = q.executeQuery()) {
                    int slot = 0;
                    while (r.next() && slot < 45) {
                        String id = r.getString("stall_id");
                        boolean available = "AVAILABLE".equals(r.getString("status")) || r.getLong("expires_at") <= System.currentTimeMillis();
                        ItemStack display = menuItem(available ? Material.EMERALD_BLOCK : Material.BARRIER,
                            "Stall " + id,
                            available ? "§aAvailable to rent" : "§cCurrently rented by " + r.getString("owner_name"),
                            "§7Price: §b" + MARKET_RENT_ES + " ES",
                            "§7Duration: §f7 days",
                            available ? "§eClick to review and confirm" : "§8Unavailable");
                        inv.setItem(slot, display);
                        if (available) holder.stallIds.put(slot, id);
                        slot++;
                    }
                }
            }
            inv.setItem(45, menuItem(Material.ARROW, "Previous Page"));
            inv.setItem(49, menuItem(Material.BOOK, "My Stall", "§7Open your rented stall management."));
            inv.setItem(53, menuItem(Material.ARROW, "Next Page"));
            player.openInventory(inv);
        } catch (Exception e) {
            getLogger().warning("Could not open stall rentals: " + e.getMessage());
            msg(player, "Could not open stall rentals.");
        }
    }

    private void openMarketRentConfirm(Player player, String stallId) {
        try {
            expireMarketRentals();
            boolean available = false;
            try (PreparedStatement q = db.prepareStatement(
                "SELECT status,expires_at FROM market_stalls WHERE stall_id=?")) {
                q.setString(1, stallId);
                try (ResultSet r = q.executeQuery()) {
                    available = r.next() && ("AVAILABLE".equals(r.getString("status")) || r.getLong("expires_at") <= System.currentTimeMillis());
                }
            }
            if (!available) { msg(player, "That stall is unavailable."); openMarketRentMenu(player); return; }
            String existing = getOwnedActiveStall(player);
            if (existing != null) { msg(player, "You already rent stall " + existing + ". Only one stall per player."); openStallManagement(player, existing); return; }
            MarketConfirmHolder holder = new MarketConfirmHolder(stallId);
            Inventory inv = Bukkit.createInventory(holder, 27, "§8Confirm Stall Rental");
            holder.inventory = inv;
            inv.setItem(4, menuItem(Material.EMERALD_BLOCK, "Rent Stall " + stallId,
                "§7Cost: §b" + MARKET_RENT_ES + " ES",
                "§7Duration: §f7 days",
                "§7No additional rental fee."));
            inv.setItem(11, menuItem(Material.LIME_WOOL, "Confirm Rental", "§ePay " + MARKET_RENT_ES + " ES and rent this stall."));
            inv.setItem(15, menuItem(Material.RED_WOOL, "Cancel", "§7Return to stall list."));
            player.openInventory(inv);
        } catch (Exception e) {
            getLogger().warning("Could not prepare stall rental: " + e.getMessage());
            msg(player, "Could not prepare that rental.");
        }
    }

    private void rentMarketStall(Player player, String stallId) throws Exception {
        expireMarketRentals();
        long currentBalance = balance(player.getUniqueId(), player.getName());
        if (currentBalance < MARKET_RENT_ES) { msg(player, "Rent costs " + MARKET_RENT_ES + " ES for 7 days. Not enough ES."); return; }
        if (getOwnedActiveStall(player) != null) { msg(player, "You can rent only one stall at a time."); return; }
        db.setAutoCommit(false);
        try {
            try (PreparedStatement u = db.prepareStatement(
                "UPDATE market_stalls SET owner_uuid=?,owner_name=?,expires_at=?,status='RENTED' " +
                "WHERE stall_id=? AND (status='AVAILABLE' OR expires_at<=?)")) {
                u.setString(1, player.getUniqueId().toString()); u.setString(2, player.getName());
                u.setLong(3, System.currentTimeMillis() + MARKET_RENT_PERIOD_MS); u.setString(4, stallId);
                u.setLong(5, System.currentTimeMillis());
                if (u.executeUpdate() != 1) throw new IllegalStateException("That stall is no longer available.");
            }
            setBalance(player.getUniqueId(), player.getName(), currentBalance - MARKET_RENT_ES);
            log(player.getName(), "OBELISK Market", MARKET_RENT_ES, "MARKET_RENT");
            db.commit();
        } catch (Exception e) { db.rollback(); throw e; }
        finally { db.setAutoCommit(true); }
        msg(player, "You rented stall " + stallId + " for 7 days. Rent: " + MARKET_RENT_ES + " ES.");
        openStallManagement(player, stallId);
    }

    private String getOwnedActiveStall(Player player) throws SQLException {
        try (PreparedStatement q = db.prepareStatement(
            "SELECT stall_id FROM market_stalls WHERE owner_uuid=? AND status='RENTED' AND expires_at>? LIMIT 1")) {
            q.setString(1, player.getUniqueId().toString()); q.setLong(2, System.currentTimeMillis());
            try (ResultSet r = q.executeQuery()) { return r.next() ? r.getString(1) : null; }
        }
    }

    private void openMyStall(Player player) {
        try {
            String stall = getOwnedActiveStall(player);
            if (stall == null) { msg(player, "You do not currently rent a stall."); openMarketRentMenu(player); return; }
            openStallManagement(player, stall);
        } catch (SQLException e) { msg(player, "Could not load your stall."); }
    }

    private void stockHeldItem(Player player, String stallId, long price) throws Exception {
        if (price < 1 || price > 1_000_000_000L) { msg(player, "Enter a valid price."); return; }
        if (!isActiveStallOwner(player, stallId)) { msg(player, "You do not own this active stall."); return; }
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) { msg(player, "Hold one example item in your main hand. It will not be consumed."); return; }
        if (getMarketChestLocation(stallId) == null) { msg(player, "Right-click your stall's stock chest once to register it first."); return; }
        ItemStack prototype = hand.clone();
        prototype.setAmount(1);
        try (PreparedStatement p = db.prepareStatement(
            "INSERT INTO market_prices(stall_id,item_key,item,price) VALUES(?,?,?,?) " +
            "ON CONFLICT(stall_id,item_key) DO UPDATE SET item=excluded.item,price=excluded.price")) {
            p.setString(1, stallId); p.setString(2, itemKey(prototype)); p.setBytes(3, serializeItem(prototype)); p.setLong(4, price); p.executeUpdate();
        }
        msg(player, "Set " + prototype.getType() + " to " + price + " ES each. Your example item was not consumed.");
        openStallManagement(player, stallId);
    }

    private void openMarketPriceMenu(Player player, String stallId) {
        try {
            if (!isActiveStallOwner(player, stallId)) { msg(player, "You do not own this active stall."); return; }
            MarketPriceHolder holder = new MarketPriceHolder(stallId);
            Inventory inv = Bukkit.createInventory(holder, 27, "§8Set Market Item Price");
            holder.inventory = inv;
            long[] prices = {1, 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000};
            for (int i = 0; i < prices.length; i++) {
                long price = prices[i];
                inv.setItem(i, menuItem(Material.EMERALD, price + " ES", "§7Set the held item's price to " + price + " ES each.", "§eClick to save this price."));
                holder.prices.put(i, price);
            }
            inv.setItem(22, menuItem(Material.ARROW, "Back to Stall Management"));
            player.openInventory(inv);
        } catch (Exception e) { msg(player, "Could not open the price menu."); }
    }

    private void openStallManagement(Player player, String stallId) {
        try {
            if (!isActiveStallOwner(player, stallId)) { msg(player, "You do not own this active stall."); return; }
            MarketStallHolder holder = new MarketStallHolder(stallId, true);
            Inventory inv = Bukkit.createInventory(holder, 54, "§8Manage Stall " + stallId);
            holder.inventory = inv;
            Location chestLocation = getMarketChestLocation(stallId);
            if (chestLocation == null) {
                inv.setItem(22, menuItem(Material.CHEST, "Register Stock Chest", "§7Right-click a chest/barrel inside your stall area."));
            } else {
                Inventory chestInventory = getChestInventory(stallId);
                int slot = 0;
                if (chestInventory != null) {
                    try (PreparedStatement q = db.prepareStatement("SELECT item,price FROM market_prices WHERE stall_id=? ORDER BY rowid LIMIT 45")) {
                        q.setString(1, stallId);
                        try (ResultSet r = q.executeQuery()) {
                            while (r.next() && slot < 45) {
                                ItemStack prototype = deserializeItem(r.getBytes("item"));
                                int count = countMatching(chestInventory, prototype);
                                if (count <= 0) continue;
                                ItemStack display = prototype.clone();
                                display.setAmount(Math.min(display.getMaxStackSize(), count));
                                ItemMeta meta = display.getItemMeta();
                                List<String> lore = meta.hasLore() && meta.getLore() != null ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                                lore.add("§7Price: §b" + r.getLong("price") + " ES each");
                                lore.add("§7Physical stock: §f" + count);
                                lore.add("§7Manage stock directly in your chest.");
                                meta.setLore(lore); display.setItemMeta(meta);
                                inv.setItem(slot++, display);
                            }
                        }
                    }
                }
            }
            inv.setItem(49, menuItem(Material.HOPPER, "Set Item Price", "§7Hold one example item in your main hand.", "§7Choose its price; the item stays with you."));
            inv.setItem(51, menuItem(Material.BARREL, "View Customer Shop", "§7Preview the items in your stock chest."));
            inv.setItem(53, menuItem(Material.BARRIER, "Release Stall", "§cAll remaining chest items go to your mailbox."));
            player.openInventory(inv);
        } catch (Exception e) { getLogger().warning("Could not open stall management: " + e.getMessage()); msg(player, "Could not open stall management."); }
    }

    private void openStallShop(Player player, String stallId) {
        try {
            if (!isRentedActiveStall(stallId)) { msg(player, "This stall is not currently rented."); return; }
            Inventory chestInventory = getChestInventory(stallId);
            if (chestInventory == null) { msg(player, "This stall has no registered stock chest."); return; }
            MarketStallHolder holder = new MarketStallHolder(stallId, false);
            Inventory inv = Bukkit.createInventory(holder, 54, "§8Stall Shop " + stallId);
            holder.inventory = inv;
            try (PreparedStatement q = db.prepareStatement("SELECT item,price FROM market_prices WHERE stall_id=? ORDER BY rowid LIMIT 45")) {
                q.setString(1, stallId);
                try (ResultSet r = q.executeQuery()) {
                    int slot = 0;
                    while (r.next() && slot < 45) {
                        ItemStack prototype = deserializeItem(r.getBytes("item"));
                        int count = countMatching(chestInventory, prototype);
                        if (count <= 0) continue;
                        long price = r.getLong("price");
                        ItemStack display = prototype.clone();
                        display.setAmount(Math.min(display.getMaxStackSize(), count));
                        ItemMeta meta = display.getItemMeta();
                        List<String> lore = meta.hasLore() && meta.getLore() != null ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                        lore.add("§7Price: §b" + price + " ES each");
                        lore.add("§7Available: §f" + count);
                        lore.add("§7Market fee: §e5% (paid from sale price)");
                        lore.add("§eClick to choose quantity");
                        meta.setLore(lore); display.setItemMeta(meta);
                        inv.setItem(slot, display);
                        holder.offers.put(slot, new MarketOffer(stallId, prototype, price, count));
                        slot++;
                    }
                }
            }
            inv.setItem(49, menuItem(Material.ARROW, "Close"));
            player.openInventory(inv);
        } catch (Exception e) { getLogger().warning("Could not open stall shop: " + e.getMessage()); msg(player, "Could not open this stall's shop."); }
    }

    private void openMarketMenu(Player player, int page) {
        try {
            List<MarketOffer> allOffers = getAllMarketOffers();
            MarketHolder holder = new MarketHolder(Math.max(0, page));
            Inventory inv = Bukkit.createInventory(holder, 54, "§8OBELISK Player Market"); holder.inventory = inv;
            int start = holder.page * 45;
            for (int i = start, slot = 0; i < Math.min(allOffers.size(), start + 45); i++, slot++) {
                MarketOffer offer = allOffers.get(i);
                ItemStack display = offer.item.clone();
                display.setAmount(Math.min(display.getMaxStackSize(), offer.stock));
                ItemMeta meta = display.getItemMeta();
                List<String> lore = meta.hasLore() && meta.getLore() != null ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                lore.add("§7Price: §b" + offer.price + " ES each");
                lore.add("§7Available: §f" + offer.stock);
                lore.add("§7Stall: §f" + offer.stallId);
                lore.add("§7Market fee: §e5% (paid from sale price)");
                lore.add("§eClick to choose quantity");
                meta.setLore(lore); display.setItemMeta(meta);
                inv.setItem(slot, display); holder.offers.put(slot, offer);
            }
            inv.setItem(45, menuItem(Material.ARROW, "Previous page"));
            inv.setItem(47, menuItem(Material.BOOK, "My Stall", "§7Manage your rented stall."));
            inv.setItem(49, menuItem(Material.BARREL, "Rent a Stall", "§7Rent for 100 ES / 7 days."));
            inv.setItem(53, menuItem(Material.ARROW, "Next page"));
            player.openInventory(inv);
        } catch (Exception e) { getLogger().warning("Could not open player market: " + e.getMessage()); msg(player, "Could not open the Player Market."); }
    }

    @EventHandler
    public void onMarketRentMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof MarketRentHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        if (slot == 45) { openMarketRentMenu(player, Math.max(0, holder.page - 1)); return; }
        if (slot == 49) { openMyStall(player); return; }
        if (slot == 53) { openMarketRentMenu(player, holder.page + 1); return; }
        String stall = holder.stallIds.get(slot);
        if (stall != null) openMarketRentConfirm(player, stall);
    }

    @EventHandler
    public void onMarketRentConfirmClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof MarketConfirmHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        if (event.getRawSlot() == 11) {
            player.closeInventory();
            try { rentMarketStall(player, holder.stallId); }
            catch (Exception e) { getLogger().warning("Stall rental failed: " + e.getMessage()); msg(player, "Rental failed. Please try again."); }
        } else if (event.getRawSlot() == 15) openMarketRentMenu(player);
    }

    @EventHandler
    public void onMarketStallMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof MarketStallHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        if (!holder.ownerMenu) {
            MarketOffer offer = holder.offers.get(slot);
            if (offer != null) { openMarketQuantityMenu(player, offer); return; }
            if (slot == 49) player.closeInventory();
            return;
        }
        if (slot == 49) openMarketPriceMenu(player, holder.stallId);
        else if (slot == 51) openStallShop(player, holder.stallId);
        else if (slot == 53) {
            player.closeInventory();
            try { releaseStallToMailbox(holder.stallId, "Market stall released"); msg(player, "Your stall has been released. All remaining chest items were sent to your mailbox."); }
            catch (Exception e) { getLogger().warning("Stall release failed: " + e.getMessage()); msg(player, "Could not release the stall."); }
        }
    }

    @EventHandler
    public void onMarketQuantityMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof MarketQuantityHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        if (event.getRawSlot() == 22) { player.closeInventory(); return; }
        Integer quantity = holder.quantities.get(event.getRawSlot());
        if (quantity == null) return;
        player.closeInventory();
        try { purchaseChestStock(player, holder.stallId, holder.item, holder.unitPrice, quantity); }
        catch (Exception e) { getLogger().warning("Chest market purchase failed: " + e.getMessage()); msg(player, "Purchase failed. Please try again."); }
    }

    @EventHandler
    public void onMarketPriceMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof MarketPriceHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        if (slot == 22) { openStallManagement(player, holder.stallId); return; }
        Long price = holder.prices.get(slot);
        if (price == null) return;
        player.closeInventory();
        try { stockHeldItem(player, holder.stallId, price); }
        catch (Exception e) { getLogger().warning("Could not stock market item: " + e.getMessage()); msg(player, "Could not stock that item. It should still be in your inventory."); }
    }

    @EventHandler
    public void onMarketMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof MarketHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        if (slot == 45) { openMarketMenu(player, Math.max(0, holder.page - 1)); return; }
        if (slot == 53) { openMarketMenu(player, holder.page + 1); return; }
        if (slot == 47) { openMyStall(player); return; }
        if (slot == 49) { openMarketRentMenu(player); return; }
        MarketOffer offer = holder.offers.get(slot);
        if (offer != null) openMarketQuantityMenu(player, offer);
    }

    private String itemKey(ItemStack item) throws Exception {
        return Base64.getEncoder().encodeToString(serializeItem(item));
    }

    private String locationKey(Location location) {
        return location.getWorld().getName() + ":" + location.getBlockX() + ":" + location.getBlockY() + ":" + location.getBlockZ();
    }

    private String getMarketChestLocationKey(String stallId) throws SQLException {
        try (PreparedStatement q = db.prepareStatement("SELECT world,x,y,z FROM market_chests WHERE stall_id=?")) {
            q.setString(1, stallId);
            try (ResultSet r = q.executeQuery()) {
                return r.next() ? r.getString("world") + ":" + r.getInt("x") + ":" + r.getInt("y") + ":" + r.getInt("z") : null;
            }
        }
    }

    private void saveMarketChest(String stallId, Location location) throws SQLException {
        try (PreparedStatement p = db.prepareStatement(
            "INSERT INTO market_chests(stall_id,world,x,y,z) VALUES(?,?,?,?,?) " +
            "ON CONFLICT(stall_id) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,z=excluded.z")) {
            p.setString(1, stallId); p.setString(2, location.getWorld().getName());
            p.setInt(3, location.getBlockX()); p.setInt(4, location.getBlockY()); p.setInt(5, location.getBlockZ()); p.executeUpdate();
        }
    }

    private Location getMarketChestLocation(String stallId) throws SQLException {
        try (PreparedStatement q = db.prepareStatement("SELECT world,x,y,z FROM market_chests WHERE stall_id=?")) {
            q.setString(1, stallId);
            try (ResultSet r = q.executeQuery()) {
                if (!r.next()) return null;
                org.bukkit.World world = Bukkit.getWorld(r.getString("world"));
                return world == null ? null : new Location(world, r.getInt("x"), r.getInt("y"), r.getInt("z"));
            }
        }
    }

    private boolean isRegisteredMarketChest(String stallId, Location location) throws SQLException {
        String key = getMarketChestLocationKey(stallId);
        return key != null && key.equals(locationKey(location));
    }

    private Inventory getChestInventory(String stallId) throws SQLException {
        Location location = getMarketChestLocation(stallId);
        if (location == null || !location.getChunk().isLoaded()) return null;
        if (!(location.getBlock().getState() instanceof Container container)) return null;
        return container.getInventory();
    }

    private boolean isRentedActiveStall(String stallId) throws SQLException {
        try (PreparedStatement q = db.prepareStatement("SELECT 1 FROM market_stalls WHERE stall_id=? AND status='RENTED' AND expires_at>?")) {
            q.setString(1, stallId); q.setLong(2, System.currentTimeMillis());
            try (ResultSet r = q.executeQuery()) { return r.next(); }
        }
    }

    private int countMatching(Inventory inventory, ItemStack prototype) {
        int count = 0;
        for (ItemStack stack : inventory.getContents())
            if (stack != null && !stack.getType().isAir() && stack.isSimilar(prototype)) count += stack.getAmount();
        return count;
    }

    private List<MarketOffer> getAllMarketOffers() throws Exception {
        List<MarketOffer> offers = new ArrayList<>();
        try (PreparedStatement q = db.prepareStatement(
            "SELECT p.stall_id,p.item,p.price FROM market_prices p JOIN market_stalls s ON s.stall_id=p.stall_id " +
            "WHERE s.status='RENTED' AND s.expires_at>? ORDER BY p.stall_id,p.rowid")) {
            q.setLong(1, System.currentTimeMillis());
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) {
                    String stallId = r.getString("stall_id");
                    ItemStack prototype = deserializeItem(r.getBytes("item"));
                    Inventory chest = getChestInventory(stallId);
                    if (chest == null) continue;
                    int count = countMatching(chest, prototype);
                    if (count > 0) offers.add(new MarketOffer(stallId, prototype, r.getLong("price"), count));
                }
            }
        }
        return offers;
    }

    private void openMarketQuantityMenu(Player player, MarketOffer offer) {
        try {
            Inventory chest = getChestInventory(offer.stallId);
            if (chest == null) { msg(player, "The stall chest is unavailable."); return; }
            int available = countMatching(chest, offer.item);
            if (available <= 0) { msg(player, "That item is out of stock."); return; }
            MarketQuantityHolder holder = new MarketQuantityHolder(offer.stallId, offer.item, offer.price);
            Inventory inv = Bukkit.createInventory(holder, 27, "§8Choose Purchase Quantity");
            holder.inventory = inv;
            int maxPurchase = Math.min(64, offer.item.getMaxStackSize());
            int[] choices = {1, 8, 16, 32, 64};
            int[] slots = {10, 11, 12, 13, 14};
            for (int i = 0; i < choices.length; i++) {
                if (choices[i] > maxPurchase) continue;
                int quantity = Math.min(choices[i], available);
                if (i > 0 && quantity == Math.min(choices[i - 1], available)) continue;
                long total = Math.multiplyExact(offer.price, quantity);
                ItemStack button = new ItemStack(Material.PAPER);
                ItemMeta meta = button.getItemMeta();
                meta.setDisplayName("§eBuy " + quantity);
                meta.setLore(Arrays.asList("§7Unit price: §b" + offer.price + " ES", "§7Total: §b" + total + " ES", "§7Available: " + available, "§eClick to purchase"));
                button.setItemMeta(meta); inv.setItem(slots[i], button); holder.quantities.put(slots[i], quantity);
            }
            ItemStack info = offer.item.clone(); info.setAmount(Math.min(info.getMaxStackSize(), available));
            ItemMeta infoMeta = info.getItemMeta();
            List<String> lore = infoMeta.hasLore() && infoMeta.getLore() != null ? new ArrayList<>(infoMeta.getLore()) : new ArrayList<>();
            lore.add("§7Price per item: §b" + offer.price + " ES"); lore.add("§7Available: §f" + available);
            infoMeta.setLore(lore); info.setItemMeta(infoMeta); inv.setItem(4, info);
            inv.setItem(22, menuItem(Material.ARROW, "Back / Close"));
            player.openInventory(inv);
        } catch (Exception e) { getLogger().warning("Could not open purchase quantity menu: " + e.getMessage()); msg(player, "Could not open the purchase menu."); }
    }

    private void purchaseChestStock(Player buyer, String stallId, ItemStack prototype, long unitPrice, int quantity) throws Exception {
        if (quantity < 1 || quantity > Math.min(64, prototype.getMaxStackSize())) throw new IllegalArgumentException("Invalid quantity");
        if (!isRentedActiveStall(stallId)) { msg(buyer, "This stall is no longer active."); return; }
        if (isActiveStallOwner(buyer, stallId)) { msg(buyer, "You cannot buy from your own stall."); return; }
        Inventory chest = getChestInventory(stallId);
        if (chest == null) { msg(buyer, "The stall chest is unavailable."); return; }
        long total = Math.multiplyExact(unitPrice, quantity);
        ItemStack[] before = cloneContents(chest.getContents());
        int remaining = quantity;
        for (int i = 0; i < chest.getSize() && remaining > 0; i++) {
            ItemStack stack = chest.getItem(i);
            if (stack == null || stack.getType().isAir() || !stack.isSimilar(prototype)) continue;
            int take = Math.min(remaining, stack.getAmount());
            int left = stack.getAmount() - take;
            if (left <= 0) chest.setItem(i, null); else { stack.setAmount(left); chest.setItem(i, stack); }
            remaining -= take;
        }
        if (remaining > 0) { chest.setContents(before); msg(buyer, "There is not enough stock anymore."); return; }
        db.setAutoCommit(false);
        try {
            String ownerUuid, ownerName;
            try (PreparedStatement q = db.prepareStatement("SELECT owner_uuid,owner_name FROM market_stalls WHERE stall_id=? AND status='RENTED' AND expires_at>?")) {
                q.setString(1, stallId); q.setLong(2, System.currentTimeMillis());
                try (ResultSet r = q.executeQuery()) {
                    if (!r.next()) throw new IllegalStateException("This stall is no longer active.");
                    ownerUuid = r.getString("owner_uuid"); ownerName = r.getString("owner_name");
                }
            }
            long buyerBal = balance(buyer.getUniqueId(), buyer.getName());
            if (buyerBal < total) throw new IllegalStateException("You need " + total + " ES to buy this quantity.");
            long fee = feeFor(total);
            long sellerGets = total - fee;
            UUID sellerId = UUID.fromString(ownerUuid);
            long sellerBal = balance(sellerId, ownerName);
            setBalance(buyer.getUniqueId(), buyer.getName(), buyerBal - total);
            setBalance(sellerId, ownerName, Math.addExact(sellerBal, sellerGets));
            treasury(Math.addExact(treasury(), fee));
            ItemStack purchased = prototype.clone(); purchased.setAmount(quantity);
            addItemMail(buyer.getUniqueId(), purchased, "Player Market purchase from stall " + stallId);
            log(buyer.getName(), ownerName, total, "MARKET_PURCHASE");
            log(ownerName, "Central Bank", fee, "MARKET_FEE");
            db.commit();
            msg(buyer, "Purchased " + quantity + " item(s) for " + total + " ES. Your items are in your mailbox.");
            Player seller = Bukkit.getPlayer(sellerId);
            if (seller != null) msg(seller, "Your stall sold " + quantity + " item(s) for " + total + " ES. Fee: " + fee + " ES. You received " + sellerGets + " ES.");
            deliverItemMail(buyer);
        } catch (Exception e) {
            db.rollback();
            chest.setContents(before);
            throw e;
        } finally { db.setAutoCommit(true); }
    }

    private ItemStack[] cloneContents(ItemStack[] contents) {
        ItemStack[] copy = new ItemStack[contents.length];
        for (int i = 0; i < contents.length; i++) copy[i] = contents[i] == null ? null : contents[i].clone();
        return copy;
    }

    private void purchaseMarketStock(Player buyer, long stockId) throws Exception {
        db.setAutoCommit(false);
        try {
            String ownerUuid, ownerName, stallId; long price; byte[] itemBytes;
            try (PreparedStatement q = db.prepareStatement(
                "SELECT s.owner_uuid,s.owner_name,s.stall_id,s.price,s.item FROM market_stock s " +
                "JOIN market_stalls t ON t.stall_id=s.stall_id WHERE s.id=? AND t.status='RENTED' AND t.expires_at>?")) {
                q.setLong(1, stockId); q.setLong(2, System.currentTimeMillis());
                try (ResultSet r = q.executeQuery()) {
                    if (!r.next()) { db.rollback(); msg(buyer, "That item is no longer for sale."); return; }
                    ownerUuid = r.getString("owner_uuid"); ownerName = r.getString("owner_name"); stallId = r.getString("stall_id");
                    price = r.getLong("price"); itemBytes = r.getBytes("item");
                }
            }
            if (buyer.getUniqueId().toString().equals(ownerUuid)) { db.rollback(); msg(buyer, "You cannot buy your own stock."); return; }
            long buyerBal = balance(buyer.getUniqueId(), buyer.getName());
            if (buyerBal < price) { db.rollback(); msg(buyer, "You need " + price + " ES to buy this item."); return; }
            long fee = feeFor(price); // 5%, rounded up to the next whole ES
            long sellerGets = price - fee;
            long sellerBal = balance(UUID.fromString(ownerUuid), ownerName);
            setBalance(buyer.getUniqueId(), buyer.getName(), buyerBal - price);
            setBalance(UUID.fromString(ownerUuid), ownerName, Math.addExact(sellerBal, sellerGets));
            treasury(Math.addExact(treasury(), fee));
            addItemMail(buyer.getUniqueId(), deserializeItem(itemBytes), "Player Market purchase from stall " + stallId);
            try (PreparedStatement d = db.prepareStatement("DELETE FROM market_stock WHERE id=?")) {
                d.setLong(1, stockId); if (d.executeUpdate() != 1) throw new IllegalStateException("Stock was already sold.");
            }
            log(buyer.getName(), ownerName, price, "MARKET_PURCHASE");
            log(ownerName, "Central Bank", fee, "MARKET_FEE");
            db.commit();
            msg(buyer, "Purchased successfully for " + price + " ES. Your item is waiting in your mailbox.");
            Player seller = Bukkit.getPlayer(UUID.fromString(ownerUuid));
            if (seller != null) msg(seller, "Your market item sold for " + price + " ES. Fee: " + fee + " ES. You received " + sellerGets + " ES.");
            deliverItemMail(buyer);
        } catch (Exception e) { db.rollback(); throw e; }
        finally { db.setAutoCommit(true); }
    }

    private byte[] serializeItem(ItemStack item) throws Exception {
        try (java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
             org.bukkit.util.io.BukkitObjectOutputStream out =
                 new org.bukkit.util.io.BukkitObjectOutputStream(bytes)) {
            out.writeObject(item.clone());
            out.flush();
            return bytes.toByteArray();
        }
    }

    private ItemStack deserializeItem(byte[] bytes) throws Exception {
        try (java.io.ByteArrayInputStream input = new java.io.ByteArrayInputStream(bytes);
             org.bukkit.util.io.BukkitObjectInputStream in =
                 new org.bukkit.util.io.BukkitObjectInputStream(input)) {
            Object value = in.readObject();
            if (!(value instanceof ItemStack item) || item.getType().isAir()) {
                throw new IllegalStateException("Invalid stored auction item");
            }
            return item;
        }
    }

    private void createMarketTables() throws SQLException {
        try (Statement s = db.createStatement()) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS auction_listings (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, seller_uuid TEXT NOT NULL, " +
                "seller_name TEXT NOT NULL, item BLOB NOT NULL, mode TEXT NOT NULL, " +
                "price INTEGER NOT NULL, current_bid INTEGER NOT NULL DEFAULT 0, " +
                "bidder_uuid TEXT, bidder_name TEXT, ends_at INTEGER NOT NULL, " +
                "status TEXT NOT NULL DEFAULT 'ACTIVE', created_at INTEGER NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS auction_status_end ON auction_listings(status,ends_at)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS item_mail (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, player_uuid TEXT NOT NULL, " +
                "item BLOB NOT NULL, reason TEXT NOT NULL, created_at INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS market_stalls (" +
                "stall_id TEXT PRIMARY KEY, owner_uuid TEXT, owner_name TEXT, " +
                "expires_at INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'AVAILABLE')");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS market_stock (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, stall_id TEXT NOT NULL, " +
                "owner_uuid TEXT NOT NULL, owner_name TEXT NOT NULL, item BLOB NOT NULL, " +
                "price INTEGER NOT NULL, created_at INTEGER NOT NULL)");
            s.executeUpdate("CREATE INDEX IF NOT EXISTS market_stock_stall ON market_stock(stall_id)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS market_areas (stall_id TEXT PRIMARY KEY, world TEXT NOT NULL, min_x INTEGER NOT NULL, min_y INTEGER NOT NULL, min_z INTEGER NOT NULL, max_x INTEGER NOT NULL, max_y INTEGER NOT NULL, max_z INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS market_chests (stall_id TEXT PRIMARY KEY, world TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS market_prices (stall_id TEXT NOT NULL, item_key TEXT NOT NULL, item BLOB NOT NULL, price INTEGER NOT NULL CHECK(price>0), PRIMARY KEY(stall_id,item_key))");
        }
    }

    private void startAuctionTimer() {
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            try {
                processExpiredAuctions();
            } catch (Exception e) {
                getLogger().warning("Auction expiry processing failed: " + e.getMessage());
            }
        }, 20L, 20L * 20L);
    }

    private void giveOrMail(Player player, ItemStack item, String reason) throws Exception {
        Map<Integer, ItemStack> leftovers = player.getInventory().addItem(item.clone());
        for (ItemStack leftover : leftovers.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), leftover);
        }
        msg(player, reason);
    }

    private void addItemMail(UUID playerId, ItemStack item, String reason) throws Exception {
        try (PreparedStatement p = db.prepareStatement(
            "INSERT INTO item_mail(player_uuid,item,reason,created_at) VALUES(?,?,?,?)")) {
            p.setString(1, playerId.toString());
            p.setBytes(2, serializeItem(item));
            p.setString(3, reason);
            p.setLong(4, System.currentTimeMillis());
            p.executeUpdate();
        }
    }

    private void deliverItemMail(Player player) {
        try (PreparedStatement p = db.prepareStatement(
            "SELECT id,item,reason FROM item_mail WHERE player_uuid=? ORDER BY id")) {
            p.setString(1, player.getUniqueId().toString());
            try (ResultSet r = p.executeQuery()) {
                List<Long> delivered = new ArrayList<>();
                Map<Long, byte[]> remaining = new LinkedHashMap<>();
                Map<Long, String> reasons = new HashMap<>();
                while (r.next()) {
                    long id = r.getLong("id");
                    ItemStack item = deserializeItem(r.getBytes("item"));
                    Map<Integer, ItemStack> leftovers = player.getInventory().addItem(item);
                    if (leftovers.isEmpty()) {
                        delivered.add(id);
                        reasons.put(id, r.getString("reason"));
                    } else {
                        ItemStack left = leftovers.values().iterator().next();
                        remaining.put(id, serializeItem(left));
                    }
                }
                for (long id : delivered) {
                    try (PreparedStatement d = db.prepareStatement("DELETE FROM item_mail WHERE id=?")) {
                        d.setLong(1, id);
                        d.executeUpdate();
                    }
                }
                for (Map.Entry<Long, byte[]> entry : remaining.entrySet()) {
                    try (PreparedStatement u = db.prepareStatement("UPDATE item_mail SET item=? WHERE id=?")) {
                        u.setBytes(1, entry.getValue());
                        u.setLong(2, entry.getKey());
                        u.executeUpdate();
                    }
                }
                if (!delivered.isEmpty()) {
                    msg(player, "You received " + delivered.size() +
                        " item delivery/deliveries from the OBELISK marketplace.");
                }
                if (!remaining.isEmpty()) {
                    msg(player, "Your item mailbox still has deliveries. Make inventory space and relog.");
                }
            }
        } catch (Exception e) {
            getLogger().warning("Could not deliver item mailbox for " + player.getName() + ": " + e.getMessage());
        }
    }

    @EventHandler
    public void onPlayerJoin(org.bukkit.event.player.PlayerJoinEvent event) {
        Bukkit.getScheduler().runTaskLater(this, () -> deliverItemMail(event.getPlayer()), 20L);
    }

    @EventHandler
    public void onPlayerQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        TradeSession session = activeTrades.get(event.getPlayer().getUniqueId());
        if (session != null) cancelTrade(session, "Trade cancelled because a player disconnected.");
        tradeRequests.remove(event.getPlayer().getUniqueId());
        tradeRequests.values().removeIf(id -> id.equals(event.getPlayer().getUniqueId()));
    }

    private boolean tradeCommand(CommandSender sender, String[] args) throws Exception {
        if (!(sender instanceof Player player)) {
            msg(sender, "Players only.");
            return true;
        }

        if (args.length == 0) {
            TradeSession current = activeTrades.get(player.getUniqueId());
            if (current == null) {
                msg(player, "Usage: /trade <player>, /trade accept, /trade es <amount>, /trade cancel");
            } else {
                openTradeViews(current);
            }
            return true;
        }

        if (args[0].equalsIgnoreCase("accept")) {
            UUID requesterId = tradeRequests.remove(player.getUniqueId());
            Player requester = requesterId == null ? null : Bukkit.getPlayer(requesterId);
            if (requester == null || !requester.isOnline()) {
                msg(player, "You have no pending trade request.");
                return true;
            }
            if (activeTrades.containsKey(player.getUniqueId()) || activeTrades.containsKey(requester.getUniqueId())) {
                msg(player, "One of you is already trading.");
                return true;
            }
            TradeSession session = new TradeSession(requester, player);
            activeTrades.put(requester.getUniqueId(), session);
            activeTrades.put(player.getUniqueId(), session);
            msg(requester, player.getName() + " accepted your trade request.");
            openTradeViews(session);
            return true;
        }

        if (args[0].equalsIgnoreCase("cancel")) {
            TradeSession session = activeTrades.get(player.getUniqueId());
            if (session == null) msg(player, "You are not in a trade.");
            else cancelTrade(session, "Trade cancelled.");
            return true;
        }

        if (args[0].equalsIgnoreCase("es")) {
            if (args.length != 2) {
                msg(player, "Usage: /trade es <amount>");
                return true;
            }
            TradeSession session = activeTrades.get(player.getUniqueId());
            if (session == null) {
                msg(player, "You are not in a trade.");
                return true;
            }
            long amount = Long.parseLong(args[1]);
            if (amount < 0 || amount > 1_000_000_000L) {
                msg(player, "Enter an amount from 0 to 1,000,000,000 ES.");
                return true;
            }
            if (balance(player.getUniqueId(), player.getName()) < amount) {
                msg(player, "You do not currently have that much ES.");
                return true;
            }
            int side = session.side(player);
            session.es[side] = amount;
            resetTradeConfirmations(session);
            updateTradeViews(session);
            msg(player, "Your trade offer is now " + amount + " ES.");
            return true;
        }

        if (args.length != 1) {
            msg(player, "Usage: /trade <player>");
            return true;
        }

        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null || target.equals(player)) {
            msg(player, "Choose another player who is online.");
            return true;
        }
        if (activeTrades.containsKey(player.getUniqueId()) || activeTrades.containsKey(target.getUniqueId())) {
            msg(player, "One of you is already trading.");
            return true;
        }
        tradeRequests.put(target.getUniqueId(), player.getUniqueId());
        msg(player, "Trade request sent to " + target.getName() + ".");
        msg(target, player.getName() + " wants to trade. Type /trade accept to accept.");
        return true;
    }

    private void openTradeViews(TradeSession session) {
        for (int side = 0; side < 2; side++) {
            TradeHolder holder = new TradeHolder(session, side);
            Inventory view = Bukkit.createInventory(holder, 54, "§8OBELISK Player Trade");
            holder.inventory = view;
            session.views[side] = view;
            session.player(side).openInventory(view);
        }
        updateTradeViews(session);
    }

    private int ownTradeSlot(int side, int index) {
        return (side == 0 ? 10 : 28) + index;
    }

    private int otherTradeSlot(int side, int index) {
        return (side == 0 ? 28 : 10) + index;
    }

    private void updateTradeViews(TradeSession session) {
        for (int side = 0; side < 2; side++) {
            Inventory view = session.views[side];
            if (view == null) continue;
            view.clear();
            int other = 1 - side;
            view.setItem(4, menuItem(Material.GOLD_INGOT, "Trade with " + session.player(other).getName(),
                "§7Your ES offer: §b" + session.es[side] + " ES",
                "§7Their ES offer: §b" + session.es[other] + " ES",
                "§7Both players must confirm."));
            for (int i = 0; i < 7; i++) {
                if (session.items[side][i] != null) view.setItem(ownTradeSlot(side, i), session.items[side][i].clone());
                if (session.items[other][i] != null) view.setItem(otherTradeSlot(side, i), session.items[other][i].clone());
            }
            view.setItem(45, menuItem(Material.BARRIER, "Cancel Trade", "§cCancel and return your offered items."));
            view.setItem(49, menuItem(
                session.confirmed[side] ? Material.LIME_DYE : Material.GREEN_WOOL,
                session.confirmed[side] ? "Confirmed" : "Confirm Trade",
                "§7Your confirmation: " + (session.confirmed[side] ? "§aYES" : "§cNO"),
                "§7Their confirmation: " + (session.confirmed[other] ? "§aYES" : "§cNO"),
                "§eClick when your offer is ready."));
            view.setItem(53, menuItem(Material.PAPER, "Offer ES",
                "§7Use §f/trade es <amount>§7 to set your ES offer.",
                "§7Use /trade es 0 to remove it."));
        }
    }

    private void resetTradeConfirmations(TradeSession session) {
        session.confirmed[0] = false;
        session.confirmed[1] = false;
    }

    @EventHandler
    public void onTradeInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof TradeHolder holder)) return;
        event.setCancelled(true);
        TradeSession session = holder.session;
        if (activeTrades.get(player.getUniqueId()) != session) return;
        int side = holder.side;
        int raw = event.getRawSlot();
        if (raw < 0) return;

        if (event.getClickedInventory() == event.getView().getTopInventory()) {
            if (raw == 45) {
                cancelTrade(session, "Trade cancelled.");
                return;
            }
            if (raw == 49) {
                if (session.confirmed[side]) {
                    session.confirmed[side] = false;
                    updateTradeViews(session);
                    return;
                }
                session.confirmed[side] = true;
                updateTradeViews(session);
                if (session.confirmed[0] && session.confirmed[1]) {
                    try {
                        completeTrade(session);
                    } catch (Exception e) {
                        getLogger().warning("Trade completion failed: " + e.getMessage());
                        msg(session.first, "Trade could not complete. Your items remain in the trade.");
                        msg(session.second, "Trade could not complete. Your items remain in the trade.");
                        resetTradeConfirmations(session);
                        updateTradeViews(session);
                    }
                }
                return;
            }
            int ownBase = side == 0 ? 10 : 28;
            if (raw >= ownBase && raw < ownBase + 7) {
                int index = raw - ownBase;
                ItemStack offered = session.items[side][index];
                if (offered != null) {
                    Map<Integer, ItemStack> left = player.getInventory().addItem(offered.clone());
                    for (ItemStack stack : left.values()) {
                        player.getWorld().dropItemNaturally(player.getLocation(), stack);
                    }
                    session.items[side][index] = null;
                    resetTradeConfirmations(session);
                    updateTradeViews(session);
                }
            }
            return;
        }

        if (event.getClickedInventory() == player.getInventory()
            && event.getClick().isLeftClick() && raw >= 54) {
            ItemStack clicked = event.getCurrentItem();
            if (clicked == null || clicked.getType().isAir()) return;
            for (int i = 0; i < 7; i++) {
                if (session.items[side][i] == null) {
                    session.items[side][i] = clicked.clone();
                    event.setCurrentItem(null);
                    resetTradeConfirmations(session);
                    updateTradeViews(session);
                    return;
                }
            }
            msg(player, "Your trade offer has no empty item slots.");
        }
    }

    @EventHandler
    public void onTradeInventoryDrag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof TradeHolder) {
            event.setCancelled(true);
        }
    }

    private void completeTrade(TradeSession session) throws Exception {
        Player first = session.first;
        Player second = session.second;
        long firstBalance = balance(first.getUniqueId(), first.getName());
        long secondBalance = balance(second.getUniqueId(), second.getName());
        if (firstBalance < session.es[0] || secondBalance < session.es[1]) {
            throw new IllegalStateException("A player no longer has enough ES for their offer.");
        }

        ItemStack[] firstSnapshot = inventorySnapshot(first.getInventory());
        ItemStack[] secondSnapshot = inventorySnapshot(second.getInventory());
        List<ItemStack> firstLeftovers = new ArrayList<>();
        List<ItemStack> secondLeftovers = new ArrayList<>();

        db.setAutoCommit(false);
        try {
            setBalance(first.getUniqueId(), first.getName(),
                Math.addExact(firstBalance - session.es[0], session.es[1]));
            setBalance(second.getUniqueId(), second.getName(),
                Math.addExact(secondBalance - session.es[1], session.es[0]));

            for (ItemStack item : session.items[0]) {
                if (item != null) {
                    Map<Integer, ItemStack> left = second.getInventory().addItem(item.clone());
                    secondLeftovers.addAll(left.values());
                }
            }
            for (ItemStack item : session.items[1]) {
                if (item != null) {
                    Map<Integer, ItemStack> left = first.getInventory().addItem(item.clone());
                    firstLeftovers.addAll(left.values());
                }
            }
            log(first.getName(), second.getName(), session.es[0], "TRADE_ES_OFFER");
            log(second.getName(), first.getName(), session.es[1], "TRADE_ES_OFFER");
            db.commit();
        } catch (Exception e) {
            db.rollback();
            restoreInventory(first.getInventory(), firstSnapshot);
            restoreInventory(second.getInventory(), secondSnapshot);
            throw e;
        } finally {
            db.setAutoCommit(true);
        }

        session.items[0] = new ItemStack[7];
        session.items[1] = new ItemStack[7];
        session.es[0] = 0;
        session.es[1] = 0;
        for (ItemStack item : firstLeftovers) {
            first.getWorld().dropItemNaturally(first.getLocation(), item);
        }
        for (ItemStack item : secondLeftovers) {
            second.getWorld().dropItemNaturally(second.getLocation(), item);
        }
        activeTrades.remove(first.getUniqueId());
        activeTrades.remove(second.getUniqueId());
        first.closeInventory();
        second.closeInventory();
        msg(first, "Trade completed successfully.");
        msg(second, "Trade completed successfully.");
    }

    private void cancelTrade(TradeSession session, String reason) {
        for (int side = 0; side < 2; side++) {
            Player player = session.player(side);
            for (ItemStack item : session.items[side]) {
                if (item == null) continue;
                Map<Integer, ItemStack> left = player.getInventory().addItem(item.clone());
                for (ItemStack stack : left.values()) {
                    if (player.isOnline()) player.getWorld().dropItemNaturally(player.getLocation(), stack);
                    else {
                        try { addItemMail(player.getUniqueId(), stack, "Cancelled trade return"); }
                        catch (Exception e) { getLogger().severe("Could not save cancelled trade item: " + e.getMessage()); }
                    }
                }
            }
            session.items[side] = new ItemStack[7];
            if (player.isOnline()) {
                player.closeInventory();
                msg(player, reason);
            }
            activeTrades.remove(player.getUniqueId());
        }
    }

    private boolean auctionCommand(CommandSender sender, String[] args) throws Exception {
        if (!(sender instanceof Player player)) {
            msg(sender, "Players only.");
            return true;
        }
        if (args.length == 0) {
            openAuctionMenu(player, 0, false);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("mine")) {
            openAuctionMenu(player, 0, true);
            return true;
        }
        if (sub.equals("cancel")) {
            if (args.length != 2) {
                msg(player, "Usage: /ah cancel <listing-id>");
                return true;
            }
            cancelAuction(player, Long.parseLong(args[1]));
            return true;
        }
        if (sub.equals("sell") || sub.equals("auction")) {
            if (args.length != 2) {
                msg(player, "Usage: /ah sell <price> OR /ah auction <starting-bid>");
                return true;
            }
            long price = Long.parseLong(args[1]);
            if (price < 1 || price > 1_000_000_000L) {
                msg(player, "Enter a price from 1 to 1,000,000,000 ES.");
                return true;
            }
            ItemStack hand = player.getInventory().getItemInMainHand();
            if (hand == null || hand.getType().isAir()) {
                msg(player, "Hold the item you want to list in your main hand.");
                return true;
            }
            ItemStack listed = hand.clone();
            byte[] encoded = serializeItem(listed);
            long end = System.currentTimeMillis() + AUCTION_DURATION_MS;
            try (PreparedStatement p = db.prepareStatement(
                "INSERT INTO auction_listings(seller_uuid,seller_name,item,mode,price,current_bid,ends_at,status,created_at) " +
                "VALUES(?,?,?,?,?,0,?,'ACTIVE',?)")) {
                p.setString(1, player.getUniqueId().toString());
                p.setString(2, player.getName());
                p.setBytes(3, encoded);
                p.setString(4, sub.equals("sell") ? "FIXED" : "BID");
                p.setLong(5, price);
                p.setLong(6, end);
                p.setLong(7, System.currentTimeMillis());
                p.executeUpdate();
            }
            player.getInventory().setItemInMainHand(null);
            log(player.getName(), "Auction House", price, sub.equals("sell") ? "AUCTION_LIST" : "BID_LIST");
            msg(player, "Listed " + listed.getAmount() + "x " + listed.getType() +
                " for " + price + " ES. Listing expires in 24 hours.");
            return true;
        }
        if (sub.equals("help")) {
            msg(player, "/ah | /ah mine | /ah sell <price> | /ah auction <starting-bid> | /ah cancel <id>");
            return true;
        }
        msg(player, "Use /ah, /ah mine, /ah sell <price>, /ah auction <starting-bid>, or /ah cancel <id>.");
        return true;
    }

    private void openAuctionMenu(Player player, int page, boolean mine) {
        try {
            AuctionHolder holder = new AuctionHolder(Math.max(0, page), mine);
            Inventory inv = Bukkit.createInventory(holder, 54,
                mine ? "§8OBELISK Your Listings" : "§8OBELISK Auction House");
            holder.inventory = inv;
            String sql = "SELECT id,item,mode,price,current_bid,bidder_name,ends_at,seller_name " +
                "FROM auction_listings WHERE status='ACTIVE' " +
                (mine ? "AND seller_uuid=? " : "") +
                "ORDER BY id DESC LIMIT ? OFFSET ?";
            try (PreparedStatement p = db.prepareStatement(sql)) {
                int index = 1;
                if (mine) p.setString(index++, player.getUniqueId().toString());
                p.setInt(index++, AUCTION_PAGE_SIZE);
                p.setInt(index, page * AUCTION_PAGE_SIZE);
                try (ResultSet r = p.executeQuery()) {
                    int slotIndex = 0;
                    while (r.next() && slotIndex < AUCTION_SLOTS.length) {
                        long id = r.getLong("id");
                        ItemStack display = deserializeItem(r.getBytes("item"));
                        ItemMeta meta = display.getItemMeta();
                        List<String> lore = meta.hasLore() && meta.getLore() != null
                            ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
                        lore.add("§8----------------");
                        lore.add("§7Seller: §f" + r.getString("seller_name"));
                        String mode = r.getString("mode");
                        if (mode.equals("FIXED")) {
                            lore.add("§7Buy price: §b" + r.getLong("price") + " ES");
                            lore.add("§eClick to buy");
                        } else {
                            lore.add("§7Starting bid: §b" + r.getLong("price") + " ES");
                            lore.add("§7Current bid: §b" + r.getLong("current_bid") + " ES");
                            String bidder = r.getString("bidder_name");
                            lore.add("§7Highest bidder: §f" + (bidder == null ? "None" : bidder));
                            lore.add("§eClick to place next bid");
                        }
                        lore.add("§7Time left: §f" + formatTimeLeft(r.getLong("ends_at")));
                        meta.setLore(lore);
                        display.setItemMeta(meta);
                        int slot = AUCTION_SLOTS[slotIndex++];
                        inv.setItem(slot, display);
                        holder.listingIds.put(slot, id);
                    }
                }
            }
            inv.setItem(45, menuItem(Material.ARROW, "Previous Page"));
            inv.setItem(49, menuItem(Material.BOOK, mine ? "All Listings" : "My Listings",
                mine ? "§7Return to all active listings." : "§7View your active listings."));
            inv.setItem(53, menuItem(Material.ARROW, "Next Page"));
            inv.setItem(47, menuItem(Material.WRITABLE_BOOK, "Create Listing",
                "§7Hold an item and use:",
                "§f/ah sell <price>",
                "§f/ah auction <starting-bid>"));
            inv.setItem(51, menuItem(Material.CLOCK, "Auction Rules",
                "§724-hour listings",
                "§75% seller fee on completed sales",
                "§75% minimum bid increase",
                "§72-minute anti-sniping extension",
                "§7Cancel only when there are no bids."));
            player.openInventory(inv);
        } catch (Exception e) {
            getLogger().warning("Could not open auction house: " + e.getMessage());
            msg(player, "Could not open the Auction House.");
        }
    }

    private String formatTimeLeft(long end) {
        long seconds = Math.max(0, (end - System.currentTimeMillis()) / 1000L);
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        return hours + "h " + minutes + "m";
    }

    @EventHandler
    public void onAuctionMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof AuctionHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        if (slot == 45) {
            openAuctionMenu(player, Math.max(0, holder.page - 1), holder.mine);
        } else if (slot == 53) {
            openAuctionMenu(player, holder.page + 1, holder.mine);
        } else if (slot == 49) {
            openAuctionMenu(player, 0, !holder.mine);
        } else if (slot == 47) {
            player.closeInventory();
            msg(player, "Hold an item, then use /ah sell <price> or /ah auction <starting-bid>.");
        } else if (holder.listingIds.containsKey(slot)) {
            long id = holder.listingIds.get(slot);
            player.closeInventory();
            try {
                if (holder.mine) cancelAuction(player, id);
                else purchaseOrBid(player, id);
            } catch (Exception e) {
                getLogger().warning("Auction action failed: " + e.getMessage());
                msg(player, "That auction action could not be completed: " + e.getMessage());
            }
            openAuctionMenu(player, holder.page, holder.mine);
        }
    }

    private long feeFor(long amount) {
        return Math.addExact(amount, 19L) / 20L;
    }

    private void purchaseOrBid(Player buyer, long listingId) throws Exception {
        String mode;
        UUID sellerId;
        String sellerName;
        long price;
        long currentBid;
        String bidderId;
        long endsAt;
        byte[] itemBytes;
        try (PreparedStatement p = db.prepareStatement(
            "SELECT seller_uuid,seller_name,item,mode,price,current_bid,bidder_uuid,ends_at " +
            "FROM auction_listings WHERE id=? AND status='ACTIVE'")) {
            p.setLong(1, listingId);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) {
                    msg(buyer, "That listing is no longer available.");
                    return;
                }
                sellerId = UUID.fromString(r.getString("seller_uuid"));
                sellerName = r.getString("seller_name");
                itemBytes = r.getBytes("item");
                mode = r.getString("mode");
                price = r.getLong("price");
                currentBid = r.getLong("current_bid");
                bidderId = r.getString("bidder_uuid");
                endsAt = r.getLong("ends_at");
            }
        }
        if (sellerId.equals(buyer.getUniqueId())) {
            msg(buyer, "You cannot buy or bid on your own listing.");
            return;
        }
        if (endsAt <= System.currentTimeMillis()) {
            processExpiredAuctions();
            msg(buyer, "That listing has expired.");
            return;
        }

        if (mode.equals("FIXED")) {
            long buyerBalance = balance(buyer.getUniqueId(), buyer.getName());
            if (buyerBalance < price) {
                msg(buyer, "You need " + price + " ES to buy this listing.");
                return;
            }
            long fee = feeFor(price);
            long sellerGets = price - fee;
            db.setAutoCommit(false);
            try {
                setBalance(buyer.getUniqueId(), buyer.getName(), buyerBalance - price);
                long sellerBalance = balance(sellerId, sellerName);
                setBalance(sellerId, sellerName, Math.addExact(sellerBalance, sellerGets));
                treasury(Math.addExact(treasury(), fee));
                addItemMail(buyer.getUniqueId(), deserializeItem(itemBytes), "Auction purchase");
                try (PreparedStatement u = db.prepareStatement(
                    "UPDATE auction_listings SET status='SOLD' WHERE id=? AND status='ACTIVE'")) {
                    u.setLong(1, listingId);
                    if (u.executeUpdate() != 1) throw new IllegalStateException("Listing was already sold.");
                }
                log(buyer.getName(), sellerName, price, "AUCTION_BUY");
                log(sellerName, "Central Bank", fee, "AUCTION_FEE");
                db.commit();
            } catch (Exception e) {
                db.rollback();
                throw e;
            } finally {
                db.setAutoCommit(true);
            }
            msg(buyer, "Purchase successful. Your item will be delivered to your inventory.");
            Player seller = Bukkit.getPlayer(sellerId);
            if (seller != null) msg(seller, "Your auction item sold for " + price + " ES. Fee: " + fee + " ES.");
            deliverItemMail(buyer);
            return;
        }

        long minimum = currentBid == 0 ? price : Math.max(price, currentBid + Math.max(1, feeFor(currentBid)));
        long buyerBalance = balance(buyer.getUniqueId(), buyer.getName());
        if (buyerBalance < minimum) {
            msg(buyer, "You need at least " + minimum + " ES for the next bid.");
            return;
        }
        db.setAutoCommit(false);
        try {
            setBalance(buyer.getUniqueId(), buyer.getName(), buyerBalance - minimum);
            if (bidderId != null) {
                UUID previousId = UUID.fromString(bidderId);
                String previousName;
                try (PreparedStatement q = db.prepareStatement("SELECT name FROM accounts WHERE uuid=?")) {
                    q.setString(1, bidderId);
                    try (ResultSet r = q.executeQuery()) {
                        previousName = r.next() ? r.getString(1) : "Previous bidder";
                    }
                }
                long previousBalance = balance(previousId, previousName);
                setBalance(previousId, previousName, Math.addExact(previousBalance, currentBid));
            }
            long newEnd = endsAt - System.currentTimeMillis() <= ANTI_SNIPE_MS
                ? endsAt + ANTI_SNIPE_MS : endsAt;
            try (PreparedStatement u = db.prepareStatement(
                "UPDATE auction_listings SET current_bid=?,bidder_uuid=?,bidder_name=?,ends_at=? " +
                "WHERE id=? AND status='ACTIVE'")) {
                u.setLong(1, minimum);
                u.setString(2, buyer.getUniqueId().toString());
                u.setString(3, buyer.getName());
                u.setLong(4, newEnd);
                u.setLong(5, listingId);
                if (u.executeUpdate() != 1) throw new IllegalStateException("Listing is no longer active.");
            }
            log(buyer.getName(), sellerName, minimum, "AUCTION_BID");
            db.commit();
        } catch (Exception e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
        msg(buyer, "Bid placed: " + minimum + " ES. Your ES is held until you are outbid or the auction ends.");
        if (bidderId != null) {
            Player previous = Bukkit.getPlayer(UUID.fromString(bidderId));
            if (previous != null) msg(previous, "You have been outbid on listing #" + listingId + ". Your ES was refunded.");
        }
    }

    private void processExpiredAuctions() throws Exception {
        List<Long> expired = new ArrayList<>();
        try (PreparedStatement p = db.prepareStatement(
            "SELECT id FROM auction_listings WHERE status='ACTIVE' AND ends_at<=?")) {
            p.setLong(1, System.currentTimeMillis());
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) expired.add(r.getLong(1));
            }
        }
        for (long id : expired) settleExpiredAuction(id);
    }

    private void settleExpiredAuction(long id) throws Exception {
        db.setAutoCommit(false);
        try {
            String sellerUuid;
            String sellerName;
            byte[] itemBytes;
            long bid;
            String bidderUuid;
            String bidderName;
            try (PreparedStatement p = db.prepareStatement(
                "SELECT seller_uuid,seller_name,item,current_bid,bidder_uuid,bidder_name " +
                "FROM auction_listings WHERE id=? AND status='ACTIVE' AND ends_at<=?")) {
                p.setLong(1, id);
                p.setLong(2, System.currentTimeMillis());
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) {
                        db.rollback();
                        return;
                    }
                    sellerUuid = r.getString("seller_uuid");
                    sellerName = r.getString("seller_name");
                    itemBytes = r.getBytes("item");
                    bid = r.getLong("current_bid");
                    bidderUuid = r.getString("bidder_uuid");
                    bidderName = r.getString("bidder_name");
                }
            }

            if (bidderUuid == null) {
                addItemMail(UUID.fromString(sellerUuid), deserializeItem(itemBytes), "Expired auction return");
                try (PreparedStatement u = db.prepareStatement(
                    "UPDATE auction_listings SET status='EXPIRED' WHERE id=?")) {
                    u.setLong(1, id);
                    u.executeUpdate();
                }
                Player seller = Bukkit.getPlayer(UUID.fromString(sellerUuid));
                if (seller != null) msg(seller, "Your auction #" + id + " expired without bids. The item is in your delivery mailbox.");
            } else {
                long fee = feeFor(bid);
                long sellerGets = bid - fee;
                UUID sellerId = UUID.fromString(sellerUuid);
                long sellerBalance = balance(sellerId, sellerName);
                setBalance(sellerId, sellerName, Math.addExact(sellerBalance, sellerGets));
                treasury(Math.addExact(treasury(), fee));
                addItemMail(UUID.fromString(bidderUuid), deserializeItem(itemBytes), "Won auction");
                try (PreparedStatement u = db.prepareStatement(
                    "UPDATE auction_listings SET status='SOLD' WHERE id=?")) {
                    u.setLong(1, id);
                    u.executeUpdate();
                }
                log(bidderName, sellerName, bid, "AUCTION_WON");
                log(sellerName, "Central Bank", fee, "AUCTION_FEE");
                Player seller = Bukkit.getPlayer(sellerId);
                Player winner = Bukkit.getPlayer(UUID.fromString(bidderUuid));
                if (seller != null) msg(seller, "Your auction #" + id + " sold for " + bid + " ES. Fee: " + fee + " ES.");
                if (winner != null) {
                    msg(winner, "You won auction #" + id + ". Your item is in your delivery mailbox.");
                    deliverItemMail(winner);
                }
            }
            db.commit();
        } catch (Exception e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
    }

    private void cancelAuction(Player player, long id) throws Exception {
        db.setAutoCommit(false);
        try {
            byte[] item;
            try (PreparedStatement p = db.prepareStatement(
                "SELECT item FROM auction_listings WHERE id=? AND seller_uuid=? AND status='ACTIVE' " +
                "AND bidder_uuid IS NULL")) {
                p.setLong(1, id);
                p.setString(2, player.getUniqueId().toString());
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) {
                        msg(player, "You can cancel only your active listings with no bids.");
                        db.rollback();
                        return;
                    }
                    item = r.getBytes("item");
                }
            }
            addItemMail(player.getUniqueId(), deserializeItem(item), "Cancelled auction return");
            try (PreparedStatement u = db.prepareStatement(
                "UPDATE auction_listings SET status='CANCELLED' WHERE id=? AND seller_uuid=? AND bidder_uuid IS NULL")) {
                u.setLong(1, id);
                u.setString(2, player.getUniqueId().toString());
                if (u.executeUpdate() != 1) throw new IllegalStateException("Listing could not be cancelled.");
            }
            db.commit();
            msg(player, "Listing cancelled. The item is in your delivery mailbox.");
            deliverItemMail(player);
        } catch (Exception e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
    }

}
