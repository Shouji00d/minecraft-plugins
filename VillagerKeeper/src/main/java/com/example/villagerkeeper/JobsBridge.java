package com.example.villagerkeeper;

import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Jobs Reborn との連携。
 * - 村人との取引(VTRADE)で Jobs が払う報酬(お金・経験値・ポイント)に、その村人からの評判による倍率を掛ける
 * - 指定した職業の Jobs レベルに応じて、取引で村人・プレイヤーが得る経験値を増やす(LevelManager が使う)
 *
 * Jobs の jar をビルドに含めないよう、JobsPrePaymentEvent はリフレクションで扱う
 * (Jobs が入っていなければ何もしない)。
 */
final class JobsBridge implements Listener {

    private static final String EVENT_CLASS = "com.gamingmesh.jobs.api.JobsPrePaymentEvent";

    private final VillagerKeeperPlugin plugin;

    private boolean enabled;
    private boolean applyMoney, applyExp, applyPoints;
    private double good, neutral, bad;
    // Jobs レベルによるボーナス
    /** ボーナスに使う Jobs の職業(複数なら、その中で一番高いレベルを使う) */
    private List<String> bonusJobs = List.of();
    private double villagerPerLevel, playerPerLevel, villagerMax, playerMax;

    private boolean registered;
    private String status = "Jobs なし";

    private Method getPlayerManager, getJobsPlayer, getJobByName, getJobProgression, getLevel;
    private Method getActionType;
    private Method getPlayer, getActionInfo, getAmount, setAmount, getExp, setExp, getPoints, setPoints;

    JobsBridge(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
    }

    void load() {
        FileConfiguration c = plugin.getConfig();
        enabled = c.getBoolean("gossip.jobs.enabled", true);
        applyMoney = c.getBoolean("gossip.jobs.apply.money", true);
        applyExp = c.getBoolean("gossip.jobs.apply.exp", true);
        applyPoints = c.getBoolean("gossip.jobs.apply.points", true);
        good = Math.max(0, c.getDouble("gossip.jobs.multiplier.good", 1.5));
        neutral = Math.max(0, c.getDouble("gossip.jobs.multiplier.neutral", 1.0));
        bad = Math.max(0, c.getDouble("gossip.jobs.multiplier.bad", 0.5));
        List<String> names = new ArrayList<>();
        for (String n : c.getStringList("gossip.jobs.level-bonus.jobs")) {
            if (n != null && !n.isBlank()) names.add(n.trim());
        }
        String single = c.getString("gossip.jobs.level-bonus.job", "");   // 1 つだけ書く古い書き方
        if (single != null && !single.isBlank()) names.add(single.trim());
        bonusJobs = names;
        if (registered) checkJobNames();
        villagerPerLevel = Math.max(0, c.getDouble("gossip.jobs.level-bonus.villager-per-level", 0.01));
        playerPerLevel = Math.max(0, c.getDouble("gossip.jobs.level-bonus.player-per-level", 0.02));
        villagerMax = Math.max(1, c.getDouble("gossip.jobs.level-bonus.villager-max", 2.0));
        playerMax = Math.max(1, c.getDouble("gossip.jobs.level-bonus.player-max", 3.0));
    }

    /** Jobs が入っていればイベントを登録する(起動時に 1 回) */
    @SuppressWarnings("unchecked")
    void register() {
        if (registered) return;
        Plugin jobs = plugin.getServer().getPluginManager().getPlugin("Jobs");
        if (jobs == null || !jobs.isEnabled()) return;
        try {
            Class<? extends Event> type = (Class<? extends Event>) Class.forName(EVENT_CLASS, true,
                    jobs.getClass().getClassLoader());
            getPlayer = type.getMethod("getPlayer");
            getActionInfo = type.getMethod("getActionInfo");
            getActionType = getActionInfo.getReturnType().getMethod("getType");
            getAmount = type.getMethod("getAmount");
            setAmount = type.getMethod("setAmount", double.class);
            getPoints = type.getMethod("getPoints");
            setPoints = type.getMethod("setPoints", double.class);
            try {
                getExp = type.getMethod("getExp");
                setExp = type.getMethod("setExp", double.class);
            } catch (NoSuchMethodException ignored) {
                getExp = null;   // 古い Jobs には経験値の項目がない
                setExp = null;
            }
            plugin.getServer().getPluginManager().registerEvent(type, this, EventPriority.HIGH,
                    (listener, event) -> {
                        if (type.isInstance(event)) onPayment(event);
                    }, plugin, true);
            try {
                ClassLoader cl = jobs.getClass().getClassLoader();
                Class<?> jobsClass = Class.forName("com.gamingmesh.jobs.Jobs", true, cl);
                Class<?> jobClass = Class.forName("com.gamingmesh.jobs.container.Job", true, cl);
                getPlayerManager = jobsClass.getMethod("getPlayerManager");
                getJobByName = jobsClass.getMethod("getJob", String.class);
                getJobsPlayer = getPlayerManager.getReturnType().getMethod("getJobsPlayer", Player.class);
                getJobProgression = getJobsPlayer.getReturnType().getMethod("getJobProgression", jobClass);
                getLevel = getJobProgression.getReturnType().getMethod("getLevel");
            } catch (ReflectiveOperationException | LinkageError ex) {
                getLevel = null;
                plugin.getLogger().warning("Jobs のレベルを読めないため、Jobs レベルのボーナスは使えません: " + ex);
            }
            registered = true;
            checkJobNames();
            status = "Jobs " + jobs.getDescription().getVersion() + " と連携中";
        } catch (ReflectiveOperationException | LinkageError ex) {
            status = "Jobs の形式が想定と違うため連携していません(" + ex.getClass().getSimpleName() + ")";
            plugin.getLogger().warning("Jobs との連携を開始できませんでした: " + ex);
        }
    }

