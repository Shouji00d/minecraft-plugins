package com.example.villagerkeeper;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Brewery 系プラグインとの橋渡し。お酒を作る・お酒のレシピと品質を読む。
 *
 *   Brewery / BreweryX     com.dre.brewery.api.BreweryApi(品質 0〜10)
 *   TheBrewingProject      サービス登録された TheBrewingProjectApi(スコア 0〜1 を品質 0〜10 に換算)
 *
 * どれにも依存させず、入っていれば反射で API を呼ぶ。
 */
final class BrewSupport {

    enum Kind { NONE, BREWERY, TBP }

    /** お酒の中身。recipe は比較用に小文字にしたレシピ名、quality は 0〜10 */
    record BrewInfo(String recipe, double quality) { }

    private boolean hooked;
    private Kind kind = Kind.NONE;
    private String pluginName = "";

    private Method bxCreate;           // BreweryApi.createBrewItem(String, int)
    private Method bxGetBrew;          // BreweryApi.getBrew(ItemStack)
    private Method bxRecipeNameOfItem; // BreweryApi.getRecipeName(ItemStack)
    private Method bxRecipeMatch;      // BreweryApi.getRecipeMatch(String)

    private Object tbpApi;
    private Class<?> tbpApiClass;
    private ClassLoader tbpLoader;

    Kind kind(TradeManager.Warner w) {
        hook(w);
        return kind;
    }

    String pluginName(TradeManager.Warner w) {
        hook(w);
        return pluginName;
    }

    /** まだ見つかっていなければ、次に使うときに探し直す(Brewery 系が後から有効になった場合。設定の読み込みのたびに呼ぶ) */
    void retryIfMissing() {
        if (kind == Kind.NONE) hooked = false;
    }

    private void hook(TradeManager.Warner w) {
        if (hooked) return;
        hooked = true;
        for (String name : List.of("BreweryX", "Brewery")) {
            Plugin p = Bukkit.getPluginManager().getPlugin(name);
            if (p == null) continue;
            try {
                Class<?> api = p.getClass().getClassLoader().loadClass("com.dre.brewery.api.BreweryApi");
                bxCreate = api.getMethod("createBrewItem", String.class, int.class);
                bxGetBrew = api.getMethod("getBrew", ItemStack.class);
                bxRecipeNameOfItem = api.getMethod("getRecipeName", ItemStack.class);
                bxRecipeMatch = api.getMethod("getRecipeMatch", String.class);
                kind = Kind.BREWERY;
                pluginName = name;
                return;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
                w.warn(name + " の API を呼び出せませんでした: " + ex);
            }
        }
        try {
            for (Class<?> c : Bukkit.getServicesManager().getKnownServices()) {
                if (c.getName().equals("dev.jsinco.brewery.bukkit.api.TheBrewingProjectApi")) {
                    tbpApiClass = c;
                    tbpLoader = c.getClassLoader();
                    tbpApi = Bukkit.getServicesManager().load(c);
                    if (tbpApi != null) {
                        kind = Kind.TBP;
                        pluginName = "TheBrewingProject";
                    }
                    return;
                }
            }
        } catch (LinkageError | RuntimeException ex) {
            w.warn("TheBrewingProject の API を呼び出せませんでした: " + ex);
        }
    }

    // ------------------------------------------------------------------ create

    /** お酒を作る。レシピが無ければ null。 */
    ItemStack create(String name, int quality, TradeManager.Warner w) throws ReflectiveOperationException {
        switch (kind(w)) {
            case BREWERY -> {
                Object result = bxCreate.invoke(null, name, quality);
                return result instanceof ItemStack item ? item.clone() : null;
            }
            case TBP -> {
                return tbpCreate(name);
            }
            default -> {
                return null;
            }
        }
    }

    /** TheBrewingProject: レシピの手順そのままのお酒(最高品質)を作る。 */
    private ItemStack tbpCreate(String name) throws ReflectiveOperationException {
        Object recipe = tbpRecipe(name);
        if (recipe == null) return null;
        Class<?> recipeClass = tbpLoader.loadClass("dev.jsinco.brewery.api.recipe.Recipe");
        List<?> steps = (List<?>) recipeClass.getMethod("getSteps").invoke(recipe);

        Object brewManager = tbpApiClass.getMethod("getBrewManager").invoke(tbpApi);
        Class<?> managerClass = tbpLoader.loadClass("dev.jsinco.brewery.api.brew.BrewManager");
        Class<?> brewClass = tbpLoader.loadClass("dev.jsinco.brewery.api.brew.Brew");
        Class<?> stateClass = tbpLoader.loadClass("dev.jsinco.brewery.api.brew.Brew$State");
        Object brew = managerClass.getMethod("createBrew", List.class).invoke(brewManager, steps);
        Object state = tbpLoader.loadClass("dev.jsinco.brewery.api.brew.Brew$State$Other")
                .getDeclaredConstructor().newInstance();
        Object item = managerClass.getMethod("toItem", brewClass, stateClass).invoke(brewManager, brew, state);
        return item instanceof ItemStack stack ? stack.clone() : null;
    }

