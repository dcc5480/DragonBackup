package io.github.dcc5480.dragonbackup.platform;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs tasks on the server thread for Minecraft versions without a server executor
 * (1.7.10 and older): the platform calls {@link #runPending} every server tick.
 */
public final class ServerTaskQueue {
    private final List<Runnable> pending = new ArrayList<Runnable>();
    private boolean closed;

    /** Queues a task; throws IllegalStateException once the server has stopped. */
    public synchronized void add(Runnable task) {
        if (closed) {
            throw new IllegalStateException("The server has stopped");
        }
        pending.add(task);
    }

    /** Server thread: runs the queued tasks. */
    public void runPending() {
        List<Runnable> tasks;
        synchronized (this) {
            if (pending.isEmpty()) {
                return;
            }
            tasks = new ArrayList<Runnable>(pending);
            pending.clear();
        }
        for (Runnable task : tasks) {
            task.run();
        }
    }

    /** The server stopped: queued tasks are dropped and new ones are refused. */
    public synchronized void close() {
        closed = true;
        pending.clear();
    }
}
