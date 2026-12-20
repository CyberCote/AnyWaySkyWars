package ru.anyway.sw;

import org.bukkit.*;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * AnyWay SkyWars: острова с клетками, сундуки с лутом и пополнением, наборы и вход через НПС с голограммами.
 */
public class AnyWaySkyWars extends JavaPlugin implements Listener, TabExecutor {

    private static final String PREFIX = "&b&lAnyWay &8» &f";
    private static final int STEP = 5;
    private static final int CLOSE_SLOT = 31;

    // ------------------------------------------------------------------ типы

    enum State { WAITING, STARTING, IN_GAME, ENDING }

    record BKey(UUID w, int x, int y, int z) { }

    static class LootEntry {
        Material mat; int min = 1, max = 1, weight = 1;
        final Map<Enchantment, Integer> ench = new LinkedHashMap<>();
    }

    static class LootTable {
        int minItems = 5, maxItems = 8, total = 0;
        final List<LootEntry> entries = new ArrayList<>();
    }

    static class Kit {
        String key, name;
        Material icon = Material.CHEST;
        final List<String> desc = new ArrayList<>();
        final List<ItemStack> items = new ArrayList<>();
    }

    static class SP {
        final UUID id;
        int island = -1;
        boolean spectating;
        int kills;
        UUID lastDamager; long lastDamageTime;
        ItemStack[] savedContents; GameMode savedMode; Location savedLoc;
        Scoreboard board;
        SP(UUID id) { this.id = id; }
    }

    static class Menu implements InventoryHolder {
        Inventory inv;
        final Map<Integer, String> map = new HashMap<>();
        @Override public Inventory getInventory() { return inv; }
    }

    // ------------------------------------------------------------------ состояние

    private State state = State.WAITING;
    private int countdown = 0;
    private int gameSeconds = 0;
    private int cageLeft = 0;
    private boolean released = false;
    private int refillsDone = 0;
    private long tick = 0;
    private long animTick = 0;
    private UUID winnerId;

    private final Random rnd = new Random();
    private final Map<UUID, SP> players = new LinkedHashMap<>();
    private final List<Location> islands = new ArrayList<>();
    private final Map<BKey, BlockState> changed = new HashMap<>();
    private final Set<BKey> cageBlocks = new HashSet<>();

    private final List<String> spawns = new ArrayList<>();
    private final List<String> islandChests = new ArrayList<>();
    private final List<String> midChests = new ArrayList<>();
    private final List<UUID> joinNpcs = new ArrayList<>();
    private final List<UUID> kitNpcs = new ArrayList<>();
    private final Map<UUID, List<UUID>> holos = new HashMap<>();

    private final Map<String, Kit> kits = new LinkedHashMap<>();
    private final Map<UUID, String> selectedKit = new HashMap<>();
    private final List<Integer> refillTimes = new ArrayList<>();
    private LootTable islandLoot = new LootTable();
    private LootTable midLoot = new LootTable();

    private String lobbyLoc, specLoc, mainLobbyLoc;
    private NamespacedKey npcKey, holoKey;
    private File arenaFile, kitFile;

    private Particle joinParticle, kitParticle;

    // ------------------------------------------------------------------ жизненный цикл

    @Override
    public void onEnable() {
        saveDefaultConfig();
        npcKey = new NamespacedKey(this, "npc");
        holoKey = new NamespacedKey(this, "holo");
        arenaFile = new File(getDataFolder(), "arena.yml");
        kitFile = new File(getDataFolder(), "kits-selected.yml");
        joinParticle = particle("END_ROD");
        kitParticle = particle("ENCHANT", "ENCHANTMENT_TABLE", "END_ROD");
        loadAll();
        cleanHolos();

        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("sw") != null) {
            getCommand("sw").setExecutor(this);
            getCommand("sw").setTabCompleter(this);
        }

