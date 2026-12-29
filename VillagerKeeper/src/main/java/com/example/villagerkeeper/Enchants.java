package com.example.villagerkeeper;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * 取引のエンチャント。
 *
 *   enchant: "efficiency:5, unbreaking:3"   … 決まったエンチャントを付ける(エンチャントの本なら本に入れる)
 *   random-enchant: 5-19                   … バニラの道具鍛冶などと同じ「レベル 5〜19 のエンチャント台相当」をランダムに付ける。
 *                                            値段(price)に、そのレベルを足す
 *   random-book: true                      … バニラの司書と同じ、ランダムなエンチャントの本。
 *                                            値段 = price + ランダム(0〜5+レベル×10) + レベル×3、宝のエンチャントは 2 倍、64 まで
 *   book-pool: "mending, efficiency"       … random-book で選ぶエンチャントを絞る(省略時は村人が売れるもの全部)
 *   random-dye: true                       … 革の防具をバニラの革細工師と同じランダムな色に染める
 *   random-color: true                     … 白い羊毛・カーペット・ベッド・旗などを、バニラの羊飼いと同じく
 *                                            16 色のどれかにする(WHITE_ で始まるアイテムの色を差し替える)
 *
 * ランダムな結果は村人ごとに保存した種(seed)から作るので、同じ村人はずっと同じエンチャントを売る。
 */
final class Enchants {

    private Enchants() { }

    /** ランダムに付けるエンチャントの設定 */
    record RandomSpec(int levelMin, int levelMax, boolean book, List<Enchantment> pool, boolean dye, boolean color) {

        /** 種から、エンチャント済みのアイテムと、値段に足す額を作る */
        Rolled roll(ItemStack base, int basePrice, long seed) {
            Random rnd = new Random(seed);
            ItemStack item = base.clone();
            if (dye) item = dyed(item, rnd);
            if (color) item = recolored(item, rnd);
            if (levelMin <= 0 && !book) return new Rolled(item, basePrice);
            if (book) {
                List<Enchantment> candidates = pool.isEmpty() ? tradeableEnchantments() : pool;
                if (candidates.isEmpty()) return new Rolled(item, basePrice);
                Enchantment e = candidates.get(rnd.nextInt(candidates.size()));
                int level = 1 + rnd.nextInt(Math.max(1, e.getMaxLevel()));
                if (item.getType() != Material.ENCHANTED_BOOK) item = new ItemStack(Material.ENCHANTED_BOOK, item.getAmount());
                ItemMeta meta = item.getItemMeta();
                if (meta instanceof EnchantmentStorageMeta esm) {
                    esm.addStoredEnchant(e, level, true);
                    item.setItemMeta(esm);
                }
                int price = basePrice + rnd.nextInt(5 + level * 10) + 3 * level;
                if (e.isTreasure()) price *= 2;
                return new Rolled(item, Math.min(64, price));
            }
            int level = levelMin + rnd.nextInt(levelMax - levelMin + 1);
            try {
                item = Bukkit.getItemFactory().enchantWithLevels(item, Math.max(1, Math.min(30, level)), false, rnd);
            } catch (RuntimeException | LinkageError ex) {
                return new Rolled(item, basePrice);
            }
            return new Rolled(item, basePrice + level);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(book ? "book" : levelMin + "-" + levelMax);
            if (dye) sb.append("/dye");
            if (color) sb.append("/color");
            for (Enchantment e : pool) sb.append(',').append(e.getKey().getKey());
            return sb.toString();
        }
    }

    record Rolled(ItemStack item, int price) { }

