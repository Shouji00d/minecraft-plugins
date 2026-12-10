package com.example.villagerkeeper;

import org.bukkit.entity.Entity;

import java.util.ArrayList;
import java.util.List;

/**
 * 他プラグインが管理している村人型 NPC(Shopkeepers の店員、Citizens の NPC など)を見分ける。
 *
 * Shopkeepers は自分の店員エンティティに Bukkit メタデータ "shopkeeper" を、
 * Citizens は "NPC" を付ける。これらの付いたエンティティには取引の書き換えもリスポーンも行わない。
 * (外部 NPC は持ち主のプラグインが自前で再出現させるため、こちらで復活させると重複する)
 */
final class NpcFilter {

    private final VillagerKeeperPlugin plugin;
    private List<String> metadataKeys = List.of("shopkeeper", "NPC");

    NpcFilter(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
    }

    void load() {
        List<String> keys = new ArrayList<>();
        for (String s : plugin.getConfig().getStringList("compat.ignore-metadata")) {
            String k = s.trim();
            if (!k.isEmpty()) keys.add(k);
        }
        // 項目がない古い config.yml や空のリストでも、安全側として既定の 2 つは見る
        if (keys.isEmpty()) {
            keys = List.of("shopkeeper", "NPC");
        }
        metadataKeys = keys;
    }

    boolean isExternalNpc(Entity entity) {
        for (String key : metadataKeys) {
            if (entity.hasMetadata(key)) return true;
        }
        return false;
    }

    String describe() {
        return metadataKeys.isEmpty() ? "(なし)" : String.join(", ", metadataKeys);
    }
}
