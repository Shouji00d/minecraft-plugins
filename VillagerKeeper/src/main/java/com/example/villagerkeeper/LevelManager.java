package com.example.villagerkeeper;

import io.papermc.paper.event.player.PlayerTradeEvent;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 村人のレベルアップに必要な経験値を、設定(leveling)の値に変える。
 *
 * バニラの村人は「経験値がしきい値(10 / 70 / 150 / 250)に届いた取引」のあとにレベルが上がり、
 * しきい値はサーバーにもクライアント(経験値バー)にも固定で入っている。そこで:
 * - 本当の経験値(設定のしきい値で数える)は村人の PDC に持つ
 * - バニラの経験値は「今のレベルの中での進み具合」を、バニラのしきい値に置き直した値にする
 *   (経験値バーが設定どおりの割合で出る)
 * - 取引の瞬間に、その取引で増えるバニラの経験値をちょうど置き直した値になるよう差し替える。
 *   設定のしきい値に届いた取引では、バニラのしきい値ちょうどにするので、バニラのレベルアップ
 *   (演出・取引の追加)がそのまま起きる
 */
final class LevelManager implements Listener {

    /** バニラの各レベルの開始経験値(添字 0 = レベル 1) */
    static final int[] VANILLA = {0, 10, 70, 150, 250};
    private static final int MAX_LEVEL = VANILLA.length;

    private final VillagerKeeperPlugin plugin;
    /** 本当の経験値(数字の文字列。ほかの記録と同じく文字列で持ち、リスポーンでも引き継ぐ。TradeManager と共通) */
    final NamespacedKey keyXp;

    private boolean enabled;
    private int[] defaults = VANILLA;
    private Map<String, int[]> byProfession = Collections.emptyMap();

    /** 取引の瞬間に差し替えた取引の、元の経験値(次の tick に戻す) */
    private final Map<MerchantRecipe, Integer> patched = new IdentityHashMap<>();
    /** 次の tick にバニラの経験値を合わせ直す村人 */
    private final Map<UUID, Villager> pending = new HashMap<>();
    private boolean flushQueued;

    LevelManager(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
        this.keyXp = plugin.trades().keyVillagerXp;
    }

    // ------------------------------------------------------------------ config

    void load() {
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("leveling");
        enabled = sec != null && sec.getBoolean("enabled", true);
        defaults = VANILLA;
        Map<String, int[]> profs = new HashMap<>();
        if (sec != null) {
            defaults = readThresholds(sec.getConfigurationSection("xp-to-level"), "leveling.xp-to-level", VANILLA);
            ConfigurationSection p = sec.getConfigurationSection("professions");
            if (p != null) {
                for (String prof : p.getKeys(false)) {
                    String where = "leveling.professions." + prof;
                    profs.put(prof.toLowerCase(Locale.ROOT),
                            readThresholds(p.getConfigurationSection(prof), where, defaults));
                }
            }
        }
        byProfession = profs;
    }

    /** 2〜5 のしきい値を読む。書いていないレベルは fallback の値。前のレベル以下の値は直して警告する。 */
    private int[] readThresholds(ConfigurationSection sec, String where, int[] fallback) {
        int[] t = fallback.clone();
        if (sec == null) return t;
        for (String key : sec.getKeys(false)) {
            int lv;
            try {
                lv = Integer.parseInt(key.trim());
            } catch (NumberFormatException ex) {
                plugin.getLogger().warning(where + "." + key + ": レベルは 2〜5 の数字で書いてください");
                continue;
            }
            if (lv < 2 || lv > MAX_LEVEL) {
                plugin.getLogger().warning(where + "." + key + ": レベルは 2〜5 の範囲です");
                continue;
            }
            t[lv - 1] = sec.getInt(key);
        }
        t[0] = 0;
        for (int i = 1; i < t.length; i++) {
            if (t[i] <= t[i - 1]) {
                plugin.getLogger().warning(where + ": レベル " + (i + 1) + " の経験値(" + t[i]
                        + ")はレベル " + i + " より大きくしてください。" + (t[i - 1] + 1) + " として扱います");
                t[i] = t[i - 1] + 1;
            }
        }
        return t;
    }

    private int[] thresholds(Villager v) {
        int[] t = byProfession.get(TradeManager.professionKey(v));
        return t != null ? t : defaults;
    }

    // ------------------------------------------------------------------ events

