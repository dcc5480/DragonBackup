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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        Files.write(world.resolve("data/locked.dat"), new byte[] {7});
        assertTrue(world.resolve("data/locked.dat").toFile().setReadOnly());  // forced and deleted all the same (Windows)
        Path to = dir.resolve("rollback/My World__old");
        Files.createDirectories(to.getParent());
        BackupProcess.moveByCopying(world, to);
        assertArrayEquals(new byte[] {7}, Files.readAllBytes(to.resolve("data/locked.dat")));
        assertFalse(Files.exists(world));
        assertFalse(Files.exists(dir.resolve("rollback/My World__old.dragonbackup-moving")));
        assertTrue(Files.isRegularFile(to.resolve("session.lock")), "a closed world moves whole");
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(to.resolve("level.dat")));
        assertTrue(Files.isDirectory(to.resolve("data/empty")));
    }

    @Test
    void aSmallFileWrittenDurablyReplacesTheOldOneWhole() throws IOException {
        Path queue = dir.resolve("backups/orphaned-data.json");
        BackupProcess.writeDurably(queue, "{\"entries\":[1]}");
        BackupProcess.writeDurably(queue, "{\"entries\":[]}");
        assertEquals("{\"entries\":[]}", new String(Files.readAllBytes(queue), StandardCharsets.UTF_8));
        assertFalse(Files.exists(dir.resolve("backups/orphaned-data.json.tmp")));
    }

    @Test
    void aRestoreSessionHoldingWhatItReplacedIsToldApart() throws IOException {
        Path session = dir.resolve("dragonbackup_restore_1");
        Files.createDirectories(session.resolve("My World"));
        Files.createDirectories(session.resolve("rollback"));
        assertFalse(BackupProcess.holdsReplaced(session), "only the restored world, and nothing moved aside yet");
        Files.createDirectories(session.resolve("rollback/My World__dragonbackup_old_1"));
        assertTrue(BackupProcess.holdsReplaced(session));
        Path chunks = dir.resolve("dragonbackup_restore_2/rollback-chunks");
        Files.createDirectories(chunks);
        Files.write(chunks.resolve("r.0.0.mca"), new byte[1]);
        assertTrue(BackupProcess.holdsReplaced(chunks.getParent()));
    }

    /** What the default rules and a rule file leave out of a world's backup, as the engine decides it. */
    private Predicate<String> engineFilter(Path world) throws IOException {
        Path rules = dir.resolve("world-backup.txt");
        Files.write(rules, "data/somemod_cache/\n".getBytes(StandardCharsets.UTF_8));
        return io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy.worldCopyFilter(world, rules, dir.resolve("store"));
    }

    private Path worldWithLeftOuts() throws IOException {
        Path world = world();
        Files.createDirectories(world.resolve("backups"));
        Files.write(world.resolve("backups/big.zip"), new byte[4096]);
        Files.createDirectories(world.resolve("data/somemod_cache"));
        Files.write(world.resolve("data/somemod_cache/x"), new byte[1]);
        Files.write(world.resolve("data/villages.dat"), new byte[1]);
        Files.createDirectories(world.resolve("playerdata"));
        Files.write(world.resolve("playerdata/u.dat"), new byte[1]);
        Files.createDirectories(world.resolve("keys_DO_NOT_SEND"));
        Files.write(world.resolve("keys_DO_NOT_SEND/k"), new byte[1]);
        return world;
    }

    @Test
    void theEngineFilterLeavesOutWhatTheBackupDoes() throws IOException {
        Path world = worldWithLeftOuts();
        Predicate<String> leaveOut = engineFilter(world);
        assertTrue(leaveOut.test("backups/"));
        assertTrue(leaveOut.test("data/somemod_cache/"));
        assertTrue(leaveOut.test("keys_DO_NOT_SEND/"));
        assertFalse(leaveOut.test("playerdata/"), "private files are backed up, privately");
        assertFalse(leaveOut.test("playerdata/u.dat"));
        assertFalse(leaveOut.test("data/"));
        assertFalse(leaveOut.test("level.dat"));
        assertFalse(leaveOut.test("region/r.0.0.mca"));
    }

    @Test
    void aFilteredCopyLeavesOutWhatTheBackupWould() throws IOException {
        Path world = worldWithLeftOuts();
        Path copy = dir.resolve("copy");
        assertTrue(TreeCopy.copy(world, copy, new BackupProcess.Canceller(), engineFilter(world)));
        assertFalse(Files.exists(copy.resolve("backups")));
        assertFalse(Files.exists(copy.resolve("data/somemod_cache")));
        assertFalse(Files.exists(copy.resolve("keys_DO_NOT_SEND")));
        assertTrue(Files.isRegularFile(copy.resolve("data/villages.dat")));
        assertTrue(Files.isRegularFile(copy.resolve("playerdata/u.dat")));
        assertTrue(Files.isRegularFile(copy.resolve("region/r.0.0.mca")));
    }

    @Test
    void theJavaCopyGoesThroughTheLinksTheBackupDoes() throws IOException {
        Path world = world();
        Path shared = dir.resolve("fast-drive/region");
        Files.createDirectories(shared);
        Files.write(shared.resolve("r.1.1.mca"), new byte[] {7});
        Files.delete(world.resolve("region/r.0.0.mca"));
        Files.delete(world.resolve("region"));
        try {
            Files.createSymbolicLink(world.resolve("region"), shared);
        } catch (IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "this system makes no symbolic links");
        }
        Files.createSymbolicLink(world.resolve("loop"), world);
        Predicate<String> follows = rel -> rel.equals("region") || rel.equals("loop");
        assertEquals(new java.util.HashSet<String>(java.util.Arrays.asList("loop", "region")),
            new java.util.HashSet<String>(TreeCopy.followedLinks(world, follows, null)));
        Path copy = dir.resolve("copy");
        assertTrue(TreeCopy.copy(world, copy, new BackupProcess.Canceller(), null, follows));
        assertFalse(Files.isSymbolicLink(copy.resolve("region")));
        assertArrayEquals(new byte[] {7}, Files.readAllBytes(copy.resolve("region/r.1.1.mca")));
        assertTrue(Files.isSymbolicLink(copy.resolve("loop")), "a loop stays a link");
    }

    @Test
    void aCpPlanCopiesFoldersWholeExceptThoseWithSomethingLeftOut() throws IOException {
        Path world = worldWithLeftOuts();
        Map<String, List<Path>> plan = TreeCopy.plan(world, engineFilter(world));
        assertEquals(new ArrayList<String>(java.util.Arrays.asList("", "data/")), new ArrayList<String>(plan.keySet()));
        List<String> top = names(plan.get(""));
        assertTrue(top.contains("region") && top.contains("playerdata") && top.contains("level.dat"), top.toString());
        assertFalse(top.contains("backups") || top.contains("keys_DO_NOT_SEND") || top.contains("data"), top.toString());
        assertEquals(java.util.Arrays.asList("empty", "villages.dat"), names(plan.get("data/")));
        assertNull(TreeCopy.plan(world, rel -> false), "nothing left out: one copy of the whole folder");
    }

    private static List<String> names(List<Path> paths) {
        List<String> out = new ArrayList<String>();
        for (Path p : paths) {
            out.add(p.getFileName().toString());
        }
        java.util.Collections.sort(out);
        return out;
    }
}
