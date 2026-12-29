package com.example.villagerkeeper;

import io.papermc.paper.event.player.PlayerTradeEvent;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.entity.WanderingTrader;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.VillagerAcquireTradeEvent;
import org.bukkit.event.entity.VillagerCareerChangeEvent;
import org.bukkit.event.entity.VillagerReplenishTradeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.TradeSelectEvent;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.MerchantInventory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 村人の取引と登録を、バニラの流れ(就職・レベルアップ・取引の引き直し・在庫補充)に合わせて更新する。
 * あわせて、取引画面での通貨の値動き(評判・村の英雄)と、お酒の買い取りを扱う。
 */
final class TradeListener implements Listener {

    private final VillagerKeeperPlugin plugin;
    private final TradeManager trades;
    /** 次の tick に refresh を予約済みの村人 */
    private final Set<UUID> queued = new HashSet<>();
    /** 取引画面を開いている村人 → その取引(閉じたときに設定どおりに戻す) */
    private final Map<UUID, TradeSession> sessions = new HashMap<>();
    /** 次の tick にお酒の買い取りの取引を合わせ直す村人(値は、取引欄を必ず計算し直させるか) */
    private final Map<UUID, Boolean> brewRefresh = new HashMap<>();

    TradeListener(VillagerKeeperPlugin plugin, TradeManager trades) {
        this.plugin = plugin;
        this.trades = trades;
    }

    /** 右クリックで取引画面が開く直前に、取引を設定どおりにそろえる。就職済みで未登録なら、ここで登録する。 */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteract(PlayerInteractEntityEvent event) {
        // 副手の右クリックだけでも取引画面は開くので、どちらの手でもそろえる
        Entity clicked = event.getRightClicked();
        if (!(clicked instanceof Villager villager) || plugin.npcs().isExternalNpc(villager)) return;
        if (villager.isTrading()) return;   // ほかのプレイヤーと取引中は触らない

        // 前回の取引画面が正しく閉じられなかった(クラッシュなど)場合に備えて、値段を設定どおりに戻しておく
        trades.restoreCurrency(villager);
        boolean changed = trades.sync(villager);
        if (changed || (TradeManager.isEmployed(villager) && !plugin.store().isRegistered(villager.getUniqueId()))) {
            plugin.saveState(villager);
        }
    }

    /** 取引画面を開いたとき: price の取引を評判・村の英雄・需要を反映した値段に、買い取りの取引を基準の代金にする。 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) {
        if (!(event.getInventory() instanceof MerchantInventory inv)) return;
        if (!(inv.getMerchant() instanceof Villager villager) || plugin.npcs().isExternalNpc(villager)) return;
        if (!(event.getPlayer() instanceof Player player)) return;
        // 右クリックを通らずに開かれた(ほかのプラグインなど)とき: 設定に合わせ直していないと、バニラの値引きが通貨の枚数から引かれる
        if (trades.isConfigured(villager) && trades.offersInOrder(villager) == null) trades.sync(villager);
        TradeSession session = trades.personalize(villager, player, inv);
        if (session != null) sessions.put(villager.getUniqueId(), session);
    }

    /** 取引画面を閉じたとき: 取引を設定どおりに戻し、使用回数を保存する。 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory() instanceof MerchantInventory inv)) return;
        if (!(inv.getMerchant() instanceof Villager villager)) return;
        UUID id = villager.getUniqueId();
        TradeSession session = sessions.remove(id);
        if (session == null) return;
        brewRefresh.remove(id);
        trades.restoreCurrency(villager, session.offers);
        // この時点ではまだ「取引中」なので、保存は次の tick に行う
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (villager.isValid() && plugin.store().isRegistered(id)) plugin.saveState(villager);
        });
    }

    /** サーバー停止時: 開いたままの取引画面の村人も、設定どおりの値段に戻す(そのプレイヤー向けの値段を保存しないように)。 */
    void restoreOpenSessions() {
        for (TradeSession session : sessions.values()) {
            if (session.villager.isValid()) trades.restoreCurrency(session.villager, session.offers);
        }
        sessions.clear();
        brewRefresh.clear();
    }

    // ------------------------------------------------------------------ お酒の買い取り(取引画面の中)

