package com.example.villagerkeeper;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Villager;
import org.bukkit.entity.ZombieVillager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.EntitiesUnloadEvent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 不慮の事故に備えて、レベル min-level 以上の村人の状態と位置を plugins/VillagerKeeper/backups/ に保存する。
 * サーバーの起動時(と /vk backup now)に 1 世代ずつ作り、管理者が /vk backup restore で 1 体ずつ戻せる。
 */
final class BackupManager implements Listener {

    /** バックアップの 1 体分 */
    static final class Entry {
        final int index;
        final UUID uuid;
        final String kind;            // registered / pending / zombie
        final VillagerStore.Loc loc;  // 無いこともある(ゾンビ化中・古い villagers.yml から読んだ村人)
        final VillagerState state;

        Entry(int index, UUID uuid, String kind, VillagerStore.Loc loc, VillagerState state) {
            this.index = index;
            this.uuid = uuid;
            this.kind = kind;
            this.loc = loc;
            this.state = state;
        }
    }

    static final class Backup {
        final File file;
        final long created;
        final String reason;
        final List<Entry> entries;

        Backup(File file, long created, String reason, List<Entry> entries) {
            this.file = file;
            this.created = created;
            this.reason = reason;
            this.entries = entries;
        }
    }

    enum Status {
        ALIVE("生きている", false),
        ZOMBIE("ゾンビ化中", false),
        PENDING("自動で復活する予定", false),
        BLOCKED("復活できずにいる(ほかのプラグインに止められたか、場所が使えない)", true),
        UNLOADED("登録あり(チャンクが読み込まれていないため未確認)", false),
        MISSING("見当たらない(登録はあるが、読み込まれた場所にいない)", true),
        DEAD("いない", true);

        final String label;
        final boolean restorable;

        Status(String label, boolean restorable) {
            this.label = label;
            this.restorable = restorable;
        }
    }

    private static final Pattern UUID_LINE = Pattern.compile("^\\s*uuid:\\s*'?([0-9a-fA-F-]{36})'?\\s*$", Pattern.MULTILINE);
    private static final String PREFIX = "villagers-";

    private final VillagerKeeperPlugin plugin;
    private final File dir;
    private boolean onStartup;
    private int minLevel;
    private int keep;
    private boolean refreshOnUnload;

    private Backup cached;

    BackupManager(VillagerKeeperPlugin plugin) {
        this.plugin = plugin;
        this.dir = new File(plugin.getDataFolder(), "backups");
    }

    void load() {
        var c = plugin.getConfig();
        onStartup = c.getBoolean("backup.on-startup", true);
        minLevel = Math.max(1, Math.min(5, c.getInt("backup.min-level", 2)));
        keep = Math.max(1, c.getInt("backup.keep", 14));
        refreshOnUnload = c.getBoolean("backup.refresh-on-unload", true);
    }

    int minLevel() {
        return minLevel;
    }

    String describe() {
        List<File> files = files();
        return "Lv" + minLevel + " 以上 / 起動時 " + (onStartup ? "保存する" : "保存しない") + " / 残す世代 " + keep
                + " / 今ある世代 " + files.size()
                + (files.isEmpty() ? "" : "(最新 " + files.get(0).getName() + ")");
    }

    void backupOnStartup() {
        if (onStartup) create("起動時");
    }

    // ------------------------------------------------------------------ 位置の更新

