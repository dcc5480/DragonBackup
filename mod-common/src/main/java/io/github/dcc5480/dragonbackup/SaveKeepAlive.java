package io.github.dcc5480.dragonbackup;

import java.lang.reflect.Field;

/**
 * Keeps vanilla's dedicated server watchdog (max-tick-time, from 1.8, 60 s by default: Fabric,
 * Forge and NeoForge servers; Spigot and Paper start their own instead) from stopping the
 * server while the server thread runs the save before a backup, which on Forge 1.8.9-1.12.2,
 * 1.14-1.15 and Fabric 1.17.0 waits for every chunk write, and on a large world or a slow disk
 * can take longer than that. The watchdog compares the time with a time the server thread sets
 * as it ticks (MinecraftServer.nextTickTime from 1.14, in Util.getMillis(); currentTime before
 * 1.13); while the save runs, and for MAX_MS at most (a save that hangs is still stopped), it
 * is shown that time as the save began plus the time the save has taken: through a mixin on
 * the watchdog where there is Mixin (Fabric), else by setting the field every second (Forge,
 * by its name at run time). Spigot's and Paper's watchdog: the Bukkit plugin's
 * WatchdogKeepAlive.
 *
 * <p>Only elapsed time is added, never a time read here: Util.getMillis() is System.nanoTime()
 * on a dedicated server, but a 1.15 client sets it to GLFW's timer, which starts at zero with
 * the game, and System.nanoTime() written there put the integrated server's next tick days
 * ahead (it waited for it, so never saw its player leave). The integrated server has no
 * watchdog, so its platforms do not set the field at all.
 */
public final class SaveKeepAlive implements AutoCloseable {
    public static final long MAX_MS = 10 * 60_000L;
    static final long EVERY_MS = 1_000L;  // well under any watchdog limit (60 s by default)

    /** When the running save began (milliseconds of System.nanoTime()), or 0. */
    private static volatile long since;

    private final Object server;
    private final Field field;  // null: none to set
    private final long tickTime;  // the field as the save began, in the server's own clock
    private final long start;  // millis() as the save began
    private Thread writer;
    private boolean done;  // under this object's lock

    private SaveKeepAlive(Object server, Field field, long tickTime, long start) {
        this.server = server;
        this.field = field;
        this.tickTime = tickTime;
        this.start = start;
    }

    /** Sets the field to its time as the save began plus the time the save has taken (never back). */
    private void show() throws IllegalAccessException {
        long taken = millis() - start;
        if (taken < MAX_MS) {
            long shown = tickTime + taken;
            if (field.getLong(server) < shown) {
                field.setLong(server, shown);
            }
        }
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
        Field found = longField(server, fieldNames);
        long at = 0;
        if (found != null) {
            try {
                at = found.getLong(server);  // the next tick time, in the server's own clock
            } catch (IllegalAccessException | RuntimeException e) {
                Log.warn("Could not tell the watchdog the save is under way ({})", e.toString());
                found = null;
            }
        }
        final SaveKeepAlive keepAlive = new SaveKeepAlive(server, found, at, since);
        if (found != null) {
            Thread t = new Thread(() -> {
                try {
                    while (millis() - keepAlive.start < MAX_MS) {
                        synchronized (keepAlive) {
                            if (keepAlive.done) {
                                return;
                            }
                            keepAlive.show();
                        }
                        Thread.sleep(EVERY_MS);
                    }
                } catch (InterruptedException e) {
                    // the save is done
                } catch (IllegalAccessException | RuntimeException e) {
                    Log.warn("Could not tell the watchdog the save is under way ({})", e.toString());
                }
            }, "DragonBackup-SaveKeepAlive");
            keepAlive.writer = t;
            t.setDaemon(true);
            t.start();
        }
        testDelay();
        return keepAlive;
    }

    /** A long field of the server's class or its superclasses, by the first of its names found (made accessible), or null. */
    static Field longField(Object server, String... names) {
        if (server == null || names == null) {
            return null;
        }
        for (Class<?> c = server.getClass(); c != null; c = c.getSuperclass()) {
            for (String name : names) {
                try {
                    Field f = c.getDeclaredField(name);
                    if (f.getType() == long.class) {
                        f.setAccessible(true);
                        return f;
                    }
                } catch (NoSuchFieldException | RuntimeException e) {
                    // not this name, or not this class
                }
            }
        }
        return null;
    }

    /**
     * The next tick time vanilla's watchdog is shown (the mixin), from the real one: while a save
     * runs, the server ticks no more, so the real one is where the save began and the time the
     * save has taken is added to it.
     */
    public static long nextTickTime(long real) {
        long s = since;
        if (s == 0) {
            return real;
        }
        long taken = millis() - s;
        return taken < MAX_MS ? real + Math.max(0, taken) : real;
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
        if (writer == null) {
            return;
        }
        synchronized (this) {
            done = true;
            try {
                // Once more as the save ends: before 1.13 the watchdog counts from the start of
                // the server's pass of ticks, and the pass goes on (catching up) after the save.
                show();
            } catch (IllegalAccessException | RuntimeException e) {
                Log.warn("Could not tell the watchdog the save is under way ({})", e.toString());
            }
        }
        writer.interrupt();
        try {
            writer.join(1000);  // no write to the field once the server ticks again
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
