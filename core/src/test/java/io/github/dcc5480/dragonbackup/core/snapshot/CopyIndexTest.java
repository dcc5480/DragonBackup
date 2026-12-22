package io.github.dcc5480.dragonbackup.core.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a temporary copy leaves out by a store's copy index (CopyIndex.open): the engine's own rules for files not read again. */
class CopyIndexTest {
    private static final long HOUR = 3_600_000L;

    private static Path file(Path root, String rel, byte[] data, long mtime) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.write(p, data);
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
        return p;
    }

    private static CopyIndex.Entry entryOf(Path p, boolean region) throws IOException {
        long size = Files.size(p);
        String sample = region || size >= SnapshotCreator.SAMPLE_MIN ? SnapshotCreator.sample(p, size) : null;
        return new CopyIndex.Entry(size, Files.getLastModifiedTime(p).toMillis(), sample, region ? null : SnapshotCreator.fileMode(p), region);
    }

    /** A store whose newest snapshot is version, indexed with entries. */
    private static Path store(Path dir, int version, long skipBefore, long fullReadDue, Map<String, CopyIndex.Entry> entries) throws IOException {
        Path store = dir.resolve("store");
        Files.createDirectories(store.resolve("snapshots"));
        Files.write(store.resolve("snapshots").resolve("2026-11-29T00-00-00Z_" + version + ".json"), new byte[]{'{', '}'});
        CopyIndex.write(store, version, skipBefore, fullReadDue, entries);
        return store;
    }

    @Test
    void filesAsTheSnapshotRecordedThemStayOut(@TempDir Path dir) throws IOException {
        long now = System.currentTimeMillis();
        Path world = dir.resolve("world");
        Path same = file(world, "data/same.dat", "same".getBytes(), now - HOUR);
        Path grown = file(world, "data/grown.dat", "grown".getBytes(), now - HOUR);
        Path recent = file(world, "data/recent.dat", "recent".getBytes(), now - 1000);
        Path region = file(world, "region/r.0.0.mca", new byte[3 * 4096], now - HOUR);
        Path moved = file(world, "region/r.1.0.mca", new byte[3 * 4096], now - HOUR);
        Map<String, CopyIndex.Entry> entries = new HashMap<>();
        entries.put("data/same.dat", entryOf(same, false));
        entries.put("data/grown.dat", entryOf(grown, false));
        entries.put("data/recent.dat", entryOf(recent, false));
        entries.put("region/r.0.0.mca", entryOf(region, true));
        CopyIndex.Entry r1 = entryOf(moved, true);
        entries.put("region/r.1.0.mca", new CopyIndex.Entry(r1.size, r1.mtime, "0000000000000000", null, true));
        Path store = store(dir, 4, now - 60_000, now + 20 * HOUR, entries);
        Files.write(grown, "grown more".getBytes());
        Files.setLastModifiedTime(grown, FileTime.fromMillis(now - HOUR));

        Path carriedOut = dir.resolve("carried.json");
        CopyIndex.Skips skips = CopyIndex.open(store, carriedOut, false);
        assertNotNull(skips);
        assertTrue(skips.test(world, "data/same.dat"));
        assertTrue(skips.test(world, "region/r.0.0.mca"));
        assertFalse(skips.test(world, "data/grown.dat"), "another size");
        assertFalse(skips.test(world, "data/recent.dat"), "modified after the snapshot began reading");
        assertFalse(skips.test(world, "region/r.1.0.mca"), "another sample");
        assertFalse(skips.test(world, "data/"), "folders are walked");
        assertFalse(skips.test(world, "data/new.dat"), "not in the index");
        skips.close();

        CopyIndex.Carried carried = CopyIndex.readCarried(carriedOut);
        assertEquals(4, carried.version);
        assertEquals(2, carried.files.size());
        assertEquals(entries.get("data/same.dat").mtime, carried.files.get("data/same.dat").mtime);
        assertTrue(carried.files.get("region/r.0.0.mca").region);
    }

    @Test
    void aBundleKeysEachFolderByItsName(@TempDir Path dir) throws IOException {
        long now = System.currentTimeMillis();
        Path nether = dir.resolve("world_nether");
        Path dat = file(nether, "level.dat", "x".getBytes(), now - HOUR);
        Map<String, CopyIndex.Entry> entries = new HashMap<>();
        entries.put("world_nether/level.dat", entryOf(dat, false));
        Path store = store(dir, 0, now - 60_000, now + 20 * HOUR, entries);
        CopyIndex.Skips skips = CopyIndex.open(store, dir.resolve("carried.json"), true);
        assertTrue(skips.test(nether, "level.dat"));
    }

    @Test
    void aFileTheRulesMoveToTheOtherSectionIsCopied(@TempDir Path dir) throws IOException {
        long now = System.currentTimeMillis();
        Path world = dir.resolve("world");
        Path a = file(world, "data/a.dat", "a".getBytes(), now - HOUR);
        Path b = file(world, "data/b.dat", "b".getBytes(), now - HOUR);
        Map<String, CopyIndex.Entry> entries = new HashMap<>();
        entries.put("data/a.dat", entryOf(a, false));
        entries.put("data/b.dat", entryOf(b, false));
        Path store = store(dir, 1, now - 60_000, now + 20 * HOUR, entries);
        Path rules = dir.resolve("world-backup.txt");
        Files.write(rules, "?data/a.dat\n".getBytes());
        CopyIndex.Skips skips = CopyIndex.open(store, dir.resolve("carried.json"), false, rules);
        assertFalse(skips.test(world, "data/a.dat"), "to be read into the private section");
        assertTrue(skips.test(world, "data/b.dat"));
    }

    @Test
    void aStaleIndexLeavesNothingOut(@TempDir Path dir) throws IOException {
        long now = System.currentTimeMillis();
        Path world = dir.resolve("world");
        Path same = file(world, "same.dat", "same".getBytes(), now - HOUR);
        Map<String, CopyIndex.Entry> entries = new HashMap<>();
        entries.put("same.dat", entryOf(same, false));

        Path store = store(dir.resolve("a"), 2, now - 60_000, now + 20 * HOUR, entries);
        assertNotNull(CopyIndex.open(store, dir.resolve("c.json"), false));
        // Another snapshot since (a command-line backup, say).
        Files.write(store.resolve("snapshots").resolve("2026-11-29T01-00-00Z_3.json"), new byte[]{'{', '}'});
        assertNull(CopyIndex.open(store, dir.resolve("c.json"), false));

        // The daily read of everything due (or about to be).
        assertNull(CopyIndex.open(store(dir.resolve("b"), 2, now - 60_000, now + 60_000, entries), dir.resolve("c.json"), false));

        // None: a failed backup deleted it.
        Path deleted = store(dir.resolve("c"), 2, now - 60_000, now + 20 * HOUR, entries);
        CopyIndex.delete(deleted);
        assertNull(CopyIndex.open(deleted, dir.resolve("c.json"), false));
    }
}
