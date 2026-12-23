package pl.kelnerzy;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

@SuppressWarnings("deprecation")
public class KelnerzyPlugin extends JavaPlugin implements Listener, CommandExecutor {

    private static class Waiter {
        final Mob mob;
        final String route;
        int idx;
        long pauseUntil;
        int stuck;

        Waiter(Mob mob, String route) {
            this.mob = mob;
            this.route = route;
        }
    }

    private NamespacedKey key;
    private final Map<String, List<Location>> routes = new HashMap<>();
    private final Map<UUID, Waiter> waiters = new HashMap<>();
    private final Map<UUID, Long> clickCooldown = new HashMap<>();
    private final Random random = new Random();
    private File routesFile;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        key = new NamespacedKey(this, "kelner");
        routesFile = new File(getDataFolder(), "routes.yml");
        loadRoutes();
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("kelner").setExecutor(this);

        // kelnerzy, którzy już stoją w załadowanych chunkach
        for (World w : Bukkit.getWorlds()) {
            for (Entity e : w.getEntities()) {
                if (e instanceof Mob && isWaiter(e)) {
                    register((Mob) e);
                }
            }
        }
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 10L);
    }

    // ------------------------------------------------------------- trasy

    private void loadRoutes() {
        routes.clear();
        if (!routesFile.exists()) {
            return;
        }
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(routesFile);
        ConfigurationSection sec = cfg.getConfigurationSection("routes");
        if (sec == null) {
            return;
        }
        for (String name : sec.getKeys(false)) {
            List<Location> list = new ArrayList<>();
            List<?> raw = sec.getList(name);
            if (raw != null) {
                for (Object o : raw) {
                    if (o instanceof Location) {
                        list.add((Location) o);
                    }
                }
            }
            routes.put(name, list);
        }
    }

    private void saveRoutes() {
        YamlConfiguration cfg = new YamlConfiguration();
        for (Map.Entry<String, List<Location>> en : routes.entrySet()) {
            cfg.set("routes." + en.getKey(), en.getValue());
        }
        try {
            getDataFolder().mkdirs();
            cfg.save(routesFile);
        } catch (IOException ex) {
            getLogger().warning("Nie udało się zapisać routes.yml: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------ kelnerzy

    private boolean isWaiter(Entity e) {
        return e.getPersistentDataContainer().has(key, PersistentDataType.STRING);
    }

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private ItemStack leather(Material mat, Color color) {
        ItemStack it = new ItemStack(mat);
        LeatherArmorMeta m = (LeatherArmorMeta) it.getItemMeta();
        m.setColor(color);
        m.setUnbreakable(true);
        it.setItemMeta(m);
        return it;
    }

    private ItemStack head() {
        String skin = getConfig().getString("skin", "");
        if (skin == null || skin.trim().isEmpty()) {
            return leather(Material.LEATHER_HELMET, Color.fromRGB(25, 25, 25));
        }
        ItemStack it = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta m = (SkullMeta) it.getItemMeta();
        m.setOwningPlayer(Bukkit.getOfflinePlayer(skin.trim()));
        it.setItemMeta(m);
        return it;
    }

    private Zombie spawnWaiter(Location loc, String route, String name) {
        final String display = color(name);
        Zombie z = loc.getWorld().spawn(loc, Zombie.class, e -> {
            e.setBaby(false);
            e.setCanBreakDoors(false);
            e.setSilent(true);
            e.setInvulnerable(true);
            e.setCanPickupItems(false);
            e.setRemoveWhenFarAway(false);
            e.setPersistent(true);
            e.setCustomName(display);
            e.setCustomNameVisible(true);
            e.getPersistentDataContainer().set(key, PersistentDataType.STRING, route);

            EntityEquipment eq = e.getEquipment();
            eq.setHelmet(head());
            eq.setChestplate(leather(Material.LEATHER_CHESTPLATE, Color.WHITE));
            eq.setLeggings(leather(Material.LEATHER_LEGGINGS, Color.fromRGB(25, 25, 25)));
            eq.setBoots(leather(Material.LEATHER_BOOTS, Color.fromRGB(25, 25, 25)));
            Material hand = Material.matchMaterial(getConfig().getString("main-hand", "BOWL"));
            if (hand != null) {
                eq.setItemInMainHand(new ItemStack(hand));
            }
            eq.setHelmetDropChance(0f);
            eq.setChestplateDropChance(0f);
            eq.setLeggingsDropChance(0f);
            eq.setBootsDropChance(0f);
            eq.setItemInMainHandDropChance(0f);
            eq.setItemInOffHandDropChance(0f);
        });
        register(z);
        return z;
    }

    private void register(Mob m) {
        String route = m.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if (route == null) {
            return;
        }
        Waiter w = new Waiter(m, route);
        w.idx = nearestIdx(m, route);
        waiters.put(m.getUniqueId(), w);
    }

    private int nearestIdx(Mob m, String route) {
        List<Location> list = routes.get(route);
        if (list == null || list.isEmpty()) {
            return 0;
        }
        int best = 0;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < list.size(); i++) {
            Location l = list.get(i);
            if (l.getWorld() == null || !l.getWorld().equals(m.getWorld())) {
                continue;
            }
            double d = l.distanceSquared(m.getLocation());
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private Player nearestPlayer(Mob m, double range) {
        Player best = null;
        double bestD = range * range;
        for (Player p : m.getWorld().getPlayers()) {
            double d = p.getLocation().distanceSquared(m.getLocation());
            if (d < bestD) {
                bestD = d;
                best = p;
            }
        }
        return best;
    }

    /** Co pół sekundy: idź do kolejnego punktu, przy punkcie postój, potem dalej. */
    private void tick() {
        long pauseMs = (long) (getConfig().getDouble("pause-seconds", 5) * 1000);
        double speed = getConfig().getDouble("speed", 0.8);
        long now = System.currentTimeMillis();

        Iterator<Waiter> it = waiters.values().iterator();
        while (it.hasNext()) {
            Waiter w = it.next();
            Mob m = w.mob;
            if (!m.isValid()) {
                it.remove();
                continue;
            }
            List<Location> r = routes.get(w.route);
            if (r == null || r.isEmpty()) {
                continue;
            }
            if (w.idx >= r.size()) {
                w.idx = 0;
            }
            Location target = r.get(w.idx);
            if (target.getWorld() == null) {
                continue;
            }

            if (now < w.pauseUntil) {
                Player near = nearestPlayer(m, 5);
                if (near != null) {
                    m.lookAt(near);
                }
                continue;
            }

            if (!target.getWorld().equals(m.getWorld())) {
                m.teleport(target);
                w.idx = (w.idx + 1) % r.size();
                continue;
            }

            double d = m.getLocation().distance(target);
            if (d < 1.6) {
                m.getPathfinder().stopPathfinding();
                w.pauseUntil = now + pauseMs;
                w.idx = (w.idx + 1) % r.size();
                w.stuck = 0;
                continue;
            }

            m.getPathfinder().moveTo(target, speed);
            w.stuck++;
            if (w.stuck > 60) { // ok. 30 s bez dotarcia: przenieś do punktu
                m.teleport(target);
                w.stuck = 0;
            }
        }
    }

    // ------------------------------------------------------------- zdarzenia

    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) {
            if (en instanceof Mob && isWaiter(en)) {
                register((Mob) en);
            }
        }
    }

    /** Kelner nigdy nie atakuje graczy. */
    @EventHandler
    public void onTarget(EntityTargetEvent e) {
        if (isWaiter(e.getEntity())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onInteract(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Entity clicked = e.getRightClicked();
        if (!(clicked instanceof Mob) || !isWaiter(clicked)) {
            return;
        }
        e.setCancelled(true);
        Player p = e.getPlayer();
        long now = System.currentTimeMillis();
        Long last = clickCooldown.get(p.getUniqueId());
        if (last != null && now - last < 2000) {
            return;
        }
        clickCooldown.put(p.getUniqueId(), now);
        List<String> msgs = getConfig().getStringList("messages");
        if (msgs.isEmpty()) {
            return;
        }
        String name = clicked.getCustomName() == null ? "Kelner" : clicked.getCustomName();
        p.sendMessage(name + ChatColor.GRAY + ": " + color(msgs.get(random.nextInt(msgs.size()))));
    }

    // -------------------------------------------------------------- komendy

    private void help(Player p) {
        p.sendMessage(color("&6&lKelnerzy &7- komendy:"));
        p.sendMessage(color("&e/kelner trasa nowa <nazwa> &7- nowa, pusta trasa"));
        p.sendMessage(color("&e/kelner trasa dodaj <nazwa> &7- dodaje punkt tam, gdzie stoisz"));
        p.sendMessage(color("&e/kelner trasa usun <nazwa> &7- usuwa trasę"));
        p.sendMessage(color("&e/kelner trasa lista &7- lista tras"));
        p.sendMessage(color("&e/kelner dodaj <trasa> [nazwa] &7- stawia kelnera na trasie"));
        p.sendMessage(color("&e/kelner usun &7- usuwa najbliższego kelnera (do 6 bloków)"));
        p.sendMessage(color("&e/kelner usunwszystkich &7- usuwa wszystkich kelnerów"));
        p.sendMessage(color("&e/kelner reload &7- przeładowuje config i trasy"));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!(sender instanceof Player)) {
            sender.sendMessage("Tylko dla graczy.");
            return true;
        }
        Player p = (Player) sender;
        if (!p.hasPermission("kelner.admin")) {
            p.sendMessage(color("&cBrak uprawnień."));
            return true;
        }
        if (a.length == 0) {
            help(p);
            return true;
        }

        switch (a[0].toLowerCase()) {
            case "trasa":
                handleRoute(p, a);
                break;
            case "dodaj":
                handleAdd(p, a);
                break;
            case "usun":
                handleRemoveNearest(p);
                break;
            case "usunwszystkich":
                int n = 0;
                for (Waiter w : new ArrayList<>(waiters.values())) {
                    w.mob.remove();
                    n++;
                }
                waiters.clear();
                p.sendMessage(color("&eUsunięto kelnerów: &f" + n));
                break;
            case "reload":
                reloadConfig();
                loadRoutes();
                p.sendMessage(color("&aPrzeładowano."));
                break;
            default:
                help(p);
        }
        return true;
    }

    private void handleRoute(Player p, String[] a) {
        if (a.length < 2) {
            help(p);
            return;
        }
        String sub = a[1].toLowerCase();
        if (sub.equals("lista")) {
            if (routes.isEmpty()) {
                p.sendMessage(color("&7Brak tras."));
            }
            for (Map.Entry<String, List<Location>> en : routes.entrySet()) {
                p.sendMessage(color("&e" + en.getKey() + " &7- punktów: &f" + en.getValue().size()));
            }
            return;
        }
        if (a.length < 3) {
            p.sendMessage(color("&cPodaj nazwę trasy."));
            return;
        }
        String name = a[2];
        switch (sub) {
            case "nowa":
                routes.put(name, new ArrayList<>());
                saveRoutes();
                p.sendMessage(color("&aUtworzono trasę &f" + name + "&a. Stawaj przy stolikach i wpisuj /kelner trasa dodaj " + name));
                break;
            case "dodaj":
                List<Location> list = routes.computeIfAbsent(name, k -> new ArrayList<>());
                list.add(p.getLocation());
                saveRoutes();
                p.sendMessage(color("&aDodano punkt nr &f" + list.size() + " &ado trasy &f" + name));
                break;
            case "usun":
                if (routes.remove(name) != null) {
                    saveRoutes();
                    p.sendMessage(color("&eUsunięto trasę &f" + name));
                } else {
                    p.sendMessage(color("&cNie ma takiej trasy."));
                }
                break;
            default:
                help(p);
        }
    }

    private void handleAdd(Player p, String[] a) {
        if (a.length < 2) {
            p.sendMessage(color("&cUżycie: /kelner dodaj <trasa> [nazwa]"));
            return;
        }
        List<Location> list = routes.get(a[1]);
        if (list == null || list.isEmpty()) {
            p.sendMessage(color("&cTrasa nie istnieje albo nie ma punktów."));
            return;
        }
        String name = getConfig().getString("display-name", "&f&lKelner");
        if (a.length > 2) {
            StringBuilder sb = new StringBuilder();
            for (int i = 2; i < a.length; i++) {
                sb.append(i > 2 ? " " : "").append(a[i]);
            }
            name = sb.toString();
        }
        spawnWaiter(list.get(0), a[1], name);
        p.sendMessage(color("&aKelner postawiony na trasie &f" + a[1]));
    }

    private void handleRemoveNearest(Player p) {
        Waiter best = null;
        double bestD = 36; // 6 bloków do kwadratu
        for (Waiter w : waiters.values()) {
            if (!w.mob.getWorld().equals(p.getWorld())) {
                continue;
            }
            double d = w.mob.getLocation().distanceSquared(p.getLocation());
            if (d < bestD) {
                bestD = d;
                best = w;
            }
        }
        if (best == null) {
            p.sendMessage(color("&cNie ma kelnera w promieniu 6 bloków."));
            return;
        }
        best.mob.remove();
        waiters.remove(best.mob.getUniqueId());
        p.sendMessage(color("&eUsunięto kelnera."));
    }
}
