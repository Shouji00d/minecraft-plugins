package com.example.villagerkeeper;

import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Villager;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 取引候補の biome(バイオーム)の判定に使う、村人・行商人の「バイオームの印」。
 *   村人:   村人の種類(姿)  plains / desert / savanna / snow / taiga / jungle / swamp
 *   行商人: 立っている場所のバイオームから、同じ 7 種のどれかを決める
 *   どちらも、取引が決まるときに海のバイオームにいれば ocean、暖かい海・ぬるい海なら warm_ocean も付く
 *           (海には村人の姿が無いため)
 *   例外:   暗い森(dark_forest)・ペールガーデン(pale_garden)にいるときは、姿に関係なく jungle として扱う
 *           (バニラではこの 2 つの村人は平原の姿になるため)
 */
final class BiomeTags {

    static final Set<String> KNOWN = Set.of("plains", "desert", "savanna", "snow", "taiga", "jungle", "swamp",
            "warm_ocean", "ocean");

    private BiomeTags() {
    }

    static Set<String> of(LivingEntity entity) {
        Set<String> tags = new HashSet<>();
        String biome = "";
        try {
            biome = entity.getLocation().getBlock().getBiome().getKey().getKey().toLowerCase(Locale.ROOT);
        } catch (RuntimeException | LinkageError ignored) {
        }
        if (isJungleLike(biome)) {
            tags.add("jungle");
        } else if (entity instanceof Villager villager) {
            try {
                tags.add(villager.getVillagerType().getKey().getKey().toLowerCase(Locale.ROOT));
            } catch (RuntimeException | LinkageError ex) {
                tags.add(typeFromBiome(biome));
            }
        } else {
            tags.add(typeFromBiome(biome));
        }
        if (biome.contains("ocean")) {
            tags.add("ocean");
            if (biome.contains("warm")) tags.add("warm_ocean");   // warm_ocean・lukewarm_ocean・deep_lukewarm_ocean
        }
        return tags;
    }

    /** 村人の姿に関係なく jungle として扱うバイオーム(暗い森・ペールガーデン) */
    static boolean isJungleLike(String b) {
        return b.equals("dark_forest") || b.equals("pale_garden");
    }

    /** バイオーム名から村人の種類を決める(バニラの村人の姿の割り当てに近い形) */
    static String typeFromBiome(String b) {
        if (b.contains("desert")) return "desert";
        if (b.contains("savanna") || b.contains("badlands")) return "savanna";
        if (b.contains("snow") || b.contains("frozen") || b.contains("ice") || b.contains("grove")
                || b.contains("jagged_peaks")) return "snow";
        if (b.contains("taiga") || b.contains("windswept")) return "taiga";
        if (b.contains("jungle") || b.contains("bamboo") || isJungleLike(b)) return "jungle";
        if (b.contains("swamp") || b.contains("mangrove")) return "swamp";
        return "plains";
    }
}
