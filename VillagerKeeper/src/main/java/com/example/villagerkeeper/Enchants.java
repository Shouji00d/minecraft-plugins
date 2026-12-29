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
 * ランダムな結果は村人ごとの種(seed)から選び、選んだエンチャント(Chosen)も保存するので、同じ村人はずっと同じものを売る。
 */
final class Enchants {

    private Enchants() { }

    /** ランダムに付けるエンチャントの設定 */
    record RandomSpec(int levelMin, int levelMax, boolean book, List<Enchantment> pool, boolean dye, boolean color,
                      String poolText) {

        private String describe() {
            return (book ? "book" : levelMin + "-" + levelMax) + (dye ? "/dye" : "") + (color ? "/color" : "");
        }

        /** エンチャントを付ける設定か(染色・色だけなら false) */
        boolean enchants() {
            return book || levelMin > 0;
        }

        /** 設定と売り物が同じ間は変わらない印。変わったら選び直す */
        int signature(ItemStack base) {
            // book-pool は書いてある文字で比べる(まだサーバーに無かったエンチャントが使えるようになっても、選び直さない)
            return (describe() + poolText + "/" + base.getType().name()).hashCode();
        }

        /** 種から、付けるエンチャントと値段の上乗せを選ぶ。選べなければ null */
        Chosen choose(ItemStack base, long seed) {
            if (!enchants()) return null;
            Random rnd = new Random(seed);
            ItemStack item = colored(base, rnd);
            Map<String, Integer> out = new LinkedHashMap<>();
            if (book) {
                List<Enchantment> candidates = pool.isEmpty() ? tradeableEnchantments() : pool;
                if (candidates.isEmpty()) return null;
                Enchantment e = candidates.get(rnd.nextInt(candidates.size()));
                int level = 1 + rnd.nextInt(Math.max(1, e.getMaxLevel()));
                out.put(e.getKey().toString(), level);
                return new Chosen(signature(base), rnd.nextInt(5 + level * 10) + 3 * level, out);
            }
            int level = levelMin + rnd.nextInt(levelMax - levelMin + 1);
            try {
                item = Bukkit.getItemFactory().enchantWithLevels(item, Math.max(1, Math.min(30, level)), false, rnd);
            } catch (RuntimeException | LinkageError ex) {
                return null;
            }
            for (Map.Entry<Enchantment, Integer> e : enchantsOf(item).entrySet()) out.put(e.getKey().getKey().toString(), e.getValue());
            return new Chosen(signature(base), level, out);
        }

        /**
         * 選んだ結果を記録していない村人(1.17.4 以前)の分を作る。seed から選び直した結果が、並んでいる取引(shown)と違えば、
         * 村人が売れるエンチャントの種類が変わっているので、並んでいるほうを残す。shownValue は、並んでいる値段の金額
         */
        Chosen adopt(ItemStack base, int basePrice, long seed, ItemStack shown, int shownValue) {
            Chosen rolled = choose(base, seed);
            if (!enchants() || shown == null) return rolled;
            Material type = book || base.getType() == Material.BOOK ? Material.ENCHANTED_BOOK : base.getType();
            Map<Enchantment, Integer> has = enchantsOf(shown);
            if (shown.getType() != type || has.isEmpty() || (book && has.size() != 1)) return rolled;
            Map<String, Integer> out = new LinkedHashMap<>();
            for (Map.Entry<Enchantment, Integer> e : has.entrySet()) out.put(e.getKey().getKey().toString(), e.getValue());
            if (rolled != null && rolled.enchants.equals(out)) return rolled;
            if (!book) return new Chosen(signature(base), Math.max(levelMin, Math.min(levelMax, shownValue - basePrice)), out);
            Map.Entry<Enchantment, Integer> e = has.entrySet().iterator().next();
            if (!pool.isEmpty() && !pool.contains(e.getKey())) return rolled;
            int level = e.getValue(), value = e.getKey().isTreasure() ? shownValue / 2 : shownValue;
            return new Chosen(signature(base), Math.max(3 * level, Math.min(4 + 13 * level, value - basePrice)), out);
        }

        /** エンチャント済みのアイテムと、上乗せした値段を作る。chosen が無い・今は付けられないなら、種から選ぶ */
        Rolled roll(ItemStack base, int basePrice, long seed, Chosen chosen) {
            ItemStack item = colored(base, new Random(seed));
            Map<Enchantment, Integer> enchants = chosen == null ? null : chosen.resolve();
            if (enchants == null) {
                chosen = choose(base, seed);
                enchants = chosen == null ? null : chosen.resolve();
            }
            if (enchants == null) return new Rolled(item, basePrice);
            int price = basePrice + chosen.add;
            if (book) {
                if (item.getType() != Material.ENCHANTED_BOOK) item = new ItemStack(Material.ENCHANTED_BOOK, item.getAmount());
                for (Enchantment e : enchants.keySet()) if (e.isTreasure()) price *= 2;
                price = Math.min(64, price);
            }
            return new Rolled(applyFixed(item, enchants), price);
        }

        private ItemStack colored(ItemStack base, Random rnd) {
            ItemStack item = base.clone();
            if (dye) item = dyed(item, rnd);
            if (color) item = recolored(item, rnd);
            return item;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(describe());
            for (Enchantment e : pool) sb.append(',').append(e.getKey().getKey());
            return sb.toString();
        }
    }

