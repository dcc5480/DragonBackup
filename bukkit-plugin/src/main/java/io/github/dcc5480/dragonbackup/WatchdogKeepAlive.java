package io.github.dcc5480.dragonbackup;

import java.lang.reflect.Method;

/**
 * While the server thread runs the save before a backup, tells Spigot's watchdog (Paper's
 * too: the same org.spigotmc.WatchdogThread) every few seconds that the server is working,
 * through its public WatchdogThread.tick(). A save of many chunks, on a large server or a slow
 * disk, can take longer than the watchdog's timeout (60 s by default), and the watchdog would
 * stop the server in the middle of it. Only for MAX_MS: a save that hangs is still stopped.
 * Where there is no such watchdog (vanilla's own is not started by Bukkit servers), nothing.
 */
final class WatchdogKeepAlive implements AutoCloseable {
    static final long EVERY_MS = 5_000L;
    static final long MAX_MS = 10 * 60_000L;

    private final Thread thread;
    private volatile boolean done;

    private WatchdogKeepAlive(final Method tick) {
        if (tick == null) {
            thread = null;
            return;
        }
        final long until = System.nanoTime() + MAX_MS * 1_000_000L;
        thread = new Thread(() -> {
            try {
                while (!done && System.nanoTime() < until) {
                    tick.invoke(null);
                    Thread.sleep(EVERY_MS);
                }
            } catch (InterruptedException e) {
                // the save is done
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.warn("Could not tell the watchdog the save is under way ({})", e.toString());
            }
        }, "DragonBackup-WatchdogKeepAlive");
        thread.setDaemon(true);
        thread.start();
    }

    /** Server thread, just before the save. */
    static WatchdogKeepAlive start() {
        Method tick;
        try {
            tick = Class.forName("org.spigotmc.WatchdogThread").getMethod("tick");
        } catch (ReflectiveOperationException | LinkageError e) {
            tick = null;
        }
        return new WatchdogKeepAlive(tick);
    }

    @Override
    public void close() {
        done = true;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
