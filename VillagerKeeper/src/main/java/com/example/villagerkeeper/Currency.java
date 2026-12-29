package com.example.villagerkeeper;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 通貨。各通貨アイテムの価値(エメラルド何個分か)を持ち、金額を村人の取引欄に収まる形へ分ける。
 *
 * 例: エメラルド=1、エメラルドブロック=9、エメラルドペーパー=90 のとき
 *   price 200 → エメラルド 20 + エメラルドペーパー 2
 *   price 179 → エメラルド 8 + エメラルドブロック 19
 *   reward 90 → エメラルドペーパー 1
 *   お酒の買い取り 100 → エメラルドブロック 11(1 欄に収まる一番近い金額)
 */
final class Currency {

    record Unit(ItemStack item, String key, int value) { }

    private final List<Unit> units;   // 価値の高い順

    Currency(List<Unit> units) {
        List<Unit> sorted = new ArrayList<>(units);
        sorted.sort(Comparator.comparingInt(Unit::value).reversed());
        this.units = List.copyOf(sorted);
    }

    static Currency load(ConfigurationSection root, ItemResolver resolver, TradeManager.Warner w) {
        List<Unit> list = new ArrayList<>();
        if (root != null) {
            int i = 0;
            for (Map<?, ?> raw : root.getMapList("units")) {
                i++;
                String where = "currency.units[" + i + "]";
                Object itemRaw = raw.get("item");
                Object valueRaw = raw.get("value");
                if (itemRaw == null || !(valueRaw instanceof Number n) || n.intValue() < 1) {
                    w.warn(where + ": item と value(1 以上の整数)を書いてください");
                    continue;
                }
                ItemResolver.Resolved r = resolver.resolve(String.valueOf(itemRaw), where);
                if (r == null) continue;
                ItemStack one = r.item().clone();
                one.setAmount(1);
                list.add(new Unit(one, r.key(), n.intValue()));
            }
        }
        return new Currency(list);
    }

    boolean isEmpty() {
        return units.isEmpty();
    }

    /** 通貨アイテムなら 1 個の価値(エメラルド換算)、通貨でなければ 0 */
    int unitValue(ItemStack item) {
        if (item == null) return 0;
        for (Unit u : units) if (u.item().isSimilar(item)) return u.value();
        return 0;
    }

    String describe() {
        if (units.isEmpty()) return "(なし)";
        List<String> parts = new ArrayList<>();
        for (Unit u : units) parts.add(u.key() + "=" + u.value());
        return String.join(", ", parts);
    }

    /**
     * プレイヤーが払う金額を、最大 maxSlots 欄(1 欄 64 個まで)の通貨アイテムに分ける。
     * 1 欄で払えるなら一番高い通貨 1 種類。2 欄なら「安い通貨, 高い通貨」の順にする
     * (バニラの値上がり・割引は 1 欄目の個数に掛かるため、細かい単位で動くように)。
     * @return 分けられなければ null
     */
    List<ItemStack> splitPrice(int value, int maxSlots) {
        if (value < 1 || maxSlots < 1) return null;
        for (Unit u : units) {
            if (value % u.value() == 0 && value / u.value() <= 64) return List.of(stack(u, value / u.value()));
        }
        if (maxSlots < 2) return null;
        for (Unit hi : units) {
            for (int a = Math.min(64, value / hi.value()); a >= 1; a--) {
                int rest = value - a * hi.value();
                for (Unit lo : units) {
                    if (lo.value() >= hi.value()) continue;
                    if (rest % lo.value() == 0 && rest / lo.value() <= 64 && rest > 0) {
                        return List.of(stack(lo, rest / lo.value()), stack(hi, a));
                    }
                }
            }
        }
        return null;
    }

    /**
     * splitPrice と同じだが、その金額ちょうどで分けられないときは、分けられる一番近い金額まで上げる(100 まで)。
     * お酒の品質で値段を変えるときに使う。それでも分けられなければ null。
     */
    List<ItemStack> splitPriceNear(int value, int maxSlots) {
        for (int v = Math.max(1, value); v <= Math.max(1, value) + 100; v++) {
            List<ItemStack> coins = splitPrice(v, maxSlots);
            if (coins != null) return coins;
        }
        return null;
    }

    /** value 以下で、分けられる一番高い金額に分ける(値上がりで取引欄に収まらなくなったとき用)。min より下がるなら null。 */
    List<ItemStack> splitPriceBelow(int value, int maxSlots, int min) {
        if (units.isEmpty()) return null;
        long most = 64L * units.get(0).value() + (maxSlots >= 2 && units.size() >= 2 ? 64L * units.get(1).value() : 0);
        for (int v = (int) Math.min(value, most); v >= Math.max(1, min); v--) {
            List<ItemStack> coins = splitPrice(v, maxSlots);
            if (coins != null) return coins;
        }
        return null;
    }

    /** 村人が払う金額を、1 種類の通貨アイテム 1 欄(64 個まで)にする。できなければ null。 */
    ItemStack splitReward(int value) {
        if (value < 1) return null;
        for (Unit u : units) {
            if (value % u.value() == 0 && value / u.value() <= 64) return stack(u, value / u.value());
        }
        return null;
    }

    /**
     * 村人が払う金額を、1 種類の通貨アイテム 1 欄にする(お酒の買い取りの代金)。
     * ちょうど表せないときは、表せる中で一番近い金額に切り下げる(例: 100 → エメラルドブロック 11 個 = 99)。
     * 一番安い通貨 1 個より少ないときは、一番安い通貨 1 個にする。通貨が無ければ null。
     */
    ItemStack bestReward(int value) {
        if (units.isEmpty()) return null;
        Unit best = null;
        int bestCount = 0;
        long bestTotal = 0;
        for (Unit u : units) {
            int max = Math.min(64, Math.max(1, u.item().getMaxStackSize()));
            int n = Math.min(max, Math.max(0, value) / u.value());
            if (n < 1) continue;
            long total = (long) n * u.value();
            if (total > bestTotal) {
                best = u;
                bestCount = n;
                bestTotal = total;
            }
        }
        if (best == null) return stack(units.get(units.size() - 1), 1);
        return stack(best, bestCount);
    }

    private static ItemStack stack(Unit u, int amount) {
        ItemStack s = u.item().clone();
        s.setAmount(amount);
        return s;
    }
}
