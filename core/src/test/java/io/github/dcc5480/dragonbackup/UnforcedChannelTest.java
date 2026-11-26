package io.github.dcc5480.dragonbackup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The region file channel the Bukkit plugin puts in place (UnforcedRegionFiles): everything as the original, force() left out only while a save runs. */
class UnforcedChannelTest {
    @TempDir
    Path dir;

    @Test
    void everyCallReachesTheOriginal() throws IOException {
        Path file = dir.resolve("r.0.0.mca");
        try (FileChannel original = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileChannel ch = new UnforcedChannel(original)) {
            assertEquals(5, ch.write(ByteBuffer.wrap("hello".getBytes(StandardCharsets.US_ASCII))));
            assertEquals(5, ch.position());
            assertEquals(6, ch.write(new ByteBuffer[]{ByteBuffer.wrap(" w".getBytes()), ByteBuffer.wrap("orld".getBytes())}, 0, 2));
            assertEquals(3, ch.write(ByteBuffer.wrap("XYZ".getBytes()), 20));  // positional, past the end
            assertEquals(23, ch.size());
            assertSame(ch, ch.position(0));
            ByteBuffer five = ByteBuffer.allocate(5);
            assertEquals(5, ch.read(five));
            assertArrayEquals("hello".getBytes(), five.array());
            ByteBuffer[] two = {ByteBuffer.allocate(2), ByteBuffer.allocate(4)};
            assertEquals(6, ch.read(two, 0, 2));
            ByteBuffer at = ByteBuffer.allocate(3);
            assertEquals(3, ch.read(at, 20));
            assertArrayEquals("XYZ".getBytes(), at.array());
            assertSame(ch, ch.truncate(11));
            assertEquals(11, ch.size());
            // An empty mapping still goes through the original, and keeps nothing open: on Windows a real one
            // holds the file until the garbage collector frees it, so the test folder could not be deleted.
            MappedByteBuffer map = ch.map(FileChannel.MapMode.READ_ONLY, 0, 0);
            assertEquals(0, map.capacity());
            Path copy = dir.resolve("copy");
            try (FileChannel out = FileChannel.open(copy, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                assertEquals(11, ch.transferTo(0, 11, out));
            }
            try (FileChannel in = FileChannel.open(copy, StandardOpenOption.READ)) {
                assertEquals(11, ch.transferFrom(in, 0, 11));
            }
            try (FileLock lock = ch.lock(0, 1, false)) {
                assertTrue(lock.isValid());
            }
            try (FileLock lock = ch.tryLock(0, 1, false)) {
                assertTrue(lock != null && lock.isValid());
            }
            ch.force(true);  // outside a save: reaches the original
            assertEquals("hello world", new String(Files.readAllBytes(file), StandardCharsets.US_ASCII));
            assertTrue(original.isOpen());
        }
        try (FileChannel original = FileChannel.open(file, StandardOpenOption.READ)) {
            FileChannel ch = new UnforcedChannel(original);
            ch.close();
            assertFalse(original.isOpen(), "closing it closes the original");
        }
    }

    @Test
    void forceIsLeftOutOnlyDuringASave() throws IOException {
        AtomicInteger forced = new AtomicInteger();
        Path file = dir.resolve("r.1.0.mca");
        try (FileChannel original = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileChannel ch = new UnforcedChannel(new ForceCounting(original, forced))) {
            ch.force(true);
            assertEquals(1, forced.get());
            long before = UnforcedChannel.skipped();
            UnforcedChannel.beginSave();
            try {
                assertTrue(UnforcedChannel.skipping());
                ch.force(true);
                ch.force(false);
            } finally {
                UnforcedChannel.endSave();
            }
            assertEquals(1, forced.get());
            assertEquals(2, UnforcedChannel.skipped() - before);
            assertFalse(UnforcedChannel.skipping());
            ch.force(false);
            assertEquals(2, forced.get());
        }
    }

    @Test
    void duringASaveWritesGoToTheFileWithoutWaitingForTheDisk() throws IOException {
        Path file = dir.resolve("r.2.0.mca");
        AtomicInteger forced = new AtomicInteger();
        ForceCounting original = new ForceCounting(FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE, StandardOpenOption.DSYNC), forced);
        FileChannel ch = new UnforcedChannel(original, file);
        ch.write(ByteBuffer.wrap("ab".getBytes()));
        assertEquals(1, original.writes.get());
        UnforcedChannel.beginSave();
        try {
            // A region file's writes: positional, relative (at the original's position), gathering.
            assertEquals(3, ch.write(ByteBuffer.wrap("XYZ".getBytes()), 10));
            assertEquals(2, ch.write(ByteBuffer.wrap("cd".getBytes())));
            assertEquals(4, ch.position());
            assertEquals(2, ch.write(new ByteBuffer[]{ByteBuffer.wrap("e".getBytes()), ByteBuffer.wrap("f".getBytes())}, 0, 2));
            assertEquals(6, ch.position());
            assertEquals(13, ch.size());
        } finally {
            UnforcedChannel.endSave();
        }
        assertEquals(1, original.writes.get(), "none reached the DSYNC channel during the save");
        UnforcedChannel.forceUnsyncedInBackground();  // then on the disk soon after, off the server thread
        long until = System.currentTimeMillis() + 10_000;
        while (forced.get() == 0 && System.currentTimeMillis() < until) {
            Thread.yield();
        }
        assertEquals(1, forced.get(), "the file written without DSYNC is forced after the save");
        ch.write(ByteBuffer.wrap("g".getBytes()));  // after it, through the original again
        assertEquals(2, original.writes.get());
        byte[] all = Files.readAllBytes(file);
        assertEquals("abcdefg", new String(all, 0, 7, StandardCharsets.US_ASCII));
        assertEquals("XYZ", new String(all, 10, 3, StandardCharsets.US_ASCII));
        ch.close();
        assertFalse(original.isOpen());

        // A path that cannot be opened: the save writes through the original, as before.
        Path gone = dir.resolve("r.3.0.mca");
        ForceCounting other = new ForceCounting(FileChannel.open(gone, StandardOpenOption.CREATE, StandardOpenOption.WRITE),
                new AtomicInteger());
        try (FileChannel wrong = new UnforcedChannel(other, dir.resolve("missing").resolve("r.3.0.mca"))) {
            UnforcedChannel.beginSave();
            try {
                assertEquals(1, wrong.write(ByteBuffer.wrap("h".getBytes()), 0));
            } finally {
                UnforcedChannel.endSave();
            }
            assertEquals(1, other.writes.get());
        }
        assertEquals("h", new String(Files.readAllBytes(gone), StandardCharsets.US_ASCII));
    }

