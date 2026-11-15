package io.github.dcc5480.dragonbackup;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The save before a backup copies the world, without the disk flush (Minecraft 1.16 and
 * later). A full save (/save-all flush) ends by waiting, on the server thread, for the
 * storage threads to write every chunk and then force every open region file to the disk
 * (FileChannel.force): seconds on a world explored this session, much longer on a hard
 * drive. The copy reads the files through the operating system, which already has every
 * write, so the force only guards against a power cut, which a backup never needs to (it
 * changes nothing in the world). While {@link #begin} is in effect on the server thread,
 * the loaders' storage mixins hand that wait to {@link #defer} instead: the server thread
 * returns once the chunks are queued, and the backup waits for the writes ({@link #end})
 * on its own thread, with saving paused.
 */
public final class UnforcedSave {
    private static final ThreadLocal<List<CompletableFuture<?>>> WRITES = new ThreadLocal<>();
    private static final AtomicInteger UNFORCED = new AtomicInteger();

    private UnforcedSave() {
    }

    /** Server thread, before the game's full save. */
    public static void begin() {
        WRITES.set(new ArrayList<CompletableFuture<?>>());
    }

    /** Server thread, after it: the writes deferred, done when all are. */
    public static CompletableFuture<?> end() {
        List<CompletableFuture<?>> writes = WRITES.get();
        WRITES.remove();
        return writes == null ? CompletableFuture.completedFuture(null)
            : CompletableFuture.allOf(writes.toArray(new CompletableFuture<?>[0]));
    }

    /** Server thread, before {@link #end}: how many waits were deferred (none where no mixin applies). */
    public static int deferred() {
        List<CompletableFuture<?>> writes = WRITES.get();
        return writes == null ? 0 : writes.size();
    }

    /** Mixins: whether a wait for the storage threads on this thread is to be deferred. */
    public static boolean deferring() {
        return WRITES.get() != null;
    }

    /**
     * Mixins: runs the storage's own wait (which then does not come back here) and keeps it,
     * returning a wait that is already over; the force that wait ends with is skipped
     * ({@link #skipForce}) until it is done, for versions where it cannot be left out.
     */
    public static CompletableFuture<Void> defer(Supplier<CompletableFuture<Void>> wait) {
        List<CompletableFuture<?>> writes = WRITES.get();
        WRITES.remove();
        UNFORCED.incrementAndGet();
        try {
            CompletableFuture<Void> f = wait.get();
            f.whenComplete((v, e) -> UNFORCED.decrementAndGet());
            writes.add(f);
        } catch (RuntimeException | Error e) {
            UNFORCED.decrementAndGet();
            throw e;
        } finally {
            WRITES.set(writes);
        }
        return CompletableFuture.completedFuture(null);
    }

    /** Mixins, on a storage thread: whether a region file force belongs to a deferred wait. */
    public static boolean skipForce() {
        return UNFORCED.get() > 0;
    }
}