    /** チャンクが読み込まれなくなるとき、登録済みの村人の最新の状態と位置を記録する(バックアップの位置を新しくするため)。 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (!refreshOnUnload) return;
        // このイベントの時点では、村人はもうワールドから外れていて isValid() は false になる。死んでいないことだけ確かめる
        for (Entity e : event.getEntities()) {
            if (e instanceof Villager v && !v.isDead() && plugin.store().isRegistered(v.getUniqueId())
                    && !plugin.npcs().isExternalNpc(v)) {
                plugin.saveState(v);
            }
        }
    }

    // ------------------------------------------------------------------ 作成

    /** バックアップを 1 世代作る。作ったファイル(対象が 0 体でも作る)を返す。失敗したら null。 */
    File create(String reason) {
        plugin.saveLoadedVillagers(false);
        VillagerStore store = plugin.store();
        List<Entry> list = new ArrayList<>();
        for (Map.Entry<UUID, VillagerState> e : store.registeredView().entrySet()) {
            if (e.getValue().level < minLevel) continue;
            list.add(new Entry(0, e.getKey(), "registered", store.locationOf(e.getKey()), e.getValue()));
        }
        for (Map.Entry<UUID, VillagerStore.Pending> e : store.pendingView().entrySet()) {
            VillagerStore.Pending p = e.getValue();
            if (p.state.level < minLevel) continue;
            list.add(new Entry(0, e.getKey(), "pending", new VillagerStore.Loc(p.world, p.x, p.y, p.z, p.yaw), p.state));
        }
        for (Map.Entry<UUID, VillagerState> e : store.zombiesView().entrySet()) {
            if (e.getValue().level < minLevel) continue;
            list.add(new Entry(0, e.getKey(), "zombie", null, e.getValue()));
        }
        // 番号が場所の順になるよう、ワールド → x → z で並べる
        list.sort(Comparator
                .comparing((Entry en) -> en.loc == null ? "\uffff" : en.loc.world())
                .thenComparingDouble(en -> en.loc == null ? 0 : en.loc.x())
                .thenComparingDouble(en -> en.loc == null ? 0 : en.loc.z())
                .thenComparing(en -> en.uuid));

        long now = System.currentTimeMillis();
        YamlConfiguration y = new YamlConfiguration();
        y.set("created", now);
        y.set("reason", reason);
        y.set("min-level", minLevel);
        ConfigurationSection vs = y.createSection("villagers");
        int i = 1;
        for (Entry en : list) {
            ConfigurationSection s = vs.createSection(Integer.toString(i++));
            s.set("uuid", en.uuid.toString());
            s.set("kind", en.kind);
            if (en.loc != null) en.loc.save(s.createSection("location"));
            en.state.save(s.createSection("state"));
        }
        File out = new File(dir, PREFIX + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date(now)) + ".yml");
        try {
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("フォルダを作れません: " + dir);
            for (int n = 2; out.exists(); n++) {
                out = new File(dir, PREFIX + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date(now)) + "-" + n + ".yml");
            }
            Files.writeString(out.toPath(), y.saveToString(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            plugin.getLogger().log(Level.SEVERE, "村人のバックアップを保存できませんでした", ex);
            return null;
        }
        plugin.getLogger().info("村人のバックアップを保存しました(" + reason + "、Lv" + minLevel + " 以上 " + list.size()
                + " 体): backups/" + out.getName());
        cached = null;
        pruneOld();
        return out;
    }

    /** keep を超えた古い世代を消し、残した世代に出てくる村人の記録だけを villagers.yml に残す。 */
    private void pruneOld() {
        List<File> files = files();
        for (int i = keep; i < files.size(); i++) {
            if (!files.get(i).delete()) plugin.getLogger().warning("古いバックアップを消せませんでした: " + files.get(i).getName());
        }
        Set<UUID> roots = new HashSet<>();
        for (File f : files.subList(0, Math.min(keep, files.size()))) {
            try {
                Matcher m = UUID_LINE.matcher(Files.readString(f.toPath(), StandardCharsets.UTF_8));
                while (m.find()) {
                    UUID id = VillagerStore.uuid(m.group(1));
                    if (id != null) roots.add(id);
                }
            } catch (IOException ex) {
                // 読めない世代があれば、記録は消さずに残しておく
                return;
            }
        }
        plugin.store().pruneHistory(roots);
    }

    // ------------------------------------------------------------------ 読み込み

    /** 新しい順のバックアップファイル */
    List<File> files() {
        File[] fs = dir.listFiles((d, n) -> n.startsWith(PREFIX) && n.endsWith(".yml"));
        if (fs == null) return List.of();
        List<File> list = new ArrayList<>(Arrays.asList(fs));
        list.sort(Comparator.comparing(File::getName).reversed());
        return list;
    }