    record Rolled(ItemStack item, int price) { }

    /**
     * 村人ごとに選んだ結果(エンチャントの ID → レベルと、値段の上乗せ)。種だけだと、Minecraft やプラグインの更新で
     * 村人が売れるエンチャントの種類が変わったときに別の結果になるので、選んだものを記録しておく。
     */
    record Chosen(int signature, int add, Map<String, Integer> enchants) {
        /** 今のサーバーに無いエンチャントがあれば null */
        Map<Enchantment, Integer> resolve() {
            Map<Enchantment, Integer> out = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> e : enchants.entrySet()) {
                Enchantment found = byName(e.getKey());
                if (found == null) return null;
                out.put(found, e.getValue());
            }
            return out;
        }

        // "印/上乗せ/minecraft:mending*1+..."(取引 ID と一緒に "1:id=...;" と並べる)
        String encode() {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Integer> e : enchants.entrySet()) parts.add(e.getKey() + "*" + e.getValue());
            return signature + "/" + add + "/" + String.join("+", parts);
        }

        static Chosen decode(String s) {
            try {
                String[] f = s.split("/", 3);
                Map<String, Integer> out = new LinkedHashMap<>();
                for (String p : f[2].split("\\+")) {
                    int star = p.lastIndexOf('*');
                    if (star > 0) out.put(p.substring(0, star), Integer.parseInt(p.substring(star + 1)));
                }
                return new Chosen(Integer.parseInt(f[0]), Integer.parseInt(f[1]), out);
            } catch (RuntimeException ex) {
                return null;
            }
        }
    }

    static String encodeChosen(Map<String, Chosen> chosen) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Chosen> e : chosen.entrySet()) parts.add(e.getKey() + "=" + e.getValue().encode());
        return String.join(";", parts);
    }

    static Map<String, Chosen> decodeChosen(String s) {
        Map<String, Chosen> out = new LinkedHashMap<>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(";")) {
            int eq = part.lastIndexOf('=');
            Chosen c = eq <= 0 ? null : Chosen.decode(part.substring(eq + 1));
            if (c != null) out.put(part.substring(0, eq), c);
        }
        return out;
    }

    /** 設定に書き間違いがあり、エンチャントを付けられない */
    static final RandomSpec INVALID = new RandomSpec(0, 0, false, List.of(), false, false, "");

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
        return listedNames(raw).size();
    }

    /** book-pool に書いてあるエンチャントの名前(順番や書き方の違いはそろえる)。無ければ空 */
    private static String poolText(Object raw) {
        java.util.Set<String> names = listedNames(raw);
        return names.isEmpty() ? "" : "," + String.join(",", names);
    }

    private static java.util.Set<String> listedNames(Object raw) {
        if (raw == null) return java.util.Set.of();
        List<?> parts = raw instanceof List<?> list ? list : List.of(raw.toString().split("[,、]"));
        java.util.Set<String> names = new java.util.TreeSet<>();
        for (Object o : parts) {
            if (o == null) continue;
            String s = o.toString().replace('\uFF1A', ':').replaceAll(":\\s*\\d+\\s*$", "").trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) names.add(s.startsWith("minecraft:") ? s.substring(10) : s);
        }
        return names;
    }

    /** アイテムに付いているエンチャントの数(エンチャントの本は中身) */
    static int count(ItemStack item) {
        return enchantsOf(item).size();
    }

    private static Map<Enchantment, Integer> enchantsOf(ItemStack item) {
        ItemMeta meta = item == null ? null : item.getItemMeta();
        if (meta == null) return Map.of();
        return meta instanceof EnchantmentStorageMeta esm ? esm.getStoredEnchants() : meta.getEnchants();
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
        if (book && pool.isEmpty() && countListed(raw.get("book-pool")) > 0) return INVALID;   // 全部の本から選ばせない
        if (book) return new RandomSpec(0, 0, true, pool, dye, color, poolText(raw.get("book-pool")));
        if (re == null) return new RandomSpec(0, 0, false, List.of(), dye, color, "");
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
            return INVALID;
        }
        lo = Math.max(1, Math.min(30, lo));
        hi = Math.max(lo, Math.min(30, hi));
        return new RandomSpec(lo, hi, false, List.of(), dye, color, "");
    }
}
