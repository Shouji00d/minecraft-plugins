package com.example.villagerkeeper;

import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.inventory.MerchantInventory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 取引画面を開いてから閉じるまでの、1 人のプレイヤーと 1 人の村人の取引。
 * 開いたときの設定(offers)を持っておき、閉じたときにその設定どおりに戻す。
 */
final class TradeSession {

    final Villager villager;
    final Player player;
    final MerchantInventory inventory;
    /** 開いたときの、村人の取引それぞれの元になった設定。並びは村人の取引と同じ */
    final List<TradeManager.TradeOffer> offers;
    /**
     * お酒の買い取りの取引を、いま置かれているお酒に合わせているか。
     * 取引の番号 → 合わせたお酒と代金を表す文字列。無ければ一覧に出している基準の状態
     */
    final Map<Integer, String> brewState = new HashMap<>();

    TradeSession(Villager villager, Player player, MerchantInventory inventory, List<TradeManager.TradeOffer> offers) {
        this.villager = villager;
        this.player = player;
        this.inventory = inventory;
        this.offers = offers;
    }

    boolean hasBrewOffers() {
        return hasBrewOffers(offers);
    }

    static boolean hasBrewOffers(List<TradeManager.TradeOffer> offers) {
        if (offers == null) return false;
        for (TradeManager.TradeOffer o : offers) {
            if (o.isBuyBrew() || o.heldBrew) return true;
        }
        return false;
    }
}