    private Object tbpRecipe(String name) throws ReflectiveOperationException {
        Object registry = tbpApiClass.getMethod("getRecipeRegistry").invoke(tbpApi);
        Class<?> registryClass = tbpLoader.loadClass("dev.jsinco.brewery.api.recipe.RecipeRegistry");
        Optional<?> found = (Optional<?>) registryClass.getMethod("getRecipe", String.class).invoke(registry, name);
        return found == null || found.isEmpty() ? null : found.get();
    }

    // ------------------------------------------------------------------ read

    /**
     * 設定に書かれたレシピ名を、お酒から読んだ名前と比べられる形にする。レシピが無ければ null。
     * Brewery: 3 つの品質名・ID のどれでもよく、真ん中の名前にそろえる。TheBrewingProject: レシピ ID。
     */
    String canonicalName(String configName, TradeManager.Warner w) throws ReflectiveOperationException {
        switch (kind(w)) {
            case BREWERY -> {
                Object recipe = bxRecipeMatch.invoke(null, configName);
                if (recipe == null) return null;
                Object middle = recipe.getClass().getMethod("getRecipeName").invoke(recipe);
                return middle == null ? null : normalize(String.valueOf(middle));
            }
            case TBP -> {
                return tbpRecipe(configName) == null ? null : normalize(configName);
            }
            default -> {
                return null;
            }
        }
    }

    /** アイテムがお酒なら、レシピ名と品質を返す。お酒でない・レシピが無いなら null(名前だけ似せた偽物もここで弾かれる)。 */
    BrewInfo read(ItemStack item, TradeManager.Warner w) {
        if (item == null || item.getType().isAir()) return null;
        try {
            switch (kind(w)) {
                case BREWERY -> {
                    Object brew = bxGetBrew.invoke(null, item);
                    if (brew == null) return null;
                    Object name = bxRecipeNameOfItem.invoke(null, item);
                    if (name == null) return null;
                    Object q = brew.getClass().getMethod("getQuality").invoke(brew);
                    return new BrewInfo(normalize(String.valueOf(name)), ((Number) q).doubleValue());
                }
                case TBP -> {
                    Object brewManager = tbpApiClass.getMethod("getBrewManager").invoke(tbpApi);
                    Class<?> managerClass = tbpLoader.loadClass("dev.jsinco.brewery.api.brew.BrewManager");
                    Optional<?> name = (Optional<?>) managerClass.getMethod("brewName", Object.class).invoke(brewManager, item);
                    Optional<?> score = (Optional<?>) managerClass.getMethod("brewScore", Object.class).invoke(brewManager, item);
                    if (name == null || name.isEmpty() || score == null || score.isEmpty()) return null;
                    double s = ((Number) score.get()).doubleValue();
                    return new BrewInfo(normalize(String.valueOf(name.get())), Math.max(0, Math.min(1, s)) * 10.0);
                }
                default -> {
                    return null;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ex) {
            w.warn("お酒の中身を読めませんでした: " + ex);
            return null;
        }
    }

    /** 比較用: 小文字にして、"brewery:" のような名前空間を外し、色コードを消す */
    static String normalize(String s) {
        String t = s.replaceAll("(?i)[§&][0-9a-fk-or]", "").trim().toLowerCase(Locale.ROOT);
        int colon = t.indexOf(':');
        return colon >= 0 ? t.substring(colon + 1) : t;
    }

    // ------------------------------------------------------------------ 取引の「払うもの」

    /** Paper 1.21.4 以降の copyDataFrom が使えるか(使えなければ ItemMeta で写す) */
    private static boolean modernCopy = true;

    /**
     * お酒と同じ種類で、名前とカスタムモデルデータだけを持つアイテム(1 個)を作る。村人の取引の「払うもの」に使う。
     * バニラの取引は、払うものに付いているデータだけを比べるので、
     * 名前とモデルが同じなら熟成年数・効果・説明文などが違うお酒でも受け付けられる。
     * Brewery の名前は色コード(§f)で始まり、モデルとともに名札や金床では付けられない。
     * どちらも品質で 3 段階(3 以下 / 4〜7 / 8 以上)に変わる。取引一覧には、このモデルのアイコンが出る。
     */
    static ItemStack nameAndModel(ItemStack source) {
        ItemStack out = new ItemStack(source.getType(), 1);
        if (modernCopy) {
            try {
                // データをそのまま写す(文字列を経由しないので、どの Brewery でも完全に一致する)
                ModernCopy.copy(source, out);
                return out;
            } catch (LinkageError | RuntimeException ex) {
                modernCopy = false;
                out = new ItemStack(source.getType(), 1);
            }
        }
        // 古い Paper: Brewery 自身と同じく、表示名の文字列(§f〜)とモデル番号で付ける
        ItemMeta from = source.getItemMeta();
        ItemMeta meta = out.getItemMeta();
        if (from != null && meta != null) {
            if (from.hasDisplayName()) meta.setDisplayName(from.getDisplayName());
            if (from.hasCustomModelData()) meta.setCustomModelData(from.getCustomModelData());
            out.setItemMeta(meta);
        }
        return out;
    }

    /** 古い Paper でクラスが見つからなくても、ここを呼ぶまで読み込まれないように分けておく */
    private static final class ModernCopy {
        private static final Set<String> TYPES = Set.of("custom_name", "item_name", "custom_model_data");

        static void copy(ItemStack from, ItemStack to) {
            to.copyDataFrom(from, type -> TYPES.contains(type.getKey().getKey()));
        }
    }
}
