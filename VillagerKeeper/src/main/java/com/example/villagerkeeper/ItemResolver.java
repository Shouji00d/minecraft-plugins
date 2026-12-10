package com.example.villagerkeeper;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * config.yml に書かれたアイテム名を ItemStack にする。
 *
 *   EMERALD:3                … バニラのアイテム(minecraft: は省略可)
 *   mm:1EBc_hikikaekenn:2    … MythicMobs のアイテム(mythic: でも可)
 *   brew:Wheatbeer           … Brewery のお酒(最高品質)
 *   brew:Wheatbeer:6         … 品質 6(1〜10)
 *   brew:Wheatbeer:10:1      … 品質 10、個数 1
 *
 * 外部プラグインには依存させず、入っていれば反射で API を呼ぶ。
 *   MythicMobs                 MythicBukkit.inst().getItemManager().getItemStack(名前)
 *   Brewery / BreweryX         BreweryApi.createBrewItem(レシピ名, 品質)
 *   TheBrewingProject          TheBrewingProjectApi のレシピの手順どおりにお酒を作る(品質は常に最高)
 */
final class ItemResolver {

    /** 解決したアイテムと、取引 ID・ハッシュ用のキー */
    record Resolved(ItemStack item, String key) { }

    private final TradeManager.Warner warner;
    /** MythicMobs・Brewery のアイテムを作れなかった数(起動直後の読み直しの判断に使う) */
    private int externalFailures;

    private boolean mythicChecked;
    private Object mythicItemManager;
    private Method mythicGetItemStack;

    private final BrewSupport brews;
    private boolean tbpQualityWarned;

    ItemResolver(TradeManager.Warner warner) {
        this(warner, new BrewSupport());
    }

    ItemResolver(TradeManager.Warner warner, BrewSupport brews) {
        this.warner = warner;
        this.brews = brews;
    }

    int externalFailures() {
        return externalFailures;
    }

    /** 入っている Brewery の種類 */
    BrewSupport.Kind brewKind() {
        return brews.kind(warner);
    }

    /** サーバーに入っている、連携できるプラグインの名前(/vk status と起動ログ用) */
    static String describeIntegrations() {
        List<String> found = new java.util.ArrayList<>();
        for (String name : List.of("MythicMobs", "BreweryX", "Brewery", "TheBrewingProject")) {
            if (Bukkit.getPluginManager().getPlugin(name) != null) found.add(name);
        }
        return found.isEmpty() ? "(なし)" : String.join(", ", found);
    }

    /** アイテム名を解決する。失敗したら警告して null。 */
    Resolved resolve(String text, String where) {
        String s = text.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        Resolved r;
        if (lower.startsWith("brew:")) {
            r = resolveBrew(s.substring(5), text, where);
        } else {
            r = resolvePlain(s, text, where);
        }
        if (r != null && r.item().getAmount() > r.item().getMaxStackSize()) {
            warner.warn(where + ": " + text + " は 1 欄に " + r.item().getMaxStackSize() + " 個までしか入りません");
            return null;
        }
        return r;
    }

    // ------------------------------------------------------------------ vanilla / MythicMobs

    private Resolved resolvePlain(String s, String text, String where) {
        int amount = 1;
        int colon = s.lastIndexOf(':');
        if (colon > 0) {
            String head = s.substring(0, colon).trim();
            String tail = s.substring(colon + 1).trim();
            boolean headIsPrefixOnly = head.equalsIgnoreCase("mm") || head.equalsIgnoreCase("mythic")
                    || head.equalsIgnoreCase("minecraft");
            if (tail.matches("\\d+") && !headIsPrefixOnly) {
                amount = Integer.parseInt(tail);
                s = head;
            }
        }
        if (amount < 1 || amount > 64) {
            warner.warn(where + ": 個数は 1〜64 にしてください (" + text + ")");
            return null;
        }

        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("mm:") || lower.startsWith("mythic:")) {
            String name = s.substring(s.indexOf(':') + 1).trim();
            ItemStack item = mythicItem(name, where);
            if (item == null) {
                externalFailures++;
                return null;
            }
            item.setAmount(amount);
            return new Resolved(item, "mm_" + name);
        }

