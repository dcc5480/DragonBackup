package io.github.dcc5480.dragonbackup;

import org.bukkit.World;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * The chunks Paper (1.19.4 and later) is unloading, whose writes its save and its storage
 * threads know nothing of yet. Paper writes such a chunk itself: other threads turn it into data
 * first, which on a busy server can take seconds, and only then is it queued for the storage
 * threads. A copy of the world made before that misses the chunk's last changes. Until its data
 * is queued, the chunk's holder names the work in one of its three fields for it (chunk, entities,
 * points of interest), and stays in the world's list of holders. Paper's own classes keep their
 * names at runtime. Where something of this is not found, there is nothing to wait for (26.x
 * queues the data at once).
 */
final class PaperUnloads {
    private static final String[] FIELDS = {"chunkDataUnload", "entityDataUnload", "poiDataUnload"};
    private static final long LIMIT_MS = 30_000L;

    private final List<Object> holders = new ArrayList<Object>();
    private Field[] fields;

    private PaperUnloads() {
    }

    /** Server thread, after the save: the chunks being unloaded now. */
    static PaperUnloads pending(List<World> worlds) {
        PaperUnloads pending = new PaperUnloads();
        try {
            for (World world : worlds) {
                Object scheduler = scheduler(world.getClass().getMethod("getHandle").invoke(world));
                Object manager = scheduler == null ? null : scheduler.getClass().getField("chunkHolderManager").get(scheduler);
                if (manager == null) {
                    continue;
                }
                for (Object holder : (List<?>) manager.getClass().getMethod("getChunkHolders").invoke(manager)) {
                    if (pending.fields == null) {
                        Field[] fields = new Field[FIELDS.length];
                        for (int i = 0; i < fields.length; i++) {
                            fields[i] = holder.getClass().getDeclaredField(FIELDS[i]);
                            fields[i].setAccessible(true);
                        }
                        pending.fields = fields;
                    }
                    if (pending.unloading(holder)) {
                        pending.holders.add(holder);
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.warn("Could not look for chunks being unloaded ({}): their last changes may reach only the next backup", e.toString());
            pending.holders.clear();
        }
        return pending;
    }

    /** The world's ChunkTaskScheduler: in a field until 1.20.6, from a method since. */
    private static Object scheduler(Object level) throws ReflectiveOperationException {
        for (Class<?> c = level.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType().getSimpleName().equals("ChunkTaskScheduler") && !Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    return f.get(level);
                }
            }
        }
        for (Method m : level.getClass().getMethods()) {
            if (m.getReturnType().getSimpleName().equals("ChunkTaskScheduler") && m.getParameterTypes().length == 0) {
                return m.invoke(level);
            }
        }
        return null;
    }

    private boolean unloading(Object holder) throws IllegalAccessException {
        for (Field f : fields) {
            if (f.get(holder) != null) {
                return true;
            }
        }
        return false;
    }

    int count() {
        return holders.size();
    }

    /** Any other thread: waits until their data is queued for the storage threads. */
    void await() {
        long start = System.currentTimeMillis();
        int found = holders.size();
        try {
            while (!holders.isEmpty()) {
                Object last = holders.get(holders.size() - 1);
                if (!unloading(last)) {
                    holders.remove(holders.size() - 1);
                } else if (System.currentTimeMillis() - start > LIMIT_MS) {
                    Log.warn("{} chunk(s) the server is unloading were not written in {} s: their last changes may reach only the next backup",
                        holders.size(), LIMIT_MS / 1000);
                    return;
                } else {
                    Thread.sleep(20L);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);  // read before
        }
        if (found > 0) {
            Log.info("Waited {} ms for {} chunk(s) the server was unloading", System.currentTimeMillis() - start, found);
        }
    }
}
