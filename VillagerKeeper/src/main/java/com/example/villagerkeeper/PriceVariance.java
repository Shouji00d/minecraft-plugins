package com.example.villagerkeeper;

/**
 * 値段のばらつき(trades.price-variance)の計算。Bukkit に依存しない部分だけをここに置く。
 *
 * 「プレイヤーの負担」に掛ける倍率 f を、村人ごとの乱数(0〜ROLL_MAX)で [min, max] から決める。
 *   村人が売る取引(プレイヤーがお金を払う): 払う金額(price、または buy に直接書いた通貨の個数) × f
 *   村人が買う取引(プレイヤーが品物を払って通貨をもらう): 払う品物の個数 × f
 * f が大きいほどプレイヤーに不利。
 *
 * 差額で儲からないようにする決まり:
 *   同じ品物を「村人が売る取引」と「村人が買う取引」の両方で扱っているとき、その品物の取引は
 *   f を 1 以上(プレイヤーに不利な向き)だけにする。
 *   → 売る値段は設定より安くならず、買い取りの代金(1 個あたり)は設定より高くならない。
 *   設定の値段そのものが「買い取り ≦ 売値」なら、ばらつかせても儲かる組み合わせはできない。
 */
final class PriceVariance {

    static final int ROLL_MAX = 10000;

    private PriceVariance() {
    }

    /** ばらつきの幅。片側だけ(oneWay)なら [1, 1+v]、そうでなければ [1-v, 1+v]。v は 0〜0.9 に収める */
    static double[] bounds(double variance, boolean oneWay) {
        double v = Math.max(0, Math.min(0.9, variance));
        return new double[]{oneWay ? 1.0 : 1.0 - v, 1.0 + v};
    }

    /** 乱数(0〜ROLL_MAX)から倍率を決める */
    static double factor(double min, double max, int roll) {
        int r = Math.max(0, Math.min(ROLL_MAX, roll));
        return min + (max - min) * r / ROLL_MAX;
    }

    /**
     * base に倍率 f を掛けて四捨五入する。ただし base × min(切り上げ)を下回らない(1 以上・cap 以下)。
     * 下限を切り上げにしているので、片側(min = 1)のときに設定より安く・多くもらえる向きには丸まらない。
     */
    static int scale(int base, double f, double min, int cap) {
        long v = Math.round(base * f);
        long floor = (long) Math.ceil(base * min - 1e-9);
        v = Math.max(v, floor);
        v = Math.max(1, Math.min(cap, v));
        return (int) v;
    }
}
