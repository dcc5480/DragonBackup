package io.github.dcc5480.dragonbackup.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Runs tasks on the server thread for Minecraft versions without a server executor
 * (1.7.10 and older), and for Forge 1.8.9-1.12.2: the platform calls {@link #runPending}
 * every server tick, and {@link #runWhile} holds the thread to run them alone (ServerHold).
 */
public final class ServerTaskQueue {
    static final long HOLD_CHECK_MS = 50L;
    private final List<Runnable> pending = new ArrayList<Runnable>();
    private boolean closed;

    /** Queues a task; throws IllegalStateException once the server has stopped. */
    public synchronized void add(Runnable task) {
        if (closed) {
            throw new IllegalStateException("The server has stopped");
        }
        pending.add(task);
        notifyAll();  // a held server thread runs it at once (runWhile)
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
            try {
                task.run();
            } catch (RuntimeException e) {
                // One that fails must not take the tasks after it, or the server, with it.
                io.github.dcc5480.dragonbackup.Log.error("A task on the server thread failed", e);
            }
        }
    }

    /**
     * Server thread: runs the queued tasks as they come, and nothing else, while {@code holding}
     * says so (asked at least every {@link #HOLD_CHECK_MS} ms), then once more.
     */
    public void runWhile(BooleanSupplier holding) {
        while (holding.getAsBoolean()) {
            runPending();
            synchronized (this) {
                if (pending.isEmpty() && !closed) {
                    try {
                        wait(HOLD_CHECK_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        runPending();
    }

    /** The server stopped: queued tasks are dropped and new ones are refused. */
    public synchronized void close() {
        closed = true;
        pending.clear();
    }
}
