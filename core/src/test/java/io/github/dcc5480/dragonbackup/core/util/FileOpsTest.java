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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Moving a folder to another drive, where it can only be copied (FileOps.copyThenDelete). */
class FileOpsTest {
    @TempDir
    Path dir;

    /** Makes a symbolic link; false where the system makes none (Windows without developer mode). */
    static boolean link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }

    @Test
    void aLinkToAFileDoesNotStopALinkToItsFolder() throws IOException {
        Path elsewhere = dir.resolve("elsewhere");
        Files.createDirectories(elsewhere);
        Files.write(elsewhere.resolve("big.dat"), new byte[] {1});
        Path world = dir.resolve("world");
        Files.createDirectories(world);
        assumeTrue(link(world.resolve("file-link"), elsewhere.resolve("big.dat")), "this system makes no symbolic links");
        assertTrue(link(world.resolve("folder-link"), elsewhere));
        assertTrue(link(world.resolve("again"), elsewhere));
        java.util.Set<Path> seen = FileOps.seenFrom(world);
        assertTrue(FileOps.followable(world.resolve("file-link"), seen));
        assertTrue(FileOps.followable(world.resolve("folder-link"), seen), "whichever the walk meets first");
        assertFalse(FileOps.followable(world.resolve("again"), seen), "a folder already gone through");
    }

    @Test
    void aFilteredCopyGoesThroughTheLinksItsRulesName() throws IOException {
        Path shared = dir.resolve("shared-mods");
        Files.createDirectories(shared.resolve("sub"));
        Files.write(shared.resolve("sub/b.jar"), new byte[] {2});
        Path elsewhere = dir.resolve("options-elsewhere.txt");
        Files.write(elsewhere, new byte[] {3});
        Path game = dir.resolve("game");
        Files.createDirectories(game);
        assumeTrue(link(game.resolve("mods"), shared), "this system makes no symbolic links");
        assertTrue(link(game.resolve("options.txt"), elsewhere));
        assertTrue(link(game.resolve("loop"), game));
        assertTrue(link(game.resolve("other"), shared));  // named by no rule
        io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy policy = new io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy(
                java.util.Collections.<String>emptyList(), java.util.Arrays.asList(">/mods", ">options.txt", ">loop"),
                java.util.Collections.<Path>emptyList(), java.util.Collections.<Path>emptyList());
        for (boolean hardLinks : new boolean[] {false, true}) {
            Path out = dir.resolve("out-" + hardLinks);
            FileOps.copyFiltered(game, out, policy, hardLinks);
            assertFalse(Files.isSymbolicLink(out.resolve("mods")));
            assertArrayEquals(new byte[] {2}, Files.readAllBytes(out.resolve("mods/sub/b.jar")));
            assertFalse(Files.isSymbolicLink(out.resolve("options.txt")));
            assertArrayEquals(new byte[] {3}, Files.readAllBytes(out.resolve("options.txt")));
            assertTrue(Files.isSymbolicLink(out.resolve("loop")), "a link to a folder holding it stays a link");
            assertTrue(Files.isSymbolicLink(out.resolve("other")));
        }
    }

    @Test
    void aFolderMovedByCopyingArrivesWholeAndLeavesNothingBehind() throws IOException {
        Path from = dir.resolve("World");
        Files.createDirectories(from.resolve("region"));
        Files.createDirectories(from.resolve("data/empty"));
        Files.write(from.resolve("level.dat"), new byte[] {1, 2, 3});
        Files.write(from.resolve("region/r.0.0.mca"), new byte[4096]);
        Files.setLastModifiedTime(from.resolve("level.dat"), FileTime.fromMillis(1_600_000_000_000L));
        Files.write(from.resolve("data/locked.dat"), new byte[] {7});
        assertTrue(from.resolve("data/locked.dat").toFile().setReadOnly());  // forced and deleted all the same
        Path to = dir.resolve("other/World__old");
        Files.createDirectories(to.getParent());

        assertEquals(to, FileOps.copyThenDelete(from, to));
        assertArrayEquals(new byte[] {7}, Files.readAllBytes(to.resolve("data/locked.dat")));
        assertFalse(Files.exists(from));
        assertFalse(Files.exists(dir.resolve("other/World__old.dragonbackup-moving")));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(to.resolve("level.dat")));
        assertEquals(4096, Files.size(to.resolve("region/r.0.0.mca")));
        assertTrue(Files.isDirectory(to.resolve("data/empty")));
        assertEquals(1_600_000_000_000L, Files.getLastModifiedTime(to.resolve("level.dat")).toMillis());
    }

    @Test
    void deletingAFolderLeavesAReadOnlyFileALinkInItLeadsTo() throws IOException {
        Path mine = dir.resolve("mine.txt");
        Files.write(mine, new byte[] {1});
        assertTrue(mine.toFile().setReadOnly());
        Path copy = dir.resolve("copy");
        Files.createDirectories(copy);
        assumeTrue(link(copy.resolve("link"), mine));
        FileOps.deleteWithRetries(copy);
        assertFalse(Files.exists(copy));
        assertTrue(Files.exists(mine));
        assertFalse(mine.toFile().canWrite(), "still read-only");
    }

    @Test
    void aFailedCopyLeavesTheOriginalAndNoPartialTarget() throws IOException {
        Path from = dir.resolve("World");
        Files.createDirectories(from);
        Files.write(from.resolve("level.dat"), new byte[] {1});
        // The copy cannot be made: a file stands where the target's folder would be.
        Files.write(dir.resolve("blocked"), new byte[0]);
        Path to = dir.resolve("blocked/World__old");

        assertThrows(IOException.class, () -> FileOps.copyThenDelete(from, to));
        assertTrue(Files.isRegularFile(from.resolve("level.dat")));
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