    /** バニラの革細工師と同じく、ランダムな 2 色の染料を混ぜた色に染める(同じ色 2 回もある) */
    static ItemStack dyed(ItemStack item, Random rnd) {
        if (!(item.getItemMeta() instanceof org.bukkit.inventory.meta.LeatherArmorMeta meta)) return item;
        org.bukkit.DyeColor[] colors = org.bukkit.DyeColor.values();
        org.bukkit.Color a = colors[rnd.nextInt(colors.length)].getColor();
        org.bukkit.Color b = colors[rnd.nextInt(colors.length)].getColor();
        // バニラの染色と同じ混ぜ方: 各色の平均に、明るさの最大値を合わせる
        int r = (a.getRed() + b.getRed()) / 2, g = (a.getGreen() + b.getGreen()) / 2, bl = (a.getBlue() + b.getBlue()) / 2;
        int maxAvg = (Math.max(a.getRed(), Math.max(a.getGreen(), a.getBlue()))
                + Math.max(b.getRed(), Math.max(b.getGreen(), b.getBlue()))) / 2;
        int maxNow = Math.max(r, Math.max(g, bl));
        if (maxNow > 0) {
            r = r * maxAvg / maxNow;
            g = g * maxAvg / maxNow;
            bl = bl * maxAvg / maxNow;
        }
        meta.setColor(org.bukkit.Color.fromRGB(Math.min(255, r), Math.min(255, g), Math.min(255, bl)));
        ItemStack out = item.clone();
        out.setItemMeta(meta);
        return out;
    }

    /** WHITE_ で始まるアイテム(羊毛・カーペット・ベッド・旗・色付きガラスなど)を、ランダムな 16 色のどれかにする */
    static ItemStack recolored(ItemStack item, Random rnd) {
        String name = item.getType().name();
        if (!name.startsWith("WHITE_")) return item;
        org.bukkit.DyeColor[] colors = org.bukkit.DyeColor.values();
        org.bukkit.DyeColor c = colors[rnd.nextInt(colors.length)];
        Material m = Material.matchMaterial(c.name() + name.substring("WHITE".length()));
        if (m == null || m == item.getType()) return item;
        ItemStack out = new ItemStack(m, item.getAmount());
        if (item.hasItemMeta()) {
            ItemMeta meta = Bukkit.getItemFactory().asMetaFor(item.getItemMeta(), m);
            if (meta != null) out.setItemMeta(meta);
        }
        return out;
    }

    /** 村人が売れるエンチャント(名前順。種から同じ結果を出すため並びを固定する) */
    @SuppressWarnings("deprecation")
    static List<Enchantment> tradeableEnchantments() {
        List<Enchantment> out = new ArrayList<>();
        for (Enchantment e : Registry.ENCHANTMENT) {
            boolean tradeable;
            try {
                tradeable = e.isTradeable();
            } catch (RuntimeException | LinkageError ex) {
                tradeable = true;
            }
            if (tradeable) out.add(e);
        }
        out.sort(Comparator.comparing(e -> e.getKey().toString()));
        return out;
    }

    /** バニラで付けられるエンチャントのレベルの上限 */
    private static final int MAX_LEVEL = 255;

    @SuppressWarnings("deprecation")
    static Enchantment byName(String name) {
        String n = name.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        try {
            NamespacedKey key = n.contains(":") ? NamespacedKey.fromString(n) : NamespacedKey.minecraft(n);
            return key == null ? null : Registry.ENCHANTMENT.get(key);
        } catch (IllegalArgumentException ex) {
            return null;   // 日本語や記号など、ID に使えない文字が入っている
        }
    }

