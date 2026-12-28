package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.cli.Main;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Jar groups the engine runs out of memory for (on Java before 22, for a moment, with plenty free). */
class JarWriterTest {
    @AfterEach
    void noMoreFailures() {
        JarWriter.failuresForTests.set(0);
    }

    private static void jar(Path path, int seed, int entries) throws IOException {
        Random random = new Random(seed);
        try (OutputStream file = Files.newOutputStream(path); ZipOutputStream zip = new ZipOutputStream(file)) {
            zip.setMethod(ZipOutputStream.STORED);
            for (int i = 0; i < entries; i++) {
                byte[] data = new byte[900_000];
                random.nextBytes(data);
                CRC32 crc = new CRC32();
                crc.update(data);
                ZipEntry e = new ZipEntry("f" + i + ".bin");
                e.setSize(data.length);
                e.setCompressedSize(data.length);
                e.setCrc(crc.getValue());
                zip.putNextEntry(e);
                zip.write(data);
                zip.closeEntry();
            }
        }
    }

    private static int run(ByteArrayOutputStream said, String... args) {
        PrintStream out = new PrintStream(said, true);
        return Main.run(args, out, out);
    }

    /** Small jars whose entries wait in an open group, then a large one (read by the writer) that fills it. */
    private static Path world(Path dir) throws IOException {
        Path world = Files.createDirectories(dir.resolve("world"));
        for (int i = 0; i < 3; i++) {
            jar(world.resolve("a" + i + ".jar"), i, 1);
        }
        jar(world.resolve("z-large.jar"), 100, 30);
        return world;
    }

    @Test
    void aGroupThatRunsOutOfMemoryForAMomentIsTriedAgain(@TempDir Path dir) throws IOException {
        JarWriter.failuresForTests.set(2);
        String store = dir.resolve("store").toString();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        assertEquals(0, run(said, "--store", store, "backup", world(dir).toString(), "--no-environment", "--threads", "1"), said.toString());
        assertEquals(0, run(said, "--store", store, "verify", "all", "--deep"), said.toString());
        assertFalse(said.toString().contains("stored whole") || said.toString().contains("in parts"), said.toString());
    }

    @Test
    void aGroupThatCannotBeStoredFailsTheBackupRatherThanLeaveJarsWithoutIt(@TempDir Path dir) throws IOException {
        JarWriter.failuresForTests.set(JarWriter.MEMORY_RETRIES + 1);
        String store = dir.resolve("store").toString();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        Path world = world(dir);
        assertNotEquals(0, run(said, "--store", store, "backup", world.toString(), "--no-environment", "--threads", "1"), said.toString());
        JarWriter.failuresForTests.set(0);
        assertEquals(0, run(said, "--store", store, "backup", world.toString(), "--no-environment", "--threads", "1"), said.toString());
        assertEquals(0, run(said, "--store", store, "verify", "all", "--deep"), said.toString());
    }
}
