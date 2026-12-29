package com.example.villagerkeeper;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantInventory;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * お酒の買い取り。取引画面の中で、バニラの取引と同じ操作で売る。
 *
 * 買い取りの取引(trades の buy-brew)の「払うもの」は、お酒と同じ名前・カスタムモデルデータだけを持つポーション。
 * バニラは払うものに付いているデータだけを比べるので、名前とモデルが同じお酒なら熟成年数などに関係なく置ける。
 * お酒が置かれたら Brewery から品質を読み、その品質の代金を「もらうもの」に出す。
 *   代金 = 基準値(reward) × 品質倍率(品質 1 以下で min、base-quality で 1.0、10 で max。間は直線)
 *        + 評判・村の英雄のボーナス(apply-reputation が true のとき)
 * 取引が成立する直前(PlayerTradeEvent)にもう一度確かめ、本物のお酒でない・代金が品質と合わないときは取り消す。
 * 在庫(max-uses)・在庫補充・村人の経験値はバニラの取引そのまま。
 */
final class BrewBuyManager {

    private final VillagerKeeperPlugin plugin;
    private final BrewSupport brews;

    private double minMultiplier = 0.1;
    private double maxMultiplier = 2.0;
    private double baseQuality = 5;
    private boolean applyReputation = true;

    // お酒を売る(sell-brew)
    private double sellMinMultiplier = 0.7;
    private double sellMaxMultiplier = 2.0;
    private double sellBaseQuality = 5;
    private double sellFloor = 0.7;

    BrewBuyManager(VillagerKeeperPlugin plugin, BrewSupport brews) {
        this.plugin = plugin;
        this.brews = brews;
    }

    void load() {
        var c = plugin.getConfig();
        minMultiplier = Math.max(0, c.getDouble("brew-buy.min-multiplier", 0.1));
        maxMultiplier = Math.max(minMultiplier, c.getDouble("brew-buy.max-multiplier", 2.0));
        baseQuality = Math.max(1.5, Math.min(9.5, c.getDouble("brew-buy.base-quality", 5)));
        applyReputation = c.getBoolean("brew-buy.apply-reputation", true);
        sellMinMultiplier = Math.max(0, c.getDouble("brew-sell.min-multiplier", 0.7));
        sellMaxMultiplier = Math.max(sellMinMultiplier, c.getDouble("brew-sell.max-multiplier", 2.0));
        sellBaseQuality = Math.max(1.5, Math.min(9.5, c.getDouble("brew-sell.base-quality", 5)));
        sellFloor = Math.max(0, c.getDouble("brew-sell.min-price-multiplier", 0.7));
        ConfigurationSection old = c.getConfigurationSection("brew-buy.professions");
        if (old != null && !old.getKeys(false).isEmpty()) {
            warn("[config] brew-buy.professions は 1.7.0 から使われません。買い取るお酒は、trades の取引候補に"
                    + " buy-brew で書いてください(README の「お酒の買い取り」)");
        }
    }

    double baseQuality() {
        return baseQuality;
    }

    /** /vk status 用 */
    String describe() {
        return String.format(java.util.Locale.ROOT, "品質倍率 %.2f〜%.2f 倍(品質 %.1f で 1 倍)・評判と村の英雄: %s",
                minMultiplier, maxMultiplier, baseQuality, applyReputation ? "反映する" : "反映しない");
    }

    /** /vk status 用(お酒を売る) */
    String describeSell() {
        return String.format(java.util.Locale.ROOT, "品質倍率 %.2f〜%.2f 倍(品質 %.1f で 1 倍)・値引きしても標準の %.2f 倍まで",
                sellMinMultiplier, sellMaxMultiplier, sellBaseQuality, sellFloor);
    }

    // ------------------------------------------------------------------ お酒を売る(sell-brew)の値段

    /** 品質から値段の倍率を出す。1 以下で min、base-quality で 1.0、10 以上で max。間は直線。 */
    double sellMultiplier(double quality) {
        return multiplier(quality, sellMinMultiplier, sellMaxMultiplier, sellBaseQuality);
    }

    /** 値段の下限: 標準の値段(price)× min-price-multiplier(切り上げ) */
    int sellFloorValue(TradeManager.TradeOffer offer) {
        return (int) Math.ceil(offer.priceValue * sellFloor - 1e-9);
    }

    /** 品質 quality のお酒の値段(値動きなし)。下限より安くはしない */
    int sellPrice(TradeManager.TradeOffer offer, double quality) {
        int value = (int) Math.round(offer.priceValue * sellMultiplier(quality));
        return Math.max(1, Math.max(sellFloorValue(offer), value));
    }

