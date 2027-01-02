package com.example.villagerkeeper;

import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Villager;
import org.bukkit.entity.WanderingTrader;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 職業・レベルごとの「取引候補」から、バニラと同じように決まった数をランダムに選んで村人に持たせる。
 *
 * 村人ごとに「どの候補を選んだか(取引 ID)」を PersistentDataContainer に保存する。
 * - レベルアップ: そのレベルの候補から新しく選び、末尾に追加する
 * - 職業を失った(取引の引き直し): 選択を消す。次に就職したとき、新しく選び直す
 * - 設定変更(/vk reload): 選択はそのまま、取引の中身(個数・在庫数など)だけ新しい設定にする。
 *   候補から消えた取引だけ、同じレベルの別の候補に置き換える
 */
final class TradeManager {

    static final int MAX_LEVEL = 5;

    private final VillagerKeeperPlugin plugin;
    final NamespacedKey keyProfession;
    final NamespacedKey keyPicks;
    final NamespacedKey keyRendered;
    /** sell-brew の取引ごとのお酒の品質 "1:id=7;3:id2=4"(取引が選ばれたときに決め、引き直すまで変えない) */
    final NamespacedKey keyQuality;
    /** 探検家の地図(explorer-map)の取引ごとの地図 "1:id=<base64>"(選ばれたときに作り、引き直すまで変えない) */
    final NamespacedKey keyMaps;
    /** 村人の本当の経験値(LevelManager。リスポーンで引き継ぐためにここでも持つ) */
    final NamespacedKey keyVillagerXp;
    /** この村人のレベルを上げたプレイヤー(LevelManager の 1 人あたりの上限。リスポーンで引き継ぐ) */
    final NamespacedKey keyLevelers;
    /** 値段のばらつき(price-variance)の取引ごとの乱数 "1:id=4821"(選ばれたときに決め、引き直すまで変えない) */
    final NamespacedKey keyVariance;
    /** random-enchant・random-book で選んだエンチャント */
    final NamespacedKey keyChosen;
    /** group-split の職業で決まった系統。設定から取引が消えても系統が変わらないように、選んだ取引とは別に覚えておく */
    final NamespacedKey keyGroup;

    /** 探検家の地図を探して見つからなかった取引 "2:id=<設定のハッシュ>"(引き直すか設定を変えるまで、もう探さない) */
    final NamespacedKey keyMapMisses;

    private boolean enabled;
    private int defaultPick;
    /** すでに持っている系統(group)の候補が選ばれやすくなる倍率 */
    private double groupBonus;
    /** 系統ごとに取引を分ける職業(trades.group-split)。職業キー → 分け方 */
    private Map<String, GroupSplit> splits = Collections.emptyMap();
    /** 値段のばらつき(村人ごと)の幅。0.2 なら ±20%。0 で無効 */
    private double priceVariance;
    private Currency currency = new Currency(List.of());
    /** 直前の読み込みで、MythicMobs・Brewery のアイテムを作れなかった数 */
    private int externalFailures;
    /** 職業キー(farmer など) → レベル → 候補 */
    private Map<String, TreeMap<Integer, Pool>> byProfession = Collections.emptyMap();
    /** 職業キー → 設定内容のハッシュ */
    private Map<String, String> professionHash = Collections.emptyMap();
    /** 行商人に足す取引の候補(trades.wandering-trader)。書いていなければ null */
    private Pool wanderingPool;
    /** 村人・行商人が売るスポーンエッグに付ける目印。付いた卵はスポナーに使えない */
    private final NamespacedKey keySoldEgg;
    private boolean protectSpawners = true;

    /** sync 実行中の村人。この間に起きたバニラの取引生成イベントは取り消すだけにする */
    private final Set<UUID> applying = new HashSet<>();

    TradeManager(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
        this.keyProfession = new NamespacedKey(plugin, "trade_profession");
        this.keyPicks = new NamespacedKey(plugin, "trade_picks");
        this.keyRendered = new NamespacedKey(plugin, "trade_rendered");
        this.keyQuality = new NamespacedKey(plugin, "trade_quality");
        this.keyMaps = new NamespacedKey(plugin, "trade_maps");
        this.keyVillagerXp = new NamespacedKey(plugin, "villager_xp");
        this.keyLevelers = new NamespacedKey(plugin, "level_players");
        this.keyVariance = new NamespacedKey(plugin, "trade_variance");
        this.keyChosen = new NamespacedKey(plugin, "trade_enchants");
        this.keyGroup = new NamespacedKey(plugin, "trade_group");
        this.keyMapMisses = new NamespacedKey(plugin, "trade_map_misses");
        this.keySoldEgg = new NamespacedKey(plugin, "sold_spawn_egg");
    }

    List<NamespacedKey> pdcKeys() {
        return List.of(keyProfession, keyPicks, keyRendered, keyQuality, keyMaps, keyVillagerXp, keyLevelers, keyVariance,
                keyMapMisses, keyChosen, keyGroup);
    }

    // ------------------------------------------------------------------ config

    void load() {
        Map<String, TreeMap<Integer, Pool>> profs = new HashMap<>();
        Map<String, String> hashes = new HashMap<>();

        enabled = plugin.getConfig().getBoolean("trades.enabled", true);
        defaultPick = Math.max(1, plugin.getConfig().getInt("trades.default-pick", 3));
        groupBonus = Math.max(0, plugin.getConfig().getDouble("trades.group-bonus", 4.0));
        splits = loadSplits();
        protectSpawners = plugin.getConfig().getBoolean("trades.protect-spawners", true);
        priceVariance = plugin.getConfig().getDouble("trades.price-variance", 0);
        if (priceVariance < 0 || priceVariance > 0.9) {
            warn("trades.price-variance は 0〜0.9 で書いてください(0.2 なら ±20%)");
            priceVariance = Math.max(0, Math.min(0.9, priceVariance));
        }

        plugin.brews().retryIfMissing();
        ItemResolver resolver = new ItemResolver(this::warn, plugin.brews());
        resolver.loadCustomItems(plugin.getConfig().getConfigurationSection("custom-items"));
        if (resolver.customItemCount() > 0) {
            plugin.getLogger().info("custom-items: " + resolver.customItemCount() + " 個");
        }
        // お酒の買い取り: 取引一覧に出す名前は、基準の品質のお酒の名前にする
        int brewQuality = plugin.brewBuy() == null ? 5 : (int) Math.round(plugin.brewBuy().baseQuality());
        plugin.getLogger().info("連携しているプラグイン: " + ItemResolver.describeIntegrations());
        currency = Currency.load(plugin.getConfig().getConfigurationSection("currency"), resolver, this::warn);
        plugin.getLogger().info("通貨: " + currency.describe());
        // 通貨アイテムを作れなかったときは、price・reward を通貨に分けられない取引も「一時的に作れない」とみなす
        boolean currencyIncomplete = resolver.externalFailures() > 0;

        ConfigurationSection root = plugin.getConfig().getConfigurationSection("trades.professions");
        if (root != null) {
            for (String profKey : root.getKeys(false)) {
                ConfigurationSection profSec = root.getConfigurationSection(profKey);
                if (profSec == null) continue;

                TreeMap<Integer, Pool> levels = new TreeMap<>();
                for (String levelKey : profSec.getKeys(false)) {
                    int level;
                    try {
                        level = Integer.parseInt(levelKey.trim());
                    } catch (NumberFormatException ex) {
                        warn(profKey + "." + levelKey + ": レベルは 1〜5 の数字で書いてください");
                        continue;
                    }
                    if (level < 1 || level > MAX_LEVEL) {
                        warn(profKey + "." + levelKey + ": レベルは 1〜5 の範囲です");
                        continue;
                    }

                    // 書き方は 2 通り: レベルの下に直接リスト / pick と trades を持つセクション
                    int pick = defaultPick;
                    Map<String, Integer> groupPicks = Map.of();
                    List<Map<?, ?>> rawList;
                    ConfigurationSection lvSec = profSec.getConfigurationSection(levelKey);
                    if (lvSec != null) {
                        pick = Math.max(1, lvSec.getInt("pick", defaultPick));
                        groupPicks = loadGroupPicks(lvSec, profKey + "." + level);
                        // trades が空欄・書いていないときに、jar に同梱の既定値(そのレベルの候補)が使われないようにする
                        rawList = lvSec.isSet("trades") ? lvSec.getMapList("trades") : List.of();
                    } else {
                        rawList = profSec.getMapList(levelKey);
                    }

                    LinkedHashMap<String, TradeOffer> offers = new LinkedHashMap<>();
                    Map<String, PickRule> rules = new HashMap<>();
                    Set<String> unavailable = new LinkedHashSet<>();
                    Set<String> unavailableBrews = new HashSet<>();
                    Map<String, Integer> enchantCounts = new HashMap<>();
                    int index = 0;
                    for (Map<?, ?> raw : rawList) {
                        index++;
                        String where = profKey + "." + level + "[" + index + "]";
                        int failuresBefore = resolver.externalFailures();
                        TradeOffer offer = parseSafely(raw, where, resolver, brewQuality);
                        if (offer == null) {
                            if (!currencyIncomplete && resolver.externalFailures() == failuresBefore) continue;   // 書き間違い
                            // MythicMobs・Brewery のアイテムを今は作れない取引: 選んでいる村人から取り上げないよう、ID を覚えておく
                            String base = TradeOffer.idOf(raw);
                            if (base == null) continue;
                            String id = base;
                            int n = 2;
                            while (offers.containsKey(id) || unavailable.contains(id)) id = base + "#" + (n++);
                            unavailable.add(id);
                            if (raw.get("buy-brew") != null) unavailableBrews.add(id);
                            if (raw.get("random-enchant") != null) enchantCounts.put(id, 1);
                            if (raw.get("enchant") != null) enchantCounts.put(id, Enchants.countListed(raw.get("enchant")));
                            PickRule rule = PickRule.parse(raw, where, msg -> { });
                            if (rule != null) rules.put(id, rule);
                            continue;
                        }
                        markSoldEgg(offer);
                        offer.allowDuplicate = flag(raw.get("allow-duplicate"));
                        String id = offer.id;
                        int n = 2;
                        while (offers.containsKey(id) || unavailable.contains(id)) id = offer.id + "#" + (n++);
                        offers.put(id, offer.withId(id));
                        PickRule rule = PickRule.parse(raw, where, this::warn);
                        if (rule != null) rules.put(id, rule);
                    }
                    if (!offers.isEmpty() || !unavailable.isEmpty()) {
                        levels.put(level, new Pool(pick, offers, rules, unavailable, unavailableBrews, enchantCounts, groupPicks));
                    }
                }
                if (noOffers(levels)) {
                    warn(profKey + ": 有効な取引が 1 つもないため、この職業はバニラのままにします");
                    // MythicMobs・Brewery のアイテムを今作れないだけなら、取引を選び終わっている村人の分は残す
                    if (levels.isEmpty()) continue;
                }
                profs.put(profKey.toLowerCase(Locale.ROOT), levels);
            }
        }
        Pool wandering = loadWandering(resolver, brewQuality);
        applyVarianceBounds(profs, wandering);
        // ハッシュはばらつきの幅を決めてから(幅を変えて /vk reload すると、取引が作り直される)
        for (Map.Entry<String, TreeMap<Integer, Pool>> e : profs.entrySet()) {
            hashes.put(e.getKey(), Integer.toHexString(e.getValue().toString().hashCode()));
        }
        byProfession = profs;
        professionHash = hashes;
        wanderingPool = wandering;
        if (wanderingPool != null) {
            plugin.getLogger().info("行商人に足す取引: 候補 " + wanderingPool.offers.size() + " 個から "
                    + Math.min(wanderingPool.pick, wanderingPool.offers.size()) + " 個");
        }
        externalFailures = resolver.externalFailures();
        plugin.getLogger().info("取引を差し替える職業: " + describe());
    }

