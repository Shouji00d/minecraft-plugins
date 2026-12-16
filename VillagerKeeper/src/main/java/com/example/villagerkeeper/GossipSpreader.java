package com.example.villagerkeeper;

import com.destroystokyo.paper.entity.villager.ReputationType;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Villager;
import org.bukkit.entity.ZombieVillager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.projectiles.ProjectileSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 村人の評判の変化を、半径内の他の村人に伝える。
 *
 * - 殴られた・殺された: 直前に半径内の村人全員の評判を記録し、次の tick に差を見る。
 *   一番大きく動いた分(本人の小さな悪評、目撃者の大きな悪評)を、まだその分動いていない村人に足す。
 *   (目撃したバニラの村人が二重に下がらないように)
 * - 治療: 治った村人にバニラが付ける分(大きな好評 +20、小さな好評 +25)を周りに足す。
 * - 取引: LevelManager が取引の評判を足すときに spread() を呼ぶ。
 */
final class GossipSpreader implements Listener {

    private record Key(UUID villager, UUID player) {}

    private static final class Watch {
        final UUID source;
        final UUID player;
        final Location center;
        final Map<UUID, int[]> before;

        Watch(UUID source, UUID player, Location center, Map<UUID, int[]> before) {
            this.source = source;
            this.player = player;
            this.center = center;
            this.before = before;
        }
    }

    private final VillagerKeeperPlugin owner;
    private final GossipSettings settings;
    private final Map<Key, Watch> watches = new LinkedHashMap<>();
    private boolean flushScheduled;

    GossipSpreader(VillagerKeeperPlugin owner, GossipSettings settings) {
        this.owner = owner;
        this.settings = settings;
    }

    List<Villager> nearby(Location center, UUID exclude) {
        List<Villager> out = new ArrayList<>();
        if (center.getWorld() == null) return out;
        double r = settings.radius;
        for (Villager v : center.getWorld().<Villager>getNearbyEntitiesByType(Villager.class, center, r, r, r,
                (Villager e) -> e.getLocation().distanceSquared(center) <= r * r)) {
            if (!v.isValid() || v.getUniqueId().equals(exclude) || settings.isIgnored(v)) continue;
            out.add(v);
        }
        return out;
    }

    /** source の評判に delta が付いたとき、周りの村人にも(rate を掛けて)同じだけ足す。 */
    void spread(Villager source, UUID player, int[] delta) {
        spread(source.getLocation(), source.getUniqueId(), player, delta);
    }

    void spread(Location center, UUID exclude, UUID player, int[] delta) {
        if (!settings.spreadEnabled || settings.radius <= 0) return;
        int[] d = scaled(delta);
        if (isZero(d)) return;
        for (Villager v : nearby(center, exclude)) Rep.add(v, player, d);
    }

    private int[] scaled(int[] delta) {
        int[] d = new int[delta.length];
        for (int i = 0; i < delta.length; i++) d[i] = (int) Math.round(delta[i] * settings.rate);
        return d;
    }

    private static boolean isZero(int[] a) {
        for (int x : a) if (x != 0) return false;
        return true;
    }

