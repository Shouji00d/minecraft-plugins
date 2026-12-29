package com.example.villagerkeeper;

import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Villager;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 村人 1 体の状態(職業・レベル・経験値・取引・名前・年齢・本プラグインの取引選択)。
 * villagers.yml への保存と、リスポーン時の復元に使う。
 */
final class VillagerState {

    String profession;      // 例 minecraft:farmer
    String type;            // 例 minecraft:plains
    int level;
    int experience;
    int age;
    String customName;
    boolean customNameVisible;
    final Map<String, String> pdc = new LinkedHashMap<>();
    final List<MerchantRecipe> recipes = new ArrayList<>();

    static VillagerState capture(Villager v, List<NamespacedKey> pdcKeys) {
        VillagerState s = new VillagerState();
        s.profession = keyOf(v.getProfession());
        s.type = keyOf(v.getVillagerType());
        s.level = v.getVillagerLevel();
        s.experience = v.getVillagerExperience();
        s.age = v.getAge();
        s.customName = v.getCustomName();
        s.customNameVisible = v.isCustomNameVisible();
        PersistentDataContainer c = v.getPersistentDataContainer();
        for (NamespacedKey k : pdcKeys) {
            String val = c.get(k, PersistentDataType.STRING);
            if (val != null) s.pdc.put(k.toString(), val);
        }
        for (MerchantRecipe r : v.getRecipes()) s.recipes.add(copy(r));
        return s;
    }

    /** 村人に状態を書き込む。ワールドに出現させる前(spawn の初期化関数の中)で呼ぶ。 */
    void applyTo(Villager v, boolean keepProfession) {
        Villager.Type t = type == null ? null : Registry.VILLAGER_TYPE.get(parseKey(type));
        if (t != null) v.setVillagerType(t);
        Villager.Profession p = profession == null ? null : Registry.VILLAGER_PROFESSION.get(parseKey(profession));
        if (p != null) v.setProfession(p);   // 職業を変えるとバニラが取引を消すので、取引より先に設定する
        // setProfession は村人の AI(働く・在庫を補充するなど、職業ごとの行動)を作り直さない。
        // バニラは子供・大人の境目をまたいだときに作り直すので、一度またいで、今の職業の行動にする(年齢は下で戻す)
        v.setBaby();
        v.setAdult();

        int xp = experience;
        String prof = TradeManager.professionKey(v);
        boolean hasJob = !prof.isEmpty() && !prof.equals("none") && !prof.equals("nitwit");
        // 経験値 0 の村人は職業ブロックの記憶がないと無職に戻るため、1 にして職業を固定する
        if (keepProfession && hasJob && xp == 0) xp = 1;

        // 取引はレベルより先に入れる(後だと、取引が空の村人としてそのレベルのバニラの取引が作られ、製図家では構造物の検索が走る)
        List<MerchantRecipe> copies = new ArrayList<>();
        for (MerchantRecipe r : recipes) copies.add(copy(r));
        v.setRecipes(copies);
        v.setVillagerLevel(Math.max(1, Math.min(5, level)));
        v.setVillagerExperience(xp);
        v.setAge(age);
        if (customName != null) {
            v.setCustomName(customName);
            v.setCustomNameVisible(customNameVisible);
        }
        applyPdcTo(v);
        if (xp > 0 && experience == 0) {
            // 本当の経験値(LevelManager)の記録も 1 にそろえる。0 のままだと、取引画面を開いたときに 0 に戻って職業を失う
            for (Map.Entry<String, String> e : pdc.entrySet()) {
                NamespacedKey k = NamespacedKey.fromString(e.getKey());
                if (k != null && k.getKey().equals("villager_xp") && e.getValue().trim().equals("0")) {
                    v.getPersistentDataContainer().set(k, PersistentDataType.STRING, "1");
                }
            }
        }
    }

    /** 本プラグインの記録(取引の選択)だけを書き込む。 */
    void applyPdcTo(Villager v) {
        PersistentDataContainer c = v.getPersistentDataContainer();
        for (Map.Entry<String, String> e : pdc.entrySet()) {
            NamespacedKey k = NamespacedKey.fromString(e.getKey());
            if (k != null) c.set(k, PersistentDataType.STRING, e.getValue());
        }
    }

