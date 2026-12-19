package com.example.villagerkeeper;

import com.destroystokyo.paper.entity.villager.ReputationType;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;

import java.util.Locale;

final class KeeperCommand implements CommandExecutor {

    private final VillagerKeeperPlugin plugin;

    KeeperCommand(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("/" + label + " reload  … config.yml を再読み込み");
            sender.sendMessage("/" + label + " status  … 現在の状態を表示");
            sender.sendMessage("/" + label + " info    … 見ている村人の評判・経験値の倍率・レベルの進み具合");
            sender.sendMessage("/" + label + " save    … villagers.yml を今すぐ保存");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "reload" -> {
                plugin.reloadAll();
                sender.sendMessage("[VillagerKeeper] 設定を再読み込みしました。取引は次に村人を右クリックしたときに反映されます"
                        + "(選ばれている取引はそのまま、中身だけ新しい設定になります)。");
            }
            case "status" -> {
                sender.sendMessage("[VillagerKeeper] 取引を差し替える職業: " + plugin.trades().describe());
                sender.sendMessage("[VillagerKeeper] 行商人に足す取引: " + plugin.trades().describeWandering());
                sender.sendMessage("[VillagerKeeper] 通貨(エメラルド換算): " + plugin.trades().describeCurrency());
                sender.sendMessage("[VillagerKeeper] お酒の販売: " + plugin.trades().describeBrewSells()
                        + "(" + plugin.brewBuy().describeSell() + ")");
                sender.sendMessage("[VillagerKeeper] お酒の買い取り: " + plugin.trades().describeBrewBuys()
                        + "(" + plugin.brewBuy().describe() + ")");
                sender.sendMessage("[VillagerKeeper] 連携しているプラグイン: " + ItemResolver.describeIntegrations());
                sender.sendMessage("[VillagerKeeper] リスポーン: " + (plugin.respawns().isEnabled() ? "有効" : "無効")
                        + " / 登録済み " + plugin.store().registeredCount() + " 体"
                        + " / 復活待ち " + plugin.store().pendingCount() + " 体"
                        + " / ゾンビ化中 " + plugin.store().zombieCount() + " 体");
                sender.sendMessage("[VillagerKeeper] 対象外にする NPC のメタデータ: " + plugin.npcs().describe());
                sender.sendMessage("[VillagerKeeper] レベルアップの経験値: " + plugin.levels().describe());
                sender.sendMessage("[VillagerKeeper] 評判: " + plugin.gossip().describe());
                sender.sendMessage("[VillagerKeeper] Jobs: " + plugin.jobs().describe());
            }
            case "info" -> info(sender);
            case "save" -> {
                plugin.store().saveAsync();
                sender.sendMessage("[VillagerKeeper] villagers.yml を保存しました。");
            }
            default -> sender.sendMessage("[VillagerKeeper] 不明なサブコマンドです: " + args[0]);
        }
        return true;
    }

    /** 見ている村人の、自分への評判・取引の経験値の倍率・レベルの進み具合 */
    private void info(CommandSender sender) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("[VillagerKeeper] ゲーム内で村人を見ながら使ってください");
            return;
        }
        Entity target = p.getTargetEntity(6);
        if (!(target instanceof Villager v)) {
            p.sendMessage("[VillagerKeeper] 村人を見ながら使ってください");
            return;
        }
        GossipSettings g = plugin.gossip();
        int[] a = Rep.read(v, p.getUniqueId());
        int score = Rep.score(a);
        p.sendMessage("[VillagerKeeper] この村人からの評判: " + score + "(良い>=" + g.goodScore + " / 悪い<=" + g.badScore + ")");
        p.sendMessage(String.format(Locale.ROOT,
                "  大きな好評 %d / 小さな好評 %d / 取引 %d / 小さな悪評 %d / 大きな悪評 %d",
                a[ReputationType.MAJOR_POSITIVE.ordinal()], a[ReputationType.MINOR_POSITIVE.ordinal()],
                a[ReputationType.TRADING.ordinal()], a[ReputationType.MINOR_NEGATIVE.ordinal()],
                a[ReputationType.MAJOR_NEGATIVE.ordinal()]));
        p.sendMessage(String.format(Locale.ROOT, "  取引の経験値: 村人 %.0f%% / プレイヤー %.0f%%",
                g.villagerXpMultiplier(score) * 100, g.playerXpMultiplier(score) * 100));
        JobsBridge jobs = plugin.jobs();
        if (jobs.levelBonusActive()) {
            int jl = jobs.jobLevel(p);
            p.sendMessage(String.format(Locale.ROOT, "  Jobs「%s」Lv %d: 経験値ボーナス 村人 ×%.2f / プレイヤー ×%.2f / Jobs の取引報酬 %.0f%%",
                    jobs.bonusJobs(), jl, jobs.villagerBonus(jl), jobs.playerBonus(jl), jobs.multiplier(score) * 100));
        }
        int level = v.getVillagerLevel();
        if (level >= 5) {
            p.sendMessage("  レベル 5(達人)");
        } else {
            int[] t = plugin.levels().thresholds(v);
            p.sendMessage("  レベル " + level + " / 経験値 " + plugin.levels().ownXp(v) + " / 次のレベルまで " + t[level]);
        }
        LevelManager lm = plugin.levels();
        if (lm.perPlayerLimit() > 0) {
            int done = lm.levelsBy(v, p.getUniqueId());
            p.sendMessage("  あなたがこの村人を上げたレベル: " + done + " / " + lm.perPlayerLimit()
                    + (lm.reachedLimit(v, p) ? "(上限。あなたの取引では経験値が入りません)" : "")
                    + (p.hasPermission(LevelManager.BYPASS_PERMISSION) ? "(制限なしの権限あり)" : ""));
        }
    }
}