    /** 取引画面に出す値段: 品質の値段に需要・評判・村の英雄を掛ける(バニラの式)。下限より安くはしない */
    int sellPersonalPrice(TradeManager.TradeOffer offer, double quality, int demand, int reputation, int heroAmplifier) {
        int value = Pricing.adjustPrice(sellPrice(offer, quality), demand, offer.priceMultiplier, reputation, heroAmplifier);
        return Math.max(1, Math.max(sellFloorValue(offer), value));
    }

    /** 品質(0〜10)から倍率を出す。1 以下で min、base-quality で 1.0、10 以上で max。間は直線。 */
    double qualityMultiplier(double quality) {
        return multiplier(quality, minMultiplier, maxMultiplier, baseQuality);
    }

    static double multiplier(double quality, double min, double max, double base) {
        if (quality <= 1) return min;
        if (quality >= 10) return max;
        if (quality <= base) return min + (1.0 - min) * (quality - 1) / (base - 1);
        return 1.0 + (max - 1.0) * (quality - base) / (10 - base);
    }

    /** 品質 quality のお酒の買い取り額(エメラルド換算。1 以上) */
    int payoutValue(TradeManager.TradeOffer offer, double quality, Villager villager, Player player) {
        int value = (int) Math.round(offer.rewardValue * qualityMultiplier(quality));
        if (applyReputation && villager != null && player != null) {
            value = Pricing.adjustPayout(value, offer.priceMultiplier, Pricing.reputation(villager, player),
                    Pricing.heroAmplifier(player));
        }
        return Math.max(1, value);
    }

    /** 買い取り額を、取引の「もらうもの」1 欄にした通貨アイテム */
    ItemStack payoutStack(TradeManager.TradeOffer offer, double quality, Villager villager, Player player) {
        return plugin.trades().currency().bestReward(payoutValue(offer, quality, villager, player));
    }

    // ------------------------------------------------------------------ 取引画面

    /**
     * 取引欄に置かれているお酒に合わせて、買い取りの取引を作り直す(取引欄が変わった次の tick に呼ぶ)。
     * 置かれたお酒の名前とモデル(Brewery は品質で 3 段階に変わる)を払うものに、品質に応じた代金をもらうものにする。
     * ほかの買い取りの取引は、一覧に出している基準の状態に戻す。
     * 書き換えたとき(または force)は、バニラに取引の結果欄を計算し直させる。
     * @return 書き換えた場合 true
     */
    boolean refresh(TradeSession s, boolean force) {
        List<MerchantRecipe> current = s.villager.getRecipes();
        if (current.size() != s.offers.size()) return false;
        ItemStack input = singleInput(s.inventory);
        int target = -1;
        BrewSupport.BrewInfo info = null;
        if (input != null) {
            info = brews.read(input, this::warn);
            if (info != null) target = targetFor(s, current.size(), info);
        }
        boolean changed = apply(s, current, target, input, info);
        if (changed || force) {
            // 取引欄 0 番を置き直すと、バニラが「どの取引か」と結果欄を計算し直す
            s.inventory.setItem(0, s.inventory.getItem(0));
        }
        return changed;
    }

    /** バニラと同じ選び方: 一覧で 2 番目以降の取引を選んでいればその取引だけ、そうでなければ上から最初に合う取引 */
    private static int targetFor(TradeSession s, int size, BrewSupport.BrewInfo info) {
        int hint = s.inventory.getSelectedRecipeIndex();
        if (hint > 0 && hint < size) {
            return matches(s.offers.get(hint), info) ? hint : -1;
        }
        for (int i = 0; i < size; i++) {
            if (matches(s.offers.get(i), info)) return i;
        }
        return -1;
    }

    private static boolean matches(TradeManager.TradeOffer o, BrewSupport.BrewInfo info) {
        return o.isBuyBrew() && o.brewCanonical.equals(info.recipe());
    }

    /**
     * 一覧で買い取りの取引を選んだとき(バニラがインベントリから取引欄にお酒を移す直前)。
     * 持っているそのレシピのお酒(バニラが探すのと同じ順番で最初のもの)に名前と代金を合わせ、バニラが移せるようにする。
     */
    void prepareSelect(TradeSession s, int index) {
        List<MerchantRecipe> current = s.villager.getRecipes();
        if (current.size() != s.offers.size() || index < 0 || index >= current.size()) return;
        TradeManager.TradeOffer o = s.offers.get(index);
        if (!o.isBuyBrew()) return;
        for (ItemStack item : selectCandidates(s)) {
            if (isEmpty(item)) continue;
            BrewSupport.BrewInfo info = brews.read(item, this::warn);
            if (info != null && matches(o, info)) {
                apply(s, current, index, item, info);
                return;
            }
        }
        apply(s, current, -1, null, null);
    }

