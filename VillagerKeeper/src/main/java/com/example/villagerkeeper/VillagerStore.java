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
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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

        Pending(VillagerState state, String world, double x, double y, double z, float yaw, long dueAt) {
            this.state = state;
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.dueAt = dueAt;
        }
    }

    private final VillagerKeeperPlugin plugin;
    private final File file;
    private final Map<UUID, VillagerState> registered = new HashMap<>();
    private final Map<UUID, Long> updatedAt = new HashMap<>();
    private final Map<UUID, Pending> pending = new HashMap<>();
    /** ゾンビ村人になった村人(キーはゾンビ村人の UUID)。治療されたら元の登録を戻す */
    private final Map<UUID, VillagerState> zombies = new HashMap<>();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "VillagerKeeper-save");
        t.setDaemon(true);
        return t;
    });
    private boolean dirty;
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
        if (!file.exists()) return;
        YamlConfiguration y = new YamlConfiguration();
        try {
            y.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.SEVERE, "villagers.yml を読み込めませんでした。中身を確認してください", ex);
            // 壊れたファイルを上書きしないよう、退避しておく
            try {
                Files.copy(file.toPath(), new File(file.getParentFile(), "villagers.broken-" + System.currentTimeMillis() + ".yml").toPath());
            } catch (IOException ignored) {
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
                pending.put(id, new Pending(VillagerState.load(st), s.getString("world"),
                        s.getDouble("x"), s.getDouble("y"), s.getDouble("z"),
                        (float) s.getDouble("yaw"), s.getLong("due-at")));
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
        write(serialize());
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
        dirty = true;
    }

    void remove(UUID id) {
        if (registered.remove(id) != null) {
            updatedAt.remove(id);
            dirty = true;
        }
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

    int zombieCount() {
        return zombies.size();
    }

    // ------------------------------------------------------------------ io

    void saveAsync() {
        String data = serialize();
        dirty = false;
        if (writer.isShutdown()) {
            write(data);
        } else {
            writer.execute(() -> write(data));
        }
    }

    private String serialize() {
        YamlConfiguration y = new YamlConfiguration();
        ConfigurationSection reg = y.createSection("villagers");
        for (Map.Entry<UUID, VillagerState> e : registered.entrySet()) {
            ConfigurationSection s = reg.createSection(e.getKey().toString());
            s.set("updated", updatedAt.getOrDefault(e.getKey(), 0L));
            e.getValue().save(s);
        }
        ConfigurationSection pend = y.createSection("pending");
        for (Map.Entry<UUID, Pending> e : pending.entrySet()) {
            Pending p = e.getValue();
            ConfigurationSection s = pend.createSection(e.getKey().toString());
            s.set("world", p.world);
            s.set("x", p.x);
            s.set("y", p.y);
            s.set("z", p.z);
            s.set("yaw", (double) p.yaw);
            s.set("due-at", p.dueAt);
            p.state.save(s.createSection("state"));
        }
        ConfigurationSection zs = y.createSection("zombies");
        for (Map.Entry<UUID, VillagerState> e : zombies.entrySet()) {
            e.getValue().save(zs.createSection(e.getKey().toString()));
        }
        return y.saveToString();
    }

    private synchronized void write(String data) {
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
            plugin.getLogger().log(Level.SEVERE, "villagers.yml を保存できませんでした", ex);
        }
    }

    private static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