    /** generation: 1 が最新。無ければ null。 */
    Backup read(int generation) {
        List<File> files = files();
        if (generation < 1 || generation > files.size()) return null;
        File f = files.get(generation - 1);
        if (cached != null && cached.file.equals(f)) return cached;
        YamlConfiguration y = new YamlConfiguration();
        try {
            y.loadFromString(Files.readString(f.toPath(), StandardCharsets.UTF_8));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "バックアップを読み込めませんでした: " + f.getName(), ex);
            return null;
        }
        List<Entry> list = new ArrayList<>();
        ConfigurationSection vs = y.getConfigurationSection("villagers");
        if (vs != null) {
            for (String k : vs.getKeys(false)) {
                ConfigurationSection s = vs.getConfigurationSection(k);
                if (s == null) continue;
                UUID id = VillagerStore.uuid(s.getString("uuid", ""));
                ConfigurationSection st = s.getConfigurationSection("state");
                int idx;
                try {
                    idx = Integer.parseInt(k);
                } catch (NumberFormatException ex) {
                    continue;
                }
                if (id == null || st == null) continue;
                list.add(new Entry(idx, id, s.getString("kind", "registered"),
                        VillagerStore.Loc.load(s.getConfigurationSection("location")), VillagerState.load(st)));
            }
        }
        list.sort(Comparator.comparingInt(e -> e.index));
        cached = new Backup(f, y.getLong("created"), y.getString("reason", ""), list);
        return cached;
    }

    // ------------------------------------------------------------------ 状態

    /** バックアップの村人が今どうなっているか */
    Status status(Entry e) {
        VillagerStore store = plugin.store();
        UUID now = store.resolve(e.uuid);
        // 復活などの直後にサーバーが落ちると、古い UUID の村人が生きたまま戻っていることがあるので、すべて確かめる
        boolean zombie = false;
        for (UUID id : store.chain(e.uuid)) {
            Entity alive = plugin.getServer().getEntity(id);
            if (alive == null || !alive.isValid()) continue;
            if (alive instanceof Villager) return Status.ALIVE;
            if (alive instanceof ZombieVillager) zombie = true;
        }
        if (zombie) return Status.ZOMBIE;
        UUID waiting = store.pendingInChain(e.uuid);
        if (waiting != null) return plugin.respawns().isBlocked(waiting) ? Status.BLOCKED : Status.PENDING;
        if (store.isZombie(now)) return Status.ZOMBIE;
        if (store.isRegistered(now)) {
            VillagerStore.Loc loc = store.locationOf(now);
            if (loc == null) loc = e.loc;
            return isLoaded(loc) ? Status.MISSING : Status.UNLOADED;
        }
        return Status.DEAD;
    }

    /** なぜいなくなったか(記録があれば) */
    String deathNote(Entry e) {
        VillagerStore store = plugin.store();
        VillagerStore.Death d = store.deathOf(store.resolve(e.uuid));
        if (d == null) d = store.deathOf(e.uuid);
        if (d == null) return null;
        return new SimpleDateFormat("MM/dd HH:mm").format(new Date(d.at())) + " " + d.cause();
    }

    private boolean isLoaded(VillagerStore.Loc loc) {
        if (loc == null) return false;
        World w = plugin.getServer().getWorld(loc.world());
        if (w == null) return false;
        int cx = (int) Math.floor(loc.x()) >> 4, cz = (int) Math.floor(loc.z()) >> 4;
        return w.isChunkLoaded(cx, cz) && w.getChunkAt(cx, cz).isEntitiesLoaded();
    }

    // ------------------------------------------------------------------ 復帰

    /**
     * バックアップの村人を出現させる。target が null なら、バックアップの位置に出す。
     * 成功したら出現した村人、失敗したら null を返し、理由を error[0] に入れる。
     */
    Villager restore(Entry e, Location target, boolean force, String[] error) {
        Status st = status(e);
        // ゾンビ化中でも、そのゾンビ村人が見当たらない(消えた・読み込まれていない)なら force で戻せる
        boolean unseenZombie = st == Status.ZOMBIE && plugin.getServer().getEntity(plugin.store().resolve(e.uuid)) == null;
        // 復活待ちは、待たずに今戻すなら force(自動の復活は取りやめるので、二重にはならない)
        if (!st.restorable && !(force && (st == Status.UNLOADED || st == Status.PENDING || unseenZombie))) {
            error[0] = "この村人は今「" + st.label + "」なので戻せません"
                    + (st == Status.UNLOADED || unseenZombie ? "(近くに行って確かめるか、force を付けると戻せます。二重にならないよう注意)" : "")
                    + (st == Status.PENDING ? "(待たずに今戻すなら force を付けてください)" : "");
            return null;
        }
        Location loc = target;
        if (loc == null) {
            if (e.loc == null) {
                error[0] = "バックアップに位置がありません。戻したい場所に立って here を付けてください";
                return null;
            }
            World w = plugin.getServer().getWorld(e.loc.world());
            if (w == null) {
                error[0] = "ワールド " + e.loc.world() + " が見つかりません";
                return null;
            }
            loc = new Location(w, e.loc.x(), e.loc.y(), e.loc.z(), e.loc.yaw(), 0f);
            w.getChunkAt(loc);   // 読み込まれていなければ読み込む
            if (!RespawnManager.isSafe(loc)) {
                error[0] = "バックアップの位置はブロックに埋まる・溶岩などの危険な場所になっています。戻したい場所に立って here を付けてください";
                return null;
            }
        }
        World world = loc.getWorld();
        if (world == null) {
            error[0] = "ワールドが見つかりません";
            return null;
        }
        boolean keepProfession = plugin.getConfig().getBoolean("respawn.keep-profession", true);
        VillagerStore store = plugin.store();
        UUID waitingId = store.pendingInChain(e.uuid);
        UUID last = store.resolve(e.uuid);
        UUID old = waitingId != null ? waitingId : last;
        // 復活待ちなら、バックアップより新しい死亡時の状態で戻す
        VillagerStore.Pending waiting = store.getPending(old);
        VillagerState state = waiting != null ? waiting.state : e.state;
        Villager v = world.spawn(loc, Villager.class, false, nv -> state.applyTo(nv, keepProfession));
        if (v == null || !v.isValid()) {
            if (v != null) v.remove();
            error[0] = "村人の出現が他のプラグインにより取り消されました。村人を出せる場所に立って here を付けてください";
            return null;
        }
        plugin.respawns().cancel(old);
        store.removePending(old);
        store.takeZombie(old);
        store.remove(last);
        store.remove(old);   // 「見当たらない」の古い登録は、戻した村人に置き換える
        plugin.saveState(v);
        store.link(old, v.getUniqueId());
        store.saveAsync();
        cached = null;
        return v;
    }

    // ------------------------------------------------------------------ 表示

    static String professionName(String key) {
        if (key == null) return "?";
        String k = key.contains(":") ? key.substring(key.indexOf(':') + 1) : key;
        return switch (k) {
            case "armorer" -> "防具鍛冶";
            case "butcher" -> "肉屋";
            case "cartographer" -> "製図家";
            case "cleric" -> "聖職者";
            case "farmer" -> "農民";
            case "fisherman" -> "釣り人";
            case "fletcher" -> "矢師";
            case "leatherworker" -> "革細工師";
            case "librarian" -> "司書";
            case "mason" -> "石工";
            case "shepherd" -> "羊飼い";
            case "toolsmith" -> "道具鍛冶";
            case "weaponsmith" -> "武器鍛冶";
            case "nitwit" -> "ニットウィット";
            case "none" -> "無職";
            default -> k;
        };
    }

    static String typeName(String key) {
        if (key == null) return "?";
        String k = key.contains(":") ? key.substring(key.indexOf(':') + 1) : key;
        return switch (k) {
            case "plains" -> "平原";
            case "desert" -> "砂漠";
            case "jungle" -> "ジャングル";
            case "savanna" -> "サバンナ";
            case "snow" -> "雪原";
            case "swamp" -> "沼地";
            case "taiga" -> "タイガ";
            default -> k;
        };
    }
}
