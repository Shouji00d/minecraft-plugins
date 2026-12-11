package com.example.villagerkeeper;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.entity.Villager;
import org.bukkit.generator.structure.Structure;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.map.MapCursor;
import org.bukkit.util.StructureSearchResult;

import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 製図家の探検家の地図(バニラの TreasureMapForEmeralds と同じ仕組み)。
 *
 *   explorer-map: monument          … 探す構造物の ID(monument / mansion / trial_chambers など)
 *   map-icon: monument              … 地図に描く印(省略時は構造物に合わせる。それ以外は red_x)
 *   map-radius: 100                 … 探す範囲(チャンク。バニラと同じ 100)
 *
 * 取引が選ばれたときに、村人のいる場所から一番近い「まだ誰も入っていない」その構造物を探し、
 * 見つかればその場所に印を付けた地図を作る(見つからなければ、その取引は選ばない。バニラと同じ)。
 * 作った地図は村人の PDC に保存し、取引を引き直すまで同じ地図を売る。
 */
final class ExplorerMaps {

    private ExplorerMaps() { }

    record Spec(String structure, String icon, int radius) {
        @Override
        public String toString() {
            return structure + "/" + icon + "/" + radius;
        }
    }

    static Spec parse(Map<?, ?> raw, String where, TradeManager.Warner w) {
        Object em = raw.get("explorer-map");
        if (em == null || em.toString().isBlank()) return null;
        String structure = em.toString().trim().toLowerCase(Locale.ROOT);
        if (structure(structure) == null) {
            w.warn(where + ": 構造物 \"" + structure + "\" が見つかりません(例 monument, mansion, trial_chambers)");
            return null;
        }
        Object ic = raw.get("map-icon");
        String icon = ic == null ? defaultIcon(structure) : ic.toString().trim().toLowerCase(Locale.ROOT);
        int radius = 100;
        Object r = raw.get("map-radius");
        if (r != null) {
            try {
                radius = Math.max(1, Integer.parseInt(r.toString().trim()));
            } catch (NumberFormatException ex) {
                w.warn(where + ": map-radius は数字で書いてください (" + r + ")");
            }
        }
        return new Spec(structure, icon, radius);
    }

    private static String defaultIcon(String structure) {
        return switch (key(structure).getKey()) {
            case "monument" -> "monument";
            case "mansion" -> "mansion";
            case "trial_chambers" -> "trial_chambers";
            default -> "red_x";
        };
    }

    private static NamespacedKey key(String s) {
        NamespacedKey k = s.contains(":") ? NamespacedKey.fromString(s) : NamespacedKey.minecraft(s);
        return k == null ? NamespacedKey.minecraft("monument") : k;
    }

    @SuppressWarnings("deprecation")
    static Structure structure(String s) {
        try {
            return Registry.STRUCTURE.get(key(s));
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static MapCursor.Type icon(String s) {
        try {
            MapCursor.Type t = Registry.MAP_DECORATION_TYPE.get(key(s));
            if (t != null) return t;
        } catch (RuntimeException | LinkageError ignored) {
        }
        return MapCursor.Type.RED_X;
    }

    /**
     * 村人の場所から構造物を探して地図を作る。見つからなければ null。
     * 地図の描画と印はサーバー(Bukkit#createExplorerMap)に任せる。まず「まだ誰も入っていない」構造物を
     * 探し、見つかった場所を起点にもう一度その種類で探すと、その構造物そのものの地図になる。
     */
    static ItemStack create(Villager villager, Spec spec) {
        World world = villager.getWorld();
        Structure st = structure(spec.structure());
        if (st == null) return null;
        try {
            StructureSearchResult found = world.locateNearestStructure(villager.getLocation(), st, spec.radius(), true);
            if (found == null) return null;
            Location target = found.getLocation();
            ItemStack map = Bukkit.createExplorerMap(world, target, st.getStructureType(), icon(spec.icon()), 2, false);
            if (map == null) return null;
            String name = switch (key(spec.structure()).getKey()) {
                case "monument" -> "filled_map.monument";
                case "mansion" -> "filled_map.mansion";
                case "trial_chambers" -> "filled_map.trial_chambers";
                default -> null;
            };
            if (name != null) {
                ItemMeta meta = map.getItemMeta();
                if (meta != null) {
                    meta.itemName(Component.translatable(name));
                    map.setItemMeta(meta);
                }
            }
            return map;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 保存 "1:id=<base64>;3:id2=<base64>"

    static String encode(Map<String, ItemStack> maps) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, ItemStack> e : maps.entrySet()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey()).append('=')
              .append(Base64.getUrlEncoder().withoutPadding().encodeToString(e.getValue().serializeAsBytes()));
        }
        return sb.toString();
    }

    static Map<String, ItemStack> decode(String s) {
        Map<String, ItemStack> out = new LinkedHashMap<>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(";")) {
            int eq = part.lastIndexOf('=');
            if (eq <= 0) continue;
            try {
                out.put(part.substring(0, eq), ItemStack.deserializeBytes(Base64.getUrlDecoder().decode(part.substring(eq + 1))));
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    static Map<String, ItemStack> empty() {
        return new HashMap<>();
    }
}
