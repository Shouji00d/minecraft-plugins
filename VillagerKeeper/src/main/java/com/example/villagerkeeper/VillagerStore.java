package com.example.villagerkeeper;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Villager;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

/**
 * plugins/VillagerKeeper/villagers.yml に、登録済みの村人と復活待ちの村人を保存する。
 *
 * - 登録: 就職した時点で「確定」させ、状態を保存する。以後、引き直し・レベルアップ・在庫補充のたびに更新する
 * - 復活待ち: 死亡時の状態と復活位置。サーバーが落ちても、次の起動時に復活させる
 */
final class VillagerStore {

    static final class Pending {
        final VillagerState state;
        final String world;
        final double x, y, z;
        final float yaw;
        final long dueAt;
        /** 死んだ場所(再起動のあと、元の村人が残っていないかを確かめる)。1.17.1 以前の記録には無いので null */
        final Loc diedAt;
        /** ここに復活できないときに順に試す、ほかの場所 */
        final List<Loc> others;

        Pending(VillagerState state, String world, double x, double y, double z, float yaw, long dueAt, Loc diedAt,
                List<Loc> others) {
            this.diedAt = diedAt;
            this.others = List.copyOf(others);
            this.state = state;
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.dueAt = dueAt;
        }
    }

    /** 復活位置を次の候補に替える(今の位置は最後に回す)。ほかの候補が無ければそのまま */
    void nextLocation(UUID id) {
        Pending p = pending.get(id);
        if (p == null || p.others.isEmpty()) return;
        Loc next = p.others.get(0);
        List<Loc> rest = new ArrayList<>(p.others.subList(1, p.others.size()));
        rest.add(new Loc(p.world, p.x, p.y, p.z, p.yaw));
        pending.put(id, new Pending(p.state, next.world(), next.x(), next.y(), next.z(), next.yaw(), p.dueAt, p.diedAt, rest));
        dirty = true;
    }

    /** 復活位置の最後の候補に loc を加える(もう候補にあれば何もしない)。古い版が書いた復活待ちには、最後の手段の場所が無いため */
    void addFallback(UUID id, Loc loc) {
        Pending p = pending.get(id);
        if (p == null || loc == null || p.others.contains(loc) || loc.equals(new Loc(p.world, p.x, p.y, p.z, p.yaw))) return;
        List<Loc> others = new ArrayList<>(p.others);
        others.add(loc);
        pending.put(id, new Pending(p.state, p.world, p.x, p.y, p.z, p.yaw, p.dueAt, p.diedAt, others));
        dirty = true;
    }

    /** 最後に確認した位置(バックアップからの復帰に使う) */
    record Loc(String world, double x, double y, double z, float yaw) {
        static Loc of(org.bukkit.Location l) {
            return l == null || l.getWorld() == null ? null
                    : new Loc(l.getWorld().getName(), l.getX(), l.getY(), l.getZ(), l.getYaw());
        }

        void save(ConfigurationSection s) {
            s.set("world", world);
            s.set("x", x);
            s.set("y", y);
            s.set("z", z);
            s.set("yaw", (double) yaw);
        }

        static Loc load(ConfigurationSection s) {
            if (s == null || s.getString("world") == null) return null;
            return new Loc(s.getString("world"), s.getDouble("x"), s.getDouble("y"), s.getDouble("z"), (float) s.getDouble("yaw"));
        }
    }

    /** 死亡の記録(バックアップの一覧で、なぜいなくなったかを表示する) */
    record Death(long at, String cause) {
    }

    record Cured(long at, VillagerState state) {
    }

    record Replaced(long at, UUID by) {
    }

    private static final long DEATH_RECORD_DAYS = 90L;
    private static final long CURED_RECORD_DAYS = 7L;

