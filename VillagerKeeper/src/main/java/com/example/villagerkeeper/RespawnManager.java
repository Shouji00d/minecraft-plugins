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
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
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

    /** 再起動のあと、死んだ場所から何チャンク先まで元の村人を探すか(最後に保存されたときの位置は少しずれるため) */
    private static final int CHECK_RADIUS = 2;
    private static final long CHECK_INTERVAL = 10L;
    private static final int CHECK_TRIES = 60;
    private static final long MAX_RETRY_MINUTES = 30L;
    private static final int WORLD_RETRIES = 4;
    private static final double VILLAGER_HEIGHT = 1.95;
    /** 1 ブロックを埋めるのに、isOccluding が false のブロック(中に出ると窒息するか、動けなくなる) */
    private static final Set<String> FULL_BLOCKS = Set.of("GLOWSTONE", "SEA_LANTERN", "ICE", "FROSTED_ICE", "REDSTONE_BLOCK", "TNT",
            "BEACON", "OBSERVER", "PISTON", "STICKY_PISTON", "SPAWNER", "TRIAL_SPAWNER", "VAULT", "SLIME_BLOCK", "BARRIER");
    /** 初期スポーン地点が埋まっているとき、何ブロック先まで安全な場所を探すか */
    private static final int SPAWN_SEARCH = 8;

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
    /** 復活できなかった回数(やり直しの間隔を決める) */
    private final Map<UUID, Integer> retries = new HashMap<>();
    /** 今のやり直しで、続けて試した場所の数 */
    private final Map<UUID, Integer> triedLocations = new HashMap<>();
    /** 元の村人が残っていないか確かめている間、読み込んだままにしているチャンク */
    private final Map<UUID, Set<ChunkPos>> checking = new HashMap<>();
    /** ゾンビ化などで「死んだが村人としては戻さない」と決まった UUID */
    private final Set<UUID> noRespawn = new HashSet<>();
    /** 治療・魔女化で現れたばかりで、まだ死んでいないもの(次の tick まで) */
    private final Set<UUID> justAppeared = new HashSet<>();

    RespawnManager(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
    }

    void load() {
        var c = plugin.getConfig();
        enabled = c.getBoolean("respawn.enabled", true);
        onlyEmployed = c.getBoolean("respawn.only-employed", true);
        delayTicks = Math.max(1L, Math.round(c.getDouble("respawn.delay-seconds", 660.0) * 20.0));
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
        justAppeared.remove(entity.getUniqueId());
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
        // 今回の死より前の復活待ちが残っていたら(サーバーが落ちて生き返っていた村人)、取り消してから今回の死因で決める
        if (originals.get(id) != villager) forgetPending(id);

        Player killer = findPlayerKiller(villager);
        if (plugin.store().isRegistered(id)) {
            plugin.store().recordDeath(id, killer != null ? "プレイヤー " + killer.getName() + " に倒された" : causeName(villager));
        }
        if (killer != null) {
            plugin.store().remove(id);
            if (log) plugin.getLogger().info(killer.getName() + " が村人を倒したため、リスポーンしません");
            return;
        }
        if (!enabled) {
            plugin.store().remove(id);   // 復活しないので登録も外す
            return;
        }
        String cause = causeName(villager);
        if (noRespawnCauses.contains(cause)) {
            plugin.store().remove(id);
            if (log) plugin.getLogger().info("村人が " + cause + " で死んだため、リスポーンしません (" + describe(villager) + ")");
            return;
        }
        schedule(villager, cause);
    }

    /**
     * 復活待ちなのに、生きた村人が読み込まれたとき(死んだ直後にサーバーが落ち、死ぬ前のチャンクに戻った場合)。
     * その村人をそのまま使い、復活は取りやめる(2 人に増えないように)。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        for (Entity e : event.getEntities()) if (mayBeStale(e)) {
            plugin.getServer().getScheduler().runTask(plugin, () -> reconcile(e));
        }
    }

    /** サーバーが落ちて前の状態に戻った村人・ゾンビ村人(か、その相手)かもしれないか */
    private boolean mayBeStale(Entity e) {
        if (!(e instanceof Villager) && !(e instanceof ZombieVillager)) return false;
        UUID id = e.getUniqueId();
        VillagerStore store = plugin.store();
        return store.getPending(id) != null || store.wasCured(id) || store.replacementOf(id) != null || !store.replacedBy(id).isEmpty();
    }

    /** 読み込まれた村人・ゾンビ村人と、記録(復活待ち・その後の姿)の食い違いをなくす。 */
    private void reconcile(Entity e) {
        if (!e.isValid()) return;
        UUID id = e.getUniqueId();
        if (e instanceof Villager villager) {
            if (plugin.store().getPending(id) != null) {
                keepSurvivor(villager);
                return;
            }
            if (villager.isTrading()) {
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> reconcile(e), 200L);
                return;
            }
        }
        UUID later = plugin.store().pendingAfter(id);
        if (later != null) {
            // このあと姿が変わってから死に、復活待ちになっている。復活待ちはファイルにあるので、残すのは片方だけでよい
            int level = plugin.store().getPending(later).state.level;
            if (e instanceof Villager villager && villager.getVillagerLevel() > level) {
                forgetPending(later);
                plugin.store().removeReplaced(id);
                plugin.store().unlink(id);
                plugin.saveState(villager);
            } else {
                removeOld(e, later);
            }
            return;
        }
        removeDuplicates(id);
        if (e instanceof ZombieVillager) uncure(e);
    }

    /** 治療した直後にサーバーが落ちて、ゾンビ村人に戻っていたとき: もう一度治療されたら元の取引に戻せるようにする。 */
    private void uncure(Entity zombie) {
        UUID id = zombie.getUniqueId();
        if (!zombie.isValid() || !plugin.store().wasCured(id)) return;
        UUID cured = plugin.store().replacementOf(id);
        if (cured != null && plugin.getServer().getEntity(cured) != null) return;
        if (cured != null) plugin.store().remove(cured);
        plugin.store().uncureZombie(id);
    }

    /**
     * 村人が保存されたあとに姿が変わり(死んで復活・ゾンビ化・治療)、その直後にサーバーが落ちると、前の姿も残っていることがある。
     * 両方が今いることを確かめられたときだけ、片方を消す(どちらもいなくならないように)。村人どうしなら、育っているほうを残す。
     */
    private void removeDuplicates(UUID id) {
        UUID now = plugin.store().replacementOf(id);
        if (now == null) now = id;
        Entity kept = plugin.getServer().getEntity(now);
        if (!isVillagerLike(kept)) return;
        for (UUID before : plugin.store().replacedBy(now)) {
            Entity old = plugin.getServer().getEntity(before);
            if (!isVillagerLike(old)) continue;
            if (isTrading(old) || isTrading(kept)) {
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> removeDuplicates(id), 200L);
                return;
            }
            if (old instanceof Villager a && kept instanceof Villager b && isMoreGrown(a, b)) {
                // 向きを入れ替える: 新しいほう → 元の村人
                plugin.store().removeReplaced(before);
                plugin.store().unlink(before);
                removeOld(kept, before);
                plugin.store().putReplaced(now, before);
                plugin.saveState(a);
                plugin.getServer().getScheduler().runTask(plugin, () -> removeDuplicates(before));
                return;
            }
            removeOld(old, now);
        }
    }

    private static boolean isVillagerLike(Entity e) {
        return (e instanceof Villager || e instanceof ZombieVillager) && e.isValid();
    }

    private static boolean isTrading(Entity e) {
        return e instanceof Villager v && v.isTrading();
    }

    private static boolean isMoreGrown(Villager a, Villager b) {
        if (a.getVillagerLevel() != b.getVillagerLevel()) return a.getVillagerLevel() > b.getVillagerLevel();
        return a.getVillagerExperience() > b.getVillagerExperience();
    }

    /** 余っているほうを消し、by(残すほう)へたどれるようにする。 */
    private void removeOld(Entity old, UUID by) {
        UUID id = old.getUniqueId();
        if (log) {
            Location l = old.getLocation();
            plugin.getLogger().info("サーバーが落ちたあとに同じ村人が 2 人になっていたため、片方を消しました ("
                    + (old instanceof Villager v ? describe(v) : "ゾンビ村人 / " + l.getWorld().getName() + " "
                    + l.getBlockX() + "," + l.getBlockY() + "," + l.getBlockZ()) + ")");
        }
        old.remove();
        plugin.store().remove(id);
        plugin.store().takeZombie(id);
        plugin.store().link(id, by);
    }

    private void keepSurvivor(Villager villager) {
        if (!villager.isValid() || plugin.store().getPending(villager.getUniqueId()) == null) return;
        plugin.saveState(villager);   // 登録し直す。古い復活待ちもここで消える
        if (log) plugin.getLogger().info("復活待ちの村人が生きて残っていたため、復活を取りやめました (" + describe(villager) + ")");
    }

    /** 生きている村人を記録するとき: 復活待ちが残っていれば取り消す。 */
    void dropStalePending(Villager villager) {
        if (villager.isValid()) forgetPending(villager.getUniqueId());
    }

    private void forgetPending(UUID id) {
        if (plugin.store().getPending(id) == null) return;
        cancel(id);
        plugin.store().removePending(id);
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
                plugin.store().putReplaced(id, event.getTransformedEntity().getUniqueId());
                // 取引はもうゾンビ村人に写されているので、ここで sync して記録だけ新しくしない(治療後に古い取引が残ってしまう)
                plugin.trades().restoreCurrency(villager);
                plugin.store().putZombie(event.getTransformedEntity().getUniqueId(),
                        VillagerState.capture(villager, plugin.trades().pdcKeys()));
                if (log) plugin.getLogger().info("村人がゾンビ村人になりました(治療すると元の村人に戻ります)");
                // ゾンビ村人の出現が他のプラグインに取り消されると、どちらもいなくなるので、村人として復活させる
                Entity zombie = event.getTransformedEntity();
                boolean byPlayer = findPlayerKiller(villager) != null;
                Place place = placeFor(villager, "INFECTION");   // 次の tick には、ベッドと職業ブロックの記憶が消えている
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (zombie.isValid() || plugin.store().takeZombie(zombie.getUniqueId()) == null) return;
                    plugin.store().removeReplaced(id);
                    plugin.store().unlink(id);   // 復活待ちは元の UUID で持つので、いないゾンビ村人へたどらせない
                    // 復活の対象かどうかは、登録を外す前に確かめてある
                    if (enabled && !byPlayer && !villager.isValid()) enqueue(id, villager, place);
                });
            }
            // 魔女の出現が他のプラグインに取り消されると、どちらもいなくなるので、村人として復活させる
            if ("LIGHTNING".equals(reason) && event.getTransformedEntity() != null && enabled && isEligible(villager)) {
                Entity witch = event.getTransformedEntity();
                justAppeared.add(witch.getUniqueId());
                Place place = placeFor(villager, "LIGHTNING");
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (!justAppeared.remove(witch.getUniqueId()) || witch.isValid() || villager.isValid()) return;
                    enqueue(id, villager, place);
                });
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
        if (plugin.store().wasCured(zombie.getUniqueId())) plugin.store().uncureZombie(zombie.getUniqueId());
        VillagerState saved = plugin.store().cureZombie(zombie.getUniqueId());
        if (!(transformed instanceof Villager cured)) return;
        justAppeared.add(cured.getUniqueId());
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            boolean died = !justAppeared.remove(cured.getUniqueId());
            if (!cured.isValid()) {
                if (!died) respawnCured(zombie, cured, saved);
                return;
            }
            if (saved != null) saved.applyPdcTo(cured);
            plugin.store().link(zombie.getUniqueId(), cured.getUniqueId());
            plugin.store().putReplaced(zombie.getUniqueId(), cured.getUniqueId());
            if (saved != null || TradeManager.isEmployed(cured)) {
                plugin.saveState(cured);
                if (log) plugin.getLogger().info("ゾンビ村人が治療され、村人として登録し直しました");
            }
        });
    }

    /** 治療で戻った村人の出現が、他のプラグインに取り消されたとき: ゾンビ村人ももういないので、復活待ちにする。 */
    private void respawnCured(ZombieVillager zombie, Villager cured, VillagerState saved) {
        if (zombie.isValid() || (saved == null && !TradeManager.isEmployed(cured))) return;
        if (!enabled) {
            plugin.getLogger().warning("治療された村人の出現が他のプラグインに取り消されました(respawn.enabled が false なので復活しません)");
            return;
        }
        plugin.getLogger().warning("治療された村人の出現が他のプラグインに取り消されたため、復活待ちにしました");
        if (saved != null) saved.applyPdcTo(cured);
        enqueue(zombie.getUniqueId(), cured, placeFor(cured, "CURED"));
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
        enqueue(id, villager, placeFor(villager, cause));
    }

    /** 復活させる場所と、そこが使えないときに順に試す場所 */
    private record Place(Location where, List<VillagerStore.Loc> others) {
    }

    private Place placeFor(Villager v, String cause) {
        Location where = chooseLocation(v, cause);
        return new Place(where, where == null ? List.of() : otherLocations(v, cause, where));
    }

    /** villager の今の状態を、id の復活待ちとして予約する。 */
    private void enqueue(UUID id, Villager villager, Place place) {
        Location where = place.where;
        if (where == null || where.getWorld() == null) {
            plugin.getLogger().warning("村人のリスポーン位置が見つかりませんでした: " + id);
            return;
        }
        plugin.trades().restoreCurrency(villager);   // 取引中に死んだ場合、そのプレイヤー向けの値段を残さない
        plugin.trades().sync(villager);
        VillagerState state = VillagerState.capture(villager, plugin.trades().pdcKeys());
        long dueAt = System.currentTimeMillis() + delayTicks * 50L;
        plugin.store().addPending(id, new VillagerStore.Pending(state, where.getWorld().getName(),
                where.getX(), where.getY(), where.getZ(), where.getYaw(), dueAt,
                VillagerStore.Loc.of(villager.getLocation()), place.others));
        originals.put(id, villager);
        tasks.put(id, plugin.getServer().getScheduler().runTaskLater(plugin, () -> respawnWhenLoaded(id), delayTicks));
    }

    /** 復活の時間が来たとき。待っている間に復活位置のチャンクが読み込まれなくなっていたら、読み込んでから復活させる。 */
    private void respawnWhenLoaded(UUID id) {
        VillagerStore.Pending p = plugin.store().getPending(id);
        World world = p == null ? null : plugin.getServer().getWorld(p.world);
        if (world == null || new ChunkPos(world, (int) Math.floor(p.x) >> 4, (int) Math.floor(p.z) >> 4).ready()) respawn(id);
        else respawnAfterRestart(id);
    }

    /** 起動時: ファイルに残っている復活待ちを予約し直す。 */
    void resumePending() {
        long now = System.currentTimeMillis();
        int count = 0;
        // 起動のときにもう読み込まれていた村人・ゾンビ村人
        for (World w : plugin.getServer().getWorlds()) {
            for (Entity e : w.getEntitiesByClasses(Villager.class, ZombieVillager.class)) if (mayBeStale(e)) reconcile(e);
        }
        for (Map.Entry<UUID, VillagerStore.Pending> e : plugin.store().pendingView().entrySet()) {
            UUID id = e.getKey();
            if (tasks.containsKey(id)) continue;
            if (plugin.getServer().getEntity(id) instanceof Villager survivor && survivor.isValid()) {
                keepSurvivor(survivor);
                continue;
            }
            World world = plugin.getServer().getWorld(e.getValue().world);
            if (world != null) plugin.store().addFallback(id, VillagerStore.Loc.of(spawnOf(world)));
            long wait = Math.max(1L, (e.getValue().dueAt - now) / 50L);
            tasks.put(id, plugin.getServer().getScheduler().runTaskLater(plugin, () -> respawnAfterRestart(id), wait));
            count++;
        }
        if (count > 0) plugin.getLogger().info("前回から持ち越した復活待ち " + count + " 体を予約しました");
    }

    /**
     * 再起動をまたいだ復活。サーバーが落ちて、死んだ場所のチャンクが保存されていなかったときは、元の村人が生きたまま
     * 残っていることがある。死んだ場所の周りと復活位置のチャンクを読み込んで確かめてから復活させる(2 人に増えないように)。
     */
    private void respawnAfterRestart(UUID id) {
        tasks.remove(id);
        VillagerStore.Pending p = plugin.store().getPending(id);
        if (p == null) return;
        Set<ChunkPos> chunks = new LinkedHashSet<>();
        addChunks(chunks, p.world, p.x, p.z, 0);
        if (p.diedAt != null) addChunks(chunks, p.diedAt.world(), p.diedAt.x(), p.diedAt.z(), CHECK_RADIUS);
        checking.put(id, chunks);
        for (ChunkPos c : chunks) {
            // サーバーを止めないよう非同期で読み込み、確かめ終わるまで読み込んだままにする
            c.world.getChunkAtAsync(c.x, c.z).thenAccept(chunk -> {
                if (checking.get(id) == chunks) c.world.addPluginChunkTicket(c.x, c.z, plugin);
            });
        }
        waitForEntities(id, chunks, CHECK_TRIES);
    }

    private void waitForEntities(UUID id, Set<ChunkPos> chunks, int triesLeft) {
        boolean ready = chunks.stream().allMatch(ChunkPos::ready);
        if (!ready && triesLeft > 0) {
            tasks.put(id, plugin.getServer().getScheduler().runTaskLater(plugin,
                    () -> waitForEntities(id, chunks, triesLeft - 1), CHECK_INTERVAL));
            return;
        }
        try {
            if (ready) respawn(id);
            else retryLater(id, "死んだ場所のチャンクを読み込めないため、元の村人が残っていないか確かめられません");
        } finally {
            releaseChunks(id);
        }
    }

    /** 確かめるために読み込んだチャンクを手放す(ほかの村人の確認で使っているものは残す)。 */
    private void releaseChunks(UUID id) {
        Set<ChunkPos> chunks = checking.remove(id);
        if (chunks == null) return;
        Set<ChunkPos> inUse = new HashSet<>();
        for (Set<ChunkPos> other : checking.values()) inUse.addAll(other);
        for (ChunkPos c : chunks) if (!inUse.contains(c)) c.world.removePluginChunkTicket(c.x, c.z, plugin);
    }

    private void addChunks(Set<ChunkPos> out, String worldName, double x, double z, int radius) {
        World world = plugin.getServer().getWorld(worldName);
        if (world == null) return;   // ワールドが無いときは respawn で扱う
        int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) out.add(new ChunkPos(world, cx + dx, cz + dz));
        }
    }

    private record ChunkPos(World world, int x, int z) {
        /** チャンクと、その中のエンティティが読み込まれているか */
        boolean ready() {
            return world.isChunkLoaded(x, z) && world.getChunkAt(x, z).isEntitiesLoaded();
        }
    }

    /** 今は復活できないとき: 復活待ちのまま残し、間隔を延ばしながらやり直す(1 分から、最長 30 分おき)。 */
    private void retryLater(UUID id, String why) {
        int n = retries.merge(id, 1, Integer::sum);
        long minutes = Math.min(MAX_RETRY_MINUTES, 1L << Math.min(5, n - 1));
        if (n == 1) plugin.getLogger().warning(why + "(復活待ちのまま残し、あとでやり直します)");
        tasks.put(id, plugin.getServer().getScheduler().runTaskLater(plugin, () -> respawnAfterRestart(id), minutes * 60L * 20L));
    }

    /** 復活できずに、やり直しを待っている村人か */
    boolean isBlocked(UUID id) {
        return retries.containsKey(id);
    }

    /** この場所では復活できないとき: 次の候補の場所をすぐ試す。すべて試し終わったら、時間をおいてやり直す。 */
    private void tryNextLocation(UUID id, VillagerStore.Pending p, String why) {
        plugin.store().nextLocation(id);
        int tried = triedLocations.merge(id, 1, Integer::sum);
        if (tried <= p.others.size()) {
            tasks.put(id, plugin.getServer().getScheduler().runTaskLater(plugin, () -> respawnAfterRestart(id), CHECK_INTERVAL));
            return;
        }
        triedLocations.remove(id);
        retryLater(id, why);
    }

    private void respawn(UUID id) {
        tasks.remove(id);
        Villager original = originals.remove(id);
        VillagerStore.Pending p = plugin.store().getPending(id);
        if (p == null) return;

        World world = plugin.getServer().getWorld(p.world);
        if (world == null) {
            // しばらく待ってもワールドが戻らなければ、メインのワールドの初期スポーン地点も候補にする
            if (retries.getOrDefault(id, 0) >= WORLD_RETRIES) {
                plugin.store().addFallback(id, VillagerStore.Loc.of(plugin.getServer().getWorlds().get(0).getSpawnLocation()));
                p = plugin.store().getPending(id);
            }
            tryNextLocation(id, p, "ワールド " + p.world + " が見つからないため、村人を復活できません");
            return;
        }
        Location loc = new Location(world, p.x, p.y, p.z, p.yaw, 0f);
        // 再起動の直後など近くにプレイヤーがいないと、チャンクが読み込まれておらず出現に失敗するので、先に読み込む
        world.getChunkAt(loc);

        // 念のため: 元の村人がまだ生きているなら何もしない(死亡が取り消された場合など)
        Entity alive = original != null ? original : plugin.getServer().getEntity(id);
        if (alive != null && alive.isValid()) {
            plugin.store().removePending(id);
            retries.remove(id);
            triedLocations.remove(id);
            // 復活待ちにしたときに登録を外しているので、生きている村人を登録し直す
            if (alive instanceof Villager still) plugin.saveState(still);
            return;
        }
        // 待っている間に、ブロックで埋まるなどして危険な場所になっていないか。初期スポーン地点が使えなければ、その近くを探す
        if (isWorldSpawn(loc)) {
            Location near = safeNear(loc);
            if (near != null) loc = near;
        }
        if (!isSafe(loc)) {
            tryNextLocation(id, p, "復活できる安全な場所がないため、村人を復活できません");
            return;
        }
        VillagerState state = p.state;
        Villager v = world.spawn(loc, Villager.class, false, nv -> state.applyTo(nv, keepProfession));
        if (v == null || !v.isValid()) {
            // 他プラグインが出現を取り消した場合(村人の出現禁止設定など)
            if (v != null) v.remove();
            tryNextLocation(id, p, "村人のリスポーンが他のプラグインにより取り消されました ("
                    + world.getName() + " " + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + ")");
            return;
        }
        // 新しい UUID で登録し直す
        plugin.saveState(v);
        plugin.store().link(id, v.getUniqueId());
        plugin.store().putReplaced(id, v.getUniqueId());
        plugin.store().removePending(id);
        plugin.getServer().getScheduler().runTask(plugin, () -> removeDuplicates(v.getUniqueId()));
        retries.remove(id);
        triedLocations.remove(id);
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

    /** 予約とやり直しをやめる(ファイルの復活待ちは残る)。 */
    void cancel(UUID id) {
        BukkitTask t = tasks.remove(id);
        if (t != null) t.cancel();
        originals.remove(id);
        retries.remove(id);
        triedLocations.remove(id);
        releaseChunks(id);
    }

    /** 停止時: 予約だけ止める。復活待ちはファイルに残る。 */
    void cancelTasks() {
        for (BukkitTask t : tasks.values()) t.cancel();
        tasks.clear();
        originals.clear();
        for (UUID id : new ArrayList<>(checking.keySet())) releaseChunks(id);
    }

    /**
     * 復活位置を locations の順に探す。死因が unsafe-death-causes に入っていれば死んだ場所は使わない。
     * どの候補も、窒息・溶岩などの危険がない場所(isSafe)だけを採用する。
     */
    private Location chooseLocation(Villager v, String cause) {
        World world = v.getWorld();
        for (String kind : locationOrder) {
            Location loc = candidate(v, cause, kind);
            if (loc != null && isSafe(loc)) return loc;
        }
        // どこも安全でなければ、最後の手段としてワールドの初期スポーン地点
        return world != null ? spawnOf(world) : null;
    }

    private Location candidate(Villager v, String cause, String kind) {
        return switch (kind) {
            case "death" -> unsafeCauses.contains(cause) ? null : v.getLocation().clone();
            case "bed" -> {
                Location bed = v.getMemory(MemoryKey.HOME);
                yield bed != null && bed.getWorld() != null ? bed.clone().add(0.5, 0.6, 0.5) : null;
            }
            case "job_site" -> {
                Location job = v.getMemory(MemoryKey.JOB_SITE);
                yield job != null && job.getWorld() != null ? job.clone().add(0.5, 1.0, 0.5) : null;
            }
            case "world_spawn" -> spawnOf(v.getWorld());
            default -> null;
        };
    }

    /** chosen に復活できなかったときに試す場所(locations の順。最後は必ず初期スポーン地点)。安全かどうかは試すときに調べる。 */
    private List<VillagerStore.Loc> otherLocations(Villager v, String cause, Location chosen) {
        List<Location> found = new ArrayList<>();
        for (String kind : locationOrder) found.add(candidate(v, cause, kind));
        found.add(spawnOf(v.getWorld()));
        List<VillagerStore.Loc> out = new ArrayList<>();
        Set<VillagerStore.Loc> seen = new HashSet<>();
        seen.add(VillagerStore.Loc.of(chosen));
        for (Location l : found) {
            VillagerStore.Loc loc = VillagerStore.Loc.of(l);
            if (loc != null && seen.add(loc)) out.add(loc);
        }
        return out;
    }

    /** 初期スポーン地点。ネザーとエンドの初期スポーン地点は岩や溶岩の中・奈落の上のことがあるので、メインのワールドのものを使う。 */
    private Location spawnOf(World world) {
        return (hasSafeSpawn(world) ? world : plugin.getServer().getWorlds().get(0)).getSpawnLocation().clone();
    }

    private static boolean hasSafeSpawn(World world) {
        return world.getEnvironment() != World.Environment.NETHER && world.getEnvironment() != World.Environment.THE_END;
    }

    private static boolean isWorldSpawn(Location loc) {
        if (!hasSafeSpawn(loc.getWorld())) return false;
        Location spawn = loc.getWorld().getSpawnLocation();
        return spawn.getBlockX() == loc.getBlockX() && spawn.getBlockY() == loc.getBlockY() && spawn.getBlockZ() == loc.getBlockZ();
    }

    /** 初期スポーン地点(ブロックの中央)。そこが埋まっているなどで使えなければ、近くの立てる場所。無ければ null */
    private static Location safeNear(Location spawn) {
        World w = spawn.getWorld();
        Location center = new Location(w, spawn.getBlockX() + 0.5, spawn.getY(), spawn.getBlockZ() + 0.5, spawn.getYaw(), 0f);
        if (isSafe(center)) return center;
        for (int d = 1; d <= SPAWN_SEARCH; d++) {   // 近い順
            for (int dx = -d; dx <= d; dx++) {
                for (int dz = -d; dz <= d; dz++) {
                    int x = spawn.getBlockX() + dx, z = spawn.getBlockZ() + dz;
                    if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
                    boolean edge = Math.max(Math.abs(dx), Math.abs(dz)) == d;
                    for (int dy = -d; dy <= d; dy += edge ? 1 : 2 * d) {
                        int y = spawn.getBlockY() + dy;
                        if (y <= w.getMinHeight()) continue;
                        Location at = new Location(w, x + 0.5, y, z + 0.5, spawn.getYaw(), 0f);
                        if (isSafe(at) && w.getBlockAt(x, y - 1, z).getType().isSolid()) return at;
                    }
                }
            }
        }
        return null;
    }

    /** 死因の名前。襲撃者に倒された場合は "RAID" とする(unsafe-death-causes で使える)。 */
    private static String causeName(Villager v) {
        EntityDamageEvent last = v.getLastDamageCause();
        if (last instanceof EntityDamageByEntityEvent byEntity && isRaidDamage(byEntity.getDamager())) return "RAID";
        if (last == null || last.getCause() == null) return "UNKNOWN";
        return last.getCause().name();
    }

    /** 足元から頭までの位置が、埋まる・燃える・傷つくブロックでなく、ワールドの高さと境界の範囲内か。 */
    static boolean isSafe(Location loc) {
        World w = loc.getWorld();
        if (w == null) return false;
        int y = loc.getBlockY();
        if (y < w.getMinHeight() || y + 1 >= w.getMaxHeight()) return false;
        Block feet = loc.getBlock();
        // ソウルサンドと泥は高さが 1 ブロックに少し足りず、上に立つと足がそのブロックの中にあることになる
        if ((feet.getType() == Material.SOUL_SAND || feet.getType() == Material.MUD) && loc.getY() - y >= 0.8) {
            feet = feet.getRelative(BlockFace.UP);
        }
        // ベッドの上のように足の高さが半端だと、頭は 2 つ上のブロックに入る
        int top = (int) Math.floor(loc.getY() + VILLAGER_HEIGHT);
        for (int by = feet.getY(); by <= Math.max(top, feet.getY() + 1); by++) {
            if (!isClear(w.getBlockAt(feet.getX(), by, feet.getZ()))) return false;
        }
        return feet.getRelative(BlockFace.DOWN).getType() != Material.MAGMA_BLOCK
                && w.getWorldBorder().isInside(loc);
    }

    private static boolean isClear(Block b) {
        Material m = b.getType();
        if (m.isOccluding()) return false;   // 石などの不透明な完全ブロックの中だと窒息する
        String name = m.name();
        if (FULL_BLOCKS.contains(name) || name.endsWith("GLASS") || name.endsWith("_LEAVES") || name.endsWith("_GRATE")) return false;
        return switch (m) {
            case LAVA, FIRE, SOUL_FIRE, POWDER_SNOW, CAMPFIRE, SOUL_CAMPFIRE, CACTUS, SWEET_BERRY_BUSH, WITHER_ROSE -> false;
            default -> true;
        };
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
            Entity by = byEntity.getDamager();
            if (by instanceof LivingEntity || by instanceof Projectile || by instanceof EvokerFangs
                    || (by instanceof AreaEffectCloud cloud && cloud.getSource() instanceof LivingEntity)) {
                return null;   // 襲撃者・ゾンビなどモブの攻撃(エヴォーカーの牙・残留ポーションも)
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
        if (damager instanceof EvokerFangs fangs && fangs.getOwner() instanceof Player p) return p;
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
