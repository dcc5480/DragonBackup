package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.diff.DiffDictionaries;
import io.github.dcc5480.dragonbackup.core.diff.Op;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How the store keeps things, piece by piece: diffs, payload deltas, re-saved chunks' fields,
 *  file versions, and which manifest entries a restore writes nothing for. */
class StoreFormatsTest {
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    static List<Object> list(Object... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    // -- diffs ------------------------------------------------------------------------

    @Test
    void pathPiecesJoinBackExactly() {
        for (String path : new String[]{"", "LastUpdate", "Level.Sections[Y=3].BlockStates", "Entities[0].Motion[2]", "a\\.b.c\\\\.d[1]",
            "\\0.x", "Level.TileTicks[54]", "x[133,-17].y", "data[uuid=1-2].z", ".lead", "[3]", "[07].a", "a..b", "a[", "a]b",
            "k[2147483648]", "Items[slot=3].tag.display.Name", "a[1]b", "trailing\\"}) {
            assertEquals(path, String.join("", DiffCodec.pathPieces(path)), path);
        }
    }

    @Test
    void compactLayoutRoundTripsOperationsExactly() throws IOException {
        List<Op> ops = Arrays.asList(
            new Op("Level.Sections[Y=3].BlockLight", Op.Kind.ARRAY_PATCH,
                map("type", "ByteArray", "patches", list(list(5L, -3L), list(9L, 127L), list(2L, 0L)))),
            new Op("Level.Sections[Y=3].SkyLight", Op.Kind.ARRAY_PATCH, map("type", "IntArray", "patches", list(list(0L, -70000L)))),
            new Op("Level.Heightmaps.X", Op.Kind.ARRAY_PATCH, map("type", "LongArray", "patches", list(list(1L, 1L << 62), list(3L, -1L)))),
            new Op("Level.Odd", Op.Kind.ARRAY_PATCH, map("type", "ByteArray", "patches", list(list(1L, 300L)))),  // kept as a map
            new Op("Level.Other", Op.Kind.ARRAY_PATCH, map("type", "ByteArray", "patches", list(), "extra", 1L)),
            new Op("Level.Sections[Y=3]", Op.Kind.DELETE, null),
            new Op("Level.Entities[0].Pos[1]", Op.Kind.SET, 64.5),
            new Op("Level.Entities[0].Pos[2]", Op.Kind.SET, 1.25),
            new Op("x[133,-17].y", Op.Kind.SET, "v"),
            new Op("", Op.Kind.REPLACE, map("a", 1)));
        Diff diff = new Diff(":12", ops, true, "", "gzip");
        Diff decoded = DiffCodec.deserialize(DiffCodec.serialize(diff));
        assertEquals(":12", decoded.base);
        assertTrue(decoded.hasFileMeta);
        assertEquals("", decoded.fileRoot);
        assertEquals("gzip", decoded.fileContainer);
        assertEquals(ops.size(), decoded.ops.size());
        for (int i = 0; i < ops.size(); i++) {
            assertEquals(ops.get(i).path, decoded.ops.get(i).path);
            assertEquals(ops.get(i).kind, decoded.ops.get(i).kind);
        }
        for (int i : new int[]{0, 2, 3, 4}) {
            assertEquals(ops.get(i).value, decoded.ops.get(i).value, ops.get(i).path);
        }
        Diff other = new Diff("region/r.0.0.mca:1,2:3", ops.subList(0, 1));
        assertEquals("region/r.0.0.mca:1,2:3", DiffCodec.deserialize(DiffCodec.serialize(other)).base);
    }

    @Test
    void theDictionaryCompressesDiffsAndOlderLayoutsAreRefused() throws IOException {
        Diff d = new Diff(":3", Collections.singletonList(new Op("Level.LastUpdate", Op.Kind.SET, 5L)));
        byte[] msg = DiffCodec.packCompact(d);
        byte[] stored = DiffDictionaries.encodeCompact(msg);
        assertTrue(DiffDictionaries.isCompact(stored));
        assertArrayEquals(msg, DiffDictionaries.decode(stored));
        assertTrue(stored.length < Compression.zlibCompress(msg, 6).length, "the dictionary knows the common keys and paths");
        IOException old = assertThrows(IOException.class, () -> DiffDictionaries.decode(Compression.zlibCompress(msg, 6)));
        assertTrue(old.getMessage().contains("before store format 4"), old.getMessage());
        byte[] unknown = stored.clone();
        unknown[1] = 99;
        IOException e = assertThrows(IOException.class, () -> DiffDictionaries.decode(unknown));
        assertTrue(e.getMessage().contains("dictionary 99"), e.getMessage());
    }

    // -- payload deltas ---------------------------------------------------------------

    static Map<String, Object> basePayload() {
        return map(
            "regions", map(
                "region/r.0.0.mca", map("0,0", 0L, "1,0", 0L, "_ts", list(1L, 2L)),
                "region/r.1.0.mca", map("0,0", 0L)),
            "other_files", map("level.dat", 0L, "data/raids.dat", map("ref", 0L, "mode", 420L)));
    }

    @Test
    void payloadDeltasRoundTripChangesAdditionsAndRemovals() {
        Map<String, Object> next = map(
            "regions", map(
                "region/r.0.0.mca", map("0,0", "D:1:0", "_ts", list(1L, 3L), "2,0", 1L),  // changed, added, 1,0 removed
                "region/r.2.0.mca", map("5,5", 1L)),                                     // new region; r.1.0 removed
            "other_files", map("level.dat", "D:1:0", "stats/x.json", 1L));               // raids.dat removed
        Map<String, Object> delta = Manifests.delta(basePayload(), next);
        assertNotNull(delta);
        @SuppressWarnings("unchecked")
        Map<String, Object> regions = (Map<String, Object>) delta.get("regions");
        assertEquals(map("0,0", "D:1:0", "_ts", list(1L, 3L), "2,0", 1L, "1,0", null), regions.get("region/r.0.0.mca"));
        assertTrue(regions.containsKey("region/r.1.0.mca") && regions.get("region/r.1.0.mca") == null);
        assertEquals(next, Manifests.applyDelta(basePayload(), delta));
        assertEquals(map("regions", map(), "other_files", map()), Manifests.delta(basePayload(), basePayload()));
    }

    /** A payload as read from disk (region entries as ChunkMap) or as plain maps. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asRead(Map<String, Object> p, boolean chunkMaps) throws IOException {
        Map<String, Object> copy = io.github.dcc5480.dragonbackup.core.util.Json.parsePayload(new java.io.ByteArrayInputStream(
                io.github.dcc5480.dragonbackup.core.util.Json.write(p, false).getBytes(StandardCharsets.UTF_8)));
        if (!chunkMaps) {
            Map<String, Object> regions = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) copy.get("regions")).entrySet()) {
                regions.put(e.getKey(), new LinkedHashMap<>((Map<String, Object>) e.getValue()));
            }
            copy.put("regions", regions);
        }
        return copy;
    }

    @Test
    @SuppressWarnings("unchecked")
    void deltasOfCompactAndPlainEntriesAgree() throws IOException {
        java.util.Random random = new java.util.Random(3);
        for (int round = 0; round < 20; round++) {
            Map<String, Object> base = io.github.dcc5480.dragonbackup.core.util.ChunkMapTest.payload(random, 6);
            Map<String, Object> next = asRead(base, false);
            Map<String, Object> regions = (Map<String, Object>) next.get("regions");
            List<String> names = new ArrayList<>(regions.keySet());
            regions.remove(names.get(0));
            Map<String, Object> changed = (Map<String, Object>) regions.get(names.get(1));
            changed.remove(changed.keySet().iterator().next());
            changed.put("_ts", (long) round);
            changed.put("31,31", "D:" + (500 + round) + ":2");
            changed.put("_vol", map("31,31", 3L));
            regions.put("region/new." + round + ".mca", map("0,0", 9L));
            for (boolean compactBase : new boolean[]{true, false}) {
                for (boolean compactNext : new boolean[]{true, false}) {
                    Map<String, Object> b = asRead(base, compactBase);
                    Map<String, Object> n = asRead(next, compactNext);
                    Map<String, Object> delta = Manifests.delta(b, n);
                    assertNotNull(delta);
                    assertEquals(3, ((Map<String, Object>) delta.get("regions")).size(), "removed, changed, new (and none else)");
                    assertTrue(Manifests.jsonEquals(n, Manifests.applyDelta(asRead(base, compactBase), delta)));
                    assertTrue(Manifests.jsonEquals(n, asRead(next, !compactNext)), "compact and plain entries compare equal");
                    assertFalse(Manifests.jsonEquals(b, n));
                }
            }
        }
    }

    @Test
    void valuesADeltaCannotExpressKeepThePayloadFull() {
        assertNull(Manifests.delta(basePayload(), map("regions", map("region/r.0.0.mca", map("0,0", null)), "other_files", map())));
        assertNull(Manifests.delta(basePayload(), map("regions", map(), "other_files", map("level.dat", null))));
        assertNull(Manifests.delta(map("regions", map("r", list(1L))), map("regions", map("r", list(2L)))));
    }

    // -- re-saved chunks (store format 5) ---------------------------------------------

    static byte[] firstChunk(String version, String folder, boolean terrain) throws IOException {
        Path dir = Paths.get("..", "tests", "fixtures", "corpus", version, folder);
        List<Path> paths = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.bin")) {
            s.forEach(paths::add);
        }
        paths.sort(null);
        for (Path p : paths) {
            if (folder.equals("pairs") && !p.getFileName().toString().endsWith(".a.bin")) {
                continue;
            }
            byte[] raw = Compression.decompressChunk(Files.readAllBytes(p));
            if (!terrain || VolatileFields.locate(raw) != null) {
                return raw;
            }
        }
        throw new AssertionError("no such chunk in " + dir);
    }

    @Test
    void volatileFieldsAreFoundInBothChunkLayouts() throws IOException {
        VolatileFields.Located modern = VolatileFields.locate(firstChunk("26.3", "pairs", true));
        assertEquals("", modern.prefix);
        VolatileFields.Located old = VolatileFields.locate(firstChunk("1.7.10", "chunks", false));
        assertEquals("Level.", old.prefix);
        assertEquals(Arrays.asList("LastUpdate", "InhabitedTime"), new ArrayList<>(old.values.keySet()));
        assertNull(VolatileFields.locate(new byte[]{0x0a, 0, 0, 0}), "a compound without them");
    }

    @Test
    void damagedChunksAreNotSearchedForever() {
        // An array or list whose length wraps around to before itself, and nesting without end.
        for (int tag : new int[] {7, 9, 11, 12}) {
            byte[] elements = tag == 9 ? new byte[] {6} : new byte[0];
            for (int length : new int[] {0x7fffffff, 0x3fffffff, 0x1fffffff, 0x1ffffffe, 0x3ffffffe, -8}) {
                java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(64);
                b.put(new byte[] {10, 0, 0, (byte) tag, 0, 1, 'a'}).put(elements).putInt(length);
                org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                    () -> assertNull(VolatileFields.locate(b.array())), tag + " of " + length);
            }
        }
        byte[] deep = new byte[400000];
        deep[0] = 10;
        for (int i = 3; i + 4 <= deep.length; i += 4) {
            deep[i] = 10;
            deep[i + 2] = 1;
            deep[i + 3] = 'a';
        }
        assertNull(VolatileFields.locate(deep));
    }

    static Map<String, Long> fields(Long lastUpdate, Long inhabited) {
        Map<String, Long> m = new LinkedHashMap<>();
        if (lastUpdate != null) {
            m.put("LastUpdate", lastUpdate);
        }
        if (inhabited != null) {
            m.put("InhabitedTime", inhabited);
        }
        return m;
    }

    @Test
    void volatileRowsRoundTripAndDetectDamage() throws IOException {
        Map<Integer, Map<String, Long>> entries = new LinkedHashMap<>();
        entries.put(0, fields(123456789L, 0L));
        entries.put(5, fields(-5L, Long.MAX_VALUE));
        entries.put(1023, fields(Long.MIN_VALUE, null));
        entries.put(700, fields(null, -1L));
        byte[] row = VolatileFields.encodeRow(entries);
        assertEquals(entries, VolatileFields.decodeRow(row));
        Map<Integer, Map<String, Long>> small = new LinkedHashMap<>();
        small.put(3, fields(72000L, 1200L));
        assertTrue(VolatileFields.encodeRow(small).length < 20);
        byte[] damaged = row.clone();
        damaged[3] ^= 1;
        assertThrows(IOException.class, () -> VolatileFields.decodeRow(damaged));
    }

    // -- file versions (store format 8) -----------------------------------------------

    static byte[] bytes(String prefix, int zeros) {
        byte[] p = prefix.getBytes(StandardCharsets.ISO_8859_1);
        return Arrays.copyOf(p, p.length + zeros);
    }

    @Test
    void alreadyCompressedFormatsAreRecognised() {
        assertTrue(FileEncoding.alreadyCompressed(bytes("PK\u0003\u0004", 200)), "jar, zip");
        assertTrue(FileEncoding.alreadyCompressed(bytes("\u001f\u008b\u0008", 200)), "gzip NBT");
        assertTrue(FileEncoding.alreadyCompressed(bytes("x\u009c", 200)), "zlib");
        assertTrue(FileEncoding.alreadyCompressed(bytes("\u0089PNG\r\n", 200)));
        assertTrue(FileEncoding.alreadyCompressed(bytes("RIFF\0\0\0\0WEBPVP8 ", 0)));
        assertTrue(FileEncoding.alreadyCompressed(bytes("\0\0\0 ftypisom", 20)));
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            text.append("x = 1\n");
        }
        assertFalse(FileEncoding.alreadyCompressed(text.toString().getBytes(StandardCharsets.US_ASCII)), "text starting with 'x'");
        assertFalse(FileEncoding.alreadyCompressed(bytes("\n\0\0", 200)), "uncompressed NBT");
    }

    @Test
    void fullVersionsAreDeflatedWhenThatHelps() throws IOException {
        byte[] tiny = "tiny".getBytes(StandardCharsets.US_ASCII);
        assertEquals(FileEncoding.RAW, FileEncoding.encodeFull(tiny).encoding);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            sb.append("option=value\n");
        }
        byte[] text = sb.toString().getBytes(StandardCharsets.US_ASCII);
        FileEncoding.Encoded encoded = FileEncoding.encodeFull(text);
        assertEquals(FileEncoding.DEFLATE, encoded.encoding);
        assertArrayEquals(text, FileEncoding.inflate(encoded.data, 0));
        byte[] jar = bytes("PK\u0003\u0004", 0);
        jar = Arrays.copyOf(jar, 1004);
        Arrays.fill(jar, 4, 1004, (byte) 'a');
        FileEncoding.Encoded stored = FileEncoding.encodeFull(jar);
        assertEquals(FileEncoding.RAW, stored.encoding);
        assertArrayEquals(jar, stored.data);
    }

    // -- restores ---------------------------------------------------------------------

    @Test
    void defaultRestoreRulesKeepStoresOtherBackupsAndWorlds() {
        for (String kept : new String[]{"dragon_backups/", "_environments/", "[Bb]ackup/", "[Bb]ackups/", "dragonbackup-ops.json"}) {
            assertTrue(Preserve.DEFAULT_RESTORE_PATTERNS.contains(kept), kept);
            assertTrue(Preserve.DEFAULT_ENVIRONMENT_RESTORE_PATTERNS.contains(kept), kept);
            assertFalse(Preserve.DEFAULT_ENVIRONMENT_RESTORE_PATTERNS.contains("!" + kept), kept);
        }
        for (String world : new String[]{"/saves/", "/world/", "/world_nether/", "/world_the_end/"}) {
            assertTrue(Preserve.DEFAULT_ENVIRONMENT_RESTORE_PATTERNS.contains(world), world);
            assertFalse(Preserve.DEFAULT_RESTORE_PATTERNS.contains(world), world);
        }
    }

    @Test
    void entriesARestoreWritesNothingForAreNotCheckedForWindowsNames() {
        // A file deleted in a later snapshot stays in its manifest as a removal marker; a
        // restore writes nothing for it, so its name must not fail a restore on Windows.
        assertFalse(Restorer.writesNothing(0L, false));
        assertTrue(Restorer.writesNothing("R:0", false));
        assertTrue(Restorer.writesNothing("RD:1:0", false));
        assertTrue(Restorer.writesNothing(map("_ts", 0L, "0,0", "R:0"), true));
        assertFalse(Restorer.writesNothing(map("0,0", "R:0", "0,1", 1L), true));
        assertFalse(Restorer.writesNothing(map("_empty", true, "0,0", "R:0"), true));
    }
}