    /** 取引画面を開く直前: 経験値バーが設定どおりの割合で出るよう、バニラの経験値を合わせる。 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) {
        if (!(event.getInventory() instanceof MerchantInventory inv)) return;
        if (!(inv.getMerchant() instanceof Villager v) || plugin.npcs().isExternalNpc(v)) return;
        if (!(event.getPlayer() instanceof Player)) return;
        if (!enabled) {
            // 無効にしたら記録を消す(有効に戻したとき、その時点のバニラの経験値から数え直す)
            v.getPersistentDataContainer().remove(keyXp);
            return;
        }
        if (!TradeManager.isEmployed(v)) return;
        int level = v.getVillagerLevel();
        if (level < 1 || level >= MAX_LEVEL) return;
        int own = ownXp(v);
        int shown = display(own, level, thresholds(v));
        if (shown != v.getVillagerExperience()) v.setVillagerExperience(shown);
    }

    /**
     * 取引の瞬間(バニラが経験値を足す直前): 本当の経験値に取引の xp を足し、
     * バニラが足す量を「置き直した値 − 今の値」に差し替える。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTrade(PlayerTradeEvent event) {
        if (!enabled) return;
        if (!(event.getVillager() instanceof Villager v) || plugin.npcs().isExternalNpc(v)) return;
        int level = v.getVillagerLevel();
        if (level < 1 || level >= MAX_LEVEL) return;   // 達人はレベルが上がらないのでバニラのまま

        MerchantRecipe recipe = event.getTrade();
        Integer original = patched.get(recipe);
        int gain = original != null ? original : recipe.getVillagerExperience();
        int own = ownXp(v) + Math.max(0, gain);
        setOwnXp(v, own);

        int current = v.getVillagerExperience();
        int target = display(own, level, thresholds(v));
        int add = Math.max(0, target - current);
        if (add != recipe.getVillagerExperience()) {
            patched.putIfAbsent(recipe, gain);
            recipe.setVillagerExperience(add);
        }
        pending.put(v.getUniqueId(), v);
        queueFlush();
    }

    /** 次の tick: 差し替えた取引の経験値を元に戻し、バニラの経験値がずれていれば合わせ直す。 */
    private void queueFlush() {
        if (flushQueued) return;
        flushQueued = true;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            flushQueued = false;
            for (Map.Entry<MerchantRecipe, Integer> e : patched.entrySet()) {
                e.getKey().setVillagerExperience(e.getValue());
            }
            patched.clear();
            for (Villager v : pending.values()) {
                if (!v.isValid()) continue;
                int level = v.getVillagerLevel();
                if (level < 1 || level >= MAX_LEVEL) continue;
                int[] t = thresholds(v);
                int vx = v.getVillagerExperience();
                // レベルアップ待ち(バニラのしきい値に届いている)なら触らない
                if (vx >= VANILLA[level]) continue;
                int shown = display(ownXp(v), level, t);
                if (shown != vx) v.setVillagerExperience(shown);
            }
            pending.clear();
        });
    }

    // ------------------------------------------------------------------ 経験値の置き直し

    /** 本当の経験値。記録が無ければ、今のバニラの経験値(レベルの中の進み具合)から作る。 */
    int ownXp(Villager v) {
        PersistentDataContainer c = v.getPersistentDataContainer();
        String raw = c.get(keyXp, PersistentDataType.STRING);
        if (raw != null) {
            try {
                return Math.max(0, Integer.parseInt(raw.trim()));
            } catch (NumberFormatException ignored) {
                // 壊れた記録は作り直す
            }
        }
        int own = fromVanilla(v.getVillagerExperience(), v.getVillagerLevel(), thresholds(v));
        setOwnXp(v, own);
        return own;
    }

    private void setOwnXp(Villager v, int xp) {
        v.getPersistentDataContainer().set(keyXp, PersistentDataType.STRING, Integer.toString(xp));
    }

    /** バニラの経験値 → 設定のしきい値での経験値(同じレベルの中の同じ割合) */
    static int fromVanilla(int vanillaXp, int level, int[] t) {
        level = Math.max(1, Math.min(MAX_LEVEL, level));
        int i = level - 1;
        if (level >= MAX_LEVEL) return t[i] + Math.max(0, vanillaXp - VANILLA[i]);
        int into = Math.max(0, Math.min(VANILLA[i + 1] - VANILLA[i], vanillaXp - VANILLA[i]));
        int own = t[i] + (int) ((long) into * (t[i + 1] - t[i]) / (VANILLA[i + 1] - VANILLA[i]));
        // 取引したことのある村人(経験値 1 以上)は 0 にしない(0 だと職業ブロックを失ったとき無職に戻る)
        return vanillaXp > 0 ? Math.max(1, own) : own;
    }

    /**
     * 設定のしきい値での経験値 → 村人に持たせるバニラの経験値(レベル 1〜4)。
     * 次のレベルのしきい値に届いていればバニラのしきい値ちょうど(= バニラがレベルを上げる)、
     * 届いていなければ、その手前までの同じ割合。
     */
    static int display(int own, int level, int[] t) {
        int i = level - 1;
        int lo = VANILLA[i], hi = VANILLA[i + 1];
        if (own >= t[i + 1]) return hi;
        int into = Math.max(0, own - t[i]);
        int shown = Math.min(hi - 1, lo + (int) ((long) into * (hi - lo) / (t[i + 1] - t[i])));
        if (own > 0) shown = Math.max(1, shown);
        return shown;
    }
}
