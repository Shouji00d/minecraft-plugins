package com.example.villagerkeeper;

import com.destroystokyo.paper.entity.villager.Reputation;
import com.destroystokyo.paper.entity.villager.ReputationType;
import org.bukkit.entity.Villager;

import java.util.UUID;

/** 村人の評判(ゴシップ)の読み書き。値は ReputationType の順の int[5]。 */
final class Rep {

    static final ReputationType[] TYPES = ReputationType.values();

    private Rep() {}

    /** バニラの上限値(GossipType の max) */
    static int max(ReputationType t) {
        return switch (t) {
            case MAJOR_NEGATIVE -> 100;
            case MINOR_NEGATIVE -> 200;
            case MINOR_POSITIVE -> 25;    // 1.20.2 で 200 から 25 になった
            case MAJOR_POSITIVE -> 20;
            case TRADING -> 25;
        };
    }

    /** バニラの評判への重み */
    static int weight(ReputationType t) {
        return switch (t) {
            case MAJOR_NEGATIVE -> -5;
            case MINOR_NEGATIVE -> -1;
            case MINOR_POSITIVE -> 1;
            case MAJOR_POSITIVE -> 5;
            case TRADING -> 1;
        };
    }

    static int[] read(Villager v, UUID player) {
        int[] a = new int[TYPES.length];
        Reputation r = v.getReputation(player);
        if (r == null) return a;
        for (int i = 0; i < TYPES.length; i++) a[i] = r.getReputation(TYPES[i]);
        return a;
    }

    static int score(int[] a) {
        int s = 0;
        for (int i = 0; i < TYPES.length; i++) s += weight(TYPES[i]) * a[i];
        return s;
    }

    static int score(Villager v, UUID player) {
        return score(read(v, player));
    }

    /** 評判に delta を足す(0〜上限に収める)。何か変わったら true */
    static boolean add(Villager v, UUID player, int[] delta) {
        boolean any = false;
        for (int d : delta) if (d != 0) { any = true; break; }
        if (!any) return false;
        Reputation r = v.getReputation(player);
        if (r == null) r = new Reputation();
        boolean changed = false;
        for (int i = 0; i < TYPES.length; i++) {
            if (delta[i] == 0) continue;
            int cur = r.getReputation(TYPES[i]);
            int next = Math.max(0, Math.min(max(TYPES[i]), cur + delta[i]));
            if (next != cur) {
                r.setReputation(TYPES[i], next);
                changed = true;
            }
        }
        if (changed) v.setReputation(player, r);
        return changed;
    }

    static int[] single(ReputationType t, int amount) {
        int[] a = new int[TYPES.length];
        a[t.ordinal()] = amount;
        return a;
    }
}