    /** 取引画面でアイテムを動かしたとき: 次の tick に、取引欄のお酒に合わせて代金を出し直す。 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        TradeSession session = brewSession(event.getInventory());
        if (session != null) scheduleBrewRefresh(session, false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        TradeSession session = brewSession(event.getInventory());
        if (session != null) scheduleBrewRefresh(session, false);
    }

    /** 一覧で取引を選んだとき: 買い取りの取引なら、持っているお酒をバニラが取引欄に移せるように合わせる。 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSelect(TradeSelectEvent event) {
        TradeSession session = brewSession(event.getInventory());
        if (session == null) return;
        plugin.brewBuy().prepareSelect(session, event.getIndex());
        scheduleBrewRefresh(session, true);
    }

    /**
     * 取引が成立する直前: お酒の買い取りなら、本物のお酒か・代金が品質どおりかを確かめ、違えば取り消す。
     * (お酒を置いてすぐ、代金を出し直す前に取った場合など。取り消したあと、正しい代金を出し直す)
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onTrade(PlayerTradeEvent event) {
        AbstractVillager entity = event.getVillager();
        if (!(entity instanceof Villager villager) || plugin.npcs().isExternalNpc(villager)) return;
        Player player = event.getPlayer();
        TradeSession session = sessions.get(villager.getUniqueId());
        List<TradeManager.TradeOffer> offers;
        MerchantInventory inv;
        if (session != null) {
            offers = session.offers;
            inv = session.inventory;
        } else {
            // 取引画面を開いたあとでプラグインが読み込まれた場合など
            offers = trades.offersInOrder(villager);
            if (!TradeSession.hasBrewOffers(offers)) return;
            inv = openMerchant(player);
        }
        if (!plugin.brewBuy().validate(villager, player, offers, inv, event.getTrade())) {
            event.setCancelled(true);
            if (session != null) scheduleBrewRefresh(session, true);
        }
    }

    private TradeSession brewSession(Inventory inventory) {
        if (!(inventory instanceof MerchantInventory inv)) return null;
        if (!(inv.getMerchant() instanceof Villager villager)) return null;
        TradeSession session = sessions.get(villager.getUniqueId());
        return session != null && session.hasBrewOffers() ? session : null;
    }

    private static MerchantInventory openMerchant(Player player) {
        try {
            return player.getOpenInventory().getTopInventory() instanceof MerchantInventory inv ? inv : null;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private void scheduleBrewRefresh(TradeSession session, boolean force) {
        UUID id = session.villager.getUniqueId();
        boolean already = brewRefresh.containsKey(id);
        brewRefresh.merge(id, force, Boolean::logicalOr);
        if (already) return;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            Boolean f = brewRefresh.remove(id);
            if (f == null || sessions.get(id) != session || !session.villager.isValid()) return;
            plugin.brewBuy().refresh(session, f);
        });
    }

    // ------------------------------------------------------------------ 取引の生成・就職・補充

    /**
     * バニラが取引を追加するとき(就職直後・レベルアップ)。
     * 設定済みの職業なら取り消して、次の tick に候補から選んだ取引を入れる。
     * どちらの場合も、次の tick に保存している状態を更新する。
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAcquireTrade(VillagerAcquireTradeEvent event) {
        AbstractVillager entity = event.getEntity();
        if (!(entity instanceof Villager villager) || plugin.npcs().isExternalNpc(villager)) return;

        if (trades.isConfigured(villager)) {
            event.setCancelled(true);
            if (trades.isApplying(villager.getUniqueId())) return;   // sync 中に起きたものは取り消すだけ
        }
        queueRefresh(villager);
    }

    /**
     * 就職したとき: 取引を選び、村人として登録・保存する。
     * 職業を失ったとき(職業ブロックを壊された・まだ取引していない): 取引の選択を消し、次の就職で選び直す。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCareerChange(VillagerCareerChangeEvent event) {
        Villager villager = event.getEntity();
        if (plugin.npcs().isExternalNpc(villager)) return;

        if (event.getReason() == VillagerCareerChangeEvent.ChangeReason.LOSING_JOB) {
            trades.forgetPicks(villager);
        }
        queueRefresh(villager);
    }

    /** 職業ブロックで働いて在庫を補充したとき、保存している取引(使用回数)も最新にする。お酒の買い取りの在庫も一緒に戻る。 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onReplenish(VillagerReplenishTradeEvent event) {
        if (!(event.getEntity() instanceof Villager villager) || plugin.npcs().isExternalNpc(villager)) return;
        if (plugin.store().isRegistered(villager.getUniqueId())) {
            queueRefresh(villager);   // 補充はイベントの後に反映されるので、次の tick に読む
        }
    }

    // ------------------------------------------------------------------ 行商人

    /** 行商人がスポーンしたとき: 次の tick に、設定の取引をバニラの取引の後ろに足す(保存はしない) */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawn(CreatureSpawnEvent event) {
        if (!(event.getEntity() instanceof WanderingTrader trader) || plugin.npcs().isExternalNpc(trader)) return;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (trader.isValid() && !plugin.npcs().isExternalNpc(trader)) trades.addWanderingTrades(trader);
        });
    }

    /** 村人・行商人から買ったスポーンエッグは、スポナー(試練のスポナーも)に使えなくする */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)
    public void onUseEgg(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block block = event.getClickedBlock();
        if (block == null) return;
        Material type = block.getType();
        if (type != Material.SPAWNER && type != Material.TRIAL_SPAWNER) return;
        if (!trades.isProtectedEgg(event.getItem())) return;
        event.setCancelled(true);
        event.getPlayer().sendMessage("§c取引で買ったスポーンエッグはスポナーには使えません");
    }

    private void queueRefresh(Villager villager) {
        UUID id = villager.getUniqueId();
        if (!queued.add(id)) return;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            queued.remove(id);
            if (!villager.isValid() || villager.isTrading()) return;
            trades.sync(villager);
            // 就職している村人は登録(確定)して保存。登録済みなら、無職に戻っても状態を更新し続ける
            if (TradeManager.isEmployed(villager) || plugin.store().isRegistered(id)) {
                plugin.saveState(villager);
            }
        });
    }
}