    private final VillagerKeeperPlugin plugin;
    private final File file;
    private final Map<UUID, Loc> locations = new HashMap<>();
    /** 復活・ゾンビ化・治療・復帰で UUID が変わったときの、古い UUID → 新しい UUID */
    private final Map<UUID, UUID> successors = new HashMap<>();
    private final Map<UUID, Death> deaths = new HashMap<>();
    private final Map<UUID, VillagerState> registered = new HashMap<>();
    private final Map<UUID, Long> updatedAt = new HashMap<>();
    private final Map<UUID, Pending> pending = new HashMap<>();
    /** ゾンビ村人になった村人(キーはゾンビ村人の UUID)。治療されたら元の登録を戻す */
    private final Map<UUID, VillagerState> zombies = new HashMap<>();
    /** 治療したゾンビ村人の UUID → 治療前の記録。治療の直後にサーバーが落ちてゾンビ村人に戻ったときに使う */
    private final Map<UUID, Cured> cured = new HashMap<>();
    /** 復活・ゾンビ化・治療で UUID が変わったときの、前の UUID → 次の UUID。落ちたあとに前の姿も残っていたら、片付けるのに使う */
    private final Map<UUID, Replaced> replaced = new HashMap<>();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "VillagerKeeper-save");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean dirty;
    /** 読めなかった villagers.yml の控えも作れなかった。元のファイルを上書きしない */
    private volatile boolean readOnly;
    /** まだ書き始めていない保存。続けて保存を頼まれたら、最新の内容 1 回分にまとめる */
    private final AtomicReference<Snapshot> queuedSave = new AtomicReference<>();
    private BukkitTask autosave;

    VillagerStore(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "villagers.yml");
    }

    // ------------------------------------------------------------------ lifecycle

    void load() {
        registered.clear();
        updatedAt.clear();
        pending.clear();
        zombies.clear();
        locations.clear();
        successors.clear();
        deaths.clear();
        cured.clear();
        replaced.clear();
        if (!file.exists()) return;
        YamlConfiguration y = new YamlConfiguration();
        try {
            y.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "villagers.yml を読み込めませんでした。中身を確認してください", ex);
            // 壊れたファイルを上書きしないよう、退避しておく
            try {
                Files.copy(file.toPath(), new File(file.getParentFile(), "villagers.broken-" + System.currentTimeMillis() + ".yml").toPath());
            } catch (IOException copyFailed) {
                readOnly = true;
                plugin.getLogger().log(Level.SEVERE, "villagers.yml の控えも作れませんでした。元のファイルを守るため、次に起動するまで"
                        + "村人の記録を保存しません。ディスクの空きとファイルの権限を確かめて、サーバーを再起動してください", copyFailed);
            }
            return;
        }
        ConfigurationSection reg = y.getConfigurationSection("villagers");
        if (reg != null) {
            for (String k : reg.getKeys(false)) {
                UUID id = uuid(k);
                ConfigurationSection s = reg.getConfigurationSection(k);
                if (id == null || s == null) continue;
                registered.put(id, VillagerState.load(s));
                updatedAt.put(id, s.getLong("updated", 0L));
                Loc loc = Loc.load(s.getConfigurationSection("location"));
                if (loc != null) locations.put(id, loc);
            }
        }
        ConfigurationSection pend = y.getConfigurationSection("pending");
        if (pend != null) {
            for (String k : pend.getKeys(false)) {
                UUID id = uuid(k);
                ConfigurationSection s = pend.getConfigurationSection(k);
                if (id == null || s == null) continue;
                ConfigurationSection st = s.getConfigurationSection("state");
                if (st == null) continue;
                List<Loc> others = new ArrayList<>();
                ConfigurationSection os = s.getConfigurationSection("others");
                for (int i = 0; os != null && os.isConfigurationSection(Integer.toString(i)); i++) {
                    Loc o = Loc.load(os.getConfigurationSection(Integer.toString(i)));
                    if (o != null) others.add(o);
                }
                pending.put(id, new Pending(VillagerState.load(st), s.getString("world"),
                        s.getDouble("x"), s.getDouble("y"), s.getDouble("z"),
                        (float) s.getDouble("yaw"), s.getLong("due-at"),
                        Loc.load(s.getConfigurationSection("died-at")), others));
            }
        }
        ConfigurationSection zs = y.getConfigurationSection("zombies");
        if (zs != null) {
            for (String k : zs.getKeys(false)) {
                UUID id = uuid(k);
                ConfigurationSection s = zs.getConfigurationSection(k);
                if (id != null && s != null) zombies.put(id, VillagerState.load(s));
            }
        }
        ConfigurationSection cs = y.getConfigurationSection("cured");
        if (cs != null) {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(CURED_RECORD_DAYS);
            for (String k : cs.getKeys(false)) {
                UUID id = uuid(k);
                ConfigurationSection s = cs.getConfigurationSection(k);
                if (id == null || s == null || s.getLong("at") < cutoff) continue;
                cured.put(id, new Cured(s.getLong("at"), VillagerState.load(s)));
            }
        }
        ConfigurationSection rs = y.getConfigurationSection("replaced");
        if (rs != null) {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(DEATH_RECORD_DAYS);
            for (String k : rs.getKeys(false)) {
                UUID id = uuid(k), by = uuid(rs.getString(k + ".by", ""));
                long at = rs.getLong(k + ".at");
                if (id != null && by != null && at >= cutoff) replaced.put(id, new Replaced(at, by));
            }
        }
        ConfigurationSection succ = y.getConfigurationSection("successors");
        if (succ != null) {
            for (String k : succ.getKeys(false)) {
                UUID from = uuid(k), to = uuid(succ.getString(k, ""));
                if (from != null && to != null) successors.put(from, to);
            }
        }
        ConfigurationSection ds = y.getConfigurationSection("deaths");
        if (ds != null) {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(DEATH_RECORD_DAYS);
            for (String k : ds.getKeys(false)) {
                UUID id = uuid(k);
                ConfigurationSection s = ds.getConfigurationSection(k);
                if (id == null || s == null || s.getLong("at") < cutoff) continue;
                deaths.put(id, new Death(s.getLong("at"), s.getString("cause", "?")));
            }
        }
        plugin.getLogger().info("登録済みの村人 " + registered.size() + " 体、復活待ち " + pending.size()
                + " 体、ゾンビ化中 " + zombies.size() + " 体を読み込みました");
    }

    void startAutosave(long intervalSeconds) {
        if (autosave != null) autosave.cancel();
        long ticks = Math.max(20L, intervalSeconds * 20L);
        autosave = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            if (dirty) saveAsync();
        }, ticks, ticks);
    }

    /** サーバー停止時: 書き込みスレッドを止めてから、同期で最終保存する。 */
    void close() {
        if (autosave != null) autosave.cancel();
        writer.shutdown();
        try {
            writer.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        write(serialize(new Snapshot()));
    }

    // ------------------------------------------------------------------ registry

    boolean isRegistered(UUID id) {
        return registered.containsKey(id);
    }

    int registeredCount() {
        return registered.size();
    }

    /** 状態を記録(未登録なら登録)する。 */
    void put(Villager v, VillagerState state) {
        registered.put(v.getUniqueId(), state);
        updatedAt.put(v.getUniqueId(), System.currentTimeMillis());
        Loc loc = Loc.of(v.getLocation());
        if (loc != null) locations.put(v.getUniqueId(), loc);
        dirty = true;
    }

    void remove(UUID id) {
        if (registered.remove(id) != null) {
            updatedAt.remove(id);
            locations.remove(id);
            dirty = true;
        }
    }

    Map<UUID, VillagerState> registeredView() {
        return new HashMap<>(registered);
    }

    Loc locationOf(UUID id) {
        return locations.get(id);
    }

    Map<UUID, VillagerState> zombiesView() {
        return new HashMap<>(zombies);
    }

    boolean isZombie(UUID id) {
        return zombies.containsKey(id);
    }

    // ------------------------------------------------------------------ history

    /** UUID が変わった(復活・ゾンビ化・治療・復帰)ことを記録する。 */
    void link(UUID from, UUID to) {
        if (from == null || to == null || from.equals(to)) return;
        successors.put(from, to);
        dirty = true;
    }

    /** link の取り消し(新しい UUID の村人・ゾンビ村人が、結局いなかったとき)。 */
    void unlink(UUID from) {
        if (successors.remove(from) != null) dirty = true;
    }

    /** 古い UUID から、今のその村人の UUID をたどる。 */
    UUID resolve(UUID id) {
        UUID cur = id;
        for (int i = 0; i < 1000; i++) {
            UUID next = successors.get(cur);
            if (next == null) return cur;
            cur = next;
        }
        return cur;
    }

    /** id から今の UUID までの、すべての UUID(古い順。id 自身も含む) */
    List<UUID> chain(UUID id) {
        List<UUID> out = new ArrayList<>();
        for (UUID cur = id; cur != null && out.size() < 1000; cur = successors.get(cur)) out.add(cur);
        return out;
    }

    /** 残しているバックアップに出てくる村人(roots)のたどり道だけを残し、それ以外の記録を消す。 */
    void pruneHistory(java.util.Set<UUID> roots) {
        java.util.Set<UUID> keep = new java.util.HashSet<>();
        for (UUID r : roots) {
            UUID cur = r;
            for (int i = 0; i < 1000 && successors.containsKey(cur) && keep.add(cur); i++) cur = successors.get(cur);
        }
        if (successors.keySet().retainAll(keep)) dirty = true;
    }

    void recordDeath(UUID id, String cause) {
        deaths.put(id, new Death(System.currentTimeMillis(), cause));
        dirty = true;
    }

    Death deathOf(UUID id) {
        return deaths.get(id);
    }

    // ------------------------------------------------------------------ pending

    Map<UUID, Pending> pendingView() {
        return new HashMap<>(pending);
    }

    int pendingCount() {
        return pending.size();
    }

    Pending getPending(UUID id) {
        return pending.get(id);
    }

    /** 死亡した村人を復活待ちにする。登録は外し、すぐにファイルへ書く。 */
    void addPending(UUID id, Pending p) {
        pending.put(id, p);
        remove(id);
        saveAsync();
    }

    void removePending(UUID id) {
        if (pending.remove(id) != null) saveAsync();
    }

    // ------------------------------------------------------------------ zombies

    void putZombie(UUID zombieId, VillagerState state) {
        zombies.put(zombieId, state);
        saveAsync();
    }

    VillagerState takeZombie(UUID zombieId) {
        VillagerState s = zombies.remove(zombieId);
        if (s != null) saveAsync();
        return s;
    }

    /** 治療した: ゾンビ化中の記録から外し、しばらく控えておく。 */
    VillagerState cureZombie(UUID zombieId) {
        VillagerState s = zombies.remove(zombieId);
        if (s != null) {
            cured.put(zombieId, new Cured(System.currentTimeMillis(), s));
            saveAsync();
        }
        return s;
    }

    boolean wasCured(UUID zombieId) {
        return cured.containsKey(zombieId);
    }

    /** 治療したはずのゾンビ村人がまだいた: ゾンビ化中の記録に戻す。 */
    void uncureZombie(UUID zombieId) {
        Cured c = cured.remove(zombieId);
        if (c == null) return;
        zombies.put(zombieId, c.state());
        successors.remove(zombieId);
        saveAsync();
    }

    // ------------------------------------------------------------------ 姿が変わった村人

    /** old の代わりに by が現れた。 */
    void putReplaced(UUID old, UUID by) {
        replaced.put(old, new Replaced(System.currentTimeMillis(), by));
        dirty = true;
    }

    void removeReplaced(UUID old) {
        if (replaced.remove(old) != null) dirty = true;
    }

    /** old のあとの姿で、復活待ちになっているもの。無ければ null */
    UUID pendingAfter(UUID old) {
        Replaced r = replaced.get(old);
        for (int i = 0; r != null && i < 1000; i++) {
            if (pending.containsKey(r.by())) return r.by();
            r = replaced.get(r.by());
        }
        return null;
    }

    /** id とその後の UUID のうち、復活待ちになっているもの(新しいものを優先)。無ければ null */
    UUID pendingInChain(UUID id) {
        UUID found = null;
        for (UUID u : chain(id)) if (pending.containsKey(u)) found = u;
        return found;
    }

    /** old の次の姿として現れた、今の UUID。姿が変わっていなければ null */
    UUID replacementOf(UUID old) {
        UUID cur = null;
        Replaced r = replaced.get(old);
        for (int i = 0; r != null && i < 1000; i++) {
            cur = r.by();
            r = replaced.get(cur);
        }
        return cur;
    }

    /** 姿が変わって id になった村人の、前の UUID */
    List<UUID> replacedBy(UUID id) {
        List<UUID> out = new ArrayList<>();
        UUID cur = id;
        for (int i = 0; cur != null && i < 1000; i++) {
            UUID before = null;
            for (Map.Entry<UUID, Replaced> e : replaced.entrySet()) if (e.getValue().by().equals(cur)) before = e.getKey();
            if (before != null) out.add(before);
            cur = before;
        }
        return out;
    }

    int zombieCount() {
        return zombies.size();
    }

    // ------------------------------------------------------------------ io

    void saveAsync() {
        Snapshot now = new Snapshot();
        dirty = false;
        if (writer.isShutdown()) {
            write(serialize(now));
            return;
        }
        if (queuedSave.getAndSet(now) != null) return;
        writer.execute(() -> {
            try {
                write(serialize(queuedSave.getAndSet(null)));
            } catch (RuntimeException ex) {
                dirty = true;   // 次の自動保存でやり直す
                plugin.getLogger().log(Level.SEVERE, "villagers.yml を保存できませんでした", ex);
            }
        });
    }

    /**
     * 保存する内容の写し。YAML にする処理は村人が多いと重いので、メインスレッドでは表だけを写し、書き込みスレッドで文字にする。
     * 中の VillagerState・Pending などは、作ったあと書き換えない(更新は新しいものに置き換える)。
     */
    private final class Snapshot {
        final Map<UUID, VillagerState> registered = new HashMap<>(VillagerStore.this.registered);
        final Map<UUID, Long> updatedAt = new HashMap<>(VillagerStore.this.updatedAt);
        final Map<UUID, Loc> locations = new HashMap<>(VillagerStore.this.locations);
        final Map<UUID, Pending> pending = new HashMap<>(VillagerStore.this.pending);
        final Map<UUID, VillagerState> zombies = new HashMap<>(VillagerStore.this.zombies);
        final Map<UUID, UUID> successors = new HashMap<>(VillagerStore.this.successors);
        final Map<UUID, Death> deaths = new HashMap<>(VillagerStore.this.deaths);
        final Map<UUID, Cured> cured = new HashMap<>(VillagerStore.this.cured);
        final Map<UUID, Replaced> replaced = new HashMap<>(VillagerStore.this.replaced);
    }

    private static String serialize(Snapshot data) {
        YamlConfiguration y = new YamlConfiguration();
        ConfigurationSection reg = y.createSection("villagers");
        for (Map.Entry<UUID, VillagerState> e : data.registered.entrySet()) {
            ConfigurationSection s = reg.createSection(e.getKey().toString());
            s.set("updated", data.updatedAt.getOrDefault(e.getKey(), 0L));
            Loc loc = data.locations.get(e.getKey());
            if (loc != null) loc.save(s.createSection("location"));
            e.getValue().save(s);
        }
        ConfigurationSection pend = y.createSection("pending");
        for (Map.Entry<UUID, Pending> e : data.pending.entrySet()) {
            Pending p = e.getValue();
            ConfigurationSection s = pend.createSection(e.getKey().toString());
            s.set("world", p.world);
            s.set("x", p.x);
            s.set("y", p.y);
            s.set("z", p.z);
            s.set("yaw", (double) p.yaw);
            s.set("due-at", p.dueAt);
            if (p.diedAt != null) p.diedAt.save(s.createSection("died-at"));
            for (int i = 0; i < p.others.size(); i++) p.others.get(i).save(s.createSection("others." + i));
            p.state.save(s.createSection("state"));
        }
        ConfigurationSection zs = y.createSection("zombies");
        for (Map.Entry<UUID, VillagerState> e : data.zombies.entrySet()) {
            e.getValue().save(zs.createSection(e.getKey().toString()));
        }
        ConfigurationSection cs = y.createSection("cured");
        for (Map.Entry<UUID, Cured> e : data.cured.entrySet()) {
            ConfigurationSection s = cs.createSection(e.getKey().toString());
            s.set("at", e.getValue().at());
            e.getValue().state().save(s);
        }
        ConfigurationSection rs = y.createSection("replaced");
        for (Map.Entry<UUID, Replaced> e : data.replaced.entrySet()) {
            ConfigurationSection s = rs.createSection(e.getKey().toString());
            s.set("at", e.getValue().at());
            s.set("by", e.getValue().by().toString());
        }
        ConfigurationSection succ = y.createSection("successors");
        for (Map.Entry<UUID, UUID> e : data.successors.entrySet()) succ.set(e.getKey().toString(), e.getValue().toString());
        ConfigurationSection ds = y.createSection("deaths");
        for (Map.Entry<UUID, Death> e : data.deaths.entrySet()) {
            ConfigurationSection s = ds.createSection(e.getKey().toString());
            s.set("at", e.getValue().at());
            s.set("cause", e.getValue().cause());
        }
        return y.saveToString();
    }

    private synchronized void write(String data) {
        if (readOnly) return;
        try {
            File dir = file.getParentFile();
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("フォルダを作れません: " + dir);
            File tmp = new File(dir, "villagers.yml.tmp");
            Files.writeString(tmp.toPath(), data, StandardCharsets.UTF_8);
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            dirty = true;   // 次の自動保存でやり直す
            plugin.getLogger().log(Level.SEVERE, "villagers.yml を保存できませんでした", ex);
        }
    }

    static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