    // ------------------------------------------------------------------ yaml

    void save(ConfigurationSection sec) {
        sec.set("profession", profession);
        sec.set("type", type);
        sec.set("level", level);
        sec.set("experience", experience);
        sec.set("age", age);
        sec.set("custom-name", customName);
        sec.set("custom-name-visible", customNameVisible);
        ConfigurationSection p = sec.createSection("pdc");
        for (Map.Entry<String, String> e : pdc.entrySet()) {
            // YAML のキーに ':' が入らないよう、名前空間を区切り直す
            p.set(e.getKey().replace(':', '~'), e.getValue());
        }
        ConfigurationSection rs = sec.createSection("recipes");
        for (int i = 0; i < recipes.size(); i++) {
            MerchantRecipe r = recipes.get(i);
            ConfigurationSection x = rs.createSection(Integer.toString(i));
            x.set("result", r.getResult());
            List<ItemStack> ing = r.getIngredients();
            for (int j = 0; j < ing.size(); j++) x.set("ingredient-" + j, ing.get(j));
            x.set("uses", r.getUses());
            x.set("max-uses", r.getMaxUses());
            x.set("exp-reward", r.hasExperienceReward());
            x.set("villager-xp", r.getVillagerExperience());
            x.set("price-multiplier", (double) r.getPriceMultiplier());
            x.set("demand", r.getDemand());
            x.set("special-price", r.getSpecialPrice());
        }
    }

    static VillagerState load(ConfigurationSection sec) {
        VillagerState s = new VillagerState();
        s.profession = sec.getString("profession");
        s.type = sec.getString("type");
        s.level = sec.getInt("level", 1);
        s.experience = sec.getInt("experience", 0);
        s.age = sec.getInt("age", 0);
        s.customName = sec.getString("custom-name");
        s.customNameVisible = sec.getBoolean("custom-name-visible", false);
        ConfigurationSection p = sec.getConfigurationSection("pdc");
        if (p != null) {
            for (String k : p.getKeys(false)) {
                String v = p.getString(k);
                if (v != null) s.pdc.put(k.replace('~', ':'), v);
            }
        }
        ConfigurationSection rs = sec.getConfigurationSection("recipes");
        if (rs != null) {
            List<String> keys = new ArrayList<>(rs.getKeys(false));
            keys.sort((a, b) -> Integer.compare(parseIntSafe(a), parseIntSafe(b)));
            for (String k : keys) {
                ConfigurationSection x = rs.getConfigurationSection(k);
                if (x == null) continue;
                ItemStack result = x.getItemStack("result");
                if (result == null) continue;
                MerchantRecipe r = new MerchantRecipe(result, x.getInt("uses"), x.getInt("max-uses", 12),
                        x.getBoolean("exp-reward", true), x.getInt("villager-xp"),
                        (float) x.getDouble("price-multiplier", 0.05), x.getInt("demand"), x.getInt("special-price"));
                List<ItemStack> ing = new ArrayList<>();
                for (int j = 0; j < 2; j++) {
                    ItemStack it = x.getItemStack("ingredient-" + j);
                    if (it != null) ing.add(it);
                }
                if (ing.isEmpty()) continue;
                r.setIngredients(ing);
                s.recipes.add(r);
            }
        }
        return s;
    }

    // ------------------------------------------------------------------ util

    static MerchantRecipe copy(MerchantRecipe r) {
        MerchantRecipe c = new MerchantRecipe(r.getResult().clone(), r.getUses(), r.getMaxUses(),
                r.hasExperienceReward(), r.getVillagerExperience(), r.getPriceMultiplier(),
                r.getDemand(), r.getSpecialPrice());
        List<ItemStack> ing = new ArrayList<>();
        for (ItemStack i : r.getIngredients()) ing.add(i.clone());
        c.setIngredients(ing);
        return c;
    }

    private static String keyOf(org.bukkit.Keyed k) {
        try {
            return k == null || k.getKey() == null ? null : k.getKey().toString();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static NamespacedKey parseKey(String s) {
        NamespacedKey k = NamespacedKey.fromString(s);
        return k != null ? k : NamespacedKey.minecraft("none");
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }
}
