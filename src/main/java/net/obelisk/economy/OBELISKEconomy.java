package net.obelisk.economy;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.*;
import java.util.*;

public final class OBELISKEconomy extends JavaPlugin {
    private Connection db;
    private NamespacedKey tokenKey;
    private static final long STARTING_BALANCE = 500;
    private static final long INITIAL_TREASURY = 500_000;

    @Override public void onEnable() {
        tokenKey = new NamespacedKey(this, "token_serial");
        try {
            if (!getDataFolder().exists() && !getDataFolder().mkdirs()) throw new IllegalStateException("Could not create plugin folder");
            Class.forName("org.sqlite.JDBC");
            db = DriverManager.getConnection("jdbc:sqlite:" + new File(getDataFolder(), "economy.db").getAbsolutePath());
            try (Statement s = db.createStatement()) {
                s.executeUpdate("CREATE TABLE IF NOT EXISTS accounts (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, balance INTEGER NOT NULL CHECK(balance >= 0))");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS tokens (serial TEXT PRIMARY KEY, status TEXT NOT NULL, owner TEXT NOT NULL)");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS transactions (id INTEGER PRIMARY KEY AUTOINCREMENT, time TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, actor TEXT NOT NULL, target TEXT NOT NULL, amount INTEGER NOT NULL, type TEXT NOT NULL)");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)");
            }
            try (PreparedStatement p = db.prepareStatement("INSERT OR IGNORE INTO settings(key,value) VALUES('treasury',?)")) { p.setLong(1, INITIAL_TREASURY); p.executeUpdate(); }
            getLogger().info("OBELISK Economy enabled. Standalone ES economy ready.");
        } catch (Exception e) { getLogger().severe("Could not start economy database: " + e.getMessage()); Bukkit.getPluginManager().disablePlugin(this); }
    }

    @Override public void onDisable() { try { if (db != null && !db.isClosed()) db.close(); } catch (SQLException ignored) {} }

    private long balance(UUID id, String name) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("INSERT OR IGNORE INTO accounts(uuid,name,balance) VALUES(?,?,?)")) { p.setString(1,id.toString()); p.setString(2,name); p.setLong(3,STARTING_BALANCE); p.executeUpdate(); }
        try (PreparedStatement p = db.prepareStatement("UPDATE accounts SET name=? WHERE uuid=?")) { p.setString(1,name); p.setString(2,id.toString()); p.executeUpdate(); }
        try (PreparedStatement p = db.prepareStatement("SELECT balance FROM accounts WHERE uuid=?")) { p.setString(1,id.toString()); try(ResultSet r=p.executeQuery()){ return r.next()?r.getLong(1):0; } }
    }
    private void setBalance(UUID id, String name, long value) throws SQLException {
        try(PreparedStatement p=db.prepareStatement("INSERT INTO accounts(uuid,name,balance) VALUES(?,?,?) ON CONFLICT(uuid) DO UPDATE SET name=excluded.name,balance=excluded.balance")){p.setString(1,id.toString());p.setString(2,name);p.setLong(3,value);p.executeUpdate();}
    }
    private long treasury() throws SQLException { try(PreparedStatement p=db.prepareStatement("SELECT value FROM settings WHERE key='treasury'" );ResultSet r=p.executeQuery()){return r.next()?r.getLong(1):0;} }
    private void treasury(long value) throws SQLException { try(PreparedStatement p=db.prepareStatement("UPDATE settings SET value=? WHERE key='treasury'")){p.setLong(1,value);p.executeUpdate();} }
    private void log(String actor,String target,long amount,String type)throws SQLException{try(PreparedStatement p=db.prepareStatement("INSERT INTO transactions(actor,target,amount,type) VALUES(?,?,?,?)")){p.setString(1,actor);p.setString(2,target);p.setLong(3,amount);p.setString(4,type);p.executeUpdate();}}
    private boolean isToken(ItemStack item) { if(item==null||item.getType()!=Material.ECHO_SHARD||!item.hasItemMeta())return false; return item.getItemMeta().getPersistentDataContainer().has(tokenKey,PersistentDataType.STRING); }
    private String serial(ItemStack item){return item.getItemMeta().getPersistentDataContainer().get(tokenKey,PersistentDataType.STRING);}
    private ItemStack createToken(String owner) throws SQLException {
        String id=UUID.randomUUID().toString();
        try(PreparedStatement p=db.prepareStatement("INSERT INTO tokens(serial,status,owner) VALUES(?,'ISSUED',?)")){p.setString(1,id);p.setString(2,owner);p.executeUpdate();}
        ItemStack item=new ItemStack(Material.ECHO_SHARD); ItemMeta meta=item.getItemMeta();
        meta.setDisplayName("§bEcoShard §7(1 ES)"); meta.setLore(List.of("§7OBELISK Central Bank", "§8Serial: " + id));
        meta.getPersistentDataContainer().set(tokenKey,PersistentDataType.STRING,id); item.setItemMeta(meta); return item;
    }
    private void msg(CommandSender s,String m){s.sendMessage("§8[§bOBELISK§8] §f"+m);}

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] a) {
        try {
            if(command.getName().equalsIgnoreCase("balance")) {
                if(!(sender instanceof Player p)){msg(sender,"Players only.");return true;}
                msg(sender,"Your balance: §b"+balance(p.getUniqueId(),p.getName())+" ES"); return true;
            }
            if(command.getName().equalsIgnoreCase("pay")) {
                if(!(sender instanceof Player from)){msg(sender,"Players only.");return true;}
                if(a.length!=2){msg(sender,"Usage: /pay <player> <amount>");return true;}
                Player to=Bukkit.getPlayerExact(a[0]); if(to==null){msg(sender,"That player must be online.");return true;}
                long amount=Long.parseLong(a[1]); if(amount<=0||amount>1_000_000_000L){msg(sender,"Enter a valid positive whole number.");return true;}
                if(from.getUniqueId().equals(to.getUniqueId())){msg(sender,"You cannot pay yourself.");return true;}
                long fromBal=balance(from.getUniqueId(),from.getName()); long fee=(amount+99)/100; long total=amount+fee;
                if(fromBal<total){msg(sender,"Not enough ES. Amount plus 1% fee: "+total+" ES.");return true;}
                db.setAutoCommit(false); try { setBalance(from.getUniqueId(),from.getName(),fromBal-total); setBalance(to.getUniqueId(),to.getName(),balance(to.getUniqueId(),to.getName())+amount); treasury(treasury()+fee); log(from.getName(),to.getName(),amount,"PLAYER_TRANSFER"); log(from.getName(),"Central Bank",fee,"TRANSFER_FEE"); db.commit(); } catch(Exception e){db.rollback();throw e;} finally{db.setAutoCommit(true);}
                msg(from,"Sent "+amount+" ES to "+to.getName()+". Fee: "+fee+" ES."); msg(to,"Received "+amount+" ES from "+from.getName()+"."); return true;
            }
            if(command.getName().equalsIgnoreCase("es")) return bankCommand(sender,a);
        } catch(NumberFormatException e){msg(sender,"Use a whole number for the amount.");}
          catch(Exception e){getLogger().warning("Command error: "+e.getMessage());msg(sender,"An economy error occurred. Please contact an administrator.");}
        return true;
    }

    private boolean bankCommand(CommandSender sender,String[] a)throws Exception{
        if(a.length==0){msg(sender,"Commands: /es deposit <amount>, /es withdraw <amount>, /es treasury, /es history");return true;}
        String sub=a[0].toLowerCase(Locale.ROOT);
        if(sub.equals("treasury")){msg(sender,"Central Bank treasury: §b"+treasury()+" ES");return true;}
        if(sub.equals("deposit")||sub.equals("withdraw")){
            if(!(sender instanceof Player p)){msg(sender,"Players only.");return true;}
            if(a.length!=2){msg(sender,"Usage: /es "+sub+" <amount>");return true;}
            int amount=Integer.parseInt(a[1]); if(amount<1||amount>36){msg(sender,"Choose an amount from 1 to 36 ES per transaction. Each Echo Shard has its own serial number.");return true;}
            if(sub.equals("withdraw")){
                long bal=balance(p.getUniqueId(),p.getName()); if(bal<amount){msg(sender,"Insufficient ES.");return true;}
                int freeSlots=0; for(ItemStack slotItem:p.getInventory().getStorageContents()) if(slotItem==null||slotItem.getType().isAir()) freeSlots++; if(freeSlots<amount){msg(sender,"You need at least "+amount+" empty inventory slots for these unique tokens.");return true;}
                db.setAutoCommit(false); try{setBalance(p.getUniqueId(),p.getName(),bal-amount); for(int i=0;i<amount;i++){ItemStack token=createToken(p.getUniqueId().toString()); HashMap<Integer,ItemStack> leftovers=p.getInventory().addItem(token); if(!leftovers.isEmpty()) throw new IllegalStateException("Inventory full");} log(p.getName(),"Physical ES",amount,"WITHDRAW"); db.commit();}catch(Exception e){db.rollback();throw e;}finally{db.setAutoCommit(true);}
                msg(sender,"Withdrew "+amount+" ES as uniquely numbered Echo Shards."); return true;
            } else {
                List<Integer> slots=new ArrayList<>(); List<String> ids=new ArrayList<>(); PlayerInventory inv=p.getInventory();
                for(int i=0;i<inv.getSize()&&ids.size()<amount;i++){ItemStack it=inv.getItem(i); if(isToken(it)){slots.add(i);ids.add(serial(it));}}
                if(ids.size()<amount){msg(sender,"You only have "+ids.size()+" valid OBELISK tokens.");return true;}
                db.setAutoCommit(false); try{
                    for(String id:ids){try(PreparedStatement q=db.prepareStatement("UPDATE tokens SET status='REDEEMED' WHERE serial=? AND status='ISSUED'")){q.setString(1,id);if(q.executeUpdate()!=1)throw new IllegalStateException("A token is invalid or has already been redeemed.");}}
                    for(int slot:slots){ItemStack it=inv.getItem(slot); if(it!=null){if(it.getAmount()>1)it.setAmount(it.getAmount()-1);else inv.setItem(slot,null);}}
                    setBalance(p.getUniqueId(),p.getName(),balance(p.getUniqueId(),p.getName())+amount); log(p.getName(),"Digital ES",amount,"DEPOSIT"); db.commit();
                }catch(Exception e){db.rollback();msg(sender,"Deposit failed. No ES was credited. "+e.getMessage());return true;}finally{db.setAutoCommit(true);}
                msg(sender,"Deposited "+amount+" ES. Your balance is now "+balance(p.getUniqueId(),p.getName())+" ES."); return true;
            }
        }
        if(sub.equals("history")){try(PreparedStatement p=db.prepareStatement("SELECT time,actor,target,amount,type FROM transactions ORDER BY id DESC LIMIT 10");ResultSet r=p.executeQuery()){msg(sender,"Latest transactions:");while(r.next())msg(sender,r.getString(1)+" | "+r.getString(2)+" → "+r.getString(3)+" | "+r.getLong(4)+" ES | "+r.getString(5));}return true;}
        if(sub.equals("admin")){
            if(!sender.hasPermission("obelisk.admin")){msg(sender,"No permission.");return true;}
            if(a.length<4){msg(sender,"Usage: /es admin <set|add|remove> <player> <amount>");return true;}
            OfflinePlayer target=Bukkit.getOfflinePlayer(a[2]); if(!target.hasPlayedBefore()&&!target.isOnline()){msg(sender,"That player has not joined before.");return true;}
            long amount=Long.parseLong(a[3]);if(amount<0){msg(sender,"Amount cannot be negative.");return true;}String name=target.getName()==null?a[2]:target.getName();long old=balance(target.getUniqueId(),name);long next=switch(a[1].toLowerCase(Locale.ROOT)){case "set"->amount;case "add"->Math.addExact(old,amount);case "remove"->Math.max(0,old-amount);default->-1;};if(next<0){msg(sender,"Use set, add, or remove.");return true;}setBalance(target.getUniqueId(),name,next);log(sender.getName(),name,Math.abs(next-old),"ADMIN_"+a[1].toUpperCase(Locale.ROOT));msg(sender,"Updated "+name+" balance to "+next+" ES.");return true;
        }
        msg(sender,"Unknown command. Use /es for help.");return true;
    }
}