    String describe() {
        if (!registered) return status;
        if (!enabled) return status + "(gossip.jobs.enabled: false のため倍率なし)";
        String s = status + String.format(Locale.ROOT, "(取引の報酬 %.0f%%〜%.0f%%)", bad * 100, good * 100);
        if (levelBonusActive()) {
            s += String.format(Locale.ROOT, " / Jobs「%s」のレベルで経験値 +%.0f%%/Lv(村人, 最大 %.0f%%)・+%.0f%%/Lv(プレイヤー, 最大 %.0f%%)",
                    bonusJobs(), villagerPerLevel * 100, villagerMax * 100, playerPerLevel * 100, playerMax * 100);
        }
        return s;
    }

    /** Jobs に無い職業名を警告する */
    private void checkJobNames() {
        if (getJobByName == null) return;
        for (String name : bonusJobs) {
            try {
                if (getJobByName.invoke(null, name) == null) {
                    plugin.getLogger().warning("gossip.jobs.level-bonus.jobs: Jobs に「" + name
                            + "」という職業がありません(jobConfig.yml の職業名か表示名を書いてください)");
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 読めなければ警告しない
            }
        }
    }

    boolean levelBonusActive() {
        return enabled && registered && getLevel != null && !bonusJobs.isEmpty()
                && (villagerPerLevel > 0 || playerPerLevel > 0);
    }

    /** プレイヤーの、ボーナスに使う職業の Jobs レベルのうち一番高いもの(どれにも就いていなければ 0) */
    int jobLevel(Player player) {
        if (!levelBonusActive()) return 0;
        try {
            Object jp = getJobsPlayer.invoke(getPlayerManager.invoke(null), player);
            if (jp == null) return 0;
            int best = 0;
            for (String name : bonusJobs) {
                Object job = getJobByName.invoke(null, name);
                if (job == null) continue;
                Object prog = getJobProgression.invoke(jp, job);
                if (prog == null) continue;
                best = Math.max(best, (int) getLevel.invoke(prog));
            }
            return best;
        } catch (ReflectiveOperationException | RuntimeException ex) {
            return 0;
        }
    }

    /** Jobs レベルによる、村人が得る経験値の倍率(1.0 = ボーナスなし) */
    double villagerBonus(int jobLevel) {
        return Math.min(villagerMax, 1.0 + villagerPerLevel * jobLevel);
    }

    /** Jobs レベルによる、プレイヤーが得る経験値の倍率(1.0 = ボーナスなし) */
    double playerBonus(int jobLevel) {
        return Math.min(playerMax, 1.0 + playerPerLevel * jobLevel);
    }

    String bonusJobs() {
        return String.join("・", bonusJobs);
    }

    double multiplier(int score) {
        return plugin.gossip().multiplier(score, good, neutral, bad);
    }

    private void onPayment(Event event) {
        if (!enabled) return;
        try {
            Object info = getActionInfo.invoke(event);
            if (info == null) return;
            Object actionType = getActionType.invoke(info);
            if (actionType == null || !"VTRADE".equals(String.valueOf(actionType))) return;

            Object op = getPlayer.invoke(event);
            if (!(op instanceof OfflinePlayer offline) || !(offline.getPlayer() instanceof Player player)) return;
            Villager villager = tradingVillager(player);
            if (villager == null || plugin.npcs().isExternalNpc(villager)) return;

            double mul = multiplier(Rep.score(villager, player.getUniqueId()));
            if (mul == 1.0) return;
            if (applyMoney) setAmount.invoke(event, (double) getAmount.invoke(event) * mul);
            if (applyPoints) setPoints.invoke(event, (double) getPoints.invoke(event) * mul);
            if (applyExp && getExp != null) setExp.invoke(event, (double) getExp.invoke(event) * mul);
        } catch (ReflectiveOperationException | RuntimeException ex) {
            plugin.getLogger().fine("Jobs の報酬に倍率を掛けられませんでした: " + ex);
        }
    }

    /** プレイヤーが今取引画面を開いている村人 */
    private static Villager tradingVillager(Player player) {
        try {
            InventoryView view = player.getOpenInventory();
            if (view.getTopInventory() instanceof MerchantInventory inv && inv.getMerchant() instanceof Villager v) return v;
        } catch (RuntimeException | LinkageError ignored) {
            // 取引画面以外
        }
        return null;
    }
}