    /** trades.group-split を読む。config.yml に書いていなければ(jar に同梱の既定値は使わず)空 */
    private Map<String, GroupSplit> loadSplits() {
        Map<String, GroupSplit> out = new HashMap<>();
        if (!plugin.getConfig().isSet("trades.group-split")) return out;
        ConfigurationSection root = plugin.getConfig().getConfigurationSection("trades.group-split");
        if (root == null) return out;
        for (String prof : root.getKeys(false)) {
            if (!root.isSet(prof)) continue;
            ConfigurationSection sec = root.getConfigurationSection(prof);
            if (sec == null) {
                warn("trades.group-split." + prof + ": default-group と bonus を、職業の下に字下げして書いてください");
                continue;
            }
            String def = sec.isSet("default-group") ? sec.getString("default-group", "").trim().toLowerCase(Locale.ROOT) : "";
            double bonus = sec.isSet("bonus") ? sec.getDouble("bonus", groupBonus) : groupBonus;
            if (bonus <= 0) {
                warn("trades.group-split." + prof + ".bonus は 0 より大きい数で書いてください(1 として扱います)");
                bonus = 1;
            }
            out.put(prof.trim().toLowerCase(Locale.ROOT), new GroupSplit(def.isEmpty() ? null : def, bonus,
                    loadChances(sec, "trades.group-split." + prof)));
        }
        return out;
    }

    /** group-split の groups(系統名: 割合)。書いていなければ空(最初に選ばれた取引で系統が決まる) */
    private Map<String, Double> loadChances(ConfigurationSection sec, String where) {
        Map<String, Double> out = new LinkedHashMap<>();
        if (!sec.isSet("groups")) return out;
        ConfigurationSection groups = sec.getConfigurationSection("groups");
        if (groups == null) {
            warn(where + ".groups は「系統名: 割合」を字下げして書いてください");
            return out;
        }
        for (String name : groups.getKeys(false)) {
            if (!groups.isSet(name)) continue;
            double w = groups.getDouble(name, -1);
            if (w < 0) {
                warn(where + ".groups." + name + " は 0 以上の数で書いてください(この系統は使いません)");
                continue;
            }
            out.put(name.trim().toLowerCase(Locale.ROOT), w);
        }
        return out;
    }

    /** レベルの group-pick(系統名: 選ぶ数)。その系統の村人だけ、pick の代わりに使う */
    private Map<String, Integer> loadGroupPicks(ConfigurationSection lvSec, String where) {
        Map<String, Integer> out = new HashMap<>();
        if (!lvSec.isSet("group-pick")) return out;
        ConfigurationSection sec = lvSec.getConfigurationSection("group-pick");
        if (sec == null) {
            warn(where + ".group-pick は「系統名: 選ぶ数」を字下げして書いてください");
            return out;
        }
        for (String name : sec.getKeys(false)) {
            if (sec.isSet(name)) out.put(name.trim().toLowerCase(Locale.ROOT), Math.max(1, sec.getInt(name, 1)));
        }
        return out;
    }

    /**
     * trades.wandering-trader を読む。書き方は職業の 1 レベル分と同じ(pick と trades)。
     * buy-brew(お酒の買い取り)と explorer-map(探検家の地図)は村人専用なので使えない。
     */
    private Pool loadWandering(ItemResolver resolver, int brewQuality) {
        // config.yml から項目を消したとき、jar に同梱の既定値(候補一式)が使われないように、書いてあるかを先に確かめる
        if (!plugin.getConfig().isSet("trades.wandering-trader.trades")) return null;
        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("trades.wandering-trader");
        if (sec == null || !sec.getBoolean("enabled", true)) return null;
        int pick = Math.max(1, sec.getInt("pick", defaultPick));
        LinkedHashMap<String, TradeOffer> offers = new LinkedHashMap<>();
        Map<String, PickRule> rules = new HashMap<>();
        int index = 0;
        for (Map<?, ?> raw : sec.getMapList("trades")) {
            index++;
            String where = "wandering-trader[" + index + "]";
            TradeOffer offer = parseSafely(raw, where, resolver, brewQuality);
            if (offer == null) continue;
            markSoldEgg(offer);
            offer.allowDuplicate = flag(raw.get("allow-duplicate"));
            if (offer.isBuyBrew() || offer.explorerMap != null) {
                warn(where + ": 行商人には buy-brew と explorer-map は使えません(この取引は無視します)");
                continue;
            }
            String id = offer.id;
            int n = 2;
            while (offers.containsKey(id)) id = offer.id + "#" + (n++);
            offers.put(id, offer.withId(id));
            PickRule rule = PickRule.parse(raw, where, this::warn);
            if (rule != null) rules.put(id, rule);
        }
        return offers.isEmpty() ? null : new Pool(pick, offers, rules);
    }

    /** 取引 1 件を読む。思わぬ書き間違いで例外になっても、その取引だけを飛ばし、設定全体の読み込みは続ける */
    private TradeOffer parseSafely(Map<?, ?> raw, String where, ItemResolver resolver, int brewQuality) {
        try {
            return TradeOffer.parse(raw, where, this::warn, resolver, currency, brewQuality);
        } catch (RuntimeException ex) {
            warn(where + ": 読み取れないため、この取引は使いません (" + ex + ")");
            return null;
        }
    }

    private static boolean flag(Object o) {
        return o != null && Boolean.parseBoolean(o.toString().trim());
    }

    /** 売るスポーンエッグに目印を付ける(買ったあとも残る)。スポナーに使えないようにするため */
    private void markSoldEgg(TradeOffer offer) {
        if (offer.sell == null || !offer.sell.getType().name().endsWith("_SPAWN_EGG")) return;
        ItemMeta meta = offer.sell.getItemMeta();
        if (meta == null) return;
        meta.getPersistentDataContainer().set(keySoldEgg, PersistentDataType.BYTE, (byte) 1);
        offer.sell.setItemMeta(meta);
    }

    /** 村人・行商人から買ったスポーンエッグで、スポナーに使わせないものか */
    boolean isProtectedEgg(ItemStack item) {
        if (!protectSpawners || item == null || !item.getType().name().endsWith("_SPAWN_EGG")) return false;
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(keySoldEgg, PersistentDataType.BYTE);
    }

    String describeWandering() {
        if (!enabled || wanderingPool == null) return "(なし)";
        return "候補 " + wanderingPool.offers.size() + " 個から " + Math.min(wanderingPool.pick, wanderingPool.offers.size()) + " 個";
    }

    /**
     * 行商人がスポーンしたとき: バニラの取引はそのままに、候補から選んだ取引を後ろに足す。
     * 村人と違って登録・保存はしない(選んだ取引はその行商人が消えるまでのもの)。
     */
    void addWanderingTrades(WanderingTrader trader) {
        Pool pool = wanderingPool;
        if (!enabled || pool == null) return;
        int target = Math.min(pool.pick, pool.offers.size());
        List<String> remaining = new ArrayList<>(pool.offers.keySet());
        Set<String> held = new HashSet<>();
        Set<String> slots = new HashSet<>();
        Set<String> here = BiomeTags.of(trader);
        List<MerchantRecipe> added = new ArrayList<>();
        List<TradeOffer> taken = new ArrayList<>();
        while (added.size() < target) {
            String next = pickWeighted(pool, remaining, held, Set.of(), slots, here, taken, null);
            if (next == null) break;
            remaining.remove(next);
            taken.add(pool.offers.get(next));
            PickRule rule = pool.rules.get(next);
            if (rule != null) {
                held.addAll(rule.groups);
                if (rule.slot != null) slots.add(rule.slot);
            }
            TradeOffer o = pool.offers.get(next);
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            if (o.isSellBrew()) {
                int q = o.qualityMin + rnd.nextInt(o.qualityMax - o.qualityMin + 1);
                added.add(sellBrewRecipe(o, q, createBrew(o, q)));
            } else {
                TradeOffer v = varied(o, o.varyMode != 0 ? rnd.nextInt(PriceVariance.ROLL_MAX + 1) : null);
                added.add(rolled(v, o.randomEnchant != null ? rnd.nextInt(Integer.MAX_VALUE) : null, null).toRecipe());
            }
        }
        if (added.isEmpty()) return;
        // getRecipes() で、まだ作られていなければバニラの取引が作られる
        List<MerchantRecipe> recipes = new ArrayList<>(trader.getRecipes());
        recipes.addAll(added);
        trader.setRecipes(recipes);
    }

    /** MythicMobs・Brewery のアイテムを作れなかったものがあったか(起動直後はレシピの読み込みが遅れることがある) */
    boolean hadExternalFailures() {
        return externalFailures > 0;
    }

    String describe() {
        if (!enabled) return "(無効)";
        if (byProfession.isEmpty()) return "(なし)";
        return String.join(", ", new TreeMap<>(byProfession).keySet());
    }

    String describeCurrency() {
        return currency.describe();
    }

