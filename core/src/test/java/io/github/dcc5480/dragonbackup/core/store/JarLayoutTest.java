package io.github.dcc5480.dragonbackup.core.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A jar read from a file (for jars too large to hold) is read as the same jar held in memory. */
class JarLayoutTest {
    @TempDir
    Path dir;

    private static byte[] zip(Random random, int entries, String comment) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            if (comment != null) {
                z.setComment(comment);
            }
            z.putNextEntry(new ZipEntry("META-INF/"));
            z.closeEntry();
            for (int i = 0; i < entries; i++) {
                byte[] data = new byte[random.nextInt(5000)];
                for (int j = 0; j < data.length; j++) {
                    data[j] = (byte) ('a' + random.nextInt(random.nextBoolean() ? 3 : 26));
                }
                ZipEntry e = new ZipEntry("com/example/C" + i + ".class");
                if (random.nextInt(4) == 0) {
                    CRC32 crc = new CRC32();
                    crc.update(data);
                    e.setMethod(ZipEntry.STORED);
                    e.setSize(data.length);
                    e.setCompressedSize(data.length);
                    e.setCrc(crc.getValue());
                }
                z.putNextEntry(e);
                z.write(data);
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private JarLayout fromFile(byte[] data) throws IOException {
        Path file = dir.resolve("j.jar");
        Files.write(file, data);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return JarLayout.parse(channel, channel.size());
        }
    }

    private void assertSame(byte[] data) throws IOException {
        JarLayout held = JarLayout.parse(data);
        JarLayout read = fromFile(data);
        if (held == null) {
            assertNull(read);
            return;
        }
        assertNotNull(read);
        assertEquals(held.count, read.count);
        assertArrayEquals(held.offset, read.offset);
        assertArrayEquals(held.length, read.length);
        assertArrayEquals(held.method, read.method);
        assertArrayEquals(held.crc, read.crc);
        assertArrayEquals(held.rawSize, read.rawSize);
        assertArrayEquals(held.central, read.central);
        assertArrayEquals(held.nameHash, read.nameHash);
        assertArrayEquals(held.identifying, read.identifying);
    }

    @Test
    void readsJarsAsTheyAreHeld() throws IOException {
        Random random = new Random(1);
        assertSame(zip(random, 30, null));
        assertSame(zip(random, 30, "a comment"));
        // Bytes before the zip, as a self-extracting archive has.
        byte[] jar = zip(random, 30, null);
        byte[] prefixed = new byte[jar.length + 1000];
        System.arraycopy(jar, 0, prefixed, 1000, jar.length);
        assertSame(prefixed);
        // The longest comment.
        StringBuilder longest = new StringBuilder();
        while (longest.length() < 0xFFFF) {
            longest.append('c');
        }
        assertSame(zip(random, 5, longest.toString()));
        assertNull(fromFile("not a zip".getBytes(StandardCharsets.US_ASCII)));
        assertNull(fromFile(new byte[0]));
    }

    @Test
    void damagedJarsAreReadAsTheyAreHeld() throws IOException {
        Random random = new Random(2);
        byte[] jar = zip(random, 20, "x");
        for (int round = 0; round < 300; round++) {
            byte[] damaged = jar.clone();
            int changes = 1 + random.nextInt(4);
            for (int i = 0; i < changes; i++) {
                // Mostly in the central directory and headers, where it matters.
                int at = random.nextBoolean() ? damaged.length - 1 - random.nextInt(Math.min(damaged.length, 2000))
                        : random.nextInt(damaged.length);
                damaged[at] = (byte) random.nextInt(256);
            }
            if (random.nextInt(10) == 0) {
                byte[] cut = new byte[damaged.length - 1 - random.nextInt(100)];
                System.arraycopy(damaged, 0, cut, 0, cut.length);
                damaged = cut;
            }
            assertSame(damaged);
        }
    }
}
