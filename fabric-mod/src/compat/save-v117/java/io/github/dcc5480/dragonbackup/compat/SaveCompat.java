package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.SharedConstants;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerEntityManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.storage.ChunkDataAccess;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Saving every world before a backup copies it, on 1.17 and 1.17.1.
 *
 * On 1.17 a flush never finishes: ServerEntityManager.flush() loops until the entities of
 * every chunk being loaded have loaded, but each load completes as a task on the server
 * thread, which the loop is blocking (1.17.1 gave the loads their own executor). So on 1.17
 * the worlds are saved without flush, then, as 1.17.1's flush does, the loads still under
 * way are completed (their tasks run here, on the server thread), the chunks they loaded are
 * saved, and the chunk and entity writes are awaited.
 */
public final class SaveCompat {
    private static final long LOAD_WAIT_MILLIS = 60_000;

    private SaveCompat() {
    }

    /** Equivalent to /save-all flush: writes every world and waits for the writes to finish. */
    public static boolean saveAndFlush(MinecraftServer server) throws ReflectiveOperationException {
        if (!"1.17".equals(SharedConstants.getGameVersion().getName())) {
            return server.save(true, true, true);
        }
        boolean saved = server.save(true, false, true);
        for (ServerWorld world : server.getWorlds()) {
            world.getChunkManager().save(true);  // writes every chunk and waits for the writes
            ServerEntityManager<?> entities = (ServerEntityManager<?>) fieldOfType(ServerWorld.class, ServerEntityManager.class).get(world);
            Object access = fieldOfType(ServerEntityManager.class, ChunkDataAccess.class).get(entities);
            long deadline = System.currentTimeMillis() + LOAD_WAIT_MILLIS;
            boolean ran;
            do {
                awaitAll(access);  // reads finished: their results wait as server tasks
                ran = false;
                while (server.runTask()) {  // allowed inside a server task, whatever the tick
                    ran = true;
                }
                entities.tick();  // adds the loaded entities
            } while (ran && System.currentTimeMillis() < deadline);
            entities.save();
            awaitAll(access);
        }
        return saved;
    }

    /**
     * Waits for the entity storage's reads and writes. 1.17.1 changed the method (awaitAll()
     * became awaitAll(boolean)), so it is found by shape, never by name (runtime names are
     * intermediary): on 1.17 the only abstract no-argument method of ChunkDataAccess.
     */
    private static void awaitAll(Object access) throws ReflectiveOperationException {
        for (Method m : ChunkDataAccess.class.getDeclaredMethods()) {
            if (Modifier.isAbstract(m.getModifiers()) && m.getParameterCount() == 0 && m.getReturnType() == void.class) {
                m.invoke(access);
                return;
            }
        }
        throw new NoSuchMethodException("ChunkDataAccess.awaitAll()");
    }

    /** A private field found by its type (the storage of a world, or of its entity manager). */
    private static Field fieldOfType(Class<?> owner, Class<?> type) throws NoSuchFieldException {
        for (Field f : owner.getDeclaredFields()) {
            if (f.getType() == type) {
                f.setAccessible(true);
                return f;
            }
        }
        throw new NoSuchFieldException(owner.getSimpleName() + " field of type " + type.getSimpleName());
    }
}