    /** 売るお酒(sell-brew)の一覧(/vk status 用) */
    String describeBrewSells() {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, TreeMap<Integer, Pool>> e : new TreeMap<>(byProfession).entrySet()) {
            Set<String> names = new java.util.LinkedHashSet<>();
            for (Pool pool : e.getValue().values()) {
                for (TradeOffer o : pool.offers.values()) if (o.isSellBrew()) names.add(o.sellBrew);
            }
            if (!names.isEmpty()) parts.add(e.getKey() + ": " + String.join(", ", names));
        }
        return parts.isEmpty() ? "(なし)" : String.join(" / ", parts);
    }

    /** 買い取るお酒の一覧(/vk status 用)。例: "farmer: Wheatbeer / butcher: Eggnog, Whiskey" */
    String describeBrewBuys() {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, TreeMap<Integer, Pool>> e : new TreeMap<>(byProfession).entrySet()) {
            Set<String> names = new java.util.LinkedHashSet<>();
            for (Pool pool : e.getValue().values()) {
                for (TradeOffer o : pool.offers.values()) if (o.isBuyBrew()) names.add(o.brewRecipe);
            }
            if (!names.isEmpty()) parts.add(e.getKey() + ": " + String.join(", ", names));
        }
        return parts.isEmpty() ? "(なし)" : String.join(" / ", parts);
    }

    Currency currency() {
        return currency;
    }

    boolean isConfigured(Villager villager) {
        if (!enabled) return false;
        String prof = professionKey(villager);
        TreeMap<Integer, Pool> levels = byProfession.get(prof);
        return levels != null && !leaveVanilla(villager, prof, levels);
    }

    private static boolean noOffers(TreeMap<Integer, Pool> levels) {
        return levels.values().stream().allMatch(pool -> pool.offers.isEmpty());
    }

    /** 候補をどれも今は作れない職業で、まだ取引を選んでいない村人か(バニラのままにする。選んである村人の取引は残す) */
    private boolean leaveVanilla(Villager villager, String prof, TreeMap<Integer, Pool> levels) {
        return noOffers(levels)
                && !prof.equals(villager.getPersistentDataContainer().get(keyProfession, PersistentDataType.STRING));
    }

    boolean isApplying(UUID id) {
        return applying.contains(id);
    }

    // ------------------------------------------------------------------ core

    /** 職業を失ったとき: 選択を消して、次の就職で選び直されるようにする。 */
    void forgetPicks(Villager villager) {
        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        pdc.remove(keyProfession);
        pdc.remove(keyPicks);
        pdc.remove(keyRendered);
        pdc.remove(keyQuality);
        pdc.remove(keyMaps);
        pdc.remove(keyMapMisses);
        pdc.remove(keyVariance);
        pdc.remove(keyChosen);
        pdc.remove(keyGroup);
        pdc.remove(keyVillagerXp);
        pdc.remove(keyLevelers);
    }

    /**
     * 村人の取引を、選択済みの候補と現在の設定に合わせる。
     * 未選択のレベルがあればランダムに選ぶ。何も変わらなければ何もしない。
     * @return 取引を書き換えた場合 true
     */
    boolean sync(Villager villager) {
        if (!enabled) return false;
        String prof = professionKey(villager);
        TreeMap<Integer, Pool> levels = byProfession.get(prof);
        if (levels == null || leaveVanilla(villager, prof, levels)) return false;

        UUID uid = villager.getUniqueId();
        applying.add(uid);
        try {
            return syncInner(villager, prof, levels);
        } finally {
            applying.remove(uid);
        }
    }

    private boolean syncInner(Villager villager, String prof, TreeMap<Integer, Pool> levels) {
        int level = Math.max(1, Math.min(MAX_LEVEL, villager.getVillagerLevel()));
        String hash = professionHash.get(prof);
        PersistentDataContainer pdc = villager.getPersistentDataContainer();

        String storedProf = pdc.get(keyProfession, PersistentDataType.STRING);
        String storedRendered = pdc.get(keyRendered, PersistentDataType.STRING);
        boolean fresh = !prof.equals(storedProf);
        TreeMap<Integer, List<String>> picks = fresh ? new TreeMap<>()
                : decodePicks(pdc.get(keyPicks, PersistentDataType.STRING));
        String storedMaps = pdc.get(keyMaps, PersistentDataType.STRING);
        Map<String, ItemStack> maps = fresh ? new LinkedHashMap<>() : ExplorerMaps.decode(storedMaps);
        boolean mapsChanged = false;
        String storedMisses = pdc.get(keyMapMisses, PersistentDataType.STRING);
        Map<String, Integer> misses = fresh ? new HashMap<>() : decodeQualities(storedMisses);

        // getRecipes() はバニラの取引生成を起こすことがある(applying 中なので取り消される)
        List<MerchantRecipe> current = villager.getRecipes();
        // 前回並べた取引(ID → 今の取引)。同じ取引は使用回数・需要・特別価格を引き継ぐ
        Map<String, MerchantRecipe> previous = new HashMap<>();
        if (!fresh) {
            List<String> oldIds = renderedEntries(storedRendered);
            for (int i = 0; i < oldIds.size() && i < current.size(); i++) previous.put(oldIds.get(i), current.get(i));
        }

        // group-split の職業の系統。一度決まったら、職業を失うまで変えない(設定からその系統が無くなったときだけ決め直す)
        GroupSplit split = splits.get(prof);
        String storedGroup = pdc.get(keyGroup, PersistentDataType.STRING);
        Set<String> lineage = Set.of();
        boolean drawn = split != null && !split.chances.isEmpty();   // 系統を割合で先に決める職業
        if (drawn) {
            lineage = !fresh && storedGroup != null && split.chances.containsKey(storedGroup) && hasGroup(levels, storedGroup)
                    ? Set.of(storedGroup) : split.draw(levels);
        } else if (split != null && !fresh) {
            lineage = storedGroup != null && hasGroup(levels, storedGroup) ? Set.of(storedGroup) : split.decided(levels, picks);
        }

        // 1) 現在のレベルまで、候補の選択をそろえる
        Set<String> here = null;   // 村人のバイオームの印(biome を書いた候補の判定用。必要になったら調べる)
        for (int lv = 1; lv <= level; lv++) {
            Pool pool = levels.get(lv);
            if (pool == null) {
                picks.remove(lv);
                continue;
            }
            List<String> chosen = new ArrayList<>(picks.getOrDefault(lv, List.of()));
            // 設定から消えた候補。MythicMobs・Brewery のアイテムを今作れないだけの候補は、選んだまま残す
            chosen.removeIf(id -> !pool.offers.containsKey(id) && !pool.unavailable.contains(id));
            // 割合で決まった系統に合わない取引(前の版で混ざった分)は外す
            if (drawn && !lineage.isEmpty()) {
                Set<String> own = lineage;
                chosen.removeIf(id -> {
                    PickRule r = pool.rules.get(id);
                    return r != null && !holdsAny(r, own) && !split.allows(r, own);
                });
            }
            // 地図がまだ無い探検家の地図(設定を変えて地図になった取引など)は今作る。見つからなければ外す
            for (Iterator<String> it = chosen.iterator(); it.hasNext(); ) {
                String id = it.next();
                TradeOffer o = pool.offers.get(id);
                if (o == null || o.explorerMap == null || maps.containsKey(lv + ":" + id)) continue;
                if (findMap(villager, o, lv + ":" + id, maps, misses)) mapsChanged = true;
                else it.remove();
            }
            int target = Math.min(pool.pickFor(lineage), pool.offers.size() + pool.unavailable.size());
            if (chosen.size() > target) chosen = new ArrayList<>(chosen.subList(0, target));
            List<String> remaining = new ArrayList<>(pool.offers.keySet());
            remaining.removeAll(chosen);
            if (chosen.size() < target) {
                Set<String> held = split == null ? heldGroups(levels, picks, lv, chosen) : lineage;
                Set<String> slots = new HashSet<>();
                for (String id : chosen) {
                    PickRule r = pool.rules.get(id);
                    if (r != null && r.slot != null) slots.add(r.slot);
                }
                // 割合で系統を決める職業では、系統の中の細かい系統(弾薬の種類など)も揃いやすくする
                Set<String> sub = new HashSet<>();
                if (drawn) {
                    sub.addAll(heldGroups(levels, picks, lv, chosen));
                    sub.removeAll(split.chances.keySet());
                }
                if (here == null) here = BiomeTags.of(villager);
                List<TradeOffer> taken = new ArrayList<>();
                for (Map.Entry<Integer, List<String>> e : picks.entrySet()) {
                    if (e.getKey() == lv) continue;   // 上のレベルの分も見る(設定の変更で下のレベルを選び足すとき)
                    Pool p = levels.get(e.getKey());
                    if (p == null) continue;
                    for (String id : e.getValue()) {
                        TradeOffer t = p.offerOrHeld(id, previous.get(e.getKey() + ":" + id));
                        if (t != null) taken.add(t);
                    }
                }
                for (String id : chosen) {
                    TradeOffer t = pool.offerOrHeld(id, previous.get(lv + ":" + id));
                    if (t != null) taken.add(t);
                }
                while (chosen.size() < target) {
                    String next = pickWeighted(pool, remaining, held, sub, slots, here, taken, split);
                    if (next == null) break;
                    remaining.remove(next);
                    TradeOffer cand = pool.offers.get(next);
                    if (cand.explorerMap != null && !maps.containsKey(lv + ":" + next)) {
                        // 探検家の地図: 近くに未探索の構造物が無ければ、この取引は選ばない(バニラと同じ)
                        if (!findMap(villager, cand, lv + ":" + next, maps, misses)) continue;
                        mapsChanged = true;
                    }
                    chosen.add(next);
                    taken.add(cand);
                    PickRule r = pool.rules.get(next);
                    if (r != null) {
                        if (split == null) held.addAll(r.groups);
                        else if (held.isEmpty()) held = lineage = split.of(r);
                        if (drawn) for (String g : r.groups) if (!split.chances.containsKey(g)) sub.add(g);
                        if (r.slot != null) slots.add(r.slot);
                    }
                }
            }
            picks.put(lv, chosen);
        }
        if (split != null && !lineage.isEmpty()) {
            String group = lineage.iterator().next();
            if (!group.equals(storedGroup)) pdc.set(keyGroup, PersistentDataType.STRING, group);
        } else if (fresh) {
            pdc.remove(keyGroup);
        }

        // 2) 取引の並び(レベル順・選んだ順)
        List<String> order = new ArrayList<>();
        List<TradeOffer> offers = new ArrayList<>();
        Set<String> held = new LinkedHashSet<>();   // 選んであるが、アイテムを今作れない取引(記録を消さずに残す)
        for (Map.Entry<Integer, List<String>> e : picks.entrySet()) {
            if (e.getKey() > level) continue;
            Pool pool = levels.get(e.getKey());
            if (pool == null) continue;
            for (String id : e.getValue()) {
                String key = e.getKey() + ":" + id;
                if (pool.unavailable.contains(id)) held.add(key);
                TradeOffer o = pool.offerOrHeld(id, previous.get(key));
                if (o != null) {
                    order.add(key);
                    offers.add(o);
                }
            }
        }
        String wanted = hash + "|" + String.join(",", order);
        Set<String> keepMaps = new HashSet<>(order);
        keepMaps.addAll(held);
        if (maps.keySet().retainAll(keepMaps)) mapsChanged = true;
        // 地図が見つからなかった記録は、取引が変わらないとき(下の return false)も残す
        String missesText = encodeQualities(new TreeMap<>(misses));
        if (misses.isEmpty()) {
            if (storedMisses != null) pdc.remove(keyMapMisses);
        } else if (!missesText.equals(storedMisses)) {
            pdc.set(keyMapMisses, PersistentDataType.STRING, missesText);
        }

        // sell-brew のお酒の品質: 選ばれたときに決めて、そのまま持ち続ける(設定の範囲から外れたら決め直す)
        String storedQuality = pdc.get(keyQuality, PersistentDataType.STRING);
        Map<String, Integer> oldQ = fresh ? Map.of() : decodeQualities(storedQuality);
        Map<String, Integer> qualities = new java.util.LinkedHashMap<>();
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            Integer q = oldQ.get(order.get(i));
            if (o.randomEnchant != null) {
                // ランダムなエンチャント: 選ばれたときに種を決め、引き直すまで同じエンチャントを売る
                if (q == null || q < 0) q = ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE);
                qualities.put(order.get(i), q);
                continue;
            }
            if (!o.isSellBrew()) continue;
            if (q == null || q < o.qualityMin || q > o.qualityMax) {
                q = o.qualityMin + ThreadLocalRandom.current().nextInt(o.qualityMax - o.qualityMin + 1);
            }
            qualities.put(order.get(i), q);
        }
        for (String key : held) if (oldQ.containsKey(key)) qualities.put(key, oldQ.get(key));
        String qualityText = encodeQualities(qualities);
        boolean qualityChanged = !qualityText.equals(storedQuality == null ? "" : storedQuality);

        // ランダムなエンチャントは、種から選んだ結果も記録する(売れるエンチャントの種類が変わっても、同じものを売り続けるように)
        String storedChosen = pdc.get(keyChosen, PersistentDataType.STRING);
        Map<String, Enchants.Chosen> oldC = fresh ? Map.of() : Enchants.decodeChosen(storedChosen);
        Map<String, Enchants.Chosen> chosenEnchants = new LinkedHashMap<>();
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            if (o.randomEnchant == null) continue;
            String key = order.get(i);
            Integer seed = qualities.get(key);
            boolean kept = seed.equals(oldQ.get(key));
            Enchants.Chosen c = chosenFor(o, seed, kept ? oldC.get(key) : null, kept ? previous.get(key) : null);
            if (c != null) chosenEnchants.put(key, c);
        }
        for (String key : held) if (oldC.containsKey(key)) chosenEnchants.put(key, oldC.get(key));
        String chosenText = Enchants.encodeChosen(chosenEnchants);
        if (!chosenText.equals(storedChosen == null ? "" : storedChosen)) qualityChanged = true;

        // 値段のばらつき: 選ばれたときに乱数を決めて、引き直すまで同じ値段にする
        String storedVariance = pdc.get(keyVariance, PersistentDataType.STRING);
        Map<String, Integer> oldV = fresh ? Map.of() : decodeQualities(storedVariance);
        Map<String, Integer> rolls = new java.util.LinkedHashMap<>();
        for (int i = 0; i < offers.size(); i++) {
            if (offers.get(i).varyMode == 0) continue;
            Integer r = oldV.get(order.get(i));
            if (r == null || r < 0 || r > PriceVariance.ROLL_MAX) r = ThreadLocalRandom.current().nextInt(PriceVariance.ROLL_MAX + 1);
            rolls.put(order.get(i), r);
        }
        for (String key : held) if (oldV.containsKey(key)) rolls.put(key, oldV.get(key));
        String varianceText = encodeQualities(rolls);
        if (!varianceText.equals(storedVariance == null ? "" : storedVariance)) qualityChanged = true;

        if (!fresh && wanted.equals(storedRendered) && current.size() == offers.size() && !qualityChanged && !mapsChanged) {
            return false;
        }

        // 3) 取引を作る。前回と同じ取引は、使用回数・需要・特別価格を引き継ぐ
        List<MerchantRecipe> recipes = new ArrayList<>();
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            if (o.held) {
                // 今作れない取引は、並んでいるものをそのまま残す。評判・需要の値引きは止める(個数から引かれて安くなりすぎるため)
                MerchantRecipe shown = previous.get(order.get(i));
                recipes.add(rebuild(shown, o.buy, o.sell));
                continue;
            }
            MerchantRecipe r = o.isSellBrew()
                    ? sellBrewRecipe(o, qualities.get(order.get(i)), createBrew(o, qualities.get(order.get(i))))
                    : withMap(rolled(varied(o, rolls.get(order.get(i))), qualities.get(order.get(i)),
                            chosenEnchants.get(order.get(i))), maps.get(order.get(i))).toRecipe();
            MerchantRecipe old = previous.get(order.get(i));
            if (old != null) {
                r.setUses(Math.min(old.getUses(), r.getMaxUses()));
                r.setDemand(old.getDemand());
                r.setSpecialPrice(old.getSpecialPrice());
            }
            recipes.add(r);
        }
        villager.setRecipes(recipes);
        pdc.set(keyProfession, PersistentDataType.STRING, prof);
        pdc.set(keyPicks, PersistentDataType.STRING, encodePicks(picks));
        pdc.set(keyRendered, PersistentDataType.STRING, wanted);
        if (maps.isEmpty()) {
            pdc.remove(keyMaps);
        } else {
            pdc.set(keyMaps, PersistentDataType.STRING, ExplorerMaps.encode(maps));
        }
        if (qualities.isEmpty()) {
            pdc.remove(keyQuality);
        } else {
            pdc.set(keyQuality, PersistentDataType.STRING, qualityText);
        }
        if (chosenEnchants.isEmpty()) {
            pdc.remove(keyChosen);
        } else {
            pdc.set(keyChosen, PersistentDataType.STRING, chosenText);
        }
        if (rolls.isEmpty()) {
            pdc.remove(keyVariance);
        } else {
            pdc.set(keyVariance, PersistentDataType.STRING, varianceText);
        }
        return true;
    }

    /**
     * 探検家の地図を作って maps に入れる。見つからなければ misses に記録して false。
     * 構造物の検索は重い(サーバーが止まって見えることがある)ので、一度見つからなかった取引は、
     * 引き直すか地図の設定を変えるまで探し直さない(バニラも 1 回しか探さない)。
     */
    private static boolean findMap(Villager villager, TradeOffer o, String key, Map<String, ItemStack> maps,
                                   Map<String, Integer> misses) {
        int spec = o.explorerMap.toString().hashCode();
        Integer missed = misses.get(key);
        if (missed != null && missed == spec) return false;
        ItemStack map = ExplorerMaps.create(villager, o.explorerMap);
        if (map == null) {
            misses.put(key, spec);
            return false;
        }
        misses.remove(key);
        maps.put(key, map);
        return true;
    }

    // ------------------------------------------------------------------ 系統(group)による選び方

    /** 村人がすでに持っている取引の系統(lv より前のレベルで選んだもの + このレベルで選んだもの) */
    private static Set<String> heldGroups(TreeMap<Integer, Pool> levels, TreeMap<Integer, List<String>> picks,
                                          int lv, List<String> chosenNow) {
        Set<String> held = new HashSet<>();
        for (Map.Entry<Integer, List<String>> e : picks.entrySet()) {
            if (e.getKey() >= lv) continue;
            Pool p = levels.get(e.getKey());
            if (p == null) continue;
            for (String id : e.getValue()) {
                PickRule r = p.rules.get(id);
                if (r != null) held.addAll(r.groups);
            }
        }
        Pool p = levels.get(lv);
        for (String id : chosenNow) {
            PickRule r = p.rules.get(id);
            if (r != null) held.addAll(r.groups);
        }
        return held;
    }

    /** この職業の候補に、その系統のものがあるか(今は作れない取引も数える) */
    private static boolean hasGroup(TreeMap<Integer, Pool> levels, String group) {
        for (Pool p : levels.values()) for (PickRule r : p.rules.values()) if (r.groups.contains(group)) return true;
        return false;
    }

    /**
     * 残りの候補から 1 つを重み付きで選ぶ。
     *   重み = weight(省略時 1) × (すでに持っている系統なら group-bonus)
     *   follow-only の候補は、その系統をすでに持っているときだけ選ばれる
     *   always の候補は、ランダムより先に必ず選ばれる(書いた順)
     *   slot が同じ候補は、このレベルで 1 つまで(slots = すでに埋まった slot)
     *   すでに持っている取引(taken。前のレベルの分も含む)と同じ品物の候補は選ばない(allow-duplicate の取引は別)
     * split があれば(trades.group-split)、held はその村人の系統 1 つだけで、ほかの系統の候補は選ばない:
     *   村人の系統 = weight × bonus / default-group・系統の無い候補 = weight / 系統が決まる前 = どの候補も weight
     * sub は、系統を割合で決める職業の細かい系統(弾薬の種類など)。同じものを持っていれば group-bonus 倍。
     * 選べる候補がなければ null。
     */
    private String pickWeighted(Pool pool, List<String> remaining, Set<String> held, Set<String> sub,
                                Set<String> slots, Set<String> here,
                                List<TradeOffer> taken, GroupSplit split) {
        for (String id : remaining) {
            PickRule r = pool.rules.get(id);
            if (r == null || !r.always) continue;
            if (!r.biomeMatches(here)) continue;
            if (alreadyTaken(pool.offers.get(id), taken)) continue;
            if (r.slot != null && slots.contains(r.slot)) continue;
            if (r.followOnly && !holdsAny(r, held)) continue;
            return id;
        }
        List<String> ids = new ArrayList<>();
        List<Double> weights = new ArrayList<>();
        double total = 0;
        for (String id : remaining) {
            if (alreadyTaken(pool.offers.get(id), taken)) continue;
            PickRule r = pool.rules.get(id);
            double wgt = 1;
            if (r != null) {
                if (!r.biomeMatches(here)) continue;
                if (r.slot != null && slots.contains(r.slot)) continue;
                boolean match = holdsAny(r, held);
                if (r.followOnly && !match) continue;
                if (split != null && !match && !split.allows(r, held)) continue;
                wgt = r.weight * (match ? (split != null ? split.bonus : groupBonus) : 1);
                if (holdsAny(r, sub)) wgt *= groupBonus;
            }
            if (wgt <= 0) continue;
            ids.add(id);
            weights.add(wgt);
            total += wgt;
        }
        if (ids.isEmpty()) return null;
        double x = ThreadLocalRandom.current().nextDouble(total);
        for (int i = 0; i < ids.size(); i++) {
            x -= weights.get(i);
            if (x < 0) return ids.get(i);
        }
        return ids.get(ids.size() - 1);
    }

    /**
     * 同じ品物の取引を、この村人・行商人がすでに持っているか(TradeOffer.sameGoods)。
     * どちらかの取引に allow-duplicate: true があれば、同じ品物でも並べてよいので数えない。
     */
    private boolean alreadyTaken(TradeOffer o, List<TradeOffer> taken) {
        if (o == null) return false;
        for (TradeOffer t : taken) {
            if (o.allowDuplicate || t.allowDuplicate) continue;
            if (o.sameGoods(t, currency)) return true;
        }
        return false;
    }

    private static boolean holdsAny(PickRule r, Set<String> held) {
        for (String g : r.groups) if (held.contains(g)) return true;
        return false;
    }

    // ------------------------------------------------------------------ ランダムなエンチャント

    /**
     * random-enchant / random-book の取引を、村人の種で具体的な取引にする(エンチャント済みのアイテムと値段)。
     * 種が無ければ設定のまま。
     */
    /** 探検家の地図の取引に、村人ごとに作った地図を入れる(無ければ設定のまま) */
    static TradeOffer withMap(TradeOffer o, ItemStack map) {
        if (o.explorerMap == null || map == null) return o;
        return o.withRoll(o.buy, map.clone(), o.priceValue);
    }

    // ------------------------------------------------------------------ 値段のばらつき(price-variance)

    /**
     * 読み込んだ全取引(職業 + 行商人)を見て、ばらつかせる取引と幅を決める(PriceVariance の説明を参照)。
     *   対象: price の取引、buy に通貨を直接書いて品物を売る取引、品物を買い取って通貨を払う取引(sell が通貨・reward)
     *   対象外: お酒(sell-brew・buy-brew)、random-enchant・random-book(もともとランダム)、通貨どうしの両替
     * 同じ品物を売る取引と買い取る取引の両方があるときは、プレイヤーに不利な向きにだけばらつかせる。
     * 設定の値段のままで「買い取り 1 個の代金 > 売値 1 個」になっている品物は、警告を出す。
     */
    private void applyVarianceBounds(Map<String, TreeMap<Integer, Pool>> profs, Pool wandering) {
        List<TradeOffer> all = new ArrayList<>();
        List<String> where = new ArrayList<>();
        for (Map.Entry<String, TreeMap<Integer, Pool>> e : profs.entrySet()) {
            for (Map.Entry<Integer, Pool> lv : e.getValue().entrySet()) {
                for (TradeOffer o : lv.getValue().offers.values()) {
                    all.add(o);
                    where.add(e.getKey() + "." + lv.getKey());
                }
            }
        }
        if (wandering != null) {
            for (TradeOffer o : wandering.offers.values()) {
                all.add(o);
                where.add("wandering-trader");
            }
        }
        // 品物ごとの、売値(1 個あたりの最安)と買い取り額(1 個あたりの最高)
        List<ItemStack> sold = new ArrayList<>();
        List<ItemStack> bought = new ArrayList<>();
        for (TradeOffer o : all) {
            int side = side(o);
            if (side == 1) sold.add(o.sell);
            if (side == -1) bought.add(o.buy.get(0));
        }
        for (int i = 0; i < all.size(); i++) {
            TradeOffer o = all.get(i);
            o.varyMode = 0;
            int side = side(o);
            if (side == 0) continue;
            ItemStack item = side == 1 ? o.sell : o.buy.get(0);
            boolean twoSided = containsSimilar(side == 1 ? bought : sold, item);
            if (side == 1 && twoSided) {
                double sellUnit = (double) payValue(o) / Math.max(1, o.sell.getAmount());
                for (TradeOffer b : all) {
                    if (side(b) != -1 || !b.buy.get(0).isSimilar(item)) continue;
                    double buyUnit = (double) currency.unitValue(b.sell) * b.sell.getAmount() / Math.max(1, b.buy.get(0).getAmount());
                    if (buyUnit > sellUnit + 1e-9) {
                        warn(where.get(i) + ": " + item.getType().name() + " は買い取り(1 個 " + fmt(buyUnit)
                                + ")が売値(1 個 " + fmt(sellUnit) + ")より高く、差額で儲かります");
                    }
                }
            }
            double v = Double.isNaN(o.variance) ? priceVariance : o.variance;
            if (v <= 0 || o.isSellBrew() || o.isBuyBrew() || o.randomEnchant != null) continue;
            double[] b = PriceVariance.bounds(v, twoSided);
            o.varyMin = b[0];
            o.varyMax = b[1];
            o.varyMode = o.priceValue > 0 ? 1 : 2;
        }
    }

    private static String fmt(double d) {
        return String.format(Locale.ROOT, "%.2f", d);
    }

    private static boolean containsSimilar(List<ItemStack> list, ItemStack item) {
        for (ItemStack s : list) if (s.isSimilar(item)) return true;
        return false;
    }

    /**
     * 取引の向き。1 = 村人が品物を売る(プレイヤーが通貨を払う)、-1 = 村人が品物を買い取る(通貨を払う)、0 = どちらでもない
     */
    private int side(TradeOffer o) {
        if (o.isBuyBrew() || o.isSellBrew() || o.buy.isEmpty()) return 0;
        boolean sellIsMoney = currency.unitValue(o.sell) > 0;
        boolean firstIsMoney = o.priceValue > 0 || currency.unitValue(o.buy.get(0)) > 0;
        if (!sellIsMoney && firstIsMoney) return 1;
        if (sellIsMoney && !firstIsMoney) return -1;
        return 0;
    }

    /** 村人が売る取引で、プレイヤーが払う通貨の金額(エメラルド換算。品物の分は数えない) */
    private int payValue(TradeOffer o) {
        if (o.priceValue > 0) return o.priceValue;
        return currency.unitValue(o.buy.get(0)) * o.buy.get(0).getAmount();
    }

    /** 村人ごとの乱数で値段をばらつかせた取引。対象でなければそのまま */
    TradeOffer varied(TradeOffer o, Integer roll) {
        if (o.varyMode == 0 || roll == null) return o;
        double f = PriceVariance.factor(o.varyMin, o.varyMax, roll);
        if (o.varyMode == 1) {
            int target = PriceVariance.scale(o.priceValue, f, o.varyMin, Integer.MAX_VALUE);
            // 通貨で表せる金額まで上げる(上げる向きなので、差額の決まりは崩れない)
            for (int value = target; value <= target + 100; value++) {
                List<ItemStack> coins = currency.splitPrice(value, 2 - o.extraBuy.size());
                if (coins == null) continue;
                List<ItemStack> merged = new ArrayList<>(coins);
                merged.addAll(o.extraBuy);
                return o.withRoll(merged, o.sell, value);
            }
            return o;
        }
        // 1 欄目の個数を変える(通貨を直接書いた売り取引なら払う通貨、買い取りなら払う品物)
        ItemStack first = o.buy.get(0);
        int cap = Math.max(1, Math.min(64, first.getMaxStackSize()));
        int amount = PriceVariance.scale(first.getAmount(), f, o.varyMin, cap);
        if (amount == first.getAmount()) return o;
        List<ItemStack> buy = new ArrayList<>(o.buy);
        ItemStack changed = first.clone();
        changed.setAmount(amount);
        buy.set(0, changed);
        return o.withRoll(buy, o.sell, o.priceValue);
    }

    /** この村人が売る、ランダムなエンチャントの中身。記録(stored)が今の設定のものならそれ、記録が無ければ並んでいる取引に合わせる */
    private Enchants.Chosen chosenFor(TradeOffer o, Integer seed, Enchants.Chosen stored, MerchantRecipe shown) {
        if (o.randomEnchant == null || seed == null) return null;
        if (stored != null) {
            return stored.signature() == o.randomEnchant.signature(o.sell) ? stored : o.randomEnchant.choose(o.sell, seed);
        }
        int value = 0;
        if (shown != null) for (ItemStack in : shown.getIngredients()) value += currency.unitValue(in) * in.getAmount();
        return o.randomEnchant.adopt(o.sell, o.priceValue, seed, shown == null ? null : shown.getResult(), value);
    }

    TradeOffer rolled(TradeOffer o, Integer seed, Enchants.Chosen chosen) {
        if (o.randomEnchant == null || seed == null) return o;
        Enchants.Rolled r = o.randomEnchant.roll(o.sell, o.priceValue, seed, chosen);
        List<ItemStack> buy = o.buy;
        int price = o.priceValue;
        if (o.priceValue > 0 && r.price() != o.priceValue) {
            List<ItemStack> coins = currency.splitPriceNear(r.price(), 2 - o.extraBuy.size());
            if (coins != null) {
                List<ItemStack> merged = new ArrayList<>(coins);
                merged.addAll(o.extraBuy);
                buy = merged;
                price = r.price();
            }
        }
        return o.withRoll(buy, r.item(), price);
    }

    // ------------------------------------------------------------------ お酒を売る(sell-brew)

    /** その品質のお酒を作る。作れなければ設定を読んだときのお酒(基準の品質) */
    private ItemStack createBrew(TradeOffer o, int quality) {
        try {
            ItemStack item = plugin.brews().create(o.sellBrew, quality, this::warn);
            if (item != null) return item;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            warn("お酒 \"" + o.sellBrew + "\" を作れませんでした: " + ex);
        }
        return o.sell.clone();
    }

    /** sell-brew の設定どおりの取引: 品質に応じた値段(下限あり)を通貨アイテムに分け、item(そのお酒)を売る */
    MerchantRecipe sellBrewRecipe(TradeOffer o, int quality, ItemStack item) {
        int value = plugin.brewBuy().sellPrice(o, quality);
        List<ItemStack> coins = currency.splitPriceNear(value, 2 - o.extraBuy.size());
        MerchantRecipe r = new MerchantRecipe(item, 0, o.maxUses, o.playerXp, o.villagerXp, o.priceMultiplier);
        if (coins == null) {
            for (ItemStack in : o.buy) r.addIngredient(in.clone());
        } else {
            for (ItemStack c : coins) r.addIngredient(c.clone());
            for (ItemStack e : o.extraBuy) r.addIngredient(e.clone());
        }
        return r;
    }

    /** 村人に並んでいる取引それぞれの、sell-brew のお酒の品質(sell-brew 以外は null)。並びは村人の取引と同じ */
    List<Integer> qualitiesInOrder(Villager villager) {
        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        List<String> entries = renderedEntries(pdc.get(keyRendered, PersistentDataType.STRING));
        Map<String, Integer> q = decodeQualities(pdc.get(keyQuality, PersistentDataType.STRING));
        List<Integer> out = new ArrayList<>();
        for (String e : entries) out.add(q.get(e));
        return out;
    }

    private static List<String> renderedEntries(String rendered) {
        if (rendered == null) return List.of();
        int bar = rendered.indexOf('|');
        String list = bar >= 0 ? rendered.substring(bar + 1) : "";
        return list.isEmpty() ? List.of() : List.of(list.split(","));
    }

    // "1:id=7;3:id2=4"
    static String encodeQualities(Map<String, Integer> q) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> e : q.entrySet()) parts.add(e.getKey() + "=" + e.getValue());
        return String.join(";", parts);
    }

    static Map<String, Integer> decodeQualities(String s) {
        Map<String, Integer> out = new HashMap<>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(";")) {
            int eq = part.lastIndexOf('=');
            if (eq <= 0) continue;
            try {
                out.put(part.substring(0, eq), Integer.parseInt(part.substring(eq + 1)));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 通貨の値動き(評判・村の英雄・需要)

    /**
     * 村人に並んでいる取引の、それぞれの元になった設定(TradeOffer)。並びは村人の取引と同じ。
     * 設定が変わってまだ作り直していない村人、設定にない職業の村人は null。
     */
    List<TradeOffer> offersInOrder(Villager villager) {
        String prof = professionKey(villager);
        TreeMap<Integer, Pool> levels = byProfession.get(prof);
        if (levels == null) return null;
        String rendered = villager.getPersistentDataContainer().get(keyRendered, PersistentDataType.STRING);
        if (rendered == null) return null;
        int bar = rendered.indexOf('|');
        if (bar < 0 || !rendered.substring(0, bar).equals(professionHash.get(prof))) return null;
        String list = rendered.substring(bar + 1);
        List<TradeOffer> out = new ArrayList<>();
        if (list.isEmpty()) return out;
        Map<String, Integer> seeds = null;
        Map<String, Enchants.Chosen> chosen = null;
        Map<String, Integer> rolls = null;
        Map<String, ItemStack> mapItems = null;
        List<MerchantRecipe> current = villager.getRecipes();
        for (String entry : list.split(",")) {
            int colon = entry.indexOf(':');
            if (colon <= 0) return null;
            try {
                Pool pool = levels.get(Integer.parseInt(entry.substring(0, colon)));
                MerchantRecipe shown = out.size() < current.size() ? current.get(out.size()) : null;
                TradeOffer o = pool == null ? null : pool.offerOrHeld(entry.substring(colon + 1), shown);
                if (o == null) return null;
                if (o.varyMode != 0) {
                    if (rolls == null) {
                        rolls = decodeQualities(villager.getPersistentDataContainer().get(keyVariance, PersistentDataType.STRING));
                    }
                    o = varied(o, rolls.get(entry));
                }
                if (o.randomEnchant != null) {
                    if (seeds == null) {
                        seeds = decodeQualities(villager.getPersistentDataContainer().get(keyQuality, PersistentDataType.STRING));
                    }
                    if (chosen == null) {
                        chosen = Enchants.decodeChosen(villager.getPersistentDataContainer().get(keyChosen, PersistentDataType.STRING));
                    }
                    Integer seed = seeds.get(entry);
                    o = rolled(o, seed, chosenFor(o, seed, chosen.get(entry), shown));
                }
                if (o.explorerMap != null) {
                    if (mapItems == null) {
                        mapItems = ExplorerMaps.decode(villager.getPersistentDataContainer().get(keyMaps, PersistentDataType.STRING));
                    }
                    o = withMap(o, mapItems.get(entry));
                }
                out.add(o);
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return out;
    }

    /**
     * 取引画面を開いたプレイヤー向けに、通貨の取引を作り直す。
     *   price の取引:     バニラの値動き(需要・評判・村の英雄)を金額で計算して通貨アイテムに分け直す
     *   buy にエメラルドブロックなどの通貨を直接書いた取引も同じ(個数から引くと、値引きが価値の分だけ何倍にもなるため)
     *   buy-brew の取引:  基準の品質のお酒の買い取り額(評判・村の英雄のボーナス込み)を表示する
     *   sell-brew の取引: その村人のお酒の品質の値段に、需要・評判・村の英雄を掛ける(標準の値段の下限あり)
     * どちらもバニラ自身の値動きは止める(価格係数 0・特別価格 0)。
     * @return 閉じるまでの間の取引の状態(閉じたときに restoreCurrency で元に戻す)。対象の取引が無ければ null
     */
    TradeSession personalize(Villager villager, org.bukkit.entity.Player player, MerchantInventory inventory) {
        if (!enabled) return null;
        List<TradeOffer> offers = offersInOrder(villager);
        if (offers == null) return null;
        List<MerchantRecipe> current = villager.getRecipes();
        if (current.size() != offers.size()) return null;

        int reputation = Pricing.reputation(villager, player);
        int hero = Pricing.heroAmplifier(player);
        List<Integer> qualities = qualitiesInOrder(villager);
        boolean any = false;
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            MerchantRecipe cur = current.get(i);
            if (o.held) {
                any = true;
                villager.setRecipe(i, rebuild(cur, o.buy, o.sell));   // 村の英雄の値引きも止める
                continue;
            }
            if (o.isSellBrew()) {
                any = true;
                Integer q = i < qualities.size() ? qualities.get(i) : null;
                if (q == null) continue;
                int value = plugin.brewBuy().sellPersonalPrice(o, q, cur.getDemand(), reputation, hero);
                int slots = 2 - o.extraBuy.size();
                List<ItemStack> coins = currency.splitPriceNear(value, slots);
                // 値上がりで取引欄に収まらなければ、収まる一番高い金額
                if (coins == null) coins = currency.splitPriceBelow(value, slots, Math.min(value, plugin.brewBuy().sellPrice(o, q)));
                List<ItemStack> ing = new ArrayList<>();
                if (coins == null) {
                    // それでも分けられなければ、並んでいる値段のまま(バニラの値動きは止める)
                    for (ItemStack c : cur.getIngredients()) ing.add(c.clone());
                } else {
                    for (ItemStack c : coins) ing.add(c.clone());
                    for (ItemStack e : o.extraBuy) ing.add(e.clone());
                }
                villager.setRecipe(i, rebuild(cur, ing, cur.getResult().clone()));
                continue;
            }
            if (o.isBuyBrew()) {
                BrewBuyManager brewBuy = plugin.brewBuy();
                ItemStack pay = brewBuy.payoutStack(o, brewBuy.baseQuality(), villager, player);
                if (pay == null) continue;
                villager.setRecipe(i, rebuild(cur, List.of(o.buy.get(0).clone()), pay));
                any = true;
                continue;
            }
            int base = o.priceValue > 0 ? o.priceValue : directPrice(o);
            if (base <= 0) continue;
            any = true;
            List<ItemStack> extra = o.priceValue > 0 ? o.extraBuy : goodsOf(o);
            int value = Pricing.adjustPrice(base, cur.getDemand(), o.priceMultiplier, reputation, hero);
            // ちょうど分けられない金額は、分けられる一番近い金額まで上げる。値上がりで取引欄に収まらなければ、収まる一番高い金額
            // (バニラの値動きに任せると、通貨の個数から引かれて値引きが大きくなりすぎる)。値動きが無ければ設定に書いた通貨のまま
            List<ItemStack> coins = null;
            if (value != base) {
                coins = currency.splitPriceNear(value, 2 - extra.size());
                if (coins == null) coins = currency.splitPriceBelow(value, 2 - extra.size(), base);
            }
            List<ItemStack> ing = new ArrayList<>();
            if (coins == null) {
                for (ItemStack b : o.buy) ing.add(b.clone());
            } else {
                for (ItemStack c : coins) ing.add(c.clone());
                for (ItemStack e : extra) ing.add(e.clone());
            }
            villager.setRecipe(i, rebuild(cur, ing, o.sell.clone()));
        }
        return any ? new TradeSession(villager, player, inventory, offers) : null;
    }

    /**
     * buy に通貨アイテムを直接書いて品物を売る取引で、払う金額(エメラルド換算)。
     * エメラルドだけの取引は、個数 = 金額でバニラの値動きと同じになるので対象にしない(0 を返す)。
     */
    private int directPrice(TradeOffer o) {
        if (o.held || o.priceValue > 0 || side(o) != 1) return 0;
        int total = 0;
        boolean onlyEmerald = true;
        for (ItemStack b : o.buy) {
            int unit = currency.unitValue(b);
            total += unit * b.getAmount();
            if (unit > 1) onlyEmerald = false;
        }
        return onlyEmerald ? 0 : total;
    }

    /** buy のうち、通貨でないアイテム */
    private List<ItemStack> goodsOf(TradeOffer o) {
        List<ItemStack> out = new ArrayList<>();
        for (ItemStack b : o.buy) if (currency.unitValue(b) == 0) out.add(b);
        return out;
    }

    /**
     * 取引の中身を差し替える。使用回数・在庫数・経験値・需要はそのまま、バニラの値動きは止める。
     */
    static MerchantRecipe rebuild(MerchantRecipe cur, List<ItemStack> ingredients, ItemStack result) {
        MerchantRecipe r = new MerchantRecipe(result, cur.getUses(), cur.getMaxUses(),
                cur.hasExperienceReward(), cur.getVillagerExperience(), 0f, cur.getDemand(), 0);
        r.setIngredients(ingredients);
        return r;
    }

    /** personalize・取引画面で書き換えた取引を、設定どおりに戻す(使用回数・需要はそのまま)。 */
    void restoreCurrency(Villager villager) {
        restoreCurrency(villager, offersInOrder(villager));
    }

    /** 取引画面を開いたときの設定(offers)で戻す。開いている間に /vk reload されても、開いたときの取引に戻せるように。 */
    void restoreCurrency(Villager villager, List<TradeOffer> offers) {
        if (offers == null) return;
        List<MerchantRecipe> current = villager.getRecipes();
        if (current.size() != offers.size()) return;
        List<Integer> qualities = qualitiesInOrder(villager);
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            if (o.held) continue;
            MerchantRecipe cur = current.get(i);
            Integer q = o.isSellBrew() && i < qualities.size() ? qualities.get(i) : null;
            MerchantRecipe r = q != null ? sellBrewRecipe(o, q, cur.getResult().clone()) : o.toRecipe();
            r.setUses(Math.min(cur.getUses(), r.getMaxUses()));
            r.setDemand(cur.getDemand());
            villager.setRecipe(i, r);
        }
    }

    static String professionKey(Villager villager) {
        try {
            Villager.Profession p = villager.getProfession();
            if (p == null || p.getKey() == null) return "";
            return p.getKey().getKey().toLowerCase(Locale.ROOT);
        } catch (RuntimeException ex) {
            return "";
        }
    }

    /** 無職・ニットウィット以外 */
    static boolean isEmployed(Villager villager) {
        String p = professionKey(villager);
        return !p.isEmpty() && !p.equals("none") && !p.equals("nitwit");
    }

    // "1=a,b;2=c,d"
    static String encodePicks(TreeMap<Integer, List<String>> picks) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<Integer, List<String>> e : picks.entrySet()) {
            parts.add(e.getKey() + "=" + String.join(",", e.getValue()));
        }
        return String.join(";", parts);
    }

    static TreeMap<Integer, List<String>> decodePicks(String s) {
        TreeMap<Integer, List<String>> out = new TreeMap<>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            try {
                int lv = Integer.parseInt(part.substring(0, eq));
                String ids = part.substring(eq + 1);
                List<String> list = new ArrayList<>();
                if (!ids.isEmpty()) Collections.addAll(list, ids.split(","));
                out.put(lv, list);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private void warn(String msg) {
        plugin.getLogger().warning("[config] " + msg);
    }

    // ------------------------------------------------------------------ data

    interface Warner {
        void warn(String msg);
    }

    static final class Pool {
        final int pick;
        /** 系統名 → その系統の村人だけ、pick の代わりに使う選ぶ数(group-pick) */
        final Map<String, Integer> groupPicks;
        final LinkedHashMap<String, TradeOffer> offers;
        /** 取引 ID → 選び方(group・weight・follow-only・always・slot)。書いていない取引は入らない */
        final Map<String, PickRule> rules;

        /** 設定にはあるが、MythicMobs・Brewery のアイテムを今は作れない取引の ID。新しくは選ばず、選んである村人からは消さない */
        final Set<String> unavailable;
        /** そのうち buy-brew のもの(お酒を確かめられないので、並べたまま取引は止める) */
        final Set<String> unavailableBrews;
        /** 今は作れない取引のうち enchant のあるもの → 付くはずのエンチャントの数 */
        final Map<String, Integer> enchantCounts;

        Pool(int pick, LinkedHashMap<String, TradeOffer> offers, Map<String, PickRule> rules) {
            this(pick, offers, rules, Set.of(), Set.of(), Map.of(), Map.of());
        }

        Pool(int pick, LinkedHashMap<String, TradeOffer> offers, Map<String, PickRule> rules, Set<String> unavailable,
             Set<String> unavailableBrews, Map<String, Integer> enchantCounts, Map<String, Integer> groupPicks) {
            this.pick = pick;
            this.groupPicks = groupPicks;
            this.offers = offers;
            this.rules = rules;
            this.unavailable = unavailable;
            this.unavailableBrews = unavailableBrews;
            this.enchantCounts = enchantCounts;
        }

        /** この系統の村人がこのレベルで選ぶ数 */
        int pickFor(Set<String> lineage) {
            for (String g : lineage) if (groupPicks.containsKey(g)) return groupPicks.get(g);
            return pick;
        }

        /** 取引の設定。今は作れない取引なら、村人に並んでいる取引(shown)をそのまま使う仮の設定。どちらも無ければ null */
        TradeOffer offerOrHeld(String id, MerchantRecipe shown) {
            TradeOffer o = offers.get(id);
            if (o != null || shown == null || !unavailable.contains(id)) return o;
            // 前の版が、エンチャントの付いていないまま並べた品は残さない
            if (Enchants.count(shown.getResult()) < enchantCounts.getOrDefault(id, 0)) return null;
            TradeOffer t = TradeOffer.held(id, shown);
            t.heldBrew = unavailableBrews.contains(id);
            return t;
        }

        // 選び方(rules)はハッシュに入れない: group や weight を変えても、選ばれている取引を作り直さない
        @Override
        public String toString() {
            return "pick=" + pick + offers + (unavailable.isEmpty() ? "" : "/unavailable=" + unavailable);
        }
    }

    /**
     * 系統ごとに取引を分ける職業の設定(trades.group-split)。村人の系統は 1 つだけで、最初に選ばれた取引の系統になる。
     * その村人には、その系統と defaultGroup(と系統の無い候補)だけが並ぶ。
     * chances(groups)があれば、取引を選ぶ前に、村人ごとにその割合で系統を決める。
     */
    record GroupSplit(String defaultGroup, double bonus, Map<String, Double> chances) {

        /** chances の割合で系統を 1 つ決める。この職業の候補に無い系統は除く。決められなければ空 */
        Set<String> draw(TreeMap<Integer, Pool> levels) {
            List<String> names = new ArrayList<>();
            double total = 0;
            for (Map.Entry<String, Double> e : chances.entrySet()) {
                if (e.getValue() <= 0 || !hasGroup(levels, e.getKey())) continue;
                names.add(e.getKey());
                total += e.getValue();
            }
            if (names.isEmpty()) return Set.of();
            double x = ThreadLocalRandom.current().nextDouble(total);
            for (String n : names) {
                x -= chances.get(n);
                if (x < 0) return Set.of(n);
            }
            return Set.of(names.get(names.size() - 1));
        }

        /** この取引で決まる系統(系統の無い取引なら空) */
        Set<String> of(PickRule r) {
            if (r == null || r.groups.isEmpty()) return Set.of();
            return Set.of(defaultGroup != null && r.groups.contains(defaultGroup) ? defaultGroup : r.groups.iterator().next());
        }

        /**
         * 系統を記録していない村人(1.18.0 以前)の系統を、選んである取引から決める。決まらなければ空。
         * 前の版で系統が混ざった村人では、defaultGroup 以外で最初のもの。
         */
        Set<String> decided(TreeMap<Integer, Pool> levels, TreeMap<Integer, List<String>> picks) {
            Set<String> found = Set.of();
            for (Map.Entry<Integer, List<String>> e : picks.entrySet()) {
                Pool p = levels.get(e.getKey());
                if (p == null) continue;
                for (String id : e.getValue()) {
                    Set<String> g = of(p.rules.get(id));
                    if (g.isEmpty()) continue;
                    if (!g.contains(defaultGroup == null ? "" : defaultGroup)) return g;
                    found = g;
                }
            }
            return found;
        }

        /** 村人の系統でない候補を、並べてよいか */
        boolean allows(PickRule r, Set<String> decided) {
            return decided.isEmpty() || r.groups.isEmpty() || (defaultGroup != null && r.groups.contains(defaultGroup));
        }
    }

    /**
     * 候補の選ばれ方。
     *   group:       系統の名前(1 つか、リスト)。同じ系統をすでに持っている村人ほど選ばれやすい
     *   weight:      選ばれやすさ(省略時 1)
     *   follow-only: true なら、その系統をすでに持っている村人にだけ出る(系統の「次の段階」)
     *   always:      true なら、ランダムより先に必ず選ぶ(pick の数に含む)。残りの枠をほかの候補からランダムに選ぶ
     *   slot:        枠の名前。同じ slot の候補は、そのレベルで 1 つまでしか選ばれない
     */
    record PickRule(Set<String> groups, double weight, boolean followOnly, boolean always, String slot, Set<String> biomes) {

        /** biome を書いていなければどこでも。書いていれば、村人・行商人の印のどれかが合うときだけ */
        boolean biomeMatches(Set<String> here) {
            if (biomes.isEmpty()) return true;
            if (here == null) return false;
            for (String b : biomes) if (here.contains(b)) return true;
            return false;
        }

        static PickRule parse(Map<?, ?> raw, String where, Warner w) {
            Object g = raw.get("group");
            Object wt = raw.get("weight");
            Object fo = raw.get("follow-only");
            Object al = raw.get("always");
            Object sl = raw.get("slot");
            Object bi = raw.get("biome");
            if (g == null && wt == null && fo == null && al == null && sl == null && bi == null) return null;
            Set<String> biomes = new HashSet<>();
            if (bi != null) {
                List<?> list = bi instanceof List<?> l ? l : List.of(bi.toString().split(","));
                for (Object o : list) {
                    String b = o == null ? "" : o.toString().trim().toLowerCase(Locale.ROOT);
                    if (b.isEmpty()) continue;
                    if (!BiomeTags.KNOWN.contains(b)) {
                        w.warn(where + ": biome「" + b + "」は使えません(使えるのは " + String.join(", ", new java.util.TreeSet<>(BiomeTags.KNOWN)) + ")");
                        continue;
                    }
                    biomes.add(b);
                }
            }
            Set<String> groups = new LinkedHashSet<>();   // 書いた順(group-split では最初の系統を使う)
            if (g instanceof List<?> list) {
                for (Object o : list) if (o != null) groups.add(o.toString().trim().toLowerCase(Locale.ROOT));
            } else if (g != null) {
                groups.add(g.toString().trim().toLowerCase(Locale.ROOT));
            }
            groups.remove("");
            double weight = 1;
            if (wt != null) {
                try {
                    weight = Double.parseDouble(wt.toString().trim());
                } catch (NumberFormatException ex) {
                    w.warn(where + ": weight は数字で書いてください (" + wt + ")");
                }
            }
            boolean followOnly = fo != null && Boolean.parseBoolean(fo.toString().trim());
            if (followOnly && groups.isEmpty()) {
                w.warn(where + ": follow-only には group も書いてください(この取引は選ばれません)");
            }
            boolean always = al != null && Boolean.parseBoolean(al.toString().trim());
            String slot = sl == null ? null : sl.toString().trim().toLowerCase(Locale.ROOT);
            if (slot != null && slot.isEmpty()) slot = null;
            return new PickRule(groups, Math.max(0, weight), followOnly, always, slot, Set.copyOf(biomes));
        }
    }

    static final class TradeOffer {
        final String id;
        final List<ItemStack> buy;
        final ItemStack sell;
        final int maxUses;
        final int villagerXp;
        final float priceMultiplier;
        final boolean playerXp;
        /** price で書いた金額(エメラルド換算)。price を使っていなければ 0 */
        final int priceValue;
        /** buy に書いたアイテム(price の通貨アイテムを除く) */
        final List<ItemStack> extraBuy;
        /** buy-brew(お酒の買い取り)のレシピ名。買い取りでなければ null */
        final String brewRecipe;
        /** buy-brew: お酒から読んだレシピ名と比べる形(小文字・色コードなし) */
        final String brewCanonical;
        /** buy-brew: 基準の品質のときの買い取り額(エメラルド換算) */
        final int rewardValue;
        /** sell-brew(お酒を売る)のレシピ名。お酒を売る取引でなければ null */
        final String sellBrew;
        /** sell-brew: 村人ごとに決めるお酒の品質の範囲 */
        final int qualityMin;
        final int qualityMax;

        private TradeOffer(String id, List<ItemStack> buy, ItemStack sell, int maxUses, int villagerXp,
                           float priceMultiplier, boolean playerXp, int priceValue, List<ItemStack> extraBuy,
                           String brewRecipe, String brewCanonical, int rewardValue,
                           String sellBrew, int qualityMin, int qualityMax) {
            this.id = id;
            this.buy = buy;
            this.sell = sell;
            this.maxUses = maxUses;
            this.villagerXp = villagerXp;
            this.priceMultiplier = priceMultiplier;
            this.playerXp = playerXp;
            this.priceValue = priceValue;
            this.extraBuy = extraBuy;
            this.brewRecipe = brewRecipe;
            this.brewCanonical = brewCanonical;
            this.rewardValue = rewardValue;
            this.sellBrew = sellBrew;
            this.qualityMin = qualityMin;
            this.qualityMax = qualityMax;
        }

        /** random-enchant / random-book の設定(無ければ null)。村人ごとの種で rolled() が具体的にする */
        Enchants.RandomSpec randomEnchant;
        /** explorer-map の設定(無ければ null) */
        ExplorerMaps.Spec explorerMap;
        /** この取引に書いた price-variance(書いていなければ NaN = trades.price-variance を使う) */
        double variance = Double.NaN;
        /** allow-duplicate: 同じ品物の取引がほかにあっても、同じ村人に並べてよい */
        boolean allowDuplicate;
        /** 値段のばらつき: 0 = しない、1 = price を変える、2 = 1 欄目の個数を変える。幅は varyMin〜varyMax 倍 */
        int varyMode;
        double varyMin = 1;
        double varyMax = 1;

        /** 今はアイテムを作れないため、村人に並んでいる取引をそのまま残しているもの(held() で作る) */
        boolean held;
        /** held のうち、お酒の買い取り(buy-brew)だったもの */
        boolean heldBrew;

        static TradeOffer held(String id, MerchantRecipe shown) {
            List<ItemStack> buy = new ArrayList<>();
            for (ItemStack in : shown.getIngredients()) if (in != null && !in.getType().isAir()) buy.add(in.clone());
            TradeOffer t = new TradeOffer(id, buy, shown.getResult().clone(), shown.getMaxUses(), shown.getVillagerExperience(),
                    shown.getPriceMultiplier(), shown.hasExperienceReward(), 0, List.of(), null, null, 0, null, 0, 0);
            t.held = true;
            return t;
        }

        /**
         * 取引 ID。id の指定がなければ「払う品 > もらう品」(個数・金額・品質を含まない)。個数を変えても同じ取引として扱われる。
         * アイテムを作れないときにも同じ ID になるよう、設定の文字だけから決める。決められなければ null。
         */
        static String idOf(Map<?, ?> raw) {
            Object idRaw = raw.get("id");
            String id;
            if (idRaw != null && !String.valueOf(idRaw).isBlank()) {
                id = String.valueOf(idRaw).trim();
            } else if (raw.get("buy-brew") != null) {
                id = "buybrew_" + brewName(raw.get("buy-brew")) + ">reward";
            } else {
                List<String> keys = new ArrayList<>();
                if (raw.get("price") != null) keys.add("price");
                Object buyRaw = raw.get("buy");
                List<?> buyList = buyRaw instanceof List<?> l ? l : buyRaw != null ? List.of(buyRaw) : List.of();
                for (Object o : buyList) {
                    String key = ItemResolver.keyOf(String.valueOf(o));
                    if (key == null) return null;
                    keys.add(key);
                }
                String sellKey;
                if (raw.get("sell-brew") != null) {
                    sellKey = "sellbrew_" + brewName(raw.get("sell-brew"));
                } else if (raw.get("reward") != null) {
                    sellKey = "reward";
                } else if (raw.get("sell") != null) {
                    sellKey = ItemResolver.keyOf(String.valueOf(raw.get("sell")));
                    if (sellKey == null) return null;
                    if (raw.get("enchant") != null) {
                        sellKey += "_" + String.valueOf(raw.get("enchant")).replaceAll("[^A-Za-z0-9]+", "_");
                    }
                } else if (raw.get("explorer-map") != null) {
                    sellKey = "map_" + String.valueOf(raw.get("explorer-map")).trim().toLowerCase(Locale.ROOT);
                } else {
                    return null;
                }
                id = String.join("+", keys) + ">" + sellKey;
            }
            return id.toLowerCase(Locale.ROOT).replaceAll("[,;=|:\\s]", "_");
        }

        private static String brewName(Object raw) {
            String name = String.valueOf(raw).trim();
            return name.toLowerCase(Locale.ROOT).startsWith("brew:") ? name.substring(5).trim() : name;
        }

        private TradeOffer copyExtras(TradeOffer t) {
            t.randomEnchant = randomEnchant;
            t.explorerMap = explorerMap;
            t.variance = variance;
            t.allowDuplicate = allowDuplicate;
            t.varyMode = varyMode;
            t.varyMin = varyMin;
            t.varyMax = varyMax;
            return t;
        }

        TradeOffer withId(String newId) {
            TradeOffer t = new TradeOffer(newId, buy, sell, maxUses, villagerXp, priceMultiplier, playerXp, priceValue, extraBuy,
                    brewRecipe, brewCanonical, rewardValue, sellBrew, qualityMin, qualityMax);
            return copyExtras(t);
        }

        /** エンチャントを決めたあとの取引(払うもの・もらうもの・値段だけ違う) */
        TradeOffer withRoll(List<ItemStack> newBuy, ItemStack newSell, int newPrice) {
            TradeOffer t = new TradeOffer(id, newBuy, newSell, maxUses, villagerXp, priceMultiplier, playerXp, newPrice, extraBuy,
                    brewRecipe, brewCanonical, rewardValue, sellBrew, qualityMin, qualityMax);
            return copyExtras(t);
        }

        boolean isBuyBrew() {
            return brewRecipe != null;
        }

        /**
         * 同じ品物の取引か(1 体の村人・行商人に同じ品を 2 回出さないための判定)。
         *   売る取引どうし: sell が同じアイテム(個数は見ない)で、エンチャントの有無も同じ
         *     (エンチャント付き・無しのダイヤの防具のように、エンチャントの有無が違えば別の品とみなす)
         *   買い取る取引どうし: buy の 1 つ目が同じアイテム
         *   お酒: 同じお酒で、品質の範囲も同じ
         *   ランダムな本(random-book)・探検家の地図(explorer-map)は対象外(中身が取引ごとに違うため)
         */
        boolean sameGoods(TradeOffer o, Currency cur) {
            if (o == this) return true;
            if (randomBook() || o.randomBook() || explorerMap != null || o.explorerMap != null) return false;
            if (isSellBrew() || o.isSellBrew()) {
                return isSellBrew() && o.isSellBrew() && sellBrew.equals(o.sellBrew)
                        && qualityMin == o.qualityMin && qualityMax == o.qualityMax;
            }
            if (isBuyBrew() || o.isBuyBrew()) {
                return isBuyBrew() && o.isBuyBrew() && brewRecipe.equals(o.brewRecipe)
                        && qualityMin == o.qualityMin && qualityMax == o.qualityMax;
            }
            boolean sells = sellsGoods(cur), oSells = o.sellsGoods(cur);
            if (sells != oSells) return false;
            if (sells) {
                return similar(sell, o.sell) && randomEnchanted() == o.randomEnchanted();
            }
            ItemStack a = buy.isEmpty() ? null : buy.get(0);
            ItemStack b = o.buy.isEmpty() ? null : o.buy.get(0);
            return a != null && b != null && similar(a, b);
        }

        /** 品物を売る取引か(sell が通貨でも reward でもない) */
        private boolean sellsGoods(Currency cur) {
            return sell != null && rewardValue <= 0 && cur.unitValue(sell) == 0;
        }

        private boolean randomBook() {
            return randomEnchant != null && randomEnchant.book();
        }

        private boolean randomEnchanted() {
            return randomEnchant != null && randomEnchant.levelMin() > 0;
        }

        private static boolean similar(ItemStack a, ItemStack b) {
            if (a == null || b == null) return a == b;
            ItemStack x = a.clone(), y = b.clone();
            x.setAmount(1);
            y.setAmount(1);
            return x.isSimilar(y);
        }

        boolean isSellBrew() {
            return sellBrew != null;
        }

        /**
         * 設定どおりの取引。buy-brew は価格係数 0(バニラの需要・評判・村の英雄でお酒の本数が変わらないように。
         * 評判・村の英雄は代金のほうに反映する)。
         */
        MerchantRecipe toRecipe() {
            MerchantRecipe r = new MerchantRecipe(sell.clone(), 0, maxUses, playerXp, villagerXp,
                    isBuyBrew() ? 0f : priceMultiplier);
            for (ItemStack in : buy) r.addIngredient(in.clone());
            return r;
        }

        /**
         * ハッシュ計算用。設定内容が同じなら同じ文字列になる。
         * アイテムは hashCode(種類・個数・名前や説明などのデータを含む)で比べるので、
         * MythicMobs 側でアイテムの中身を変えたときも /vk reload で取引が作り直される。
         */
        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            for (ItemStack in : buy) sb.append(in.getType().name()).append('x').append(in.getAmount())
                    .append('#').append(Integer.toHexString(in.hashCode())).append('+');
            sb.append("=>").append(sell.getType().name()).append('x').append(sell.getAmount())
              .append('#').append(Integer.toHexString(sell.hashCode()))
              .append('/').append(maxUses).append('/').append(villagerXp)
              .append('/').append(priceMultiplier).append('/').append(playerXp);
            if (isBuyBrew()) sb.append("/brew=").append(brewCanonical).append('/').append(rewardValue);
            if (randomEnchant != null) sb.append("/rand=").append(randomEnchant);
            if (explorerMap != null) sb.append("/map=").append(explorerMap);
            if (varyMode != 0) sb.append("/vary=").append(varyMin).append('-').append(varyMax);
            if (isSellBrew()) sb.append("/sellbrew=").append(sellBrew).append('/').append(priceValue)
                    .append('/').append(qualityMin).append('-').append(qualityMax);
            return sb.toString();
        }

        /**
         * 取引 1 件を読む。
         *   buy:    払うアイテム(1〜2 個)。"EMERALD:3" や "mm:アイテム名:2"
         *   price:  払う金額(エメラルド換算)。通貨アイテムに自動で分けて buy の前に入れる
         *   sell:   もらえるアイテム
         *   reward: もらえる金額(エメラルド換算)。通貨アイテム 1 種類にする
         *   buy-brew: お酒の買い取り。払うのはこのレシピのお酒 1 本(品質は問わない)、reward は基準の品質のときの金額
         *   sell-brew: お酒を売る。品質は村人ごとにランダム(quality の範囲)、price は基準の品質のときの値段
         */
        static TradeOffer parse(Map<?, ?> raw, String where, Warner w, ItemResolver resolver, Currency currency) {
            return parse(raw, where, w, resolver, currency, 5);
        }

        static TradeOffer parse(Map<?, ?> raw, String where, Warner w, ItemResolver resolver, Currency currency,
                                int brewQuality) {
            Object brewRaw = raw.get("buy-brew");
            if (brewRaw != null) return parseBuyBrew(raw, brewRaw, where, w, resolver, currency, brewQuality);
            Object sellBrewRaw = raw.get("sell-brew");
            if (sellBrewRaw != null) return parseSellBrew(raw, sellBrewRaw, where, w, resolver, currency, brewQuality);

            List<ItemStack> buy = new ArrayList<>();
            List<String> buyKeys = new ArrayList<>();
            Object buyRaw = raw.get("buy");
            List<?> buyList = buyRaw instanceof List<?> l ? l : buyRaw != null ? List.of(buyRaw) : List.of();
            for (Object o : buyList) {
                ItemResolver.Resolved r = resolver.resolve(String.valueOf(o), where);
                if (r == null) return null;
                buy.add(r.item());
                buyKeys.add(r.key());
            }

            List<ItemStack> extraBuy = List.copyOf(buy);
            int priceValue = 0;
            Object priceRaw = raw.get("price");
            if (priceRaw != null) {
                int price = intOf(priceRaw, -1);
                if (price < 1) {
                    w.warn(where + ": price は 1 以上の整数で書いてください");
                    return null;
                }
                if (currency.isEmpty()) {
                    w.warn(where + ": price を使うには currency.units に通貨を設定してください");
                    return null;
                }
                List<ItemStack> coins = currency.splitPrice(price, 2 - buy.size());
                if (coins == null) {
                    w.warn(where + ": price " + price + " は通貨アイテムで表せません"
                            + "(取引欄は 2 つ・1 欄 64 個まで。buy と合わせて 2 欄以内)");
                    return null;
                }
                priceValue = price;
                List<ItemStack> merged = new ArrayList<>(coins);
                merged.addAll(buy);
                buy = merged;
                buyKeys.add(0, "price");
            }
            if (buy.isEmpty() || buy.size() > 2) {
                w.warn(where + ": 払うものは buy と price を合わせて 1〜2 欄にしてください");
                return null;
            }

            Object sellRaw = raw.get("sell");
            Object rewardRaw = raw.get("reward");
            ItemStack sell;
            String sellKey;
            if (sellRaw != null && rewardRaw != null) {
                w.warn(where + ": sell と reward はどちらか一方だけ書いてください");
                return null;
            } else if (rewardRaw != null) {
                int reward = intOf(rewardRaw, -1);
                if (reward < 1) {
                    w.warn(where + ": reward は 1 以上の整数で書いてください");
                    return null;
                }
                sell = currency.splitReward(reward);
                if (sell == null) {
                    w.warn(where + ": reward " + reward + " は通貨アイテム 1 種類・64 個以内で表せません");
                    return null;
                }
                sellKey = "reward";
            } else if (sellRaw != null) {
                ItemResolver.Resolved r = resolver.resolve(String.valueOf(sellRaw), where);
                if (r == null) return null;
                boolean[] missing = {false};
                Map<org.bukkit.enchantments.Enchantment, Integer> enchants = Enchants.parseFixed(raw.get("enchant"), where, msg -> {
                    missing[0] = true;
                    w.warn(msg);
                });
                if (missing[0]) {
                    // エンチャントの無いまま同じ値段で売らない。付けられるようになるまで、この取引は並べない
                    w.warn(where + ": 付けられないエンチャントがあるため、直るまでこの取引は売りません");
                    resolver.markUnavailable();
                    return null;
                }
                sell = Enchants.applyFixed(r.item(), enchants);
                sellKey = r.key();
                if (raw.get("enchant") != null) {
                    sellKey += "_" + String.valueOf(raw.get("enchant")).replaceAll("[^A-Za-z0-9]+", "_");
                }
            } else if (raw.get("explorer-map") != null) {
                sell = new ItemStack(org.bukkit.Material.FILLED_MAP);
                sellKey = "map_" + String.valueOf(raw.get("explorer-map")).trim().toLowerCase(Locale.ROOT);
            } else {
                w.warn(where + ": sell か reward がありません");
                return null;
            }

            int maxUses = intOf(raw.get("max-uses"), 12);
            int xp = intOf(raw.get("xp"), 2);
            float mult = (float) doubleOf(raw.get("price-multiplier"), 0.05);
            boolean playerXp = !(raw.get("give-player-xp") instanceof Boolean b) || b;

            String id = idOf(raw);

            TradeOffer offer = new TradeOffer(id, buy, sell, Math.max(1, maxUses), Math.max(0, xp), Math.max(0f, mult), playerXp,
                    priceValue, extraBuy, null, null, 0, null, 0, 0);
            offer.randomEnchant = Enchants.parseRandom(raw, where, w);
            if (offer.randomEnchant == Enchants.INVALID) {
                w.warn(where + ": 付けられないエンチャントがあるため、直るまでこの取引は売りません");
                resolver.markUnavailable();
                return null;
            }
            Object varianceRaw = raw.get("price-variance");
            if (varianceRaw != null) {
                double v = doubleOf(varianceRaw, -1);
                if (v < 0 || v > 0.9) {
                    w.warn(where + ": price-variance は 0〜0.9 で書いてください(0 でこの取引はばらつかせない)");
                } else {
                    offer.variance = v;
                }
            }
            if (raw.get("explorer-map") != null) {
                offer.explorerMap = ExplorerMaps.parse(raw, where, w);
                if (offer.explorerMap == null) return null;
            }
            if (offer.randomEnchant != null && priceValue <= 0
                    && (offer.randomEnchant.book() || offer.randomEnchant.levelMin() > 0)) {
                w.warn(where + ": random-enchant / random-book の値段の上乗せは price で書いた取引だけに効きます");
            }
            return offer;
        }

        /**
         * お酒の買い取り。
         *   buy-brew: Wheatbeer   買い取るお酒のレシピ名(Brewery は 3 つの名前のどれでも)
         *   reward:   9           品質が基準(brew-buy.base-quality)のときの金額。実際の代金は品質で 0.1〜2 倍
         * 払うものは「お酒と同じ名前・カスタムモデルデータだけを持つポーション」。それが同じなら熟成年数などは問わない。
         */
        private static TradeOffer parseBuyBrew(Map<?, ?> raw, Object brewRaw, String where, Warner w,
                                               ItemResolver resolver, Currency currency, int brewQuality) {
            if (raw.get("buy") != null || raw.get("price") != null || raw.get("sell") != null) {
                w.warn(where + ": buy-brew は buy・price・sell と一緒に書けません(払うのはお酒 1 本、もらうのは reward の金額です)");
                return null;
            }
            String name = String.valueOf(brewRaw).trim();
            if (name.toLowerCase(Locale.ROOT).startsWith("brew:")) name = name.substring(5).trim();
            if (name.isEmpty()) {
                w.warn(where + ": buy-brew にお酒のレシピ名を書いてください");
                return null;
            }
            int reward = intOf(raw.get("reward"), -1);
            if (reward < 1) {
                w.warn(where + ": buy-brew には reward(品質が基準のときの買い取り額。1 以上の整数)を書いてください");
                return null;
            }
            if (currency.isEmpty()) {
                w.warn(where + ": buy-brew を使うには currency.units に通貨を設定してください");
                return null;
            }
            ItemResolver.BrewTemplate t = resolver.brewTemplate(name, brewQuality, where);
            if (t == null) return null;
            ItemStack result = currency.bestReward(reward);

            int maxUses = intOf(raw.get("max-uses"), 12);
            int xp = intOf(raw.get("xp"), 2);
            float mult = (float) doubleOf(raw.get("price-multiplier"), 0.05);
            boolean playerXp = !(raw.get("give-player-xp") instanceof Boolean b) || b;

            String id = idOf(raw);

            return new TradeOffer(id, List.of(t.ingredient()), result, Math.max(1, maxUses), Math.max(0, xp),
                    Math.max(0f, mult), playerXp, 0, List.of(), name, t.canonical(), reward, null, 0, 0);
        }

        /**
         * お酒を売る(品質は村人ごとにランダム)。
         *   sell-brew: 白ビール   売るお酒のレシピ名
         *   price:     9          品質が基準(brew-sell.base-quality)のときの値段。品質で 0.7〜2 倍
         *   quality:   1-10       村人ごとに決める品質の範囲(省略時 1-10。"8" なら品質 8 だけ)
         *   buy:       [BOOK:1]   一緒に払うアイテム(任意。1 個まで)
         */
        private static TradeOffer parseSellBrew(Map<?, ?> raw, Object brewRaw, String where, Warner w,
                                                ItemResolver resolver, Currency currency, int brewQuality) {
            if (raw.get("sell") != null || raw.get("reward") != null || raw.get("buy-brew") != null) {
                w.warn(where + ": sell-brew は sell・reward・buy-brew と一緒に書けません");
                return null;
            }
            String name = String.valueOf(brewRaw).trim();
            if (name.toLowerCase(Locale.ROOT).startsWith("brew:")) name = name.substring(5).trim();
            if (name.isEmpty()) {
                w.warn(where + ": sell-brew にお酒のレシピ名を書いてください");
                return null;
            }
            int price = intOf(raw.get("price"), -1);
            if (price < 1) {
                w.warn(where + ": sell-brew には price(品質が基準のときの値段。1 以上の整数)を書いてください");
                return null;
            }
            if (currency.isEmpty()) {
                w.warn(where + ": sell-brew を使うには currency.units に通貨を設定してください");
                return null;
            }
            int[] range = parseQualityRange(raw.get("quality"));
            if (range == null) {
                w.warn(where + ": quality は 1〜10 の数か \"最小-最大\"(例 \"4-10\")で書いてください");
                return null;
            }
            if (resolver.brewKind() == BrewSupport.Kind.TBP && range[0] != 10) {
                w.warn(where + ": TheBrewingProject ではお酒の品質を指定できないため、品質 10 だけを売ります");
                range = new int[]{10, 10};
            }

            List<ItemStack> extra = new ArrayList<>();
            List<String> buyKeys = new ArrayList<>();
            Object buyRaw = raw.get("buy");
            List<?> buyList = buyRaw instanceof List<?> l ? l : buyRaw != null ? List.of(buyRaw) : List.of();
            for (Object o : buyList) {
                ItemResolver.Resolved r = resolver.resolve(String.valueOf(o), where);
                if (r == null) return null;
                extra.add(r.item());
                buyKeys.add(r.key());
            }
            if (extra.size() > 1) {
                w.warn(where + ": sell-brew と一緒に払う buy は 1 個までです(もう 1 欄は代金に使います)");
                return null;
            }
            List<ItemStack> coins = currency.splitPrice(price, 2 - extra.size());
            if (coins == null) {
                w.warn(where + ": price " + price + " は通貨アイテムで表せません(取引欄は 2 つ・1 欄 64 個まで)");
                return null;
            }
            int shown = Math.max(range[0], Math.min(range[1], brewQuality));
            ItemResolver.Resolved template = resolver.resolve("brew:" + name + ":" + shown, where);
            if (template == null) return null;

            List<ItemStack> buy = new ArrayList<>(coins);
            buy.addAll(extra);
            buyKeys.add(0, "price");

            int maxUses = intOf(raw.get("max-uses"), 12);
            int xp = intOf(raw.get("xp"), 2);
            float mult = (float) doubleOf(raw.get("price-multiplier"), 0.05);
            boolean playerXp = !(raw.get("give-player-xp") instanceof Boolean b) || b;

            String id = idOf(raw);

            return new TradeOffer(id, buy, template.item(), Math.max(1, maxUses), Math.max(0, xp), Math.max(0f, mult),
                    playerXp, price, List.copyOf(extra), null, null, 0, name, range[0], range[1]);
        }

        /** null → 1-10、数 → その品質だけ、"a-b" → a〜b。不正なら null */
        static int[] parseQualityRange(Object raw) {
            int lo;
            int hi;
            if (raw == null) {
                lo = 1;
                hi = 10;
            } else if (raw instanceof Number n) {
                lo = hi = n.intValue();
            } else {
                String s = String.valueOf(raw).trim();
                int dash = s.indexOf('-');
                try {
                    if (dash > 0) {
                        lo = Integer.parseInt(s.substring(0, dash).trim());
                        hi = Integer.parseInt(s.substring(dash + 1).trim());
                    } else {
                        lo = hi = Integer.parseInt(s);
                    }
                } catch (NumberFormatException ex) {
                    return null;
                }
            }
            if (lo < 1 || hi > 10 || lo > hi) return null;
            return new int[]{lo, hi};
        }

        private static int intOf(Object o, int def) {
            if (o instanceof Number n) return n.intValue();
            if (o != null) {
                try { return Integer.parseInt(o.toString().trim()); } catch (NumberFormatException ignored) { }
            }
            return def;
        }

        private static double doubleOf(Object o, double def) {
            if (o instanceof Number n) return n.doubleValue();
            if (o != null) {
                try { return Double.parseDouble(o.toString().trim()); } catch (NumberFormatException ignored) { }
            }
            return def;
        }
    }
}
