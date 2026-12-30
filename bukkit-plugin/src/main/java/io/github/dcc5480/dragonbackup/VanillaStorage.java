package io.github.dcc5480.dragonbackup;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/**
 * The save before a backup without the disk flush on servers whose chunk storage is
 * Minecraft's own (Spigot 1.18 and later), which take no mixins (see UnforcedSave). "save-all
 * flush" waits on the server thread for every storage thread (chunks, entities, points of interest: Minecraft's IOWorker) and forces every region file
 * to the disk; "save-all" only queues the writes. So after "save-all" each IOWorker's wait
 * without the force (its one method taking a boolean, synchronize(false)) is handed to
 * UnforcedSave, and the backup waits for it on its own thread.
 *
 * <p>Spigot renames Minecraft's methods and fields, so everything is found by type from
 * CraftWorld.getHandle(): IOWorker by its class name (the same under Spigot's names and
 * Mojang's), reached through Minecraft's own objects. From 1.18 on, a save without flush
 * also skips a chunk that one saved in the last 10 seconds (ChunkMap.chunkSaveCooldowns,
 * its one Long2LongMap field, in the class whose superclass keeps the region files): those
 * times are cleared first, so every chunk changed since is saved. It also skips a chunk the
 * game is still working on (one near chunks being generated, for example) and one it is
 * unloading, where a save with flush waits for both: settle() does that first. Null where any of this is
 * not found, and before 1.18: 1.16's wait always forces, and a 1.16-1.17 save without flush
 * leaves out chunks whose save is not ready at once (the server tests' chunk was not
 * written at all), which "flush" waits for. Paper before 1.19.4 serializes chunks on other
 * threads before its own PaperFileIOThread writes them, which nothing here can wait for:
 * null there too. The caller then keeps "save-all flush".
 */
final class VanillaStorage {
    private static final int MAX_DEPTH = 6;
    private static final String LONG2LONG = "it.unimi.dsi.fastutil.longs.Long2LongMap";
    private static final String LONG2OBJECT = "it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap";
    private static final long SETTLE_NANOS = 60L * 1000000000L;

    private final List<Object> workers;
    private final List<Method> waits;
    private final List<Map<?, ?>> cooldowns;
    private final List<ChunkMap> chunkMaps;

    private VanillaStorage(Finder found) {
        this.workers = found.workers;
        this.waits = found.waits;
        this.cooldowns = found.cooldowns;
        this.chunkMaps = found.chunkMaps;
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
            if (finder.workers.isEmpty() || finder.cooldowns.size() < worlds.size() || finder.chunkMaps.size() < worlds.size()) {
                Log.info("Saving with flush: found {} storage thread(s), {} chunk save cooldown(s) and {} chunk map(s) for {} world(s)",
                    finder.workers.size(), finder.cooldowns.size(), finder.chunkMaps.size(), worlds.size());
                return null;
            }
            return new VanillaStorage(finder);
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

    /**
     * Server thread, before "save-all": waits until the game is done with every chunk it is working
     * on, running its own tasks meanwhile, and saves those it is unloading, as "flush" does. False
     * if that takes too long or cannot be done: the caller saves with flush.
     */
    boolean settle() {
        long start = System.nanoTime();
        long deadline = start + SETTLE_NANOS;
        int waited = 0;
        try {
            boolean again;
            do {
                again = false;
                for (ChunkMap map : chunkMaps) {
                    int busy = map.waitForChunks(deadline);
                    map.saveUnloading();
                    waited += busy;
                    again |= busy > 0;  // running the game's tasks can have started work on others
                }
                if (System.nanoTime() - deadline >= 0) {
                    Log.warn("Some chunks were still being worked on after {} s; saving with flush", SETTLE_NANOS / 1000000000L);
                    return false;
                }
            } while (again);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.warn("Could not wait for the chunks being worked on ({}); saving with flush", e.toString());
            return false;
        }
        if (waited > 0) {
            Log.info("Waited {} ms for {} chunk(s) the game was still working on", (System.nanoTime() - start) / 1000000L, waited);
        }
        return true;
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

    /**
     * One world's chunk map (ChunkMap), its parts found by type: the maps of its chunks (its three
     * Long2ObjectLinkedOpenHashMap fields: those loaded, those shown to the rest of the game and those
     * being unloaded), the queue of the game's own tasks (the one field whose class has a public
     * method taking a BooleanSupplier, managedBlock), and tick(BooleanSupplier), its one protected
     * method of that kind, which saves and drops the chunks being unloaded.
     */
    private static final class ChunkMap {
        private final Object map;
        private final List<Field> chunks = new ArrayList<Field>();
        private Object tasks;
        private Method managedBlock;
        private Method tick;
        private final Map<Class<?>, List<Field>> work = new HashMap<Class<?>, List<Field>>();

        private ChunkMap(Object map) {
            this.map = map;
        }

        /** Null if a part is not found as described. */
        static ChunkMap of(Object map) throws IllegalAccessException {
            ChunkMap found = new ChunkMap(map);
            for (Field f : map.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                if (f.getType().getName().equals(LONG2OBJECT)) {
                    f.setAccessible(true);
                    found.chunks.add(f);
                } else if (f.getType().getName().startsWith("net.minecraft.util.thread.")) {
                    Method m = onlyMethod(f.getType(), Modifier.PUBLIC);
                    if (m != null) {
                        f.setAccessible(true);
                        found.tasks = f.get(map);
                        found.managedBlock = m;
                    }
                }
            }
            found.tick = onlyMethod(map.getClass(), Modifier.PROTECTED);
            return found.chunks.size() == 3 && found.tasks != null && found.tick != null ? found : null;
        }

        /** The class's one void method taking just a BooleanSupplier with this access, or null. */
        private static Method onlyMethod(Class<?> c, int access) {
            Method found = null;
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 1 && p[0] == BooleanSupplier.class && m.getReturnType() == void.class
                    && (m.getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE)) == access
                    && !Modifier.isStatic(m.getModifiers())) {
                    if (found != null) {
                        return null;
                    }
                    found = m;
                }
            }
            if (found != null) {
                found.setAccessible(true);
            }
            return found;
        }