        Material mat = Material.matchMaterial(s);
        if (mat == null || mat.isAir() || !mat.isItem()) {
            warner.warn(where + ": アイテム名 \"" + s + "\" が見つかりません");
            return null;
        }
        return new Resolved(new ItemStack(mat, amount), mat.name());
    }

    private ItemStack mythicItem(String name, String where) {
        if (!mythicChecked) {
            mythicChecked = true;
            Plugin mm = Bukkit.getPluginManager().getPlugin("MythicMobs");
            if (mm != null) {
                try {
                    Class<?> c = mm.getClass().getClassLoader().loadClass("io.lumine.mythic.bukkit.MythicBukkit");
                    Object inst = c.getMethod("inst").invoke(null);
                    mythicItemManager = c.getMethod("getItemManager").invoke(inst);
                    mythicGetItemStack = mythicItemManager.getClass().getMethod("getItemStack", String.class);
                } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
                    warner.warn("MythicMobs の API を呼び出せませんでした: " + ex);
                    mythicItemManager = null;
                }
            }
        }
        if (mythicItemManager == null) {
            warner.warn(where + ": MythicMobs が入っていないため \"mm:" + name + "\" を使えません");
            return null;
        }
        try {
            Object result = mythicGetItemStack.invoke(mythicItemManager, name);
            if (result instanceof ItemStack item && item.getType() != Material.AIR) return item.clone();
        } catch (ReflectiveOperationException | RuntimeException ex) {
            warner.warn(where + ": MythicMobs のアイテム \"" + name + "\" を作れませんでした: " + ex);
            return null;
        }
        warner.warn(where + ": MythicMobs のアイテム \"" + name + "\" が見つかりません(名前の大文字・小文字も確認してください)");
        return null;
    }

    // ------------------------------------------------------------------ Brewery

    /** "レシピ名" / "レシピ名:品質" / "レシピ名:品質:個数" */
    private Resolved resolveBrew(String body, String text, String where) {
        String[] parts = body.split(":");
        String name = parts[0].trim();
        int quality = 10;
        int amount = 1;
        try {
            if (parts.length >= 2) quality = Integer.parseInt(parts[1].trim());
            if (parts.length >= 3) amount = Integer.parseInt(parts[2].trim());
        } catch (NumberFormatException ex) {
            warner.warn(where + ": お酒は \"brew:レシピ名:品質:個数\" の形で書いてください (" + text + ")");
            return null;
        }
        if (name.isEmpty() || parts.length > 3) {
            warner.warn(where + ": お酒は \"brew:レシピ名:品質:個数\" の形で書いてください (" + text + ")");
            return null;
        }
        if (quality < 1 || quality > 10) {
            warner.warn(where + ": お酒の品質は 1〜10 にしてください (" + text + ")");
            return null;
        }
        if (amount < 1) {
            warner.warn(where + ": 個数は 1 以上にしてください (" + text + ")");
            return null;
        }
        ItemStack item = brewItem(name, quality, where);
        if (item == null) {
            externalFailures++;
            return null;
        }
        item.setAmount(amount);
        // 取引 ID に品質は含めない(品質を変えても同じ取引として、中身だけ更新されるように)
        return new Resolved(item, "brew_" + name);
    }

    /** お酒の買い取り(buy-brew)の「払うもの」: 名前とモデルだけのアイテムと、比較用のレシピ名 */
    record BrewTemplate(ItemStack ingredient, String canonical) { }

    /**
     * buy-brew 用。品質 quality のお酒を作って名前とカスタムモデルデータだけを写し、レシピ名も調べる。
     * 取引一覧には、この品質の名前とアイコン(Brewery は品質で 3 段階に変わる)が表示される。
     */
    BrewTemplate brewTemplate(String name, int quality, String where) {
        if (brews.kind(warner) == BrewSupport.Kind.NONE) {
            warner.warn(where + ": Brewery(Brewery / BreweryX / TheBrewingProject)が入っていないため、お酒 \"" + name + "\" を買い取れません");
            externalFailures++;
            return null;
        }
        try {
            ItemStack item = brews.create(name, quality, warner);
            String canonical = item == null ? null : brews.canonicalName(name, warner);
            if (item == null || canonical == null) {
                warner.warn(where + ": " + brews.pluginName(warner) + " のレシピ \"" + name + "\" が見つかりません");
                externalFailures++;
                return null;
            }
            return new BrewTemplate(BrewSupport.nameAndModel(item), canonical);
        } catch (ReflectiveOperationException | RuntimeException ex) {
            warner.warn(where + ": お酒 \"" + name + "\" を調べられませんでした: " + ex);
            externalFailures++;
            return null;
        }
    }

    private ItemStack brewItem(String name, int quality, String where) {
        BrewSupport.Kind kind = brews.kind(warner);
        if (kind == BrewSupport.Kind.NONE) {
            warner.warn(where + ": Brewery(Brewery / BreweryX / TheBrewingProject)が入っていないため \"brew:" + name + "\" を使えません");
            return null;
        }
        if (kind == BrewSupport.Kind.TBP && quality != 10 && !tbpQualityWarned) {
            tbpQualityWarned = true;
            warner.warn("TheBrewingProject ではお酒の品質を指定できないため、すべて最高品質で作ります");
        }
        try {
            ItemStack item = brews.create(name, quality, warner);
            if (item != null) return item;
            warner.warn(where + ": " + brews.pluginName(warner) + " のレシピ \"" + name + "\" が見つかりません");
        } catch (ReflectiveOperationException | RuntimeException ex) {
            warner.warn(where + ": お酒 \"" + name + "\" を作れませんでした: " + ex);
        }
        return null;
    }
}
