package com.example.villagerkeeper;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;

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
            }
            case "save" -> {
                plugin.store().saveAsync();
                sender.sendMessage("[VillagerKeeper] villagers.yml を保存しました。");
            }
            default -> sender.sendMessage("[VillagerKeeper] 不明なサブコマンドです: " + args[0]);
        }
        return true;
    }
}
