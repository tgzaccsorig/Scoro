package ru.goodbadworld.board;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class GoodBadBoard extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final Set<UUID> disabled = new HashSet<>();

    // Vault
    private Object economy;
    private Method economyGetBalance;

    // PlaceholderAPI
    private Method papiSet;

    // RuClans (через reflection, чтобы не зависеть от его .jar при сборке)
    private Plugin ruPlugin;
    private Method ruManager;      // RuClans#manager()
    private Method ruGetClan;      // ClanManager#getClan(Player)
    private Method ruMaxMembers;   // ClanManager#maxMembers()
    private Method clanRoleOf;     // Clan#roleOf(UUID)
    private Field clanTag;
    private Field clanName;
    private Field clanCoins;
    private Field clanColor;
    private Field clanMembers;
    private Field roleTitle;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        hookIntegrations();
        getServer().getPluginManager().registerEvents(this, this);
        startTask();
        for (Player p : Bukkit.getOnlinePlayers()) {
            update(p);
        }
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        }
    }

    private void startTask() {
        Bukkit.getScheduler().cancelTasks(this);
        long interval = Math.max(1, getConfig().getLong("update-interval", 20));
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                update(p);
            }
        }, 20L, interval);
    }

    // ---------- подключение других плагинов ----------

    private void hookIntegrations() {
        economy = null;
        economyGetBalance = null;
        papiSet = null;
        ruPlugin = null;

        if (Bukkit.getPluginManager().getPlugin("Vault") != null) {
            try {
                Class<?> ecoClass = Class.forName("net.milkbowl.vault.economy.Economy");
                RegisteredServiceProvider<?> rsp = Bukkit.getServicesManager().getRegistration(ecoClass);
                if (rsp != null) {
                    economy = rsp.getProvider();
                    economyGetBalance = ecoClass.getMethod("getBalance", OfflinePlayer.class);
                    getLogger().info("Vault найден, деньги берутся из экономики.");
                }
            } catch (Throwable t) {
                getLogger().warning("Не удалось подключить Vault: " + t.getMessage());
            }
        }

        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                Class<?> papi = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
                papiSet = papi.getMethod("setPlaceholders", Player.class, String.class);
                getLogger().info("PlaceholderAPI найден.");
            } catch (Throwable t) {
                getLogger().warning("Не удалось подключить PlaceholderAPI: " + t.getMessage());
            }
        }

        Plugin ru = Bukkit.getPluginManager().getPlugin("RuClans");
        if (ru != null && ru.isEnabled()) {
            try {
                ClassLoader cl = ru.getClass().getClassLoader();
                Class<?> managerClass = Class.forName("ru.ruclans.ClanManager", true, cl);
                Class<?> clanClass = Class.forName("ru.ruclans.Clan", true, cl);
                Class<?> roleClass = Class.forName("ru.ruclans.Role", true, cl);

                ruManager = ru.getClass().getMethod("manager");
                ruGetClan = managerClass.getMethod("getClan", Player.class);
                ruMaxMembers = managerClass.getMethod("maxMembers");
                clanRoleOf = clanClass.getMethod("roleOf", UUID.class);
                clanTag = clanClass.getField("tag");
                clanName = clanClass.getField("name");
                clanCoins = clanClass.getField("coins");
                clanColor = clanClass.getField("color");
                clanMembers = clanClass.getField("members");
                roleTitle = roleClass.getField("title");

                ruPlugin = ru;
                getLogger().info("RuClans найден, кланы берутся из него.");
            } catch (Throwable t) {
                getLogger().warning("Не удалось подключить RuClans: " + t);
            }
        }
    }

    // ---------- события ----------

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        // небольшая задержка, чтобы Vault/кланы успели загрузить данные игрока
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (e.getPlayer().isOnline()) update(e.getPlayer());
        }, 10L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        e.getPlayer().setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
    }

    // ---------- scoreboard ----------

    private void update(Player player) {
        if (disabled.contains(player.getUniqueId())) {
            return;
        }

        List<String> lines = getConfig().getStringList("lines");
        if (lines.size() > 15) {
            lines = lines.subList(0, 15);
        }

        Scoreboard board = player.getScoreboard();
        Objective obj = board.getObjective("gbboard");

        // создаём личный scoreboard, если у игрока основной/чужой
        if (obj == null || board == Bukkit.getScoreboardManager().getMainScoreboard()) {
            board = Bukkit.getScoreboardManager().getNewScoreboard();
            obj = board.registerNewObjective("gbboard", Criteria.DUMMY, Component.text("gbboard"));
            obj.setDisplaySlot(DisplaySlot.SIDEBAR);
            player.setScoreboard(board);
        }

        obj.displayName(LEGACY.deserialize(getConfig().getString("title", "&e&lgoodbadworld")));

        Map<String, String> vars = buildVars(player);

        int size = lines.size();
        for (int i = 0; i < size; i++) {
            String entry = entryFor(i);
            Team team = board.getTeam("gbl" + i);
            if (team == null) {
                team = board.registerNewTeam("gbl" + i);
                team.addEntry(entry);
            }
            team.prefix(LEGACY.deserialize(render(player, lines.get(i), vars)));
            obj.getScore(entry).setScore(size - i);
        }

        // убрать лишние строки, если в конфиге их стало меньше
        for (int i = size; i < 15; i++) {
            Team team = board.getTeam("gbl" + i);
            if (team != null) {
                board.resetScores(entryFor(i));
                team.unregister();
            }
        }
    }

    /** Уникальная невидимая запись для каждой строки. */
    private String entryFor(int index) {
        return "\u00a7" + Integer.toHexString(index) + "\u00a7r";
    }

    private String render(Player p, String line, Map<String, String> vars) {
        String res = line;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            res = res.replace("{" + e.getKey() + "}", e.getValue());
        }
        // любые другие плейсхолдеры PlaceholderAPI прямо в строках конфига
        if (papiSet != null && res.indexOf('%') >= 0) {
            res = applyPapi(p, res);
        }
        return res;
    }

    /** Все переменные для одного игрока, считаются один раз за обновление. */
    private Map<String, String> buildVars(Player p) {
        Map<String, String> v = new HashMap<>();

        v.put("nick", p.getName());
        v.put("ping", formatPing(p.getPing()));
        v.put("money", getMoney(p));
        v.put("rank", getRank(p));

        // убийства / смерти (из статистики Minecraft)
        int kills = safeStat(p, Statistic.PLAYER_KILLS);
        int deaths = safeStat(p, Statistic.DEATHS);
        int mobs = safeStat(p, Statistic.MOB_KILLS);
        v.put("kills", String.valueOf(kills));
        v.put("deaths", String.valueOf(deaths));
        v.put("mobs", String.valueOf(mobs));
        double kd = deaths == 0 ? kills : (double) kills / deaths;
        v.put("kd", String.format(Locale.US, "%.2f", kd));

        // время в игре
        long ticks = safeStat(p, Statistic.PLAY_ONE_MINUTE);
        v.put("playtime", formatPlaytime(ticks / 20L));

        // сервер
        v.put("online", String.valueOf(Bukkit.getOnlinePlayers().size()));
        v.put("max", String.valueOf(Bukkit.getMaxPlayers()));
        v.put("tps", formatTps());

        // клан (RuClans)
        fillClan(p, v);

        return v;
    }

    private void fillClan(Player p, Map<String, String> v) {
        String none = getConfig().getString("no-clan", "&7Нет");
        String noCoins = getConfig().getString("no-clan-coins", "&7—");

        v.put("clan", none);
        v.put("clan_tag", none);
        v.put("clan_name", none);
        v.put("clan_coins", noCoins);
        v.put("clan_members", noCoins);
        v.put("clan_role", noCoins);

        if (ruPlugin == null) return;

        try {
            Object manager = ruManager.invoke(ruPlugin);
            Object clan = ruGetClan.invoke(manager, p);
            if (clan == null) return;

            String tag = String.valueOf(clanTag.get(clan));
            String name = String.valueOf(clanName.get(clan));
            long coins = clanCoins.getLong(clan);
            char color = clanColor.getChar(clan);
            Map<?, ?> members = (Map<?, ?>) clanMembers.get(clan);
            int max = (int) ruMaxMembers.invoke(manager);

            String c = "&" + color;
            v.put("clan", c + "[" + tag + "] " + name);
            v.put("clan_tag", c + "[" + tag + "]");
            v.put("clan_name", c + name);
            v.put("clan_coins", "&e" + formatNumber(coins));
            v.put("clan_members", "&f" + members.size() + "/" + max);

            Object role = clanRoleOf.invoke(clan, p.getUniqueId());
            if (role != null) {
                v.put("clan_role", "&f" + roleTitle.get(role));
            }
        } catch (Throwable t) {
            // клан не показываем, но scoreboard не ломаем
        }
    }

    private int safeStat(Player p, Statistic stat) {
        try {
            return p.getStatistic(stat);
        } catch (Throwable t) {
            return 0;
        }
    }

    private String formatPing(int ping) {
        String color = ping <= 80 ? "&a" : ping <= 150 ? "&e" : "&c";
        return color + ping + " мс";
    }

    private String formatTps() {
        try {
            double tps = Math.min(20.0, Bukkit.getTPS()[0]);
            String color = tps >= 19.0 ? "&a" : tps >= 15.0 ? "&e" : "&c";
            return color + String.format(Locale.US, "%.1f", tps);
        } catch (Throwable t) {
            return "&7?";
        }
    }

    private String formatPlaytime(long seconds) {
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long minutes = (seconds % 3600) / 60;
        if (days > 0) return days + "д " + hours + "ч";
        if (hours > 0) return hours + "ч " + minutes + "м";
        return minutes + "м";
    }

    private String getMoney(Player p) {
        if (economy != null && economyGetBalance != null) {
            try {
                double bal = (double) economyGetBalance.invoke(economy, p);
                return getConfig().getString("currency-symbol", "$") + formatNumber(bal);
            } catch (Throwable ignored) {
            }
        }
        String ph = getConfig().getString("money-placeholder", "");
        if (!ph.isEmpty() && papiSet != null) {
            String res = applyPapi(p, ph);
            if (!res.equals(ph)) return res;
        }
        return "0";
    }

    private String getRank(Player p) {
        String none = getConfig().getString("no-rank", "&7Игрок");
        String ph = getConfig().getString("rank-placeholder", "");
        if (ph.isEmpty() || papiSet == null) return none;
        String raw = applyPapi(p, ph).trim();
        if (raw.isEmpty() || raw.equals(ph)) return none;
        String pretty = getConfig().getString("rank-names." + raw.toLowerCase(Locale.ROOT));
        return pretty != null ? pretty : raw;
    }

    private String applyPapi(Player p, String text) {
        try {
            return (String) papiSet.invoke(null, p, text);
        } catch (Throwable t) {
            return text;
        }
    }

    private String formatNumber(double v) {
        if (v == Math.floor(v)) {
            return String.format(Locale.US, "%,d", (long) v).replace(',', ' ');
        }
        return String.format(Locale.US, "%,.2f", v).replace(',', ' ');
    }

    // ---------- команда ----------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "toggle";

        if (sub.equals("reload")) {
            if (!sender.hasPermission("goodbadboard.reload")) {
                sender.sendMessage(msg("no-permission"));
                return true;
            }
            reloadConfig();
            hookIntegrations();
            startTask();
            sender.sendMessage(msg("reloaded"));
            return true;
        }

        if (!(sender instanceof Player player)) {
            sender.sendMessage(getConfig().getString("messages.players-only", "Только для игроков."));
            return true;
        }

        if (disabled.remove(player.getUniqueId())) {
            update(player);
            player.sendMessage(msg("toggled-on"));
        } else {
            disabled.add(player.getUniqueId());
            player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
            player.sendMessage(msg("toggled-off"));
        }
        return true;
    }

    private Component msg(String key) {
        return LEGACY.deserialize(getConfig().getString("messages." + key, key));
    }
}
