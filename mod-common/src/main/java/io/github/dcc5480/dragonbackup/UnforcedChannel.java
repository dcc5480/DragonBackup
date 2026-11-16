package io.github.dcc5480.dragonbackup;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A region file's channel that passes every call on to the one it replaces, except force()
 * while a backup's save runs ({@link #skipping}): see the Bukkit plugin's UnforcedRegionFiles. Outside that
 * window it forces as the original would, so it can stay in place after the save.
 */
public final class UnforcedChannel extends FileChannel {
    private static final AtomicInteger SKIPPING = new AtomicInteger();
    private static final AtomicLong SKIPPED = new AtomicLong();

    final FileChannel delegate;

    public UnforcedChannel(FileChannel delegate) {
        this.delegate = delegate;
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
        return delegate.write(src);
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
        return delegate.write(srcs, offset, length);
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
        return delegate.write(src, position);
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
        delegate.close();
    }
}
