package com.example.villagerkeeper;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EvokerFangs;
import org.bukkit.entity.LightningStrike;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Raider;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.Villager;
import org.bukkit.entity.ZombieVillager;
import org.bukkit.entity.memory.MemoryKey;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 登録済み(就職したことがある)村人が、プレイヤー以外の原因で死んだとき、
 * 死亡時の状態を引き継いで復活させる。復活待ちは villagers.yml に保存し、再起動をまたいでも失われない。
 * no-respawn-causes に書いた死因(既定は圧死)は、プレイヤーに倒されたときと同じく復活させない。
 */
final class RespawnManager implements Listener {

    private final VillagerKeeperPlugin plugin;

    private boolean enabled;
    private boolean onlyEmployed;
    private long delayTicks;
    private List<String> locationOrder;
    private Set<String> unsafeCauses;
    /** この死因で死んだ村人は復活させない */
    private Set<String> noRespawnCauses;
    private boolean preventZombie;
    private boolean preventWitch;
    private boolean keepProfession;
    private boolean log;

    /** 復活待ち UUID → 予約タスク */
    private final Map<UUID, BukkitTask> tasks = new HashMap<>();
    /** 死亡イベントの時点の村人(念のため「まだ生きていないか」を確かめるのに使う) */
    private final Map<UUID, Villager> originals = new HashMap<>();
    /** ゾンビ化などで「死んだが村人としては戻さない」と決まった UUID */
    private final Set<UUID> noRespawn = new HashSet<>();

    RespawnManager(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
    }

    void load() {
        var c = plugin.getConfig();
        enabled = c.getBoolean("respawn.enabled", true);
        onlyEmployed = c.getBoolean("respawn.only-employed", true);
        delayTicks = Math.max(1L, Math.round(c.getDouble("respawn.delay-seconds", 5.0) * 20.0));
        locationOrder = new ArrayList<>();
        for (String s : c.getStringList("respawn.locations")) locationOrder.add(s.trim().toLowerCase(Locale.ROOT));
        if (locationOrder.isEmpty()) locationOrder = List.of("death", "bed", "job_site", "world_spawn");
        unsafeCauses = new HashSet<>();
        for (String s : c.getStringList("respawn.unsafe-death-causes")) unsafeCauses.add(s.trim().toUpperCase(Locale.ROOT));
        noRespawnCauses = new HashSet<>();
        for (String s : c.getStringList("respawn.no-respawn-causes")) noRespawnCauses.add(s.trim().toUpperCase(Locale.ROOT));
        preventZombie = c.getBoolean("respawn.prevent-zombie-conversion", false);
        preventWitch = c.getBoolean("respawn.prevent-witch-conversion", true);
        keepProfession = c.getBoolean("respawn.keep-profession", true);
        log = c.getBoolean("respawn.log", true);
    }

    boolean isEnabled() {
        return enabled;
    }

    // ------------------------------------------------------------------ events

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(EntityDeathEvent event) {
        LivingEntity entity = event.getEntity();
        if (entity instanceof ZombieVillager zombie) {
            // 治療されないままゾンビ村人が倒された: バニラどおり、元の村人は戻らない
            if (plugin.store().takeZombie(zombie.getUniqueId()) != null) {
                plugin.store().recordDeath(zombie.getUniqueId(), "ゾンビ村人のまま倒された");
                if (log) plugin.getLogger().info("ゾンビ村人が治療されないまま倒されたため、元の村人は戻りません");
            }
            return;
        }
        if (!(entity instanceof Villager villager)) return;
        UUID id = villager.getUniqueId();
        if (noRespawn.remove(id)) return;
        // Shopkeepers の店員などは持ち主のプラグインが自前で再出現させるので触らない
        if (plugin.npcs().isExternalNpc(villager)) return;

        Player killer = findPlayerKiller(villager);
        if (plugin.store().isRegistered(id)) {
            plugin.store().recordDeath(id, killer != null ? "プレイヤー " + killer.getName() + " に倒された" : causeName(villager));
        }
        if (killer != null) {
            plugin.store().remove(id);
            if (log) plugin.getLogger().info(killer.getName() + " が村人を倒したため、リスポーンしません");
            return;
        }
        if (!enabled) return;
        String cause = causeName(villager);
        if (noRespawnCauses.contains(cause)) {
            plugin.store().remove(id);
            if (log) plugin.getLogger().info("村人が " + cause + " で死んだため、リスポーンしません (" + describe(villager) + ")");
            return;
        }
        schedule(villager, cause);
    }

