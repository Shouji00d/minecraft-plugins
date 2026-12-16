package com.example.villagerkeeper;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Entity;

import java.util.Locale;

/**
 * 評判(ゴシップ)の設定: 周りの村人への伝播と、評判による取引の経験値の倍率。
 * (もとは別プラグイン VillagerGossip だったもの)
 */
final class GossipSettings {

    private final VillagerKeeperPlugin plugin;

    // 伝播
    boolean spreadEnabled;
    double radius;
    double rate;
    boolean spreadTrade, spreadHurt, spreadKill, spreadCure;

    // 評判の良し悪し
    int goodScore;
    int badScore;

    // 経験値
    boolean xpEnabled;
    double vGood, vNeutral, vBad;
    double pGood, pNeutral, pBad;

    GossipSettings(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
    }

    void load() {
        FileConfiguration c = plugin.getConfig();
        spreadEnabled = c.getBoolean("gossip.spread.enabled", true);
        radius = Math.max(0, c.getDouble("gossip.spread.radius", 32));
        rate = Math.max(0, c.getDouble("gossip.spread.rate", 1.0));
        spreadTrade = c.getBoolean("gossip.spread.events.trade", true);
        spreadHurt = c.getBoolean("gossip.spread.events.hurt", true);
        spreadKill = c.getBoolean("gossip.spread.events.kill", true);
        spreadCure = c.getBoolean("gossip.spread.events.cure", true);

        goodScore = Math.max(1, c.getInt("gossip.reputation.good", 100));
        badScore = Math.min(-1, c.getInt("gossip.reputation.bad", -100));

        xpEnabled = c.getBoolean("gossip.xp.enabled", true);
        vGood = Math.max(0, c.getDouble("gossip.xp.villager.good", 1.0));
        vNeutral = Math.max(0, c.getDouble("gossip.xp.villager.neutral", 1.0));
        vBad = Math.max(0, c.getDouble("gossip.xp.villager.bad", 0.01));
        pGood = Math.max(0, c.getDouble("gossip.xp.player.good", 3.0));
        pNeutral = Math.max(0, c.getDouble("gossip.xp.player.neutral", 1.0));
        pBad = Math.max(0, c.getDouble("gossip.xp.player.bad", 0.5));
    }

    String describe() {
        return String.format(Locale.ROOT,
                "伝播 %s(半径 %.0f, 割合 %.2f) / 経験値の倍率 %s(村人 %.0f%%〜%.0f%%, プレイヤー %.0f%%〜%.0f%%, 良い>=%d 悪い<=%d)",
                spreadEnabled ? "有効" : "無効", radius, rate, xpEnabled ? "有効" : "無効",
                vBad * 100, vGood * 100, pBad * 100, pGood * 100, goodScore, badScore);
    }

    boolean isIgnored(Entity e) {
        return plugin.npcs().isExternalNpc(e);
    }

    /** 評判の点数から倍率を出す。0 で neutral、good 以上で good、bad 以下で bad、その間は直線。 */
    double multiplier(int score, double good, double neutral, double bad) {
        if (score >= 0) {
            double t = Math.min(1.0, score / (double) goodScore);
            return neutral + (good - neutral) * t;
        }
        double t = Math.min(1.0, score / (double) badScore);
        return neutral + (bad - neutral) * t;
    }

    double villagerXpMultiplier(int score) {
        return xpEnabled ? multiplier(score, vGood, vNeutral, vBad) : 1.0;
    }

    double playerXpMultiplier(int score) {
        return xpEnabled ? multiplier(score, pGood, pNeutral, pBad) : 1.0;
    }
}
