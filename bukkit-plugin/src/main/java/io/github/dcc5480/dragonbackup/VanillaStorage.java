package io.github.dcc5480.dragonbackup;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * The save before a backup without the disk flush on servers whose chunk storage is
 * Minecraft's own (Spigot 1.18 and later), which take no mixins (see UnforcedSave). "save-all flush" waits on the server thread for every storage thread
 * (chunks, entities, points of interest: Minecraft's IOWorker) and forces every region file
 * to the disk; "save-all" only queues the writes. So after "save-all" each IOWorker's wait
 * without the force (its one method taking a boolean, synchronize(false)) is handed to
 * UnforcedSave, and the backup waits for it on its own thread.
 *
 * <p>Spigot renames Minecraft's methods and fields, so everything is found by type from
 * CraftWorld.getHandle(): IOWorker by its class name (the same under Spigot's names and
 * Mojang's), reached through Minecraft's own objects. From 1.18 on, a save without flush
 * also skips a chunk that one saved in the last 10 seconds (ChunkMap.chunkSaveCooldowns,
 * its one Long2LongMap field, in the class whose superclass keeps the region files): those
 * times are cleared first, so every chunk changed since is saved. Null where any of this is
 * not found, and before 1.18: 1.16's wait always forces, and a 1.16-1.17 save without flush
 * leaves out chunks whose save is not ready at once (the server tests' chunk was not
 * written at all), which "flush" waits for. Paper before 1.19.4 serializes chunks on other
 * threads before its own PaperFileIOThread writes them, which nothing here can wait for:
 * null there too. The caller then keeps "save-all flush".
 */
final class VanillaStorage {
    private static final int MAX_DEPTH = 6;
    private static final String LONG2LONG = "it.unimi.dsi.fastutil.longs.Long2LongMap";

    private final List<Object> workers;
    private final List<Method> waits;
    private final List<Map<?, ?>> cooldowns;

    private VanillaStorage(List<Object> workers, List<Method> waits, List<Map<?, ?>> cooldowns) {
        this.workers = workers;
        this.waits = waits;
        this.cooldowns = cooldowns;
    }

    /** Server thread. Null if the storage is not found as described (the caller saves with flush). */
    static VanillaStorage find(List<World> worlds, int minor) {
        if (minor < 18 || classExists("com.destroystokyo.paper.io.PaperFileIOThread")) {
            return null;
        }
        try {
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            Finder finder = new Finder(server);
            for (World world : worlds) {
                Object handle = world.getClass().getMethod("getHandle").invoke(world);
                finder.level = handle;
                finder.walk(handle);
            }
            if (finder.workers.isEmpty() || finder.cooldowns.size() < worlds.size()) {
                Log.info("Saving with flush: found {} storage thread(s) and {} chunk save cooldown(s) for {} world(s)",
                    finder.workers.size(), finder.cooldowns.size(), worlds.size());
                return null;
            }
            return new VanillaStorage(finder.workers, finder.waits, finder.cooldowns);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.warn("Could not find the server's chunk storage ({}); saving with flush", e.toString());
            return null;
        }
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** Server thread, before "save-all": every chunk changed since its last save is saved. */
    void clearSaveCooldowns() {
        for (Map<?, ?> m : cooldowns) {
            m.clear();
        }
    }

    /** Server thread, after "save-all": the backup waits for the writes it queued, without the force. */
    @SuppressWarnings("unchecked")
    void deferWrites() {
        for (int i = 0; i < workers.size(); i++) {
            Object worker = workers.get(i);
            Method wait = waits.get(i);
            UnforcedSave.defer(() -> {
                try {
                    return (CompletableFuture<Void>) wait.invoke(worker, false);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Could not wait for the server's chunk writes", e);
                }
            });
        }
    }

    int workerCount() {
        return workers.size();
    }

    private static final class Finder {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        final List<Object> workers = new ArrayList<Object>();
        final List<Method> waits = new ArrayList<Method>();
        final List<Map<?, ?>> cooldowns = new ArrayList<Map<?, ?>>();
        final Object server;
        Object level;

        Finder(Object server) {
            this.server = server;
        }

        /** Breadth first, so each object is reached by its shortest path from the level. */
        void walk(Object level) throws IllegalAccessException {
            Deque<Object[]> queue = new ArrayDeque<Object[]>();
            if (seen.add(level)) {
                queue.add(new Object[]{level, 0});
            }
            while (!queue.isEmpty()) {
                Object[] next = queue.poll();
                visit(next[0], (Integer) next[1], queue);
            }
        }

        private void visit(Object obj, int depth, Deque<Object[]> queue) throws IllegalAccessException {
            Class<?> c = obj.getClass();
            if (c.getSimpleName().equals("IOWorker")) {
                Method wait = synchronize(c);
                if (wait != null) {
                    wait.setAccessible(true);
                    workers.add(obj);
                    waits.add(wait);
                }
                return;
            }
            if (depth >= MAX_DEPTH) {
                return;
            }
            boolean chunkMap = keepsRegionFilesInSuperclass(c);
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    Class<?> t = f.getType();
                    if (Modifier.isStatic(f.getModifiers()) || t.isPrimitive()) {
                        continue;
                    }
                    if (chunkMap && k == c && t.getName().equals(LONG2LONG)) {
                        f.setAccessible(true);
                        Object map = f.get(obj);
                        if (map instanceof Map && cooldowns.stream().noneMatch(m -> m == map)) {  // (empty maps are equal)
                            cooldowns.add((Map<?, ?>) map);
                        }
                        continue;
                    }
                    // Minecraft's own objects only, never back to the server or a level.
                    if (!t.getName().startsWith("net.minecraft.") || t.isInstance(server) || t.isInstance(level)) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object value = f.get(obj);
                    if (value != null && value != server && value != level && seen.add(value)) {
                        queue.add(new Object[]{value, depth + 1});
                    }
                }
            }
        }

        /** The chunk map: its superclass (ChunkStorage) keeps the region files, through an IOWorker or (Paper) directly. */
        private static boolean keepsRegionFilesInSuperclass(Class<?> c) {
            for (Class<?> k = c.getSuperclass(); k != null && k != Object.class; k = k.getSuperclass()) {
                for (Field f : k.getDeclaredFields()) {
                    String type = f.getType().getSimpleName();
                    if (type.equals("IOWorker") || type.equals("RegionFileStorage") || type.equals("RegionFileCache")) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** IOWorker's one method taking a boolean and returning a CompletableFuture: synchronize(boolean flush). */
        private static Method synchronize(Class<?> c) {
            Method found = null;
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 1 && p[0] == boolean.class && CompletableFuture.class.isAssignableFrom(m.getReturnType())) {
                    if (found != null) {
                        return null;
                    }
                    found = m;
                }
            }
            return found;
        }
    }
}
