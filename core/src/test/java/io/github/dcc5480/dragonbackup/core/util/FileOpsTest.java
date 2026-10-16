package io.github.dcc5480.dragonbackup.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Moving a folder to another drive, where it can only be copied (FileOps.copyThenDelete). */
class FileOpsTest {
    @TempDir
    Path dir;

    @Test
    void aFolderMovedByCopyingArrivesWholeAndLeavesNothingBehind() throws IOException {
        Path from = dir.resolve("World");
        Files.createDirectories(from.resolve("region"));
        Files.createDirectories(from.resolve("data/empty"));
        Files.write(from.resolve("level.dat"), new byte[] {1, 2, 3});
        Files.write(from.resolve("region/r.0.0.mca"), new byte[4096]);
        Files.setLastModifiedTime(from.resolve("level.dat"), FileTime.fromMillis(1_600_000_000_000L));
        Path to = dir.resolve("other/World__old");
        Files.createDirectories(to.getParent());

        assertEquals(to, FileOps.copyThenDelete(from, to));
        assertFalse(Files.exists(from));
        assertFalse(Files.exists(dir.resolve("other/World__old.dragonbackup-moving")));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(to.resolve("level.dat")));
        assertEquals(4096, Files.size(to.resolve("region/r.0.0.mca")));
        assertTrue(Files.isDirectory(to.resolve("data/empty")));
        assertEquals(1_600_000_000_000L, Files.getLastModifiedTime(to.resolve("level.dat")).toMillis());
    }

    @Test
    void aFailedCopyLeavesTheOriginalAndNoPartialTarget() throws IOException {
        Path from = dir.resolve("World");
        Files.createDirectories(from);
        Files.write(from.resolve("level.dat"), new byte[] {1});
        // The partial copy cannot be renamed into place: a file holds the target's name.
        Path to = dir.resolve("World__old");
        Files.write(to, new byte[0]);

        assertThrows(IOException.class, () -> FileOps.copyThenDelete(from, to));
        assertTrue(Files.isRegularFile(from.resolve("level.dat")));
        assertFalse(Files.exists(dir.resolve("World__old.dragonbackup-moving")));
    }

    /** With DRAGONBACKUP_OTHER_DRIVE set to a folder on another drive: a real move there and back. */
    @Test
    @EnabledIfEnvironmentVariable(named = "DRAGONBACKUP_OTHER_DRIVE", matches = ".+")
    void aFolderMovesToAnotherDriveAndBack() throws IOException {
        Path other = Files.createTempDirectory(Paths.get(System.getenv("DRAGONBACKUP_OTHER_DRIVE")), "fileops");
        try {
            assertFalse(Files.getFileStore(other).equals(Files.getFileStore(dir)), "not another drive");
            Path from = dir.resolve("World");
            Files.createDirectories(from.resolve("region"));
            Files.write(from.resolve("region/r.0.0.mca"), new byte[] {7});
            Path there = FileOps.moveWithRetries(from, other.resolve("World"));
            assertFalse(Files.exists(from));
            Path back = FileOps.moveWithRetries(there, dir.resolve("World2"));
            assertFalse(Files.exists(there));
            assertArrayEquals(new byte[] {7}, Files.readAllBytes(back.resolve("region/r.0.0.mca")));
        } finally {
            FileOps.deleteWithRetries(other);
        }
    }
}