        new BukkitRunnable() { @Override public void run() { secondTick(); } }.runTaskTimer(this, 20L, 20L);
        new BukkitRunnable() { @Override public void run() { fastTick(); } }.runTaskTimer(this, 20L, STEP);
    }

    @Override
    public void onDisable() {
        if (state != State.WAITING || !players.isEmpty()) {
            try { resetGame(); } catch (Exception ignored) { }
        }
        for (UUID id : new ArrayList<>(holos.keySet())) removeHolo(id);
    }

    private static Particle particle(String... names) {
        for (String n : names) {
            try { return Particle.valueOf(n); } catch (IllegalArgumentException ignored) { }
        }
        return Particle.END_ROD;
    }

    private void loadAll() {
        reloadConfig();
        kits.clear();
        ConfigurationSection ks = getConfig().getConfigurationSection("kits");
        if (ks != null) {
            for (String key : ks.getKeys(false)) {
                ConfigurationSection s = ks.getConfigurationSection(key);
                if (s == null) continue;
                Kit k = new Kit();
                k.key = key;
                k.name = color(s.getString("name", key));
                for (String d : s.getStringList("desc")) k.desc.add(color(d));
                Material ic = Material.matchMaterial(s.getString("icon", "CHEST"));
                k.icon = ic == null ? Material.CHEST : ic;
                for (String it : s.getStringList("items")) {
                    ItemStack st = parseStack(it);
                    if (st != null) k.items.add(st);
                }
                kits.put(key, k);
            }
        }
        islandLoot = loadLoot("chests.island", 6, 9);
        midLoot = loadLoot("chests.mid", 9, 13);
        refillTimes.clear();
        for (int t : getConfig().getIntegerList("refill-times")) refillTimes.add(t);
        Collections.sort(refillTimes);
        loadArena();
        loadSelected();
    }

    // ------------------------------------------------------------------ предметы и лут

    private Map<Enchantment, Integer> parseEnch(String s) {
        Map<Enchantment, Integer> out = new LinkedHashMap<>();
        for (String part : s.split(",")) {
            String[] kv = part.split("=");
            if (kv.length != 2) continue;
            try {
                Enchantment en = Enchantment.getByKey(NamespacedKey.minecraft(kv[0].trim().toLowerCase(Locale.ROOT)));
                if (en != null) out.put(en, Integer.parseInt(kv[1].trim()));
                else getLogger().warning("Неизвестное зачарование: " + kv[0]);
            } catch (Exception ignored) { }
        }
        return out;
    }

    /** "ПРЕДМЕТ:КОЛИЧЕСТВО [зачарования]" */
    private ItemStack parseStack(String s) {
        try {
            String[] p = s.trim().split("\\s+");
            String[] mp = p[0].split(":");
            Material m = Material.matchMaterial(mp[0]);
            if (m == null) { getLogger().warning("Неизвестный предмет: " + s); return null; }
            int amount = mp.length > 1 ? Integer.parseInt(mp[1]) : 1;
            ItemStack it = new ItemStack(m, Math.max(1, amount));
            if (p.length > 1) {
                for (Map.Entry<Enchantment, Integer> en : parseEnch(p[1]).entrySet()) it.addUnsafeEnchantment(en.getKey(), en.getValue());
            }
            return it;
        } catch (Exception e) {
            getLogger().warning("Битая запись предмета: " + s);
            return null;
        }
    }

    private LootTable loadLoot(String path, int defMin, int defMax) {
        LootTable t = new LootTable();
        t.minItems = Math.max(1, getConfig().getInt(path + ".min-items", defMin));
        t.maxItems = Math.max(t.minItems, getConfig().getInt(path + ".max-items", defMax));
        for (String s : getConfig().getStringList(path + ".loot")) {
            try {
                String[] p = s.trim().split("\\s+");
                String[] mp = p[0].split(":");
                Material m = Material.matchMaterial(mp[0]);
                if (m == null) { getLogger().warning("Неизвестный предмет в луте: " + s); continue; }
                LootEntry le = new LootEntry();
                le.mat = m;
                if (mp.length > 1) {
                    String[] r = mp[1].split("-");
                    le.min = Math.max(1, Integer.parseInt(r[0]));
                    le.max = r.length > 1 ? Math.max(le.min, Integer.parseInt(r[1])) : le.min;
                }
                le.weight = p.length > 1 ? Math.max(1, Integer.parseInt(p[1])) : 1;
                if (p.length > 2) le.ench.putAll(parseEnch(p[2]));
                t.entries.add(le);
                t.total += le.weight;
            } catch (Exception e) {
                getLogger().warning("Битая запись лута: " + s);
            }
        }
        return t;
    }

    private ItemStack roll(LootTable t) {
        if (t.entries.isEmpty() || t.total <= 0) return null;
        int r = rnd.nextInt(t.total);
        for (LootEntry le : t.entries) {
            r -= le.weight;
            if (r < 0) {
                int amount = le.min + rnd.nextInt(le.max - le.min + 1);
                ItemStack it = new ItemStack(le.mat, Math.max(1, Math.min(amount, le.mat.getMaxStackSize())));
                for (Map.Entry<Enchantment, Integer> en : le.ench.entrySet()) it.addUnsafeEnchantment(en.getKey(), en.getValue());
                return it;
            }
        }
        return null;
    }

    private void fillChest(Block b, LootTable t) {
        BlockState st = b.getState();
        Inventory inv;
        if (st instanceof Chest ch) inv = ch.getBlockInventory();
        else if (st instanceof Container c) inv = c.getInventory();
        else return;
        inv.clear();
        int n = t.minItems + rnd.nextInt(t.maxItems - t.minItems + 1);
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < inv.getSize(); i++) slots.add(i);
        Collections.shuffle(slots, rnd);
        for (int i = 0; i < n && i < slots.size(); i++) {
            ItemStack it = roll(t);
            if (it != null) inv.setItem(slots.get(i), it);
        }
    }

    private int fillAllChests() {
        int n = 0;
        for (String s : islandChests) { Block b = blockOf(s); if (b != null) { fillChest(b, islandLoot); n++; } }
        for (String s : midChests) { Block b = blockOf(s); if (b != null) { fillChest(b, midLoot); n++; } }
        return n;
    }

    private static String bser(Block b) {
        return b.getWorld().getName() + ";" + b.getX() + ";" + b.getY() + ";" + b.getZ();
    }

    private static Block blockOf(String s) {
        try {
            String[] a = s.split(";");
            World w = Bukkit.getWorld(a[0]);
            if (w == null) return null;
            return w.getBlockAt(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
        } catch (Exception e) {
            return null;
        }
    }

    private void giveStack(Player p, ItemStack it) {
        PlayerInventory inv = p.getInventory();
        String n = it.getType().name();
        if (n.endsWith("_HELMET") && inv.getHelmet() == null) inv.setHelmet(it);
        else if (n.endsWith("_CHESTPLATE") && inv.getChestplate() == null) inv.setChestplate(it);
        else if (n.endsWith("_LEGGINGS") && inv.getLeggings() == null) inv.setLeggings(it);
        else if (n.endsWith("_BOOTS") && inv.getBoots() == null) inv.setBoots(it);
        else {
            Map<Integer, ItemStack> rest = inv.addItem(it);
            for (ItemStack r : rest.values()) p.getWorld().dropItemNaturally(p.getLocation(), r);
        }
    }

    private String kitOf(UUID id) {
        String k = selectedKit.get(id);
        if (k != null && kits.containsKey(k)) return k;
        String def = getConfig().getString("default-kit", "");
        if (kits.containsKey(def)) return def;
        return kits.isEmpty() ? null : kits.keySet().iterator().next();
    }

    private void giveKit(Player p) {
        String key = kitOf(p.getUniqueId());
        Kit k = key == null ? null : kits.get(key);
        if (k == null) return;
        for (ItemStack it : k.items) giveStack(p, it.clone());
    }

    private void loadSelected() {
        selectedKit.clear();
        if (!kitFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(kitFile);
        for (String k : y.getKeys(false)) {
            try { selectedKit.put(UUID.fromString(k), y.getString(k)); } catch (Exception ignored) { }
        }
    }

    private void saveSelected() {
        YamlConfiguration y = new YamlConfiguration();
        for (Map.Entry<UUID, String> en : selectedKit.entrySet()) y.set(en.getKey().toString(), en.getValue());
        try {
            getDataFolder().mkdirs();
            y.save(kitFile);
        } catch (IOException e) {
            getLogger().severe("Не удалось сохранить kits-selected.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ арена (сохранение)

    private static String ser(Location l) {
        return l.getWorld().getName() + ";" + l.getX() + ";" + l.getY() + ";" + l.getZ() + ";" + l.getYaw() + ";" + l.getPitch();
    }

    private static Location de(String s) {
        if (s == null) return null;
        try {
            String[] a = s.split(";");
            World w = Bukkit.getWorld(a[0]);
            if (w == null) return null;
            return new Location(w, Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3]),
                    Float.parseFloat(a[4]), Float.parseFloat(a[5]));
        } catch (Exception e) {
            return null;
        }
    }

    private void loadArena() {
        spawns.clear();
        islandChests.clear();
        midChests.clear();
        joinNpcs.clear();
        kitNpcs.clear();
        lobbyLoc = specLoc = mainLobbyLoc = null;
        if (!arenaFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(arenaFile);
        lobbyLoc = y.getString("lobby");
        specLoc = y.getString("spectator");
        mainLobbyLoc = y.getString("main-lobby");
        spawns.addAll(y.getStringList("spawns"));
        islandChests.addAll(y.getStringList("chests.island"));
        midChests.addAll(y.getStringList("chests.mid"));
        for (String s : y.getStringList("join-npcs")) {
            try { joinNpcs.add(UUID.fromString(s)); } catch (Exception ignored) { }
        }
        for (String s : y.getStringList("kit-npcs")) {
            try { kitNpcs.add(UUID.fromString(s)); } catch (Exception ignored) { }
        }
    }

    private void saveArena() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("lobby", lobbyLoc);
        y.set("spectator", specLoc);
        y.set("main-lobby", mainLobbyLoc);
        y.set("spawns", spawns);
        y.set("chests.island", islandChests);
        y.set("chests.mid", midChests);
        List<String> j = new ArrayList<>();
        for (UUID u : joinNpcs) j.add(u.toString());
        y.set("join-npcs", j);
        List<String> k = new ArrayList<>();
        for (UUID u : kitNpcs) k.add(u.toString());
        y.set("kit-npcs", k);
        try {
            getDataFolder().mkdirs();
            y.save(arenaFile);
        } catch (IOException e) {
            getLogger().severe("Не удалось сохранить arena.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ вспомогательное

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    private void msg(Player p, String s) { p.sendMessage(color(PREFIX + s)); }

    private void broadcast(String s) {
        for (UUID id : new ArrayList<>(players.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) p.sendMessage(color(PREFIX + s));
        }
    }

    private void sound(Player p, Sound s, float pitch) { p.playSound(p.getLocation(), s, 1f, pitch); }

    private BKey key(Block b) { return new BKey(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ()); }

    private List<Location> readySpawns() {
        List<Location> l = new ArrayList<>();
        for (String s : spawns) {
            Location loc = de(s);
            if (loc != null) l.add(loc);
        }
        return l;
    }

    private int maxPlayers() { return readySpawns().size(); }

    private boolean arenaReady() { return de(lobbyLoc) != null && readySpawns().size() >= 2; }

    private World arenaWorld() {
        if (!islands.isEmpty()) return islands.get(0).getWorld();
        List<Location> l = readySpawns();
        return l.isEmpty() ? null : l.get(0).getWorld();
    }

    private int alive() {
        int n = 0;
        for (SP g : players.values()) if (g.island >= 0 && !g.spectating) n++;
        return n;
    }

    private String fmtTime(int sec) {
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }

    @SuppressWarnings("deprecation")
    private void resetPlayerState(Player p) {
        p.setHealth(p.getMaxHealth());
        p.setFoodLevel(20);
        p.setSaturation(20f);
        p.setFireTicks(0);
        p.setFallDistance(0f);
        p.setExp(0f);
        p.setLevel(0);
        for (PotionEffect pe : new ArrayList<>(p.getActivePotionEffects())) p.removePotionEffect(pe.getType());
    }

    private void clearInv(Player p) {
        p.getInventory().clear();
        p.getInventory().setArmorContents(new ItemStack[4]);
    }

    private ItemStack named(Material m, String name, List<String> lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            if (lore != null) meta.setLore(lore);
            it.setItemMeta(meta);
        }
        return it;
    }

    private static String pretty(Material m) {
        return m.name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    // ------------------------------------------------------------------ вход / выход

    private void joinGame(Player p) {
        if (players.containsKey(p.getUniqueId())) { msg(p, "&cВы уже в игре."); return; }
        if (!arenaReady()) { msg(p, "&cАрена ещё не настроена. Сообщите администратору."); return; }
        if (state == State.IN_GAME || state == State.ENDING) { msg(p, "&cИгра уже идёт. Попробуйте позже."); return; }
        if (players.size() >= maxPlayers()) { msg(p, "&cАрена заполнена."); return; }

        SP g = new SP(p.getUniqueId());
        g.savedContents = p.getInventory().getContents();
        g.savedMode = p.getGameMode();
        g.savedLoc = p.getLocation();
        players.put(p.getUniqueId(), g);

        clearInv(p);
        resetPlayerState(p);
        p.setGameMode(GameMode.ADVENTURE);
        p.teleport(de(lobbyLoc));
        giveLobbyItems(p);
        g.board = Bukkit.getScoreboardManager().getNewScoreboard();
        p.setScoreboard(g.board);

        broadcast("&b" + p.getName() + " &fприсоединился &7(" + players.size() + "/" + maxPlayers() + ")");
        sound(p, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f);
        checkCountdown();
        updateBoards();
    }

    private void giveLobbyItems(Player p) {
        p.getInventory().setItem(0, named(Material.NETHER_STAR, color("&b&lВыбор набора &7(ПКМ)"), null));
        p.getInventory().setItem(8, named(Material.BARRIER, color("&cПокинуть игру"), null));
    }

    private void leaveGame(Player p, boolean quitting) {
        SP g = players.get(p.getUniqueId());
        if (g == null) return;

        boolean wasAlive = state == State.IN_GAME && g.island >= 0 && !g.spectating;
        if (wasAlive) {
            broadcast("&b" + p.getName() + " &fвышел из игры.");
            Location dl = p.getLocation();
            for (ItemStack it : p.getInventory().getContents()) {
                if (it != null && it.getType() != Material.AIR) dl.getWorld().dropItemNaturally(dl, it);
            }
            g.spectating = true;
        } else if (state == State.WAITING || state == State.STARTING) {
            broadcast("&b" + p.getName() + " &fпокинул игру &7(" + (players.size() - 1) + "/" + maxPlayers() + ")");
        }

        players.remove(p.getUniqueId());
        restorePlayer(p, g);

        if (state == State.WAITING || state == State.STARTING) checkCountdown();
        else if (state == State.IN_GAME) checkWin();
        updateBoards();
    }

    private void restorePlayer(Player p, SP g) {
        for (PotionEffect pe : new ArrayList<>(p.getActivePotionEffects())) p.removePotionEffect(pe.getType());
        p.setGameMode(g.savedMode == null ? GameMode.SURVIVAL : g.savedMode);
        clearInv(p);
        if (g.savedContents != null) p.getInventory().setContents(g.savedContents);
        resetPlayerState(p);
        p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        Location back = de(mainLobbyLoc);
        if (back == null) back = g.savedLoc;
        if (back != null) p.teleport(back);
    }

    // ------------------------------------------------------------------ таймер лобби

    private void checkCountdown() {
        int n = players.size();
        int max = maxPlayers();
        int min = Math.max(2, getConfig().getInt("min-players", 2));
        int full = getConfig().getInt("countdown-full", 10);
        int normal = getConfig().getInt("countdown", 60);

        if (state != State.WAITING && state != State.STARTING) return;

        if (max > 0 && n >= max) {
            if (state != State.STARTING) { state = State.STARTING; countdown = full; }
            else if (countdown > full) countdown = full;
            broadcast("&fВсе игроки в сборе! Старт через &b" + countdown + " &fсек.");
        } else if (n >= min) {
            if (state == State.WAITING) {
                state = State.STARTING;
                countdown = normal;
                broadcast("&fИгроков достаточно. Старт через &b" + countdown + " &fсек.");
            }
        } else if (state == State.STARTING) {
            state = State.WAITING;
            broadcast("&cНедостаточно игроков. Таймер остановлен.");
        }
    }

    private void secondTick() {
        switch (state) {
            case WAITING:
                break;
            case STARTING:
                countdown--;
                if (countdown <= 0) {
                    startGame();
                } else if (countdown == 30 || countdown == 20 || countdown == 10 || countdown <= 5) {
                    broadcast("&fСтарт через &b" + countdown + " &fсек.");
                    for (UUID id : players.keySet()) {
                        Player p = Bukkit.getPlayer(id);
                        if (p == null) continue;
                        sound(p, Sound.BLOCK_NOTE_BLOCK_PLING, 1.5f);
                        if (countdown <= 5) p.sendTitle(color("&b&l" + countdown), color("&fПриготовьтесь"), 0, 20, 5);
                    }
                }
                break;
            case IN_GAME:
                if (!released) {
                    cageLeft--;
                    if (cageLeft <= 0) {
                        releaseCages();
                    } else if (cageLeft <= 5) {
                        for (UUID id : players.keySet()) {
                            Player p = Bukkit.getPlayer(id);
                            if (p == null) continue;
                            sound(p, Sound.BLOCK_NOTE_BLOCK_PLING, 1.5f);
                            p.sendTitle(color("&b&l" + cageLeft), color("&fКлетки откроются"), 0, 20, 5);
                        }
                    }
                } else {
                    gameSeconds++;
                    checkRefill();
                }
                break;
            case ENDING:
                countdown--;
                Player w = winnerId == null ? null : Bukkit.getPlayer(winnerId);
                if (w != null && countdown > 0) fireworkAt(w.getLocation());
                if (countdown <= 0) resetGame();
                break;
            default:
                break;
        }
        if (state == State.WAITING || state == State.STARTING) {
            Location lb = de(lobbyLoc);
            if (lb != null) {
                for (UUID id : players.keySet()) {
                    Player p = Bukkit.getPlayer(id);
                    if (p != null && p.getWorld().equals(lb.getWorld()) && p.getLocation().getY() < lb.getY() - 30) p.teleport(lb);
                }
            }
        }
        updateBoards();
    }

    private void fireworkAt(Location l) {
        try {
            Firework fw = l.getWorld().spawn(l, Firework.class);
            FireworkMeta fm = fw.getFireworkMeta();
            fm.addEffect(FireworkEffect.builder().withColor(Color.AQUA, Color.WHITE).withFade(Color.BLUE)
                    .with(FireworkEffect.Type.BALL_LARGE).trail(true).build());
            fm.setPower(0);
            fw.setFireworkMeta(fm);
            fw.detonate();
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ старт игры

    private void startGame() {
        islands.clear();
        islands.addAll(readySpawns());
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < islands.size(); i++) order.add(i);
        Collections.shuffle(order, rnd);

        restoreBlocks();
        clearArenaEntities();
        gameSeconds = 0;
        tick = 0;
        refillsDone = 0;
        released = false;
        winnerId = null;
        cageLeft = Math.max(3, getConfig().getInt("cage-delay", 10));
        state = State.IN_GAME;

        int i = 0;
        for (UUID id : new ArrayList<>(players.keySet())) {
            Player p = Bukkit.getPlayer(id);
            SP g = players.get(id);
            if (p == null || g == null || i >= order.size()) continue;
            g.island = order.get(i++);
            g.spectating = false;
            g.kills = 0;
            g.lastDamager = null;

            Location sp = islands.get(g.island).clone();
            sp.setX(sp.getBlockX() + 0.5);
            sp.setZ(sp.getBlockZ() + 0.5);
            buildCage(sp);

            clearInv(p);
            resetPlayerState(p);
            p.setGameMode(GameMode.SURVIVAL);
            p.teleport(sp);
            giveKit(p);
            Kit k = kits.get(kitOf(id));
            p.sendTitle(color("&b&lSKYWARS"), color("&fКлетки откроются через &b" + cageLeft + " &fсек."), 5, 50, 10);
            sound(p, Sound.ENTITY_ENDER_DRAGON_GROWL, 1f);
            p.sendMessage(color("&b&m                                        "));
            p.sendMessage(color("&b&lAnyWay SkyWars"));
            p.sendMessage(color("&fОбыщите сундуки и останьтесь последним!"));
            if (k != null) p.sendMessage(color("&fВаш набор: " + k.name));
            p.sendMessage(color("&b&m                                        "));
        }

        fillAllChests();
        updateBoards();
    }

    private void buildCage(Location sp) {
        World w = sp.getWorld();
        Material m = Material.matchMaterial(getConfig().getString("cage-block", "LIGHT_BLUE_STAINED_GLASS"));
        if (m == null) m = Material.GLASS;
        int bx = sp.getBlockX(), by = sp.getBlockY(), bz = sp.getBlockZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = 0; dy <= 3; dy++) {
                    boolean wall = (Math.abs(dx) == 1 || Math.abs(dz) == 1) && dy <= 2;
                    boolean roof = dy == 3;
                    if (!wall && !roof) continue;
                    Block b = w.getBlockAt(bx + dx, by + dy, bz + dz);
                    if (b.getType().isAir()) {
                        b.setType(m, false);
                        cageBlocks.add(key(b));
                    }
                }
            }
        }
    }

    private void removeCages() {
        for (BKey k : cageBlocks) {
            World w = Bukkit.getWorld(k.w());
            if (w != null) w.getBlockAt(k.x(), k.y(), k.z()).setType(Material.AIR, false);
        }
        cageBlocks.clear();
    }

    private void releaseCages() {
        removeCages();
        released = true;
        for (UUID id : players.keySet()) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            p.sendTitle(color("&a&lВПЕРЁД!"), color("&fОбыщите сундуки и сражайтесь"), 0, 40, 10);
            sound(p, Sound.ENTITY_PLAYER_LEVELUP, 1f);
        }
    }

    private void checkRefill() {
        if (refillsDone >= refillTimes.size()) return;
        if (gameSeconds < refillTimes.get(refillsDone)) return;
        refillsDone++;
        fillAllChests();
        broadcast("&e&lСундуки пополнены!");
        for (UUID id : players.keySet()) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            p.sendTitle("", color("&eСундуки пополнены"), 0, 30, 10);
            sound(p, Sound.BLOCK_CHEST_OPEN, 1f);
        }
    }

    private void clearArenaEntities() {
        World w = arenaWorld();
        if (w == null) return;
        for (Item it : w.getEntitiesByClass(Item.class)) it.remove();
        for (TNTPrimed t : w.getEntitiesByClass(TNTPrimed.class)) t.remove();
        for (Arrow a : w.getEntitiesByClass(Arrow.class)) a.remove();
        for (FallingBlock f : w.getEntitiesByClass(FallingBlock.class)) f.remove();
    }

    // ------------------------------------------------------------------ пустота

    private void fastTick() {
        animTick++;
        npcVisuals();
        if (state != State.IN_GAME) return;
        tick += STEP;
        if (released) checkVoid();
    }

    private void checkVoid() {
        double need = getConfig().getDouble("void-fall-distance", 10);
        for (UUID id : new ArrayList<>(players.keySet())) {
            SP g = players.get(id);
            Player p = Bukkit.getPlayer(id);
            if (g == null || p == null || g.island < 0 || g.spectating) continue;
            World w = p.getWorld();
            Location loc = p.getLocation();
            boolean kill = false;
            if (loc.getY() < w.getMinHeight() - 10) kill = true;
            else if (p.getFallDistance() >= need) {
                double dist = loc.getY() - w.getMinHeight() + 1;
                RayTraceResult r = w.rayTraceBlocks(loc, new Vector(0, -1, 0), dist, FluidCollisionMode.ALWAYS, true);
                if (r == null) kill = true;
            }
            if (kill) handleDeath(p, g, "void");
        }
    }

    // ------------------------------------------------------------------ смерть / победа

    private Player recentKiller(SP g) {
        if (g.lastDamager == null) return null;
        if (System.currentTimeMillis() - g.lastDamageTime > 10000) return null;
        SP kg = players.get(g.lastDamager);
        if (kg == null || kg.spectating) return null;
        return Bukkit.getPlayer(g.lastDamager);
    }

    private Location specPoint() {
        Location s = de(specLoc);
        if (s != null) return s;
        List<Location> l = islands.isEmpty() ? readySpawns() : islands;
        if (l.isEmpty()) return de(lobbyLoc);
        double x = 0, y = 0, z = 0;
        for (Location c : l) { x += c.getX(); y += c.getY(); z += c.getZ(); }
        return new Location(l.get(0).getWorld(), x / l.size(), y / l.size() + 20, z / l.size());
    }

    private void handleDeath(Player p, SP g, String cause) {
        if (state != State.IN_GAME || g.island < 0 || g.spectating) return;

        Player killer = recentKiller(g);
        String text;
        if (killer != null) {
            SP kg = players.get(killer.getUniqueId());
            if (kg != null) kg.kills++;
            sound(killer, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f);
            text = "&e" + p.getName() + " &fбыл убит игроком &c" + killer.getName();
        } else if (cause.equals("void")) {
            text = "&e" + p.getName() + " &fупал в пустоту";
        } else {
            text = "&e" + p.getName() + " &fпогиб";
        }

        if (!cause.equals("void")) {
            Location dl = p.getLocation();
            for (ItemStack it : p.getInventory().getContents()) {
                if (it != null && it.getType() != Material.AIR) dl.getWorld().dropItemNaturally(dl, it);
            }
            dl.getWorld().strikeLightningEffect(dl);
        }

        clearInv(p);
        resetPlayerState(p);
        g.lastDamager = null;
        g.spectating = true;
        p.setGameMode(GameMode.SPECTATOR);
        Location spec = specPoint();
        if (spec != null) p.teleport(spec);
        p.sendTitle(color("&c&lВы погибли"), color("&fВыйти из игры: &b/sw leave"), 5, 60, 10);
        sound(p, Sound.ENTITY_WITHER_SPAWN, 1f);

        int left = alive() ;
        broadcast(text + " &8| &7осталось: &b" + left);
        checkWin();
        updateBoards();
    }

    private void checkWin() {
        if (state != State.IN_GAME) return;
        List<SP> alive = new ArrayList<>();
        for (SP g : players.values()) if (g.island >= 0 && !g.spectating) alive.add(g);
        if (alive.size() > 1) return;
        endGame(alive.size() == 1 ? alive.get(0) : null);
    }

    private void endGame(SP winner) {
        state = State.ENDING;
        countdown = Math.max(3, getConfig().getInt("end-delay", 10));
        removeCages();
        Player wp = winner == null ? null : Bukkit.getPlayer(winner.id);
        winnerId = wp == null ? null : wp.getUniqueId();
        String winName = wp == null ? null : wp.getName();
        for (UUID id : players.keySet()) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            p.sendMessage(color("&b&m                                        "));
            p.sendMessage(color("&b&lПОБЕДИТЕЛЬ: &f" + (winName == null ? "никто" : winName)));
            if (winner != null) p.sendMessage(color("&fУбийств: &b" + winner.kills));
            p.sendMessage(color("&fСпасибо за игру на &b" + getConfig().getString("server-name", "AnyWay") + "&f!"));
            p.sendMessage(color("&b&m                                        "));
            if (winName != null && p.getName().equals(winName)) {
                p.sendTitle(color("&b&lПОБЕДА!"), color("&fВы победили в SkyWars"), 5, 80, 20);
                sound(p, Sound.ENTITY_PLAYER_LEVELUP, 1f);
            } else {
                p.sendTitle(color("&b&l" + (winName == null ? "Ничья" : winName)), color("&fпобедил в SkyWars"), 5, 80, 20);
            }
        }
        if (winName != null) Bukkit.broadcastMessage(color(PREFIX + "&b" + winName + " &fпобедил в SkyWars!"));
        updateBoards();
    }

    private void restoreBlocks() {
        for (BlockState bs : changed.values()) {
            try { bs.update(true, false); } catch (Exception ignored) { }
        }
        changed.clear();
    }

    private void resetGame() {
        removeCages();
        restoreBlocks();
        clearArenaEntities();
        for (UUID id : new ArrayList<>(players.keySet())) {
            SP g = players.get(id);
            Player p = Bukkit.getPlayer(id);
            if (p != null && g != null) restorePlayer(p, g);
        }
        players.clear();
        islands.clear();
        state = State.WAITING;
        countdown = 0;
        gameSeconds = 0;
        released = false;
        winnerId = null;
        updateBoards();
    }

    // ------------------------------------------------------------------ НПС: оформление

    private Villager spawnNpc(Location l, String type, Villager.Profession prof) {
        Villager v = (Villager) l.getWorld().spawnEntity(l, EntityType.VILLAGER);
        v.setAI(false);
        v.setInvulnerable(true);
        v.setSilent(true);
        v.setCollidable(false);
        v.setPersistent(true);
        v.setRemoveWhenFarAway(false);
        v.setProfession(prof);
        v.setVillagerType(Villager.Type.SNOW);
        v.setVillagerLevel(5);
        v.setCustomNameVisible(false);
        v.getPersistentDataContainer().set(npcKey, PersistentDataType.STRING, type);
        return v;
    }

    private String npcType(Entity e) {
        if (!(e instanceof Villager)) return null;
        return e.getPersistentDataContainer().get(npcKey, PersistentDataType.STRING);
    }

    private boolean isHolo(Entity e) {
        return e instanceof ArmorStand && e.getPersistentDataContainer().has(holoKey, PersistentDataType.STRING);
    }

    private List<String> npcLines(String type) {
        boolean alt = (animTick / 4) % 2 == 0;
        String cta = alt ? "&e&l" : "&6&l";
        List<String> l = new ArrayList<>();
        if (type.equals("join")) {
            l.add("&b&l✦ &f&lSKY&b&lWARS &b&l✦");
            l.add("&7Каждый сам за себя");
            if (state == State.IN_GAME || state == State.ENDING) {
                l.add("&c● &fИдёт игра &8| &f" + alive() + " &7в живых");
                l.add("&7Подождите окончания");
            } else {
                l.add("&a● &fОжидание &8| &f" + players.size() + "&7/&f" + Math.max(maxPlayers(), 1));
                l.add(cta + "▶ КЛИК, ЧТОБЫ ИГРАТЬ ◀");
            }
        } else {
            l.add("&d&l✦ НАБОРЫ ✦");
            l.add("&7Выберите стартовый набор");
            l.add(cta + "▶ НАЖМИТЕ ◀");
        }
        return l;
    }

    private void ensureHolo(Villager v, List<String> lines) {
        List<UUID> ids = holos.get(v.getUniqueId());
        boolean ok = ids != null && ids.size() == lines.size();
        if (ok) {
            for (UUID s : ids) {
                Entity st = Bukkit.getEntity(s);
                if (st == null || !st.isValid()) { ok = false; break; }
            }
        }
        if (!ok) {
            removeHolo(v.getUniqueId());
            ids = new ArrayList<>();
            Location base = v.getLocation().add(0, 2.05, 0);
            for (int i = 0; i < lines.size(); i++) {
                Location l = base.clone().add(0, (lines.size() - 1 - i) * 0.27, 0);
                ArmorStand as = (ArmorStand) l.getWorld().spawnEntity(l, EntityType.ARMOR_STAND);
                as.setVisible(false);
                as.setGravity(false);
                as.setMarker(true);
                as.setSmall(true);
                as.setBasePlate(false);
                as.setArms(false);
                as.setInvulnerable(true);
                as.setSilent(true);
                as.setCollidable(false);
                as.setPersistent(false);
                as.setCustomNameVisible(true);
                as.setCustomName(color(lines.get(i)));
                as.getPersistentDataContainer().set(holoKey, PersistentDataType.STRING, v.getUniqueId().toString());
                ids.add(as.getUniqueId());
            }
            holos.put(v.getUniqueId(), ids);
        } else {
            for (int i = 0; i < lines.size(); i++) {
                Entity st = Bukkit.getEntity(ids.get(i));
                String nm = color(lines.get(i));
                if (st != null && !nm.equals(st.getCustomName())) st.setCustomName(nm);
            }
        }
    }

    private void removeHolo(UUID npc) {
        List<UUID> ids = holos.remove(npc);
        if (ids == null) return;
        for (UUID s : ids) {
            Entity e = Bukkit.getEntity(s);
            if (e != null) e.remove();
        }
    }

    private void cleanHolos() {
        for (World w : Bukkit.getWorlds()) {
            for (ArmorStand a : w.getEntitiesByClass(ArmorStand.class)) {
                if (a.getPersistentDataContainer().has(holoKey, PersistentDataType.STRING)) a.remove();
            }
        }
        holos.clear();
    }

    private void npcVisuals() {
        for (UUID id : new ArrayList<>(joinNpcs)) npcVisual(id, "join");
        for (UUID id : new ArrayList<>(kitNpcs)) npcVisual(id, "kit");
    }

    private void npcVisual(UUID id, String type) {
        Entity e = Bukkit.getEntity(id);
        if (!(e instanceof Villager v) || !v.isValid()) return;
        ensureHolo(v, npcLines(type));

        World w = v.getWorld();
        Location loc = v.getLocation();
        Player nearest = null;
        double nd = 36; // 6 блоков
        boolean anyNear = false;
        for (Player pl : w.getPlayers()) {
            double d = pl.getLocation().distanceSquared(loc);
            if (d < 576) anyNear = true;
            if (d < nd) { nd = d; nearest = pl; }
        }
        if (!anyNear) return;

        if (getConfig().getBoolean("npc.particles", true)) {
            double a = animTick * 0.45;
            double y = 0.2 + ((animTick % 20) / 20.0) * 1.8;
            if (type.equals("join")) {
                for (int k = 0; k < 2; k++) {
                    double ang = a + k * Math.PI;
                    w.spawnParticle(joinParticle, loc.getX() + Math.cos(ang) * 0.75, loc.getY() + y, loc.getZ() + Math.sin(ang) * 0.75, 1, 0, 0, 0, 0);
                }
            } else {
                w.spawnParticle(kitParticle, loc.getX(), loc.getY() + 1.2, loc.getZ(), 3, 0.6, 0.6, 0.6, 0.4);
            }
        }

        if (nearest != null && getConfig().getBoolean("npc.look-at-players", true)) {
            Vector dir = nearest.getEyeLocation().toVector().subtract(loc.clone().add(0, 1.6, 0).toVector());
            Location nl = loc.clone();
            nl.setDirection(dir);
            if (nl.getPitch() > 25f) nl.setPitch(25f);
            if (nl.getPitch() < -25f) nl.setPitch(-25f);
            double diff = Math.abs(((nl.getYaw() - loc.getYaw() + 540) % 360) - 180);
            if (diff > 8) v.teleport(nl);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteractNpc(PlayerInteractEntityEvent e) {
        String type = npcType(e.getRightClicked());
        if (type == null) return;
        e.setCancelled(true);
        if (e.getHand() != EquipmentSlot.HAND) return;
        Player p = e.getPlayer();
        SP g = players.get(p.getUniqueId());
        if (type.equals("join")) {
            joinGame(p);
        } else if (type.equals("kit")) {
            if (g != null && (state == State.IN_GAME || state == State.ENDING)) return;
            openKits(p);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onNpcDamage(EntityDamageEvent e) {
        if (npcType(e.getEntity()) != null || isHolo(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler
    public void onTransform(EntityTransformEvent e) {
        if (npcType(e.getEntity()) != null) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ меню наборов

    private void openKits(Player p) {
        Menu m = new Menu();
        m.inv = Bukkit.createInventory(m, 36, color("&3&lНаборы"));
        fillKitMenu(m, p);
        p.openInventory(m.inv);
        sound(p, Sound.UI_BUTTON_CLICK, 1.2f);
    }

    private void fillKitMenu(Menu m, Player p) {
        m.map.clear();
        Inventory inv = m.inv;
        ItemStack pane = named(Material.GRAY_STAINED_GLASS_PANE, " ", null);
        for (int i = 0; i < inv.getSize(); i++) inv.setItem(i, pane);
        String sel = kitOf(p.getUniqueId());
        Enchantment glow = Enchantment.getByKey(NamespacedKey.minecraft("unbreaking"));

        List<Kit> list = new ArrayList<>(kits.values());
        int n = Math.min(list.size(), 9);
        int start = 9 + (9 - n) / 2;
        for (int i = 0; i < n; i++) {
            Kit k = list.get(i);
            boolean on = k.key.equals(sel);
            List<String> lore = new ArrayList<>(k.desc);
            lore.add("");
            lore.add(color("&7Предметы:"));
            for (ItemStack it : k.items) lore.add(color("&8 • &f" + it.getAmount() + "x " + pretty(it.getType())));
            lore.add("");
            lore.add(color(on ? "&a✔ Выбран" : "&e▶ Нажмите, чтобы выбрать"));
            ItemStack icon = named(k.icon, k.name + (on ? color(" &a✔") : ""), lore);
            if (on && glow != null) {
                ItemMeta meta = icon.getItemMeta();
                if (meta != null) {
                    meta.addEnchant(glow, 1, true);
                    meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
                    icon.setItemMeta(meta);
                }
            }
            inv.setItem(start + i, icon);
            m.map.put(start + i, k.key);
        }
        inv.setItem(CLOSE_SLOT, named(Material.BARRIER, color("&cЗакрыть"), null));
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (e.getInventory().getHolder() instanceof Menu m) {
            e.setCancelled(true);
            if (!(e.getWhoClicked() instanceof Player p)) return;
            if (e.getClickedInventory() == null || e.getClickedInventory() != e.getInventory()) return;
            int slot = e.getRawSlot();
            if (slot == CLOSE_SLOT) { p.closeInventory(); return; }
            String key = m.map.get(slot);
            if (key == null) return;
            selectedKit.put(p.getUniqueId(), key);
            saveSelected();
            Kit k = kits.get(key);
            msg(p, "&fНабор выбран: " + (k == null ? key : k.name));
            sound(p, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.3f);
            fillKitMenu(m, p);
            return;
        }
        if (e.getWhoClicked() instanceof Player pl) {
            SP g = players.get(pl.getUniqueId());
            if (g != null && state != State.IN_GAME) e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof Menu) { e.setCancelled(true); return; }
        if (e.getWhoClicked() instanceof Player pl) {
            SP g = players.get(pl.getUniqueId());
            if (g != null && state != State.IN_GAME) e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------ блоки

    private boolean tracked(World w) {
        return state == State.IN_GAME && w != null && w.equals(arenaWorld());
    }

    private void record(Block b) {
        if (!tracked(b.getWorld())) return;
        changed.putIfAbsent(key(b), b.getState());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        SP g = players.get(e.getPlayer().getUniqueId());
        if (g == null) return;
        if (state != State.IN_GAME || !released || g.spectating || g.island < 0) { e.setCancelled(true); return; }
        if (cageBlocks.contains(key(e.getBlock()))) { e.setCancelled(true); return; }
        record(e.getBlock());
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        Player p = e.getPlayer();
        SP g = players.get(p.getUniqueId());
        if (g == null) return;
        if (state != State.IN_GAME || !released || g.spectating || g.island < 0) { e.setCancelled(true); return; }
        Block b = e.getBlockPlaced();
        if (b.getType() == Material.TNT) {
            e.setCancelled(true);
            EquipmentSlot hs = e.getHand();
            ItemStack hand = p.getInventory().getItem(hs);
            if (hand != null) {
                if (hand.getAmount() <= 1) p.getInventory().setItem(hs, null);
                else { hand.setAmount(hand.getAmount() - 1); p.getInventory().setItem(hs, hand); }
            }
            TNTPrimed t = b.getWorld().spawn(b.getLocation().add(0.5, 0, 0.5), TNTPrimed.class);
            t.setFuseTicks(50);
            t.setSource(p);
            return;
        }
        if (tracked(b.getWorld())) changed.putIfAbsent(key(b), e.getBlockReplacedState());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        SP g = players.get(e.getPlayer().getUniqueId());
        if (g == null) return;
        if (state != State.IN_GAME || !released || g.spectating || g.island < 0) { e.setCancelled(true); return; }
        record(e.getBlockClicked().getRelative(e.getBlockFace()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) {
        SP g = players.get(e.getPlayer().getUniqueId());
        if (g == null) return;
        if (state != State.IN_GAME || !released || g.spectating || g.island < 0) { e.setCancelled(true); return; }
        record(e.getBlockClicked());
    }

    @EventHandler(ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        if (!tracked(e.getBlock().getWorld())) return;
        record(e.getToBlock());
    }

    @EventHandler(ignoreCancelled = true)
    public void onForm(BlockFormEvent e) {
        if (!tracked(e.getBlock().getWorld())) return;
        record(e.getBlock());
    }

    @EventHandler(ignoreCancelled = true)
    public void onFall(EntityChangeBlockEvent e) {
        if (!tracked(e.getBlock().getWorld())) return;
        record(e.getBlock());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) {
        if (tracked(e.getBlock().getWorld())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onIgnite(BlockIgniteEvent e) {
        if (!tracked(e.getBlock().getWorld())) return;
        if (e.getCause() == BlockIgniteEvent.IgniteCause.FLINT_AND_STEEL) record(e.getBlock());
        else e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        if (tracked(e.getBlock().getWorld())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        if (tracked(e.getBlock().getWorld())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        if (!tracked(e.getLocation().getWorld())) return;
        e.blockList().removeIf(b -> cageBlocks.contains(key(b)));
        for (Block b : e.blockList()) record(b);
    }

    // ------------------------------------------------------------------ урон, смерть и прочее

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player)) return;
        Player p = (Player) e.getEntity();
        SP g = players.get(p.getUniqueId());
        if (g == null) return;
        if (state != State.IN_GAME || !released || g.island < 0 || g.spectating) { e.setCancelled(true); return; }
        long now = System.currentTimeMillis();

        if (e instanceof EntityDamageByEntityEvent) {
            Entity d = ((EntityDamageByEntityEvent) e).getDamager();
            Player attacker = null;
            if (d instanceof Player) attacker = (Player) d;
            else if (d instanceof Projectile && ((Projectile) d).getShooter() instanceof Player) attacker = (Player) ((Projectile) d).getShooter();
            else if (d instanceof TNTPrimed && ((TNTPrimed) d).getSource() instanceof Player) attacker = (Player) ((TNTPrimed) d).getSource();
            if (attacker != null && !attacker.equals(p)) {
                SP ag = players.get(attacker.getUniqueId());
                if (ag == null || ag.spectating) { e.setCancelled(true); return; }
                g.lastDamager = attacker.getUniqueId();
                g.lastDamageTime = now;
            }
        }

        if (e.getCause() == EntityDamageEvent.DamageCause.VOID || e.getFinalDamage() >= p.getHealth()) {
            e.setCancelled(true);
            handleDeath(p, g, e.getCause() == EntityDamageEvent.DamageCause.VOID ? "void" : "other");
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        SP g = players.get(p.getUniqueId());
        if (g == null) return;
        e.getDrops().clear();
        e.setDeathMessage(null);
        e.setKeepInventory(false);
        e.setDroppedExp(0);
        Bukkit.getScheduler().runTask(this, () -> {
            p.spigot().respawn();
            if (state == State.IN_GAME) handleDeath(p, g, "other");
            else {
                Location lb = de(lobbyLoc);
                if (lb != null) p.teleport(lb);
            }
        });
    }

    @EventHandler
    public void onFood(FoodLevelChangeEvent e) {
        if (e.getEntity() instanceof Player && players.containsKey(e.getEntity().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler
    public void onPickup(EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player)) return;
        SP g = players.get(e.getEntity().getUniqueId());
        if (g == null) return;
        if (state != State.IN_GAME || g.spectating) e.setCancelled(true);
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent e) {
        SP g = players.get(e.getPlayer().getUniqueId());
        if (g == null) return;
        if (state != State.IN_GAME || g.spectating) e.setCancelled(true);
    }

    @EventHandler
    public void onSpawn(CreatureSpawnEvent e) {
        if (e.getSpawnReason() == CreatureSpawnEvent.SpawnReason.NATURAL && e.getLocation().getWorld() == arenaWorld()) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        SP g = players.get(p.getUniqueId());
        if (g == null) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (state == State.WAITING || state == State.STARTING) {
            e.setCancelled(true);
            ItemStack it = e.getItem();
            if (it == null) return;
            if (it.getType() == Material.BARRIER) leaveGame(p, false);
            else if (it.getType() == Material.NETHER_STAR) openKits(p);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        leaveGame(e.getPlayer(), true);
    }

    // ------------------------------------------------------------------ скорборд

    private void updateBoards() {
        for (UUID id : new ArrayList<>(players.keySet())) {
            SP g = players.get(id);
            Player p = Bukkit.getPlayer(id);
            if (g == null || p == null) continue;
            if (g.board == null) {
                g.board = Bukkit.getScoreboardManager().getNewScoreboard();
                p.setScoreboard(g.board);
            }
            drawBoard(p, g);
        }
    }

    @SuppressWarnings("deprecation")
    private void drawBoard(Player p, SP g) {
        Scoreboard sb = g.board;
        Objective obj = sb.getObjective("asw");
        String title = "&b&l" + getConfig().getString("server-name", "AnyWay").toUpperCase(Locale.ROOT) + " &f&lSKYWARS";
        if (obj == null) {
            obj = sb.registerNewObjective("asw", "dummy", color(title));
            obj.setDisplaySlot(DisplaySlot.SIDEBAR);
        }
        Kit k = kits.get(kitOf(p.getUniqueId()));
        List<String> lines = new ArrayList<>();
        lines.add("");
        if (state == State.IN_GAME || state == State.ENDING) {
            if (!released && state == State.IN_GAME) lines.add("&fКлетки: &b" + Math.max(cageLeft, 0) + " сек");
            else lines.add("&fВремя: &b" + fmtTime(gameSeconds));
            lines.add("&fЖивых: &b" + alive());
            lines.add("&fУбийств: &b" + g.kills);
            lines.add("");
            if (refillsDone < refillTimes.size() && state == State.IN_GAME && released) {
                lines.add("&fПополнение: &e" + fmtTime(Math.max(0, refillTimes.get(refillsDone) - gameSeconds)));
            } else {
                lines.add("&fПополнение: &7—");
            }
            if (k != null) lines.add("&fНабор: " + k.name);
        } else {
            lines.add("&fИгроков: &b" + players.size() + "&7/&b" + Math.max(maxPlayers(), 1));
            lines.add("");
            if (state == State.STARTING) lines.add("&fСтарт через: &b" + countdown + " сек");
            else lines.add("&fОжидание игроков...");
            lines.add("");
            if (k != null) lines.add("&fНабор: " + k.name);
            lines.add("&fРежим: &bСоло");
        }
        lines.add("");
        lines.add("&b&l" + getConfig().getString("server-name", "AnyWay"));

        for (String en : new ArrayList<>(sb.getEntries())) sb.resetScores(en);
        int score = lines.size();
        for (int i = 0; i < lines.size() && i < 15; i++) {
            String line = color(lines.get(i)) + ChatColor.COLOR_CHAR + Integer.toHexString(i);
            obj.getScore(line).setScore(score--);
        }
    }

    // ------------------------------------------------------------------ команды

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (a.length == 0) { help(sender); return true; }
        String sub = a[0].toLowerCase(Locale.ROOT);

        if (sub.equals("join") || sub.equals("leave")) {
            if (!(sender instanceof Player)) { sender.sendMessage("Только для игроков."); return true; }
            Player p = (Player) sender;
            if (sub.equals("join")) joinGame(p);
            else if (players.containsKey(p.getUniqueId())) leaveGame(p, false);
            else msg(p, "&cВы не в игре.");
            return true;
        }

        if (!sender.hasPermission("anyway.admin")) {
            sender.sendMessage(color(PREFIX + "&cНет прав."));
            return true;
        }

        switch (sub) {
            case "reload":
                loadAll();
                sender.sendMessage(color(PREFIX + "Перезагружено."));
                return true;
            case "status":
                status(sender);
                return true;
            case "forcestart":
                if (state == State.WAITING || state == State.STARTING) {
                    if (!arenaReady()) { sender.sendMessage(color(PREFIX + "&cАрена не настроена.")); return true; }
                    if (players.isEmpty()) { sender.sendMessage(color(PREFIX + "&cНет игроков в лобби.")); return true; }
                    startGame();
                } else sender.sendMessage(color(PREFIX + "&cИгра уже идёт."));
                return true;
            case "forcestop":
                if (state == State.IN_GAME || state == State.ENDING) {
                    resetGame();
                    sender.sendMessage(color(PREFIX + "Игра остановлена."));
                } else sender.sendMessage(color(PREFIX + "&cИгра не идёт."));
                return true;
            case "refill": {
                int n = fillAllChests();
                sender.sendMessage(color(PREFIX + "Сундуков заполнено: " + n));
                return true;
            }
            case "setlobby": case "setspec": case "setmainlobby": {
                if (!(sender instanceof Player)) { sender.sendMessage("Только для игроков."); return true; }
                Player p = (Player) sender;
                String s = ser(p.getLocation());
                if (sub.equals("setlobby")) lobbyLoc = s;
                else if (sub.equals("setspec")) specLoc = s;
                else mainLobbyLoc = s;
                saveArena();
                msg(p, "&aТочка сохранена.");
                return true;
            }
            case "spawn":
                return spawnCmd(sender, a);
            case "chest":
                return chestCmd(sender, a);
            case "npc":
                return npcCmd(sender, a);
            default:
                help(sender);
                return true;
        }
    }

    private boolean spawnCmd(CommandSender sender, String[] a) {
        if (a.length < 2) { help(sender); return true; }
        String op = a[1].toLowerCase(Locale.ROOT);
        if (op.equals("list")) {
            if (spawns.isEmpty()) { sender.sendMessage(color(PREFIX + "Островов нет.")); return true; }
            int i = 1;
            for (String s : spawns) {
                Location l = de(s);
                sender.sendMessage(color("&b" + (i++) + ". &f" + (l == null ? "&cмир не найден" : l.getWorld().getName() + " " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ())));
            }
            return true;
        }
        if (op.equals("clear")) {
            spawns.clear();
            saveArena();
            sender.sendMessage(color(PREFIX + "Все острова удалены."));
            return true;
        }
        if (!(sender instanceof Player)) { sender.sendMessage("Только для игроков."); return true; }
        Player p = (Player) sender;
        if (op.equals("add")) {
            Location l = p.getLocation();
            l.setX(l.getBlockX() + 0.5);
            l.setZ(l.getBlockZ() + 0.5);
            spawns.add(ser(l));
            saveArena();
            msg(p, "&aОстров #" + spawns.size() + " добавлен. Стойте на блоке острова: вокруг будет клетка.");
            return true;
        }
        if (op.equals("remove")) {
            String best = null;
            double bd = 16;
            for (String s : spawns) {
                Location l = de(s);
                if (l == null || !l.getWorld().equals(p.getWorld())) continue;
                double d = l.distanceSquared(p.getLocation());
                if (d <= bd) { bd = d; best = s; }
            }
            if (best == null) { msg(p, "&cРядом (до 4 блоков) нет острова."); return true; }
            spawns.remove(best);
            saveArena();
            msg(p, "&aОстров удалён.");
            return true;
        }
        help(sender);
        return true;
    }

    private boolean chestCmd(CommandSender sender, String[] a) {
        if (a.length < 2) { help(sender); return true; }
        String op = a[1].toLowerCase(Locale.ROOT);
        if (op.equals("list")) {
            sender.sendMessage(color(PREFIX + "Островных сундуков: &b" + islandChests.size() + " &fцентральных: &b" + midChests.size()));
            return true;
        }
        if (op.equals("clear")) {
            islandChests.clear();
            midChests.clear();
            saveArena();
            sender.sendMessage(color(PREFIX + "Все сундуки сброшены."));
            return true;
        }
        if (!(sender instanceof Player)) { sender.sendMessage("Только для игроков."); return true; }
        Player p = (Player) sender;

        if (op.equals("add") || op.equals("remove")) {
            Block b = p.getTargetBlockExact(6);
            if (b == null || !(b.getState() instanceof Container)) { msg(p, "&cНаведите курсор на сундук или бочку (до 6 блоков)."); return true; }
            String s = bser(b);
            if (op.equals("remove")) {
                boolean r = islandChests.remove(s) | midChests.remove(s);
                saveArena();
                msg(p, r ? "&aСундук убран из списка." : "&cЭтот сундук не был в списке.");
                return true;
            }
            if (a.length < 3 || !(a[2].equalsIgnoreCase("island") || a[2].equalsIgnoreCase("mid"))) { msg(p, "&cУкажите тип: island или mid"); return true; }
            islandChests.remove(s);
            midChests.remove(s);
            if (a[2].equalsIgnoreCase("island")) islandChests.add(s); else midChests.add(s);
            saveArena();
            msg(p, "&aСундук добавлен (" + a[2].toLowerCase(Locale.ROOT) + ").");
            return true;
        }

        if (op.equals("scan")) {
            List<Location> sp = readySpawns();
            if (sp.isEmpty()) { msg(p, "&cСначала добавьте острова: /sw spawn add"); return true; }
            int r = 100;
            if (a.length > 2) {
                try { r = Integer.parseInt(a[2]); } catch (NumberFormatException ex) { msg(p, "&cРадиус - число."); return true; }
            }
            r = Math.max(10, Math.min(r, 200));
            double islandR = getConfig().getDouble("island-radius", 14);
            World w = p.getWorld();
            Chunk pc = p.getLocation().getChunk();
            int cr = (r >> 4) + 1;
            int addedI = 0, addedM = 0;
            Location origin = p.getLocation();
            for (int cx = pc.getX() - cr; cx <= pc.getX() + cr; cx++) {
                for (int cz = pc.getZ() - cr; cz <= pc.getZ() + cr; cz++) {
                    Chunk ch = w.getChunkAt(cx, cz);
                    for (BlockState st : ch.getTileEntities()) {
                        if (!(st instanceof Chest) && !(st instanceof Barrel)) continue;
                        Location bl = st.getLocation();
                        if (bl.distanceSquared(origin) > (double) r * r) continue;
                        double nearest = Double.MAX_VALUE;
                        for (Location s : sp) {
                            if (!s.getWorld().equals(w)) continue;
                            nearest = Math.min(nearest, s.distance(bl));
                        }
                        String key = bser(st.getBlock());
                        if (islandChests.contains(key) || midChests.contains(key)) continue;
                        if (nearest <= islandR) { islandChests.add(key); addedI++; }
                        else { midChests.add(key); addedM++; }
                    }
                }
            }
            saveArena();
            msg(p, "&aНайдено: островных &b" + addedI + "&a, центральных &b" + addedM + "&a. Всего: &b" + (islandChests.size() + midChests.size()));
            return true;
        }
        help(sender);
        return true;
    }

    private boolean npcCmd(CommandSender sender, String[] a) {
        if (!(sender instanceof Player)) { sender.sendMessage("Только для игроков."); return true; }
        Player p = (Player) sender;
        if (a.length < 2) { help(sender); return true; }
        String op = a[1].toLowerCase(Locale.ROOT);
        if (op.equals("join") || op.equals("kit")) {
            Location l = p.getLocation();
            l.setYaw(l.getYaw() + 180f);
            l.setPitch(0f);
            Villager v;
            if (op.equals("join")) {
                v = spawnNpc(l, "join", Villager.Profession.CARTOGRAPHER);
                joinNpcs.add(v.getUniqueId());
            } else {
                v = spawnNpc(l, "kit", Villager.Profession.WEAPONSMITH);
                kitNpcs.add(v.getUniqueId());
            }
            saveArena();
            msg(p, op.equals("join") ? "&aНПС для входа в игру создан." : "&aНПС выбора наборов создан.");
            return true;
        }
        if (op.equals("remove")) {
            Villager best = null;
            double bd = 9;
            for (Entity e : p.getNearbyEntities(3, 3, 3)) {
                if (npcType(e) == null) continue;
                double d = e.getLocation().distanceSquared(p.getLocation());
                if (d <= bd) { bd = d; best = (Villager) e; }
            }
            if (best == null) { msg(p, "&cРядом (до 3 блоков) нет НПС."); return true; }
            joinNpcs.remove(best.getUniqueId());
            kitNpcs.remove(best.getUniqueId());
            removeHolo(best.getUniqueId());
            best.remove();
            saveArena();
            msg(p, "&aНПС удалён.");
            return true;
        }
        help(sender);
        return true;
    }

    private void status(CommandSender s) {
        s.sendMessage(color("&b&lAnyWay SkyWars &7- статус"));
        s.sendMessage(color("&fСостояние: &b" + state + " &7| игроков: &b" + players.size()));
        s.sendMessage(color("&fЛобби: " + mark(lobbyLoc) + " &7| Наблюдатели: " + (de(specLoc) != null ? "&aесть" : "&7не задано")
                + " &7| Возврат: " + (de(mainLobbyLoc) != null ? "&aесть" : "&7не задано")));
        s.sendMessage(color("&fОстровов: &b" + readySpawns().size() + " &7| сундуков: &b" + islandChests.size() + "&7+&b" + midChests.size()
                + " &7| наборов: &b" + kits.size()));
        s.sendMessage(color("&fНПС входа: &b" + joinNpcs.size() + " &7| НПС наборов: &b" + kitNpcs.size()));
    }

    private String mark(String loc) { return de(loc) != null ? "&a✔&7" : "&c✘&7"; }

    private void help(CommandSender s) {
        s.sendMessage(color("&b&lAnyWay SkyWars"));
        s.sendMessage(color("&b/sw join &f/ &b/sw leave &7- войти в игру / выйти"));
        if (!s.hasPermission("anyway.admin")) return;
        s.sendMessage(color("&b/sw setlobby &7- лобби ожидания"));
        s.sendMessage(color("&b/sw setspec &7- точка наблюдателей (по желанию)"));
        s.sendMessage(color("&b/sw setmainlobby &7- куда вернуть игроков после игры (по желанию)"));
        s.sendMessage(color("&b/sw spawn add|remove|list|clear &7- острова (встаньте на блок острова)"));
        s.sendMessage(color("&b/sw chest add <island|mid> &7- сундук под курсором, &b/sw chest remove"));
        s.sendMessage(color("&b/sw chest scan [радиус] &7- найти все сундуки вокруг, &b/sw chest list|clear"));
        s.sendMessage(color("&b/sw npc join|kit|remove &7- НПС входа / наборов / удалить"));
        s.sendMessage(color("&b/sw status | forcestart | forcestop | refill | reload"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] a) {
        List<String> out = new ArrayList<>();
        List<String> opts = new ArrayList<>();
        if (a.length == 1) {
            opts.add("join"); opts.add("leave");
            if (sender.hasPermission("anyway.admin")) {
                for (String s : new String[]{"setlobby", "setspec", "setmainlobby", "spawn", "chest", "npc",
                        "status", "forcestart", "forcestop", "refill", "reload"}) opts.add(s);
            }
        } else if (!sender.hasPermission("anyway.admin")) {
            return out;
        } else if (a.length == 2 && a[0].equalsIgnoreCase("spawn")) {
            opts.add("add"); opts.add("remove"); opts.add("list"); opts.add("clear");
        } else if (a.length == 2 && a[0].equalsIgnoreCase("chest")) {
            opts.add("add"); opts.add("remove"); opts.add("scan"); opts.add("list"); opts.add("clear");
        } else if (a.length == 3 && a[0].equalsIgnoreCase("chest") && a[1].equalsIgnoreCase("add")) {
            opts.add("island"); opts.add("mid");
        } else if (a.length == 2 && a[0].equalsIgnoreCase("npc")) {
            opts.add("join"); opts.add("kit"); opts.add("remove");
        }
        String last = a[a.length - 1].toLowerCase(Locale.ROOT);
        for (String s : opts) if (s.startsWith(last)) out.add(s);
        return out;
    }
}