        /** Waits for each chunk being worked on; returns how many there were. */
        int waitForChunks(long deadline) throws ReflectiveOperationException {
            Set<Object> holders = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
            for (Field f : chunks) {
                holders.addAll(((Map<?, ?>) f.get(map)).values());
            }
            int busy = 0;
            for (Object holder : holders) {
                List<Field> futures = workOf(holder.getClass());
                if (!done(holder, futures)) {
                    busy++;
                    managedBlock.invoke(tasks, (BooleanSupplier) () -> done(holder, futures) || System.nanoTime() - deadline >= 0);
                }
            }
            return busy;
        }

        void saveUnloading() throws ReflectiveOperationException {
            tick.invoke(map, (BooleanSupplier) () -> true);
        }

        /**
         * The futures a save of the chunk waits for: the volatile ones of its holder (full, ticking and
         * entity ticking; in recent versions also the generation of chunks near it) and, before 1.21, the one
         * for the chunk to save. Not those of its last promotion, which may never be completed, and of
         * sending it to players.
         */
        private List<Field> workOf(Class<?> holder) throws NoSuchFieldException {
            List<Field> found = work.get(holder);
            if (found == null) {
                found = new ArrayList<Field>();
                for (Class<?> k = holder; k != null && k != Object.class; k = k.getSuperclass()) {
                    for (Field f : k.getDeclaredFields()) {
                        if (f.getType() == CompletableFuture.class && !Modifier.isStatic(f.getModifiers())
                            && (Modifier.isVolatile(f.getModifiers()) || ofAChunk(f.getGenericType()))) {
                            f.setAccessible(true);
                            found.add(f);
                        }
                    }
                }
                if (found.size() < 3) {
                    throw new NoSuchFieldException("the work on a chunk, in " + holder.getName());
                }
                work.put(holder, found);
            }
            return found;
        }

        /** CompletableFuture of a class of Minecraft's (IChunkAccess), not of Void or anything ("?"). */
        private static boolean ofAChunk(Type type) {
            Type[] of = type instanceof ParameterizedType ? ((ParameterizedType) type).getActualTypeArguments() : new Type[0];
            return of.length == 1 && of[0] instanceof Class && of[0] != Void.class;
        }

        private static boolean done(Object holder, List<Field> futures) {
            try {
                for (Field f : futures) {
                    CompletableFuture<?> future = (CompletableFuture<?>) f.get(holder);
                    if (future != null && !future.isDone()) {
                        return false;
                    }
                }
                return true;
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class Finder {
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        final List<Object> workers = new ArrayList<Object>();
        final List<Method> waits = new ArrayList<Method>();
        final List<Map<?, ?>> cooldowns = new ArrayList<Map<?, ?>>();
        final List<ChunkMap> chunkMaps = new ArrayList<ChunkMap>();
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
            if (chunkMap) {
                ChunkMap found = ChunkMap.of(obj);
                if (found != null) {
                    chunkMaps.add(found);
                }
            }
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