    /** The original, counting the forces and writes that reach it. */
    private static final class ForceCounting extends FileChannel {
        private final FileChannel d;
        private final AtomicInteger forced;
        final AtomicInteger writes = new AtomicInteger();

        ForceCounting(FileChannel d, AtomicInteger forced) {
            this.d = d;
            this.forced = forced;
        }

        @Override
        public void force(boolean metaData) throws IOException {
            forced.incrementAndGet();
            d.force(metaData);
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            return d.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return d.read(dsts, offset, length);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            writes.incrementAndGet();
            return d.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            writes.incrementAndGet();
            return d.write(srcs, offset, length);
        }

        @Override
        public long position() throws IOException {
            return d.position();
        }

        @Override
        public FileChannel position(long p) throws IOException {
            d.position(p);
            return this;
        }

        @Override
        public long size() throws IOException {
            return d.size();
        }

        @Override
        public FileChannel truncate(long size) throws IOException {
            d.truncate(size);
            return this;
        }

        @Override
        public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target) throws IOException {
            return d.transferTo(position, count, target);
        }

        @Override
        public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) throws IOException {
            return d.transferFrom(src, position, count);
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return d.read(dst, position);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            writes.incrementAndGet();
            return d.write(src, position);
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
            return d.map(mode, position, size);
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) throws IOException {
            return d.lock(position, size, shared);
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return d.tryLock(position, size, shared);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            d.close();
        }
    }
}