    /** バニラが取引欄に移すお酒を探す順番: 取引欄(いったんインベントリへ戻される)、インベントリ上段から、ホットバー */
    private static List<ItemStack> selectCandidates(TradeSession s) {
        List<ItemStack> out = new ArrayList<>();
        out.add(s.inventory.getItem(0));
        out.add(s.inventory.getItem(1));
        PlayerInventory inv = s.player.getInventory();
        for (int i = 9; i < 36; i++) out.add(inv.getItem(i));
        for (int i = 0; i < 9; i++) out.add(inv.getItem(i));
        return out;
    }

    /** target 番の取引を input のお酒に合わせ、ほかの買い取りの取引は基準の状態に戻す。書き換えたら true */
    private boolean apply(TradeSession s, List<MerchantRecipe> current, int target, ItemStack input,
                          BrewSupport.BrewInfo info) {
        ItemStack targetIngredient = null;
        ItemStack targetResult = null;
        String targetKey = null;
        if (target >= 0) {
            targetResult = payoutStack(s.offers.get(target), info.quality(), s.villager, s.player);
            if (targetResult == null) {
                target = -1;
            } else {
                targetIngredient = BrewSupport.nameAndModel(input);
                targetKey = input.getType() + "|" + legacyName(input) + "|" + modelOf(input) + "|" + signature(targetResult);
            }
        }
        boolean changed = false;
        for (int i = 0; i < s.offers.size(); i++) {
            TradeManager.TradeOffer o = s.offers.get(i);
            if (!o.isBuyBrew()) continue;
            String want = i == target ? targetKey : null;
            if (Objects.equals(s.brewState.get(i), want)) continue;
            ItemStack ingredient;
            ItemStack result;
            if (i == target) {
                ingredient = targetIngredient;
                result = targetResult;
            } else {
                ingredient = o.buy.get(0).clone();
                result = payoutStack(o, baseQuality, s.villager, s.player);
                if (result == null) continue;
            }
            s.villager.setRecipe(i, TradeManager.rebuild(current.get(i), List.of(ingredient), result));
            if (want == null) {
                s.brewState.remove(i);
            } else {
                s.brewState.put(i, want);
            }
            changed = true;
        }
        return changed;
    }

    /**
     * 取引が成立する直前(PlayerTradeEvent)。お酒の買い取りなら、置かれているのが本物のそのレシピのお酒で、
     * 代金がその品質どおりかを確かめる。
     * @return 取引させてよければ true。false なら取り消す
     */
    boolean validate(Villager villager, Player player, List<TradeManager.TradeOffer> offers,
                     MerchantInventory inventory, MerchantRecipe trade) {
        if (!TradeSession.hasBrewOffers(offers)) return true;
        List<MerchantRecipe> current = villager.getRecipes();
        int index = -1;
        for (int i = 0; i < current.size(); i++) {
            if (current.get(i) == trade) {
                index = i;
                break;
            }
        }
        if (index < 0) return false;   // 村人の取引に無い古い取引(取引欄を計算し直す前のもの)は通さない
        if (current.size() != offers.size()) return true;
        TradeManager.TradeOffer o = offers.get(index);
        if (o.heldBrew) return false;   // Brewery が動いておらず、本物のお酒か確かめられない
        if (!o.isBuyBrew()) return true;
        ItemStack input = inventory == null ? null : singleInput(inventory);
        if (input == null) return false;
        BrewSupport.BrewInfo info = brews.read(input, this::warn);
        if (info == null || !matches(o, info)) return false;
        ItemStack expected = payoutStack(o, info.quality(), villager, player);
        return expected != null && signature(expected).equals(signature(trade.getResult()));
    }

    // ------------------------------------------------------------------ helpers

    /** 取引欄 2 つのうち、片方だけにアイテムがあればそれ(1 品の取引はバニラでもこのときだけ成立する) */
    static ItemStack singleInput(MerchantInventory inv) {
        ItemStack a = inv.getItem(0);
        ItemStack b = inv.getItem(1);
        boolean emptyA = isEmpty(a);
        boolean emptyB = isEmpty(b);
        if (emptyA == emptyB) return null;
        return emptyA ? b : a;
    }

    private static boolean isEmpty(ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0;
    }

    /** 種類・個数・表示名。代金の通貨アイテムを見分けるのに使う */
    static String signature(ItemStack item) {
        if (item == null) return "";
        return item.getType() + "x" + item.getAmount() + "|" + legacyName(item);
    }

    static String legacyName(ItemStack item) {
        try {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasDisplayName()) return meta.getDisplayName();
        } catch (RuntimeException ignored) {
        }
        return "";
    }

    static String modelOf(ItemStack item) {
        try {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.hasCustomModelData()) return String.valueOf(meta.getCustomModelData());
        } catch (RuntimeException ignored) {
        }
        return "";
    }

    private void warn(String msg) {
        plugin.getLogger().warning(msg);
    }
}
