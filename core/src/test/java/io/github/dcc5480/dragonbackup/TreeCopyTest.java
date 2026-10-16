package io.github.dcc5480.dragonbackup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The mods' own folder copies (mod-common TreeCopy): the Windows world copy, which leaves out a running
 * game's session.lock, and moving a folder to another drive. */
class TreeCopyTest {
    @TempDir
    Path dir;

    private Path world() throws IOException {
        Path world = dir.resolve("My World");
        Files.createDirectories(world.resolve("region"));
        Files.createDirectories(world.resolve("dimensions/minecraft/overworld/region"));
        Files.createDirectories(world.resolve("data/empty"));
        Files.write(world.resolve("level.dat"), new byte[] {1, 2, 3});
        Files.write(world.resolve("region/r.0.0.mca"), new byte[8192]);
        Files.write(world.resolve("dimensions/minecraft/overworld/region/r.1.0.mca"), new byte[] {9});
        Files.write(world.resolve(".hidden"), "x".getBytes(StandardCharsets.UTF_8));
        Files.write(world.resolve("session.lock"), "☃".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(world.resolve("level.dat"), FileTime.fromMillis(1_600_000_000_000L));
        return world;
    }

    @Test
    void copiesEverythingButTheLockedSessionLock() throws IOException {
        Path world = world();
        Path copy = dir.resolve("copy");
        // As a running game holds it; on Windows this lock makes the file unreadable.
        try (FileChannel channel = FileChannel.open(world.resolve("session.lock"), StandardOpenOption.WRITE);
             FileLock lock = channel.lock()) {
            assertTrue(TreeCopy.copy(world, copy, new BackupProcess.Canceller()));
        }
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(copy.resolve("level.dat")));
        assertEquals(8192, Files.size(copy.resolve("region/r.0.0.mca")));
        assertArrayEquals(new byte[] {9}, Files.readAllBytes(copy.resolve("dimensions/minecraft/overworld/region/r.1.0.mca")));
        assertTrue(Files.isRegularFile(copy.resolve(".hidden")));
        assertTrue(Files.isDirectory(copy.resolve("data/empty")));
        assertFalse(Files.exists(copy.resolve("session.lock")));
        assertEquals(1_600_000_000_000L, Files.getLastModifiedTime(copy.resolve("level.dat")).toMillis());
    }

    @Test
    void aCancelledCopyStops() throws IOException {
        Path world = world();
        BackupProcess.Canceller canceller = new BackupProcess.Canceller();
        canceller.cancel("Tester");
        assertFalse(TreeCopy.copy(world, dir.resolve("copy"), canceller));
        assertFalse(Files.exists(dir.resolve("copy/level.dat")));
    }

    @Test
    void aFolderMovedByCopyingKeepsEverythingAndLeavesNothingBehind() throws IOException {
        Path world = world();
        Path to = dir.resolve("rollback/My World__old");
        Files.createDirectories(to.getParent());
        BackupProcess.moveByCopying(world, to);
        assertFalse(Files.exists(world));
        assertFalse(Files.exists(dir.resolve("rollback/My World__old.dragonbackup-moving")));
        assertTrue(Files.isRegularFile(to.resolve("session.lock")), "a closed world moves whole");
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(to.resolve("level.dat")));
        assertTrue(Files.isDirectory(to.resolve("data/empty")));
    }
}
