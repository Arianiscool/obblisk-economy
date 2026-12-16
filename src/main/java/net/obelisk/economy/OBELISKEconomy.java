
package net.obelisk.economy;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;

public final class OBELISKEconomy extends JavaPlugin implements Listener {

    private Connection db;
    private NamespacedKey banknoteKey;

    private static final long STARTING_BALANCE = 100;
    private static final long INITIAL_TREASURY = 500_000;
    private static final long NETHERITE_BUY_PRICE = 120;
    private static final long NETHERITE_SELL_PRICE = 100;
    private static final int DAILY_NETHERITE_SELL_LIMIT = 2;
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

            Bukkit.getPluginManager().registerEvents(this, this);

            getLogger().info("OBELISK Economy enabled with physical banknotes.");

        } catch (Exception e) {
            getLogger().severe("Could not start economy database: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        try {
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

            inv.setItem(22, menuItem(Material.BOOK, "My History",
                "§7View your own latest transactions."));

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

                    case 22 -> {
                        player.closeInventory();
                        player.performCommand("es history");
                    }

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
}
