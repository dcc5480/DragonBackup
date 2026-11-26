package io.github.dcc5480.dragonbackup;

import java.lang.reflect.Field;

/**
 * Keeps vanilla's dedicated server watchdog (max-tick-time, 60 s by default: Fabric, Forge and
 * NeoForge servers) from stopping the server while the server thread runs the save before a
 * backup, which on 1.14-1.15 and Fabric 1.17.0 waits for every chunk write, and on a large
 * world or a slow disk can take longer than that. The watchdog compares the time with the
 * server's next tick time (MinecraftServer.nextTickTime, in Util.getMillis(): System.nanoTime()
 * in milliseconds); while the save runs, and for MAX_MS at most (a save that hangs is still
 * stopped), it is shown the time now: through a mixin on the watchdog where there is Mixin
 * (Fabric), else by setting the field every second (Forge 1.14-1.15, by its name at run
 * time). Spigot's and Paper's own watchdog: the Bukkit plugin's WatchdogKeepAlive.
 */
public final class SaveKeepAlive implements AutoCloseable {
    public static final long MAX_MS = 10 * 60_000L;
    static final long EVERY_MS = 1_000L;  // well under any watchdog limit (60 s by default)

    /** When the running save began (milliseconds of System.nanoTime()), or 0. */
    private static volatile long since;

    private final Thread writer;
    private volatile boolean done;

    private SaveKeepAlive(Thread writer) {
        this.writer = writer;
    }

    private static long millis() {
        return System.nanoTime() / 1_000_000L;
    }

    /** Server thread, just before the save; closed just after it. */
    public static SaveKeepAlive begin() {
        return begin(null, (String[]) null);
    }

    /**
     * As begin(), also setting the server's next tick time field (its names to try: the run
     * time name first) every few seconds, for loaders without Mixin. Where none is found,
     * as begin().
     */
    public static SaveKeepAlive begin(final Object server, String... fieldNames) {
        since = Math.max(1, millis());
        Field found = null;
        if (server != null && fieldNames != null) {
            for (Class<?> c = server.getClass(); c != null && found == null; c = c.getSuperclass()) {
                for (String name : fieldNames) {
                    try {
                        Field f = c.getDeclaredField(name);
                        if (f.getType() == long.class) {
                            f.setAccessible(true);
                            found = f;
                            break;
                        }
                    } catch (NoSuchFieldException | RuntimeException e) {
                        // not this name, or not this class
                    }
                }
            }
        }
        final Field field = found;
        final long until = millis() + MAX_MS;
        final SaveKeepAlive[] self = new SaveKeepAlive[1];
        Thread t = field == null ? null : new Thread(() -> {
            try {
                while (millis() < until) {
                    synchronized (self) {
                        if (self[0] != null && self[0].done) {
                            return;
                        }
                        long now = millis();
                        if (field.getLong(server) < now) {
                            field.setLong(server, now);
                        }
                    }
                    Thread.sleep(EVERY_MS);
                }
            } catch (InterruptedException e) {
                // the save is done
            } catch (IllegalAccessException | RuntimeException e) {
                Log.warn("Could not tell the watchdog the save is under way ({})", e.toString());
            }
        }, "DragonBackup-SaveKeepAlive");
        SaveKeepAlive keepAlive = new SaveKeepAlive(t);
        synchronized (self) {
            self[0] = keepAlive;
        }
        if (t != null) {
            t.setDaemon(true);
            t.start();
        }
        testDelay();
        return keepAlive;
    }

    /** The next tick time vanilla's watchdog is shown (the mixin): the time now while a save runs. */
    public static long nextTickTime(long real) {
        long s = since;
        if (s == 0) {
            return real;
        }
        long now = millis();
        return now - s < MAX_MS ? Math.max(real, now) : real;
    }

    /** Tests: a save made as long as dragonbackup.testSaveDelayMs asks (none otherwise). */
    private static void testDelay() {
        long ms = Long.getLong("dragonbackup.testSaveDelayMs", 0L);
        if (ms > 0) {
            Log.info("Test: the save before a backup takes {} ms longer", ms);
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        since = 0;
        done = true;
        if (writer != null) {
            writer.interrupt();
            try {
                writer.join(1000);  // no write to the field once the server ticks again
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