    // ------------------------------------------------------------------ 殴る・殺す

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!settings.spreadEnabled || settings.radius <= 0) return;
        if (!(event.getEntity() instanceof Villager villager) || settings.isIgnored(villager)) return;
        Player player = attacker(event.getDamager());
        if (player == null) return;
        boolean lethal = event.getFinalDamage() >= villager.getHealth();
        if (lethal ? !(settings.spreadKill || settings.spreadHurt) : !settings.spreadHurt) return;
        watch(villager, player.getUniqueId(), lethal);
    }

    private static Player attacker(Entity damager) {
        if (damager instanceof Player p) return p;
        if (damager instanceof Projectile proj) {
            ProjectileSource src = proj.getShooter();
            if (src instanceof Player p) return p;
        }
        return null;
    }

    private void watch(Villager source, UUID player, boolean lethal) {
        Key key = new Key(source.getUniqueId(), player);
        if (watches.containsKey(key)) return;   // 同じ tick の 2 回目以降は最初の記録で比べる
        Location center = source.getLocation();
        Map<UUID, int[]> before = new HashMap<>();
        before.put(source.getUniqueId(), Rep.read(source, player));
        for (Villager v : nearby(center, source.getUniqueId())) before.put(v.getUniqueId(), Rep.read(v, player));
        watches.put(key, new Watch(source.getUniqueId(), player, center, before));
        if (!flushScheduled) {
            flushScheduled = true;
            Bukkit.getScheduler().runTask(owner, () -> flush());
        }
    }

    private void flush() {
        flushScheduled = false;
        List<Watch> list = new ArrayList<>(watches.values());
        watches.clear();
        for (Watch w : list) flush(w);
    }

    private void flush(Watch w) {
        Map<UUID, Villager> alive = new HashMap<>();
        Map<UUID, int[]> deltas = new HashMap<>();
        for (Map.Entry<UUID, int[]> e : w.before.entrySet()) {
            if (!(Bukkit.getEntity(e.getKey()) instanceof Villager v) || !v.isValid()) continue;
            int[] after = Rep.read(v, w.player);
            int[] d = new int[after.length];
            for (int i = 0; i < d.length; i++) d[i] = after[i] - e.getValue()[i];
            alive.put(e.getKey(), v);
            deltas.put(e.getKey(), d);
        }

        // 種類ごとに一番大きく動いた量
        int[] best = new int[Rep.TYPES.length];
        for (int[] d : deltas.values()) {
            for (int i = 0; i < d.length; i++) if (Math.abs(d[i]) > Math.abs(best[i])) best[i] = d[i];
        }
        boolean sourceDead = !alive.containsKey(w.source);
        if (!settings.spreadHurt) best[ReputationType.MINOR_NEGATIVE.ordinal()] = 0;
        if (!settings.spreadKill || !sourceDead) best[ReputationType.MAJOR_NEGATIVE.ordinal()] = 0;
        int[] target = scaled(best);
        if (isZero(target)) return;

        // 半径内(記録した時点 + 今)の村人に、まだ届いていない分だけ足す
        Map<UUID, Villager> all = new HashMap<>(alive);
        for (Villager v : nearby(w.center, w.source)) all.putIfAbsent(v.getUniqueId(), v);
        for (Villager v : all.values()) {
            if (v.getUniqueId().equals(w.source)) continue;
            int[] own = deltas.getOrDefault(v.getUniqueId(), new int[target.length]);
            int[] add = new int[target.length];
            for (int i = 0; i < add.length; i++) {
                if (target[i] > 0) add[i] = Math.max(0, target[i] - own[i]);
                else if (target[i] < 0) add[i] = Math.min(0, target[i] - own[i]);
            }
            Rep.add(v, w.player, add);
        }
    }

    // ------------------------------------------------------------------ 治療

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCure(EntityTransformEvent event) {
        if (!settings.spreadEnabled || !settings.spreadCure || settings.radius <= 0) return;
        if (event.getTransformReason() != EntityTransformEvent.TransformReason.CURED) return;
        if (!(event.getEntity() instanceof ZombieVillager zombie)) return;
        OfflinePlayer curer = zombie.getConversionPlayer();
        if (curer == null) return;
        UUID player = curer.getUniqueId();
        UUID cured = event.getTransformedEntity().getUniqueId();
        Location center = zombie.getLocation();
        int[] delta = new int[Rep.TYPES.length];
        delta[ReputationType.MAJOR_POSITIVE.ordinal()] = 20;
        delta[ReputationType.MINOR_POSITIVE.ordinal()] = 25;
        // 治った村人が出てきた後で(その村人は除く)
        Bukkit.getScheduler().runTask(owner, () -> spread(center, cured, player, delta));
    }
}