    /** ゾンビ化・魔女化を止める(止めた場合、ゾンビに倒された村人はリスポーン対象になる)。 */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onTransform(EntityTransformEvent event) {
        if (!enabled || !(event.getEntity() instanceof Villager villager)) return;
        if (plugin.npcs().isExternalNpc(villager)) return;
        String reason = event.getTransformReason().name();
        if (("INFECTION".equals(reason) && preventZombie) || ("LIGHTNING".equals(reason) && preventWitch)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTransformResult(EntityTransformEvent event) {
        if (plugin.npcs().isExternalNpc(event.getEntity())) return;
        String reason = event.getTransformReason().name();

        // ゾンビ村人が治療されて村人に戻った
        if (event.getEntity() instanceof ZombieVillager zombie && "CURED".equals(reason)) {
            if (!event.isCancelled()) onCured(zombie, event.getTransformedEntity());
            return;
        }
        // ゾンビ村人が治療以外で別の姿に変わった(ドラウンドなど): もう村人には戻らない
        if (event.getEntity() instanceof ZombieVillager zombie) {
            if (!event.isCancelled() && plugin.store().takeZombie(zombie.getUniqueId()) != null) {
                plugin.store().recordDeath(zombie.getUniqueId(), "ゾンビ村人のまま姿が変わった (" + reason + ")");
            }
            return;
        }
        if (!(event.getEntity() instanceof Villager villager)) return;
        UUID id = villager.getUniqueId();

        if (!event.isCancelled()) {
            // 別の姿に変わった → 村人としては復活させない
            noRespawn.add(id);
            cancel(id);
            plugin.store().removePending(id);
            // ゾンビ村人になった場合は、治療されたときのために登録を引き継いでおく
            if (plugin.store().isRegistered(id)) plugin.store().recordDeath(id, switch (reason) {
                case "INFECTION" -> "ゾンビ村人になった";
                case "LIGHTNING" -> "雷で魔女になった";
                default -> "姿が変わった (" + reason + ")";
            });
            if ("INFECTION".equals(reason) && event.getTransformedEntity() != null && isEligible(villager)) {
                plugin.store().link(id, event.getTransformedEntity().getUniqueId());
                // 取引はもうゾンビ村人に写されているので、ここで sync して記録だけ新しくしない(治療後に古い取引が残ってしまう)
                plugin.trades().restoreCurrency(villager);
                plugin.store().putZombie(event.getTransformedEntity().getUniqueId(),
                        VillagerState.capture(villager, plugin.trades().pdcKeys()));
                if (log) plugin.getLogger().info("村人がゾンビ村人になりました(治療すると元の村人に戻ります)");
            }
            plugin.store().remove(id);
            plugin.getServer().getScheduler().runTask(plugin, () -> noRespawn.remove(id));
            return;
        }
        // ゾンビ化を止めた場合、その村人はゾンビに倒されて死んでいるので、ここで復活を予約する
        if (enabled && "INFECTION".equals(event.getTransformReason().name()) && findPlayerKiller(villager) == null) {
            schedule(villager, "INFECTION");
        }
    }

    /**
     * 治療で村人に戻ったとき。職業・レベル・取引・割引はバニラが引き継ぐので、
     * 本プラグインの取引の選択(PDC)だけ戻し、新しい村人として登録し直す。
     */
    private void onCured(ZombieVillager zombie, Entity transformed) {
        VillagerState saved = plugin.store().takeZombie(zombie.getUniqueId());
        if (!(transformed instanceof Villager cured)) return;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!cured.isValid()) return;
            if (saved != null) saved.applyPdcTo(cured);
            plugin.store().link(zombie.getUniqueId(), cured.getUniqueId());
            if (saved != null || TradeManager.isEmployed(cured)) {
                plugin.saveState(cured);
                if (log) plugin.getLogger().info("ゾンビ村人が治療され、村人として登録し直しました");
            }
        });
    }

    // ------------------------------------------------------------------ core

    private boolean isEligible(Villager villager) {
        if (!onlyEmployed) return true;
        // 就職したことがある(登録済み)、または今まさに就職している村人だけ
        return plugin.store().isRegistered(villager.getUniqueId()) || TradeManager.isEmployed(villager);
    }

    private void schedule(Villager villager, String cause) {
        UUID id = villager.getUniqueId();
        if (tasks.containsKey(id) || plugin.store().getPending(id) != null) return;
        if (!isEligible(villager)) {
            plugin.store().remove(id);
            return;
        }

        Location where = chooseLocation(villager, cause);
        if (where == null || where.getWorld() == null) {
            plugin.getLogger().warning("村人のリスポーン位置が見つかりませんでした: " + id);
            return;
        }
        plugin.trades().restoreCurrency(villager);   // 取引中に死んだ場合、そのプレイヤー向けの値段を残さない
        plugin.trades().sync(villager);
        VillagerState state = VillagerState.capture(villager, plugin.trades().pdcKeys());
        long dueAt = System.currentTimeMillis() + delayTicks * 50L;
        plugin.store().addPending(id, new VillagerStore.Pending(state, where.getWorld().getName(),
                where.getX(), where.getY(), where.getZ(), where.getYaw(), dueAt));
        originals.put(id, villager);
        tasks.put(id, plugin.getServer().getScheduler().runTaskLater(plugin, () -> respawn(id), delayTicks));
    }

    /** 起動時: ファイルに残っている復活待ちを予約し直す。 */
    void resumePending() {
        long now = System.currentTimeMillis();
        int count = 0;
        for (Map.Entry<UUID, VillagerStore.Pending> e : plugin.store().pendingView().entrySet()) {
            UUID id = e.getKey();
            if (tasks.containsKey(id)) continue;
            long wait = Math.max(1L, (e.getValue().dueAt - now) / 50L);
            tasks.put(id, plugin.getServer().getScheduler().runTaskLater(plugin, () -> respawn(id), wait));
            count++;
        }
        if (count > 0) plugin.getLogger().info("前回から持ち越した復活待ち " + count + " 体を予約しました");
    }

    private void respawn(UUID id) {
        tasks.remove(id);
        Villager original = originals.remove(id);
        VillagerStore.Pending p = plugin.store().getPending(id);
        if (p == null) return;

        World world = plugin.getServer().getWorld(p.world);
        if (world == null) {
            plugin.getLogger().warning("ワールド " + p.world + " が見つからないため、村人を復活できません(復活待ちのまま残します)");
            return;
        }
        Location loc = new Location(world, p.x, p.y, p.z, p.yaw, 0f);
        // 再起動の直後など近くにプレイヤーがいないと、チャンクが読み込まれておらず出現に失敗するので、先に読み込む
        world.getChunkAt(loc);

        // 念のため: 元の村人がまだ生きているなら何もしない(死亡が取り消された場合など)
        Entity alive = original != null ? original : plugin.getServer().getEntity(id);
        if (alive != null && alive.isValid()) {
            plugin.store().removePending(id);
            return;
        }
        Villager v = world.spawn(loc, Villager.class, false, nv -> p.state.applyTo(nv, keepProfession));
        if (v == null || !v.isValid()) {
            // 他プラグインが出現を取り消した場合(村人の出現禁止設定など)
            if (v != null) v.remove();
            plugin.store().removePending(id);
            plugin.getLogger().warning("村人のリスポーンが他のプラグインにより取り消されました ("
                    + world.getName() + " " + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + ")");
            return;
        }
        // 新しい UUID で登録し直す
        plugin.saveState(v);
        plugin.store().link(id, v.getUniqueId());
        plugin.store().removePending(id);
        if (log) {
            plugin.getLogger().info("村人をリスポーンしました (" + describe(v) + ")");
        }
    }

    /** ログ用: 職業・レベル・場所。 */
    private static String describe(Villager v) {
        String prof = TradeManager.professionKey(v);
        Location loc = v.getLocation();
        return String.format("%s / Lv%d / %s %d,%d,%d", prof.isEmpty() ? "?" : prof, v.getVillagerLevel(),
                v.getWorld().getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
    }

    private void cancel(UUID id) {
        BukkitTask t = tasks.remove(id);
        if (t != null) t.cancel();
        originals.remove(id);
    }

    /** 停止時: 予約だけ止める。復活待ちはファイルに残る。 */
    void cancelTasks() {
        for (BukkitTask t : tasks.values()) t.cancel();
        tasks.clear();
        originals.clear();
    }

    /**
     * 復活位置を locations の順に探す。死因が unsafe-death-causes に入っていれば死んだ場所は使わない。
     * どの候補も、窒息・溶岩などの危険がない場所(isSafe)だけを採用する。
     */
    private Location chooseLocation(Villager v, String cause) {
        World world = v.getWorld();
        for (String kind : locationOrder) {
            Location loc = switch (kind) {
                case "death" -> unsafeCauses.contains(cause) ? null : v.getLocation().clone();
                case "bed" -> {
                    Location bed = v.getMemory(MemoryKey.HOME);
                    yield bed != null && bed.getWorld() != null ? bed.clone().add(0.5, 0.6, 0.5) : null;
                }
                case "job_site" -> {
                    Location job = v.getMemory(MemoryKey.JOB_SITE);
                    yield job != null && job.getWorld() != null ? job.clone().add(0.5, 1.0, 0.5) : null;
                }
                case "world_spawn" -> world != null ? world.getSpawnLocation().clone() : null;
                default -> null;
            };
            if (loc != null && isSafe(loc)) return loc;
        }
        // どこも安全でなければ、最後の手段としてワールドの初期スポーン地点
        return world != null ? world.getSpawnLocation().clone() : null;
    }

    /** 死因の名前。襲撃者に倒された場合は "RAID" とする(unsafe-death-causes で使える)。 */
    private static String causeName(Villager v) {
        EntityDamageEvent last = v.getLastDamageCause();
        if (last instanceof EntityDamageByEntityEvent byEntity && isRaidDamage(byEntity.getDamager())) return "RAID";
        if (last == null || last.getCause() == null) return "UNKNOWN";
        return last.getCause().name();
    }

    /** 足元と頭の位置が、埋まる・燃えるブロックでなく、ワールドの高さの範囲内か。 */
    static boolean isSafe(Location loc) {
        World w = loc.getWorld();
        if (w == null) return false;
        int y = loc.getBlockY();
        if (y < w.getMinHeight() || y + 1 >= w.getMaxHeight()) return false;
        Block feet = loc.getBlock();
        return isClear(feet) && isClear(feet.getRelative(BlockFace.UP));
    }

    private static boolean isClear(Block b) {
        Material m = b.getType();
        if (m.isOccluding()) return false;   // 石などの不透明な完全ブロックの中だと窒息する
        return m != Material.LAVA && m != Material.FIRE && m != Material.SOUL_FIRE && m != Material.POWDER_SNOW;
    }

    /**
     * プレイヤーによる殺害かどうか。
     * - 最後の一撃が生き物などの攻撃: その攻撃の主がプレイヤー(本人・飛び道具・着火した TNT・ペット・残留ポーション・
     *   召雷の雷)ならプレイヤーの殺害。襲撃者・ゾンビなどモブの攻撃なら、直前にプレイヤーが殴っていてもプレイヤー以外の死
     * - 最後が環境(落下・溶岩・窒息・void など): 直前にプレイヤーが攻撃していれば(getKiller)プレイヤーの殺害
     */
    private static Player findPlayerKiller(Villager v) {
        EntityDamageEvent last = v.getLastDamageCause();
        if (last instanceof EntityDamageByEntityEvent byEntity) {
            Player p = playerBehind(byEntity.getDamager());
            if (p != null) return p;
            if (byEntity.getDamager() instanceof LivingEntity || byEntity.getDamager() instanceof Projectile) {
                return null;   // 襲撃者・ゾンビなどモブの攻撃
            }
        }
        return v.getKiller();
    }

    private static Player playerBehind(Entity damager) {
        if (damager instanceof Player p) return p;
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Player p) return p;
        if (damager instanceof TNTPrimed tnt && tnt.getSource() instanceof Player p) return p;
        if (damager instanceof Tameable pet && pet.getOwner() instanceof Player p) return p;
        if (damager instanceof AreaEffectCloud cloud && cloud.getSource() instanceof Player p) return p;
        if (damager instanceof LightningStrike bolt && bolt.getCausingPlayer() != null) return bolt.getCausingPlayer();
        return null;
    }

    /** 襲撃者(ピリジャー・ヴィンディケーター・ラヴェジャー・エヴォーカー・魔女など)の攻撃か。 */
    private static boolean isRaidDamage(Entity damager) {
        if (damager instanceof Raider) return true;
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Raider) return true;
        return damager instanceof EvokerFangs fangs && fangs.getOwner() instanceof Raider;
    }
}
