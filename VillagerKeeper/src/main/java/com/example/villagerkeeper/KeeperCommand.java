package com.example.villagerkeeper;

import com.destroystokyo.paper.entity.villager.ReputationType;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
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
            sender.sendMessage("/" + label + " backup  … 村人のバックアップ(事故で死んだ村人を戻す)");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "reload" -> {
                String error = plugin.reloadAll();
                if (error != null) {
                    sender.sendMessage("[VillagerKeeper] config.yml の書き方に間違いがあるため、読み込みませんでした(今の設定のままです): " + error);
                    return true;
                }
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
                sender.sendMessage("[VillagerKeeper] バックアップ: " + plugin.backups().describe());
            }
            case "info" -> info(sender);
            case "backup", "bk" -> backup(sender, label, Arrays.copyOfRange(args, 1, args.length));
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

    // ------------------------------------------------------------------ backup

    private static final int PAGE = 10;
    private static final String P = "[VillagerKeeper] ";

    private void backup(CommandSender sender, String label, String[] args) {
        String base = "/" + label + " backup";
        if (args.length == 0) {
            sender.sendMessage(base + " list [near 半径|lost|all] [ページ] [@世代]  … バックアップの村人と、今どうなっているか");
            sender.sendMessage(base + " restore <番号> [here] [force] [@世代]  … 村人を戻す(here: 自分の位置に)");
            sender.sendMessage(base + " now    … 今すぐバックアップを作る");
            sender.sendMessage(base + " files  … バックアップの世代の一覧(@1 が最新)");
            return;
        }
        BackupManager bm = plugin.backups();
        // @世代 はどこに書いてもよい
        int gen = 1;
        List<String> rest = new ArrayList<>();
        for (String a : Arrays.copyOfRange(args, 1, args.length)) {
            if (a.startsWith("@")) {
                Integer g = intOrNull(a.substring(1));
                if (g == null || g < 1) {
                    sender.sendMessage(P + "世代は @1(最新)、@2 … のように書いてください");
                    return;
                }
                gen = g;
            } else {
                rest.add(a.toLowerCase(Locale.ROOT));
            }
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "now" -> {
                File f = bm.create("コマンド (" + sender.getName() + ")");
                sender.sendMessage(P + (f != null ? "バックアップを作りました: backups/" + f.getName() : "バックアップを作れませんでした。サーバーログを確認してください"));
            }
            case "files" -> {
                List<File> files = bm.files();
                if (files.isEmpty()) {
                    sender.sendMessage(P + "バックアップはまだありません");
                    return;
                }
                for (int i = 0; i < files.size(); i++) {
                    sender.sendMessage("  @" + (i + 1) + "  " + files.get(i).getName());
                }
            }
            case "list" -> list(sender, base, bm, gen, rest);
            case "restore" -> restore(sender, bm, gen, rest);
            default -> sender.sendMessage(P + "不明なサブコマンドです: " + args[0] + "(" + base + " で使い方を表示)");
        }
    }

    private BackupManager.Backup readOrTell(CommandSender sender, BackupManager bm, int gen) {
        BackupManager.Backup b = bm.read(gen);
        if (b == null) {
            sender.sendMessage(P + (bm.files().isEmpty() ? "バックアップはまだありません(次の起動時か /vk backup now で作られます)"
                    : "@" + gen + " のバックアップがないか、読み込めませんでした(/vk backup files で一覧)"));
        }
        return b;
    }

    private void list(CommandSender sender, String base, BackupManager bm, int gen, List<String> args) {
        BackupManager.Backup b = readOrTell(sender, bm, gen);
        if (b == null) return;
        Player player = sender instanceof Player p ? p : null;
        String mode = player != null ? "near" : "lost";
        double radius = 64;
        int page = 1;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            Integer n = intOrNull(a);
            if (a.equals("near") || a.equals("lost") || a.equals("all")) {
                mode = a;
                // near の直後の数字は半径
                Integer r = a.equals("near") && i + 1 < args.size() ? intOrNull(args.get(i + 1)) : null;
                if (r != null) {
                    radius = Math.max(1, r);
                    i++;
                }
            } else if (n != null) {
                page = Math.max(1, n);
            }
        }
        if (mode.equals("near") && player == null) mode = "lost";

        List<BackupManager.Entry> shown = new ArrayList<>();
        List<BackupManager.Status> statuses = new ArrayList<>();
        for (BackupManager.Entry e : b.entries) {
            if (mode.equals("near")) {
                if (e.loc == null || !e.loc.world().equals(player.getWorld().getName())) continue;
                if (distance(player.getLocation(), e.loc) > radius) continue;
            }
            BackupManager.Status st = bm.status(e);
            if (mode.equals("lost") && !st.restorable) continue;
            shown.add(e);
            statuses.add(st);
        }
        if (mode.equals("near")) {
            // 近い順
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < shown.size(); i++) order.add(i);
            order.sort((x, y) -> Double.compare(distance(player.getLocation(), shown.get(x).loc), distance(player.getLocation(), shown.get(y).loc)));
            List<BackupManager.Entry> s2 = new ArrayList<>();
            List<BackupManager.Status> t2 = new ArrayList<>();
            for (int i : order) {
                s2.add(shown.get(i));
                t2.add(statuses.get(i));
            }
            shown.clear();
            shown.addAll(s2);
            statuses.clear();
            statuses.addAll(t2);
        }
        String when = new SimpleDateFormat("MM/dd HH:mm").format(new Date(b.created));
        String what = switch (mode) {
            case "near" -> "半径 " + (int) radius + " ブロック以内";
            case "lost" -> "戻せる村人(いない・見当たらない)";
            default -> "すべて";
        };
        int pages = Math.max(1, (shown.size() + PAGE - 1) / PAGE);
        page = Math.min(page, pages);
        sender.sendMessage(P + "@" + gen + " " + when + "(" + b.reason + ")のバックアップ / " + what + ": "
                + shown.size() + " 体" + (pages > 1 ? "(" + page + "/" + pages + " ページ)" : ""));
        if (shown.isEmpty()) {
            if (mode.equals("near")) sender.sendMessage("  近くにバックアップの村人はいません(lost で戻せる村人をすべて表示)");
            return;
        }
        for (int i = (page - 1) * PAGE; i < Math.min(shown.size(), page * PAGE); i++) {
            BackupManager.Entry e = shown.get(i);
            BackupManager.Status st = statuses.get(i);
            StringBuilder line = new StringBuilder();
            line.append("#").append(e.index).append(" ")
                    .append(BackupManager.professionName(e.state.profession)).append(" Lv").append(e.state.level)
                    .append("(").append(BackupManager.typeName(e.state.type)).append(")");
            if (e.state.customName != null) line.append(" 「").append(e.state.customName).append("」");
            if (e.loc != null) {
                line.append(" ").append(e.loc.world()).append(" ").append((int) Math.floor(e.loc.x())).append(",")
                        .append((int) Math.floor(e.loc.y())).append(",").append((int) Math.floor(e.loc.z()));
                if (player != null && e.loc.world().equals(player.getWorld().getName())) {
                    line.append("(").append((int) distance(player.getLocation(), e.loc)).append("m)");
                }
            } else {
                line.append(" 位置なし");
            }
            line.append(" … ").append(st.label);
            String note = st.restorable ? bm.deathNote(e) : null;
            if (note != null) line.append("(").append(note).append(")");
            Component c = Component.text(line.toString(), st.restorable ? NamedTextColor.YELLOW : NamedTextColor.GRAY);
            if (st.restorable) {
                String cmd = "/vk backup restore " + e.index + (e.loc == null ? " here" : "") + (gen != 1 ? " @" + gen : "");
                c = c.append(Component.text(" [戻す]", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.suggestCommand(cmd))
                        .hoverEvent(HoverEvent.showText(Component.text(cmd + "\nhere を付けると自分の位置に戻します"))));
            }
            sender.sendMessage(c);
        }
        if (page < pages) {
            sender.sendMessage("  次のページ: " + base + " list " + mode + (mode.equals("near") ? " " + (int) radius : "") + " " + (page + 1) + (gen != 1 ? " @" + gen : ""));
        }
    }

    private void restore(CommandSender sender, BackupManager bm, int gen, List<String> args) {
        if (args.isEmpty() || intOrNull(args.get(0)) == null) {
            sender.sendMessage(P + "番号を指定してください: /vk backup restore <番号> [here] [force] [@世代](番号は /vk backup list で確認)");
            return;
        }
        BackupManager.Backup b = readOrTell(sender, bm, gen);
        if (b == null) return;
        int idx = intOrNull(args.get(0));
        BackupManager.Entry e = null;
        for (BackupManager.Entry x : b.entries) {
            if (x.index == idx) e = x;
        }
        if (e == null) {
            sender.sendMessage(P + "@" + gen + " のバックアップに #" + idx + " はありません");
            return;
        }
        Location target = null;
        if (args.contains("here")) {
            if (!(sender instanceof Player p)) {
                sender.sendMessage(P + "here はゲーム内で使ってください");
                return;
            }
            target = p.getLocation();
        }
        String[] err = new String[1];
        Villager v = bm.restore(e, target, args.contains("force"), err);
        if (v == null) {
            sender.sendMessage(P + "#" + idx + " を戻せませんでした: " + err[0]);
            return;
        }
        Location l = v.getLocation();
        String msg = String.format(Locale.ROOT, "#%d %s Lv%d を戻しました (%s %d,%d,%d)", idx,
                BackupManager.professionName(e.state.profession), v.getVillagerLevel(),
                l.getWorld().getName(), l.getBlockX(), l.getBlockY(), l.getBlockZ());
        sender.sendMessage(P + msg);
        plugin.getLogger().info(sender.getName() + " がバックアップ(" + b.file.getName() + ")から村人を戻しました: " + msg);
    }

    private static double distance(Location a, VillagerStore.Loc b) {
        double dx = a.getX() - b.x(), dy = a.getY() - b.y(), dz = a.getZ() - b.z();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static Integer intOrNull(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
