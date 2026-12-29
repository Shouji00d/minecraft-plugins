package com.example.villagerkeeper;

import com.destroystokyo.paper.entity.villager.ReputationType;
import io.papermc.paper.event.player.PlayerTradeEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.EntityEffect;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ExperienceOrb;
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
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 取引の経験値とレベルアップを受け持つ。
 * - レベルアップに必要な経験値を、設定(leveling)の値に変える
 * - 評判(gossip.xp)に応じて、村人が得る経験値・プレイヤーが得る経験値オーブに倍率を掛ける
 * - Jobs の指定した職業のレベルに応じて、さらに経験値を増やす(gossip.jobs.level-bonus)
 * - 取引の評判(+2)を周りの村人にも伝える(gossip.spread)
 * - 1 人のプレイヤーが 1 体の村人を上げられるレベルの数を制限する(leveling.levels-per-player)
 *
 * バニラのしきい値(10 / 70 / 150 / 250)はクライアントの経験値バーにも固定で入っているので、
 * 本当の経験値(設定のしきい値で数える)は村人の PDC に持ち、バニラの経験値には
 * 「今のレベルの中での進み具合」をバニラの目盛りに置き直した値を入れる(バーが設定どおりの割合で出る)。
 * 取引の経験値はバニラの処理を止めて(PlayerTradeEvent#setRewardExp(false))、ここで足す。
 * レベルアップもここで行う(Villager#increaseLevel)。
 */
final class LevelManager implements Listener {

    /** バニラの各レベルの開始経験値(添字 0 = レベル 1) */
    static final int[] VANILLA = {0, 10, 70, 150, 250};
    private static final int MAX_LEVEL = VANILLA.length;
    private static final int LEVEL_UP_DELAY = 40;
    private static final int TRADE_GOSSIP = 2;
    static final String BYPASS_PERMISSION = "villagerkeeper.level.bypass";

    private final VillagerKeeperPlugin plugin;
    /** 本当の経験値(数字の文字列。ほかの記録と同じく文字列で持ち、リスポーンでも引き継ぐ。TradeManager と共通) */
    final NamespacedKey keyXp;
    /** この村人のレベルを上げたプレイヤーの UUID(レベルアップ 1 回につき 1 つ、カンマ区切り。TradeManager と共通) */
    final NamespacedKey keyLevelers;

    private boolean enabled;
    private int[] defaults = VANILLA;
    private Map<String, int[]> byProfession = Collections.emptyMap();
    /** 1 人のプレイヤーが 1 体の村人を上げられるレベルの数(0 = 制限なし) */
    private int perPlayer;
    private String limitMessage = "";

    private final GossipSettings gossip;
    private final GossipSpreader spreader;
    /** レベルアップ待ちの村人 → 残り tick と、レベルを上げたプレイヤー */
    private final Map<UUID, LevelUp> levelUps = new HashMap<>();

    private static final class LevelUp {
        final UUID player;
        int ticks = LEVEL_UP_DELAY;

        LevelUp(UUID player) {
            this.player = player;
        }
    }

    LevelManager(VillagerKeeperPlugin plugin, GossipSettings gossip, GossipSpreader spreader) {
        this.plugin = plugin;
        this.gossip = gossip;
        this.spreader = spreader;
        this.keyXp = plugin.trades().keyVillagerXp;
        this.keyLevelers = plugin.trades().keyLevelers;
    }

    void start() {
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::tickLevelUps, 1L, 1L);
    }

    // ------------------------------------------------------------------ config

    void load() {
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("leveling");
        enabled = sec != null && sec.getBoolean("enabled", true);
        defaults = VANILLA;
        Map<String, int[]> profs = new HashMap<>();
        perPlayer = sec == null ? 0 : Math.max(0, sec.getInt("levels-per-player", 0));
        limitMessage = sec == null ? "" : sec.getString("levels-per-player-message",
                "&eこの村人はもうあなたの取引ではレベルが上がりません。ほかのプレイヤーに取引してもらいましょう");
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

    String describe() {
        String limit = perPlayer > 0 ? " / 1 人が上げられるのは 1 体につき " + perPlayer + " レベルまで" : "";
        if (!enabled) return "バニラ(10 / 70 / 150 / 250)" + limit;
        StringBuilder sb = new StringBuilder();
        sb.append(defaults[1]).append(" / ").append(defaults[2]).append(" / ").append(defaults[3]).append(" / ").append(defaults[4]);
        if (!byProfession.isEmpty()) sb.append("(職業別: ").append(String.join(", ", byProfession.keySet())).append(")");
        return sb.append(limit).toString();
    }

    int[] thresholds(Villager v) {
        if (!enabled) return VANILLA;
        int[] t = byProfession.get(TradeManager.professionKey(v));
        return t != null ? t : defaults;
    }

    // ------------------------------------------------------------------ events

    /** 取引画面を開く直前: 経験値バーが設定どおりの割合で出るよう、バニラの経験値を合わせる。 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) {
        if (!(event.getInventory() instanceof MerchantInventory inv)) return;
        if (!(inv.getMerchant() instanceof Villager v) || plugin.npcs().isExternalNpc(v)) return;
        if (!(event.getPlayer() instanceof Player player)) return;
        if (!takesOver() || !TradeManager.isEmployed(v)) return;
        int level = v.getVillagerLevel();
        if (level < 1 || level >= MAX_LEVEL) return;
        if (reachedLimit(v, player) && !limitMessage.isEmpty()) {
            player.sendActionBar(LegacyComponentSerializer.legacyAmpersand().deserialize(limitMessage));
        }
        int shown = display(ownXp(v), level, thresholds(v));
        if (shown != v.getVillagerExperience()) v.setVillagerExperience(shown);
    }

    /** 経験値の処理をバニラから引き取るか(レベルの値か、評判による倍率を使うとき) */
    private boolean takesOver() {
        return enabled || perPlayer > 0 || gossip.xpEnabled || plugin.jobs().levelBonusActive();
    }

    // ------------------------------------------------------------------ 1 人あたりのレベルの上限

    /** このプレイヤーが、この村人のレベルをもう上げられないか */
    boolean reachedLimit(Villager v, Player p) {
        if (perPlayer <= 0 || p.hasPermission(BYPASS_PERMISSION)) return false;
        // レベルアップ待ち(取引画面を閉じてから 2 秒)の分も数える
        LevelUp waiting = levelUps.get(v.getUniqueId());
        int coming = waiting != null && waiting.player.equals(p.getUniqueId()) ? 1 : 0;
        return levelsBy(v, p.getUniqueId()) + coming >= perPlayer;
    }

    int perPlayerLimit() {
        return perPlayer;
    }

    /** このプレイヤーがこの村人のレベルを上げた回数 */
    int levelsBy(Villager v, UUID pid) {
        String raw = v.getPersistentDataContainer().get(keyLevelers, PersistentDataType.STRING);
        if (raw == null || raw.isEmpty()) return 0;
        String id = pid.toString();
        int n = 0;
        for (String s : raw.split(",")) if (s.trim().equals(id)) n++;
        return n;
    }

    private void addLeveler(Villager v, UUID pid) {
        PersistentDataContainer c = v.getPersistentDataContainer();
        String raw = c.get(keyLevelers, PersistentDataType.STRING);
        String next = raw == null || raw.isEmpty() ? pid.toString() : raw + "," + pid;
        c.set(keyLevelers, PersistentDataType.STRING, next);
    }

    /**
     * 取引の瞬間: バニラの「村人の経験値・レベルアップ・プレイヤーの経験値オーブ・取引の評判」を止め、
     * 評判の倍率と設定のしきい値を使って同じことをする。
     *
     * バニラ(Villager#rewardTradeXp)の動き:
     *   村人の経験値 += 取引の経験値。しきい値に届いたら、取引画面が閉じて 40 tick 後にレベルアップ(再生 10 秒)
     *   プレイヤーの経験値オーブ = 3〜6(この取引でレベルアップが決まったら +5)、取引が「経験値あり」のときだけ
     *   次の tick に、取引の評判 +2 と嬉しそうなパーティクル
     * PlayerTradeEvent#setRewardExp(false) にすると、この rewardTradeXp がまるごと呼ばれなくなる。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTrade(PlayerTradeEvent event) {
        if (!(event.getVillager() instanceof Villager villager) || plugin.npcs().isExternalNpc(villager)) return;
        Player player = event.getPlayer();
        UUID pid = player.getUniqueId();

        if (!takesOver()) {
            // バニラが経験値を足すので、本当の経験値の記録は捨てる(次に引き取るとき、その時点の値から数え直す)
            villager.getPersistentDataContainer().remove(keyXp);
            // 経験値はバニラのまま。取引の評判(+2)だけ周りに伝える(本人にはバニラが付ける)
            if (gossip.spreadTrade) {
                int[] delta = Rep.single(ReputationType.TRADING, TRADE_GOSSIP);
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (villager.isValid()) spreader.spread(villager, pid, delta);
                });
            }
            return;
        }
        if (!event.isRewardingExp()) return;   // 他のプラグインが経験値を止めている
        event.setRewardExp(false);

        MerchantRecipe trade = event.getTrade();
        int recipeXp = trade.getVillagerExperience();
        boolean rewardOrb = trade.hasExperienceReward();
        int score = Rep.score(villager, pid);   // 取引の評判を足す前の評判で決める
        int jobLevel = plugin.jobs().jobLevel(player);   // Jobs のレベルによるボーナス(連携していなければ 0)
        double vMul = gossip.villagerXpMultiplier(score) * plugin.jobs().villagerBonus(jobLevel);
        double pMul = gossip.playerXpMultiplier(score) * plugin.jobs().playerBonus(jobLevel);

        // 取引そのものはこのあとバニラが行うので、反映は次の tick に
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!villager.isValid()) return;
            ThreadLocalRandom rnd = ThreadLocalRandom.current();

            // 1 人あたりの上限に届いているプレイヤーの取引では、村人に経験値が入らず、レベルも上がらない
            // (まとめ買いでは同じ tick に何回も取引するので、1 回ごとにここで確かめる)
            boolean capped = reachedLimit(villager, player);
            // 村人の経験値(本当の経験値に足し、バニラの経験値はバーの表示用に置き直す)
            int gain = capped ? 0 : randomRound(Math.max(0, recipeXp) * vMul, rnd);
            int own = ownXp(villager) + gain;
            // 評判が悪くて経験値が入らなくても、取引した村人は 0 のままにしない(0 だと職業ブロックを置き直して取引を引き直せる)
            if (recipeXp > 0) own = Math.max(1, own);
            setOwnXp(villager, own);
            int level = villager.getVillagerLevel();
            int[] t = thresholds(villager);
            int orb = 3 + rnd.nextInt(4);
            if (level >= 1 && level < MAX_LEVEL) {
                villager.setVillagerExperience(display(own, level, t));
                if (!capped && own >= t[level] && !levelUps.containsKey(villager.getUniqueId())) {
                    levelUps.put(villager.getUniqueId(), new LevelUp(pid));
                    orb += 5;
                }
            } else {
                villager.setVillagerExperience(villager.getVillagerExperience() + gain);
            }

            // プレイヤーの経験値
            if (rewardOrb) {
                int amount = randomRound(orb * pMul, rnd);
                if (amount > 0) {
                    Location at = villager.getLocation().add(0, 0.5, 0);
                    villager.getWorld().spawn(at, ExperienceOrb.class, o -> o.setExperience(amount));
                }
            }

            // 取引の評判 +2(周りの村人にも)
            int[] delta = Rep.single(ReputationType.TRADING, TRADE_GOSSIP);
            Rep.add(villager, pid, delta);
            villager.playEffect(EntityEffect.VILLAGER_HAPPY);
            if (gossip.spreadTrade) spreader.spread(villager, pid, delta);
        });
    }

    /** 小数を確率で丸める(1.3 → 30% で 2、70% で 1)。平均が倍率どおりになる */
    private static int randomRound(double v, ThreadLocalRandom rnd) {
        if (v <= 0) return 0;
        int base = (int) Math.floor(v);
        return base + (rnd.nextDouble() < v - base ? 1 : 0);
    }

    /** レベルアップ待ちを進める(バニラと同じく、取引画面が閉じてから 40 tick 後) */
    private void tickLevelUps() {
        if (levelUps.isEmpty()) return;
        Iterator<Map.Entry<UUID, LevelUp>> it = levelUps.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, LevelUp> e = it.next();
            if (!(plugin.getServer().getEntity(e.getKey()) instanceof Villager v) || !v.isValid()) {
                it.remove();
                continue;
            }
            if (v.isTrading()) continue;
            if (--e.getValue().ticks > 0) continue;
            it.remove();
            int level = v.getVillagerLevel();
            if (level >= MAX_LEVEL) continue;
            v.increaseLevel(1);   // 取引の追加(VillagerAcquireTradeEvent)はバニラ・TradeListener がそのまま行う
            // レベルを上げたプレイヤーとして記録(実際に上がったときだけ。待っている間に村人が死ぬ・サーバーが止まるなどで
            // 上がらなかったら記録せず、次の取引でまた上げられる)
            if (perPlayer > 0) addLeveler(v, e.getValue().player);
            v.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 200, 0));
            int next = v.getVillagerLevel();
            if (next < MAX_LEVEL) v.setVillagerExperience(display(ownXp(v), next, thresholds(v)));
            else v.setVillagerExperience(Math.max(v.getVillagerExperience(), VANILLA[MAX_LEVEL - 1]));
        }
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
