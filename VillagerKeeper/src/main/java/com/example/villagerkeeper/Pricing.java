package com.example.villagerkeeper;

import com.destroystokyo.paper.entity.villager.Reputation;
import com.destroystokyo.paper.entity.villager.ReputationType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/**
 * バニラの値動き(需要・評判・村の英雄)を、エメラルド換算の金額で計算する。
 *
 * バニラは「1 欄目の個数」に対して次の式で値段を変える(MerchantOffer / Villager#updateSpecialPrices)。
 *   需要       + max(0, floor(個数 × 需要 × 価格係数))
 *   評判       - floor(評判 × 価格係数)
 *   村の英雄   - max(floor((0.3 + 0.0625 × 効果レベル) × 個数), 1)
 * ここでは「個数」の代わりに金額(エメラルド何個分か)を入れて、同じ式で計算する。
 */
final class Pricing {

    private Pricing() {
    }

    /** バニラと同じ重みで合計した、そのプレイヤーに対する村人の評判 */
    static int reputation(Villager villager, Player player) {
        try {
            Reputation r = villager.getReputation(player.getUniqueId());
            if (r == null) return 0;
            return -5 * r.getReputation(ReputationType.MAJOR_NEGATIVE)
                    - r.getReputation(ReputationType.MINOR_NEGATIVE)
                    + r.getReputation(ReputationType.MINOR_POSITIVE)
                    + 5 * r.getReputation(ReputationType.MAJOR_POSITIVE)
                    + r.getReputation(ReputationType.TRADING);
        } catch (RuntimeException | LinkageError ex) {
            return 0;
        }
    }

    /** 村の英雄の効果レベル(0 始まり)。効果が無ければ -1 */
    static int heroAmplifier(Player player) {
        PotionEffect e = player.getPotionEffect(PotionEffectType.HERO_OF_THE_VILLAGE);
        return e == null ? -1 : e.getAmplifier();
    }

    /** 払う金額にバニラの値動きを掛ける。結果は 1 以上。 */
    static int adjustPrice(int base, int demand, float multiplier, int reputation, int heroAmplifier) {
        long value = base;
        value += Math.max(0, (int) Math.floor((float) (base * demand) * multiplier));
        if (reputation != 0) value -= (int) Math.floor(reputation * multiplier);
        if (heroAmplifier >= 0) value -= Math.max((int) Math.floor((0.3 + 0.0625 * heroAmplifier) * base), 1);
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, value));
    }

    /**
     * 村人が払う金額(お酒の買い取り)に、評判と村の英雄をボーナスとして足す。
     * 値引きの式を逆向きに使う(評判が悪いと減る)。結果は 0 以上。
     */
    static int adjustPayout(int base, float multiplier, int reputation, int heroAmplifier) {
        long value = base;
        if (reputation != 0) value += (int) Math.floor(reputation * multiplier);
        if (heroAmplifier >= 0) value += Math.max((int) Math.floor((0.3 + 0.0625 * heroAmplifier) * base), 1);
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, value));
    }
}