    /** enchant に書いてあるエンチャントの種類の数(見つからないものも数える) */
    static int countListed(Object raw) {
        if (raw == null) return 0;
        List<?> parts = raw instanceof List<?> list ? list : List.of(raw.toString().split("[,、]"));
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Object o : parts) {
            if (o == null) continue;
            String s = o.toString().replace('\uFF1A', ':').replaceAll(":\\s*\\d+\\s*$", "").trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) names.add(s.startsWith("minecraft:") ? s.substring(10) : s);
        }
        return names.size();
    }

    /** アイテムに付いているエンチャントの数(エンチャントの本は中身) */
    static int count(ItemStack item) {
        ItemMeta meta = item == null ? null : item.getItemMeta();
        if (meta == null) return 0;
        return meta instanceof EnchantmentStorageMeta esm ? esm.getStoredEnchants().size() : meta.getEnchants().size();
    }

    /** "efficiency:5, unbreaking:3" → 順番どおりの Map。読めないものは警告して飛ばす */
    static Map<Enchantment, Integer> parseFixed(Object raw, String where, TradeManager.Warner w) {
        Map<Enchantment, Integer> out = new LinkedHashMap<>();
        if (raw == null) return out;
        List<String> parts = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) if (o != null) parts.add(o.toString());
        } else {
            for (String s : raw.toString().split("[,、]")) parts.add(s);
        }
        for (String p : parts) {
            String s = p.trim().replace('\uFF1A', ':');   // 全角の「:」も区切りとして読む
            if (s.isEmpty()) continue;
            int level = 1;
            int colon = s.lastIndexOf(':');
            if (colon > 0 && s.substring(colon + 1).trim().matches("\\d+")) {
                String digits = s.substring(colon + 1).trim();
                try {
                    level = Integer.parseInt(digits);
                } catch (NumberFormatException ex) {
                    level = Integer.MAX_VALUE;
                }
                if (level > MAX_LEVEL) {
                    w.warn(where + ": エンチャント \"" + s + "\" のレベルは " + MAX_LEVEL + " までです(このエンチャントは付けません)");
                    continue;
                }
                s = s.substring(0, colon);
            }
            Enchantment e = byName(s);
            if (e == null) {
                w.warn(where + ": エンチャント \"" + s + "\" が見つかりません(英語の ID で書いてください。例 efficiency)");
                continue;
            }
            out.put(e, Math.max(1, level));
        }
        return out;
    }

    /** 決まったエンチャントを付ける。本ならエンチャントの本にして中に入れる */
    static ItemStack applyFixed(ItemStack item, Map<Enchantment, Integer> enchants) {
        if (enchants.isEmpty()) return item;
        ItemStack out = item;
        if (out.getType() == Material.BOOK) out = new ItemStack(Material.ENCHANTED_BOOK, out.getAmount());
        ItemMeta meta = out.getItemMeta();
        if (meta == null) return out;
        for (Map.Entry<Enchantment, Integer> e : enchants.entrySet()) {
            if (meta instanceof EnchantmentStorageMeta esm) esm.addStoredEnchant(e.getKey(), e.getValue(), true);
            else meta.addEnchant(e.getKey(), e.getValue(), true);
        }
        out.setItemMeta(meta);
        return out;
    }

    /** random-enchant / random-book / book-pool / random-dye / random-color を読む。どれも無ければ null */
    static RandomSpec parseRandom(Map<?, ?> raw, String where, TradeManager.Warner w) {
        Object re = raw.get("random-enchant");
        Object rb = raw.get("random-book");
        boolean book = rb != null && (rb instanceof Boolean b ? b : Boolean.parseBoolean(rb.toString().trim())
                || rb.toString().trim().equals("○"));
        Object rd = raw.get("random-dye");
        boolean dye = rd != null && (rd instanceof Boolean b2 ? b2 : Boolean.parseBoolean(rd.toString().trim())
                || rd.toString().trim().equals("○"));
        Object rc = raw.get("random-color");
        boolean color = rc != null && (rc instanceof Boolean b3 ? b3 : Boolean.parseBoolean(rc.toString().trim())
                || rc.toString().trim().equals("○"));
        if (re == null && !book && !dye && !color) return null;
        List<Enchantment> pool = new ArrayList<>(parseFixed(raw.get("book-pool"), where, w).keySet());
        if (book) return new RandomSpec(0, 0, true, pool, dye, color);
        if (re == null) return new RandomSpec(0, 0, false, List.of(), dye, color);
        int lo = 5, hi = 19;
        String s = re.toString().trim();
        try {
            int dash = s.indexOf('-');
            if (dash > 0) {
                lo = Integer.parseInt(s.substring(0, dash).trim());
                hi = Integer.parseInt(s.substring(dash + 1).trim());
            } else {
                lo = hi = Integer.parseInt(s);
            }
        } catch (NumberFormatException ex) {
            w.warn(where + ": random-enchant は \"5-19\" のように書いてください (" + s + ")");
            return null;
        }
        lo = Math.max(1, Math.min(30, lo));
        hi = Math.max(lo, Math.min(30, hi));
        return new RandomSpec(lo, hi, false, List.of(), dye, color);
    }
}
