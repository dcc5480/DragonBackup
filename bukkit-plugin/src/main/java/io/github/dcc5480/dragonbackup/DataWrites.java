package io.github.dcc5480.dragonbackup;

import org.bukkit.World;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Waits for the files in a world's data folder (maps, the scoreboard, raids, forced chunks):
 * from 1.21.2 on, a save without "flush" leaves writing them to other threads, and a copy made
 * at once could hold half a file. Minecraft's DimensionDataStorage keeps the last such write
 * in its one CompletableFuture field; it is found by type, as its name differs between Paper
 * (Mojang's names) and Spigot, up to two steps from the level (level, chunk source, storage)
 * or the server (26.x). Before 1.21.2 there is no such field, and nothing to wait for.
 */
final class DataWrites {
    private static final List<String> STORAGES = Arrays.asList("DimensionDataStorage", "WorldPersistentData", "SavedDataStorage");

    private DataWrites() {
    }

    /** Server thread, after the save: handed to the backup's own thread where it waits there (UnforcedSave), else waited for here. */
    static void await(List<World> worlds) {
        for (CompletableFuture<?> write : find(worlds)) {
            if (UnforcedSave.deferring()) {
                UnforcedSave.defer(() -> write.handle((v, e) -> null));
            } else {
                write.handle((v, e) -> null).join();
            }
        }
    }

    private static List<CompletableFuture<?>> find(List<World> worlds) {
        List<CompletableFuture<?>> out = new ArrayList<CompletableFuture<?>>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        try {
            Object server = org.bukkit.Bukkit.getServer().getClass().getMethod("getServer").invoke(org.bukkit.Bukkit.getServer());
            seen.add(server);
            for (World world : worlds) {
                Object level = world.getClass().getMethod("getHandle").invoke(world);
                seen.add(level);
            }
            for (Object root : new ArrayList<Object>(seen)) {
                search(root, 2, seen, out);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.info("Did not look for the server's data file writes: {}", e.toString());
        }
        return out;
    }

    private static void search(Object obj, int depth, Set<Object> seen, List<CompletableFuture<?>> out) throws IllegalAccessException {
        boolean storage = STORAGES.contains(obj.getClass().getSimpleName());
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                boolean wanted = storage ? f.getType() == CompletableFuture.class
                    : depth > 0 && f.getType().getName().startsWith("net.minecraft.");
                if (Modifier.isStatic(f.getModifiers()) || !wanted) {
                    continue;
                }
                f.setAccessible(true);
                Object value = f.get(obj);
                if (value == null) {
                    continue;
                }
                if (storage) {
                    out.add((CompletableFuture<?>) value);
                } else if (seen.add(value)) {
                    search(value, depth - 1, seen, out);
                }
            }
        }
    }
}
