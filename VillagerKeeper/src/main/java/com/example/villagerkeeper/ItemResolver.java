package com.example.villagerkeeper;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * config.yml に書かれたアイテム名を ItemStack にする。
 *
 *   EMERALD:3                … バニラのアイテム(minecraft: は省略可)
 *   mm:1EBc_hikikaekenn:2    … MythicMobs のアイテム(mythic: でも可)
 *   qa:ak47:1                … QualityArmory の銃・弾など(qualityarmory: でも可)。名前は /qa give で使う名前
 *   brew:Wheatbeer           … Brewery のお酒(最高品質)
 *   brew:Wheatbeer:6         … 品質 6(1〜10)
 *   brew:Wheatbeer:10:1      … 品質 10、個数 1
 *   custom:チョココロネ:3     … config.yml の custom-items に書いたアイテム(素材 + 名前 + モデルなど)
 *
 * 外部プラグインには依存させず、入っていれば反射で API を呼ぶ。
 *   MythicMobs                 MythicBukkit.inst().getItemManager().getItemStack(名前)
 *   QualityArmory              QualityArmory.getCustomItemAsItemStack(getCustomItemByName(名前))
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

    private boolean armoryChecked;
    private Method armoryGetByName;
    private Method armoryGetItemStack;

    private final BrewSupport brews;
    private boolean tbpQualityWarned;

    /** custom-items に書いたアイテム(名前 → 1 個分の見本)。名前は小文字で引く */
    private final Map<String, ItemStack> customItems = new HashMap<>();

    ItemResolver(TradeManager.Warner warner) {
        this(warner, new BrewSupport());
    }

    ItemResolver(TradeManager.Warner warner, BrewSupport brews) {
        this.warner = warner;
        this.brews = brews;
    }

    /** 今は作れない取引として数える(エンチャントが見つからないとき) */
    void markUnavailable() {
        externalFailures++;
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
        for (String name : List.of("MythicMobs", "QualityArmory", "BreweryX", "Brewery", "TheBrewingProject")) {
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
        String[] split = splitAmount(s);
        s = split[0];
        int amount = split[1] == null ? 1 : parseAmount(split[1]);
        if (amount < 1 || amount > 64) {
            warner.warn(where + ": 個数は 1〜64 にしてください (" + text + ")");
            return null;
        }

        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("custom:")) {
            String name = s.substring(7).trim();
            ItemStack base = customItems.get(name.toLowerCase(Locale.ROOT));
            if (base == null) {
                warner.warn(where + ": custom-items に \"" + name + "\" がありません");
                return null;
            }
            ItemStack item = base.clone();
            item.setAmount(amount);
            return new Resolved(item, "custom_" + name);
        }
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
        if (isArmory(lower)) {
            String name = s.substring(s.indexOf(':') + 1).trim();
            ItemStack item = armoryItem(name, where);
            if (item == null) {
                externalFailures++;
                return null;
            }
            item.setAmount(amount);
            return new Resolved(item, "qa_" + name);
        }

        Material mat = Material.matchMaterial(s);
        if (mat == null || mat.isAir() || !mat.isItem()) {
            warner.warn(where + ": アイテム名 \"" + s + "\" が見つかりません");
            return null;
        }
        return new Resolved(new ItemStack(mat, amount), mat.name());
    }

    /** 取引 ID に使うキー(resolve が返す key と同じ)を、アイテムを作らずに文字だけから決める。読めなければ null */
    static String keyOf(String text) {
        String s = text.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("brew:")) return "brew_" + s.substring(5).split(":")[0].trim();
        s = splitAmount(s)[0];
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("custom:")) return "custom_" + s.substring(7).trim();
        if (lower.startsWith("mm:") || lower.startsWith("mythic:")) return "mm_" + s.substring(s.indexOf(':') + 1).trim();
        if (isArmory(lower)) return "qa_" + s.substring(s.indexOf(':') + 1).trim();
        Material mat = Material.matchMaterial(s);
        return mat == null ? null : mat.name();
    }

    /** "アイテム名:個数" → {アイテム名, 個数}。個数が無ければ {アイテム名, null} */
    private static String[] splitAmount(String s) {
        int colon = s.lastIndexOf(':');
        if (colon > 0) {
            String head = s.substring(0, colon).trim();
            String tail = s.substring(colon + 1).trim();
            boolean headIsPrefixOnly = head.equalsIgnoreCase("mm") || head.equalsIgnoreCase("mythic")
                    || head.equalsIgnoreCase("minecraft") || head.equalsIgnoreCase("custom")
                    || head.equalsIgnoreCase("qa") || head.equalsIgnoreCase("qualityarmory");
            if (tail.matches("\\d+") && !headIsPrefixOnly) return new String[]{head, tail};
        }
        return new String[]{s, null};
    }

    /** 個数(数字だけの文字列)を読む。桁が大きすぎれば -1(個数の範囲外として警告される) */
    private static int parseAmount(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ex) {
            return -1;
        }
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

    // ------------------------------------------------------------------ QualityArmory

    private static boolean isArmory(String lower) {
        return lower.startsWith("qa:") || lower.startsWith("qualityarmory:");
    }

    private ItemStack armoryItem(String name, String where) {
        if (!armoryChecked) {
            armoryChecked = true;
            Plugin qa = Bukkit.getPluginManager().getPlugin("QualityArmory");
            if (qa != null) {
                try {
                    Class<?> c = qa.getClass().getClassLoader().loadClass("me.zombie_striker.qg.api.QualityArmory");
                    Method byName = c.getMethod("getCustomItemByName", String.class);
                    armoryGetItemStack = c.getMethod("getCustomItemAsItemStack", byName.getReturnType());
                    armoryGetByName = byName;
                } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
                    warner.warn("QualityArmory の API を呼び出せませんでした: " + ex);
                }
            }
        }
        if (armoryGetByName == null) {
            warner.warn(where + ": QualityArmory を使えないため \"qa:" + name + "\" を使えません");
            return null;
        }
        try {
            Object found = armoryGetByName.invoke(null, name);
            Object result = found == null ? null : armoryGetItemStack.invoke(null, found);
            if (result instanceof ItemStack item && item.getType() != Material.AIR) return item.clone();
        } catch (ReflectiveOperationException | RuntimeException ex) {
            warner.warn(where + ": QualityArmory のアイテム \"" + name + "\" を作れませんでした: " + ex);
            return null;
        }
        warner.warn(where + ": QualityArmory のアイテム \"" + name + "\" が見つかりません(/qa give で使う名前を書いてください)");
        return null;
    }

    // ------------------------------------------------------------------ custom-items

    /**
     * config.yml の custom-items を読む。RecipeManager などで作る「バニラの食べ物に名前と
     * カスタムモデルデータを付けただけ」のアイテムを、同じ形で作れるようにする。
     *
     *   チョココロネ:
     *     material: PUMPKIN_PIE
     *     name: "§fチョココロネ§f"     (&f のように & でも書ける)
     *     model: 9                    (custom-model-data でも可)
     *     lore: ["§3..."]             (省略可)
     *
     *   カスタムヘッド:
     *     texture: "eyJ0ZXh0dXJlcyI6..."  頭配布サイトの「Value」。テクスチャの URL やハッシュだけでも可
     *     (material は省略すると PLAYER_HEAD)
     *   テクスチャはスキン画像の場所なので、バージョンが変わっても同じ値が使える。
     *   同じテクスチャの頭は同じ UUID になるので、重ねられる。
     *
     * 名前と説明文は、RecipeManager と同じく Bukkit の旧来の API(色コード付きの文字列)で付ける。
     * こうしておくと、作業台で作ったものと村人から買ったものが同じアイテムとして重なる。
     */
    @SuppressWarnings("deprecation")
    void loadCustomItems(ConfigurationSection sec) {
        customItems.clear();
        if (sec == null) return;
        for (String key : sec.getKeys(false)) {
            ConfigurationSection c = sec.getConfigurationSection(key);
            String where = "custom-items." + key;
            if (c == null) {
                warner.warn(where + ": material・name・model を書いてください");
                continue;
            }
            String texture = c.isSet("texture") ? c.getString("texture") : null;
            // 書いていない項目に、jar に同梱の config.yml の値が使われないよう、isSet で確かめてから読む
            String matName = c.getString("material", texture != null ? "PLAYER_HEAD" : "");
            Material mat = Material.matchMaterial(matName);
            if (mat == null || mat.isAir() || !mat.isItem()) {
                warner.warn(where + ": material \"" + matName + "\" が見つかりません");
                continue;
            }
            ItemStack item = new ItemStack(mat, 1);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                String name = c.isSet("name") ? c.getString("name") : null;
                if (name != null) meta.setDisplayName(color(name));
                Object model = c.isSet("model") ? c.get("model") : c.isSet("custom-model-data") ? c.get("custom-model-data") : null;
                if (model != null) {
                    try {
                        meta.setCustomModelData(Integer.parseInt(model.toString().trim()));
                    } catch (NumberFormatException ex) {
                        warner.warn(where + ": model は数字で書いてください (" + model + ")");
                    }
                }
                List<String> lore = c.isSet("lore") ? c.getStringList("lore") : List.of();
                if (!lore.isEmpty()) meta.setLore(lore.stream().map(ItemResolver::color).toList());
                if (texture != null) {
                    if (meta instanceof SkullMeta skull) {
                        String value = textureValue(texture);
                        PlayerProfile profile = Bukkit.createProfile(
                                UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)), "VKHead");
                        profile.setProperty(new ProfileProperty("textures", value));
                        skull.setPlayerProfile(profile);
                    } else {
                        warner.warn(where + ": texture は material が PLAYER_HEAD のときだけ使えます");
                    }
                }
                item.setItemMeta(meta);
            }
            customItems.put(key.toLowerCase(Locale.ROOT), item);
        }
    }

    /**
     * texture の書き方を、プロフィールの textures の値(Base64)にそろえる。
     *   Base64 の Value       → そのまま
     *   http://textures.minecraft.net/texture/xxxx や xxxx(ハッシュ) → Value を組み立てる
     */
    static String textureValue(String texture) {
        String t = texture.trim();
        String hash = null;
        int slash = t.lastIndexOf("/texture/");
        if (slash >= 0) hash = t.substring(slash + "/texture/".length());
        else if (t.matches("[0-9a-fA-F]{32,}")) hash = t;
        if (hash == null) return t;
        String json = "{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/" + hash + "\"}}}";
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    int customItemCount() {
        return customItems.size();
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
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
