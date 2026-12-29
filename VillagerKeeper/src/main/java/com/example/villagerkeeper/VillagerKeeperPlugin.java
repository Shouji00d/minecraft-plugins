package com.example.villagerkeeper;

import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Villager;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;

public final class VillagerKeeperPlugin extends JavaPlugin {

    private TradeManager tradeManager;
    private TradeListener tradeListener;
    private RespawnManager respawnManager;
    private NpcFilter npcFilter;
    private VillagerStore store;
    private BrewSupport brewSupport;
    private BrewBuyManager brewBuyManager;
    private LevelManager levelManager;
    private GossipSettings gossip;
    private JobsBridge jobs;
    private BackupManager backupManager;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        npcFilter = new NpcFilter(this);
        npcFilter.load();

        brewSupport = new BrewSupport();

        // お酒の買い取りの設定(基準の品質)は、取引の読み込みで使うので先に読む
        brewBuyManager = new BrewBuyManager(this, brewSupport);
        brewBuyManager.load();

        tradeManager = new TradeManager(this);
        tradeManager.load();

        // 評判の伝播・評判による経験値の倍率(もとは VillagerGossip)と、レベルアップに必要な経験値
        gossip = new GossipSettings(this);
        gossip.load();
        jobs = new JobsBridge(this);
        jobs.load();
        GossipSpreader spreader = new GossipSpreader(this, gossip);
        levelManager = new LevelManager(this, gossip, spreader);
        levelManager.load();

        store = new VillagerStore(this);
        store.load();
        store.startAutosave(getConfig().getLong("storage.save-interval-seconds", 60L));

        respawnManager = new RespawnManager(this);
        respawnManager.load();

        // 不慮の事故に備えて、起動時にレベル 2 以上(backup.min-level)の村人をバックアップする
        backupManager = new BackupManager(this);
        backupManager.load();
        backupManager.backupOnStartup();

        tradeListener = new TradeListener(this, tradeManager);
        getServer().getPluginManager().registerEvents(tradeListener, this);
        getServer().getPluginManager().registerEvents(respawnManager, this);
        getServer().getPluginManager().registerEvents(backupManager, this);
        getServer().getPluginManager().registerEvents(levelManager, this);
        getServer().getPluginManager().registerEvents(spreader, this);
        levelManager.start();
        // Jobs は VillagerKeeper より後に有効になることがあるので、起動が終わってから連携する
        getServer().getScheduler().runTask(this, () -> {
            jobs.register();
            getLogger().info("Jobs: " + jobs.describe());
        });
        if (getServer().getPluginManager().getPlugin("VillagerGossip") != null) {
            getLogger().warning("VillagerGossip が入っています。評判の伝播と経験値の倍率は VillagerKeeper に統合したので、"
                    + "二重にかからないよう plugins フォルダから VillagerGossip を外してください");
        }

        PluginCommand cmd = getCommand("villagerkeeper");
        if (cmd != null) {
            cmd.setExecutor(new KeeperCommand(this));
        }

        // 前回の停止・クラッシュで残った復活待ちを、ワールドの準備ができてから処理する
        getServer().getScheduler().runTaskLater(this, respawnManager::resumePending, 40L);

        // MythicMobs・Brewery はアイテムやレシピの読み込みが遅れることがあるので、作れなかったものがあれば 5 秒後に読み直す
        getServer().getScheduler().runTaskLater(this, () -> {
            if (tradeManager.hadExternalFailures()) {
                getLogger().info("作れなかった取引(MythicMobs・Brewery のアイテム、エンチャントなど)を読み直します");
                tradeManager.load();
            }
        }, 100L);
        getLogger().info("VillagerKeeper を有効化しました");
    }

    @Override
    public void onDisable() {
        // 復活待ちはファイルに残し、次の起動時に復活させる
        if (respawnManager != null) respawnManager.cancelTasks();
        if (tradeListener != null) tradeListener.restoreOpenSessions();
        if (store != null) {
            // 停止時のチャンクの保存はプラグインが止まった後なので、最新の状態と位置をここで記録する
            if (npcFilter != null && tradeManager != null) saveLoadedVillagers(true);
            store.close();
        }
    }

    /**
     * 読み込まれている登録済みの村人の記録を、今の状態・位置に更新する。
     * 取引中の村人は、そのプレイヤー向けの値段になっているので記録しない(停止時は値段を戻してあるので includeTrading で含める)。
     */
    void saveLoadedVillagers(boolean includeTrading) {
        for (World w : getServer().getWorlds()) {
            for (Villager v : w.getEntitiesByClass(Villager.class)) {
                if (v.isTrading() && !includeTrading) continue;
                if (v.isValid() && store.isRegistered(v.getUniqueId()) && !npcFilter.isExternalNpc(v)) record(v);
            }
        }
    }

    /** 設定を読み直す。config.yml の書き方が壊れていれば、今の設定のまま何もせず、その理由を返す。成功なら null。 */
    String reloadAll() {
        File file = new File(getDataFolder(), "config.yml");
        if (file.exists()) {
            try {
                new YamlConfiguration().load(file);
            } catch (IOException | InvalidConfigurationException ex) {
                getLogger().warning("config.yml を読み込めないため、今の設定のまま続けます: " + ex.getMessage());
                return String.valueOf(ex.getMessage());
            }
        }
        reloadConfig();
        npcFilter.load();
        brewBuyManager.load();
        tradeManager.load();
        gossip.load();
        jobs.load();
        levelManager.load();
        respawnManager.load();
        backupManager.load();
        store.startAutosave(getConfig().getLong("storage.save-interval-seconds", 60L));
        return null;
    }

    /** 村人の現在の状態を登録・保存する(未登録なら登録して「確定」させる)。取引中は保存しない(閉じたときに保存)。 */
    void saveState(Villager villager) {
        if (villager.isTrading()) return;
        record(villager);
    }

    private void record(Villager villager) {
        respawnManager.dropStalePending(villager);
        store.put(villager, VillagerState.capture(villager, tradeManager.pdcKeys()));
    }

    LevelManager levels() {
        return levelManager;
    }

    JobsBridge jobs() {
        return jobs;
    }

    GossipSettings gossip() {
        return gossip;
    }

    TradeManager trades() {
        return tradeManager;
    }

    BackupManager backups() {
        return backupManager;
    }

    RespawnManager respawns() {
        return respawnManager;
    }

    NpcFilter npcs() {
        return npcFilter;
    }

    VillagerStore store() {
        return store;
    }

    BrewSupport brews() {
        return brewSupport;
    }

    BrewBuyManager brewBuy() {
        return brewBuyManager;
    }
}
