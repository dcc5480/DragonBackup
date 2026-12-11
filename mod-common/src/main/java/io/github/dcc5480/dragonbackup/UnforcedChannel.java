package io.github.dcc5480.dragonbackup;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A region file's channel that passes every call on to the one it replaces, except force()
 * while a backup's save runs ({@link #skipping}): see the Bukkit plugin's UnforcedRegionFiles.
 * Outside that window it forces as the original would, so it can stay in place after the save.
 *
 * <p>Given the file's path, it also writes without waiting for the disk while the save runs:
 * a server with sync-chunk-writes (on by default) opens region files with DSYNC, so each
 * chunk written waits for the disk, and on a hard disk a save of a few thousand chunks can
 * take longer than the server's watchdog allows. Those writes go through a second channel on
 * the same file, opened without DSYNC when first needed and closed with this one (closing it
 * at the save's end could fail a storage thread's write already under way).
 */
public final class UnforcedChannel extends FileChannel {
    private static final AtomicInteger SKIPPING = new AtomicInteger();
    private static final AtomicLong SKIPPED = new AtomicLong();
    private static final AtomicLong UNSYNCED_WRITES = new AtomicLong();
    /** Channels written without DSYNC since the last forceUnsynced(). */
    private static final java.util.Set<UnforcedChannel> UNSYNCED = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<UnforcedChannel, Boolean>());

    final FileChannel delegate;
    /** The region file, or null: writes always go to the original. */
    final Path path;
    private FileChannel unsynced;
    /** The second channel could not be opened: writes go to the original from then on. */
    private boolean unsyncedFailed;

    public UnforcedChannel(FileChannel delegate) {
        this(delegate, null);
    }

    public UnforcedChannel(FileChannel delegate, Path path) {
        this.delegate = delegate;
        this.path = path;
    }

    /** While a save runs, a channel on the same file without DSYNC (else the original). */
    private FileChannel writer() throws IOException {
        if (path == null || !skipping()) {
            return delegate;
        }
        synchronized (this) {
            if (unsynced == null) {
                if (!isOpen() || unsyncedFailed) {
                    return delegate;  // closed: fails as the original does
                }
                try {
                    unsynced = FileChannel.open(path, StandardOpenOption.WRITE);
                } catch (IOException | RuntimeException e) {
                    unsyncedFailed = true;
                    return delegate;
                }
            }
            UNSYNCED_WRITES.incrementAndGet();
            UNSYNCED.add(this);
            return unsynced;
        }
    }

    /** Server thread, around the game's save: forces are left out until {@link #endSave}. */
    public static void beginSave() {
        SKIPPING.incrementAndGet();
    }

    public static void endSave() {
        SKIPPING.decrementAndGet();
    }

    /** How many forces have been left out so far. */
    public static long skipped() {
        return SKIPPED.get();
    }

    /** How many writes have gone through a channel without DSYNC so far. */
    public static long unsyncedWrites() {
        return UNSYNCED_WRITES.get();
    }

    /**
     * After the save, on a thread of its own: the region files written without DSYNC are
     * forced to the disk (a force reaches the file's every write, whichever channel made it),
     * so they are on it for good soon after the save, as the server's setting asks, without the
     * server thread waiting. A region file closed meanwhile was forced as it closed.
     */
    public static void forceUnsyncedInBackground() {
        if (UNSYNCED.isEmpty()) {
            return;
        }
        Thread t = new Thread(() -> {
            for (java.util.Iterator<UnforcedChannel> it = UNSYNCED.iterator(); it.hasNext(); ) {
                UnforcedChannel ch = it.next();
                it.remove();
                try {
                    if (ch.isOpen()) {
                        ch.delegate.force(false);
                    }
                } catch (IOException | RuntimeException e) {
                    // closed meanwhile: forced as it closed
                }
            }
        }, "DragonBackup-RegionForce");
        t.setDaemon(true);
        t.start();
    }

    public static boolean skipping() {
        return SKIPPING.get() > 0;
    }

    @Override
    public void force(boolean metaData) throws IOException {
        if (skipping()) {
            SKIPPED.incrementAndGet();
            return;
        }
        delegate.force(metaData);
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        return delegate.read(dst);
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
        return delegate.read(dsts, offset, length);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        FileChannel w = writer();
        if (w == delegate) {
            return delegate.write(src);
        }
        synchronized (delegate) {  // at the original's position, which moves on as its own write would
            long at = delegate.position();
            int n = w.write(src, at);
            delegate.position(at + n);
            return n;
        }
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
        FileChannel w = writer();
        if (w == delegate) {
            return delegate.write(srcs, offset, length);
        }
        long total = 0;
        for (int k = offset; k < offset + length; k++) {
            while (srcs[k].hasRemaining()) {
                total += write(srcs[k]);
            }
        }
        return total;
    }

    @Override
    public long position() throws IOException {
        return delegate.position();
    }

    @Override
    public FileChannel position(long newPosition) throws IOException {
        delegate.position(newPosition);
        return this;
    }

    @Override
    public long size() throws IOException {
        return delegate.size();
    }

    @Override
    public FileChannel truncate(long size) throws IOException {
        delegate.truncate(size);
        return this;
    }

    @Override
    public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
        return delegate.transferTo(position, count, target);
    }

    @Override
    public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException {
        return delegate.transferFrom(src, position, count);
    }

    @Override
    public int read(ByteBuffer dst, long position) throws IOException {
        return delegate.read(dst, position);
    }

    @Override
    public int write(ByteBuffer src, long position) throws IOException {
        return writer().write(src, position);
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
        return delegate.map(mode, position, size);
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) throws IOException {
        return delegate.lock(position, size, shared);
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) throws IOException {
        return delegate.tryLock(position, size, shared);
    }

    @Override
    protected void implCloseChannel() throws IOException {
        FileChannel w;
        synchronized (this) {
            w = unsynced;
            unsynced = null;
        }
        try {
            if (w != null) {
                w.close();
            }
            if (UNSYNCED.remove(this)) {
                // Written without DSYNC, and closed while the save leaves its force out (the
                // cache let it go): forced here, as forceUnsyncedInBackground no longer can.
                delegate.force(false);
            }
        } finally {
            delegate.close();
        }
    }
}
