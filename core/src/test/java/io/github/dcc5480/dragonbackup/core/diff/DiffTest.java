package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.Lz4Block;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.RawString;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Diffs must reproduce the new version exactly (verify-on-write must never be needed), on the
 * real chunks and files of tests/fixtures/corpus and on hand-built cases; the palette codec
 * reproduces Minecraft's packed arrays exactly.
 */
class DiffTest {
    static final Path FIXTURES = Paths.get("..", "tests", "fixtures");
    static final Path CORPUS = FIXTURES.resolve("corpus");

    static List<Path> glob(Path dir, String suffix) throws IOException {
        if (!Files.isDirectory(dir)) {
            return Collections.emptyList();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(suffix)).sorted().collect(Collectors.toList());
        }
    }

    static List<Path> versions() throws IOException {
        try (Stream<Path> s = Files.list(CORPUS)) {
            return s.filter(Files::isDirectory).sorted().collect(Collectors.toList());
        }
    }

    static List<Path> corpus(String folder, String suffix) throws IOException {
        List<Path> out = new ArrayList<>();
        for (Path v : versions()) {
            out.addAll(glob(v.resolve(folder), suffix));
        }
        return out;
    }

    static String name(Path p) {
        return CORPUS.relativize(p).toString();
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    static NbtList list(Object... items) {
        NbtList l = new NbtList();
        l.addAll(Arrays.asList(items));
        return l;
    }

    /** Diff old to new, send it through the stored layout, apply it, and compare with new. */
    static void expectExact(Map<String, Object> oldNbt, Map<String, Object> newNbt) throws IOException {
        Diff diff = new Diff("t:0", DiffEngine.diff(oldNbt, newNbt));
        Diff restored = DiffCodec.deserialize(DiffCodec.serialize(diff));
        Map<String, Object> base = Nbt.parse(Nbt.write("", oldNbt)).value;
        assertArrayEquals(Nbt.write("", newNbt), Nbt.write("", DiffApply.apply(base, restored.ops)));
    }

    static Diff chunkDiff(byte[] a, byte[] b, ChunkDiffs.VerifyStats stats) throws IOException {
        return ChunkDiffs.computeChunkDiff(ChunkDiffs.replay(a, Collections.emptyList()), a, b, null, "region:0,0:0", stats);
    }

    @Test
    void baseVersionReadsOnlyTheStartOfACompactDiff() throws IOException {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("x", 1);
        a.put("s", "text");
        Map<String, Object> b = new LinkedHashMap<>(a);
        b.put("x", 2);
        List<Op> ops = DiffEngine.diff(a, b);
        assertTrue(!ops.isEmpty());
        for (String base : new String[]{":0", ":5", ":127", ":128", ":255", ":256", ":65535", ":65536", ":" + Integer.MAX_VALUE,
                ":" + (Integer.MAX_VALUE + 1L), ":-1", null, "r:0,0:7"}) {
            for (List<Op> o : Arrays.asList(ops, new ArrayList<Op>())) {
                byte[] stored = DiffCodec.serialize(new Diff(base, o));
                assertEquals(DiffCodec.deserialize(stored).baseVersion(), DiffCodec.baseVersion(stored), base);
            }
        }
    }

    @TestFactory
    Stream<DynamicTest> realChunkPairsDiffExactly() throws IOException {
        return corpus("pairs", ".a.bin").stream().map(a -> DynamicTest.dynamicTest(name(a), () -> {
            byte[] old = Files.readAllBytes(a);
            byte[] next = Files.readAllBytes(a.resolveSibling(a.getFileName().toString().replace(".a.bin", ".b.bin")));
            ChunkDiffs.VerifyStats stats = new ChunkDiffs.VerifyStats();
            Diff diff = chunkDiff(old, next, stats);
            assertNotNull(diff, "diff rejected by verify-on-write");
            assertArrayEquals(next, ChunkDiffs.rebuildBlob(old, Collections.singletonList(DiffCodec.deserialize(diff.serialized))),
                "compressed bytes too");
        }));
    }

    @TestFactory
    Stream<DynamicTest> lz4ChunkPairsDiffExactly() throws IOException {
        return glob(FIXTURES.resolve("lz4"), ".a.bin").stream().map(a -> DynamicTest.dynamicTest(a.getFileName().toString(), () -> {
            byte[] old = Files.readAllBytes(a);
            byte[] next = Files.readAllBytes(a.resolveSibling(a.getFileName().toString().replace(".a.bin", ".b.bin")));
            assertEquals(4, old[4]);
            assertEquals(4, next[4]);
            Diff diff = chunkDiff(old, next, new ChunkDiffs.VerifyStats());
            assertNotNull(diff);
            byte[] rebuilt = ChunkDiffs.rebuildBlob(old, Collections.singletonList(DiffCodec.deserialize(diff.serialized)));
            // The fixtures come from a server: lz4-java's Java compressor, which rebuilds use.
            assertArrayEquals(next, rebuilt);
        }));
    }

    @TestFactory
    Stream<DynamicTest> diffsBetweenUnrelatedChunksVerify() throws IOException {
        // Diffing unrelated chunks exercises every operation.
        return versions().stream().map(v -> DynamicTest.dynamicTest(v.getFileName().toString(), () -> {
            List<Path> chunks = glob(v.resolve("chunks"), ".bin");
            ChunkDiffs.VerifyStats stats = new ChunkDiffs.VerifyStats();
            for (int i = 0; i + 1 < chunks.size(); i++) {
                byte[] a = Files.readAllBytes(chunks.get(i));
                byte[] b = Files.readAllBytes(chunks.get(i + 1));
                if (a[4] == b[4]) {
                    chunkDiff(a, b, stats);
                }
            }
            assertEquals(0, stats.mismatch, "mismatches: " + stats.mismatchSamples);
            assertEquals(0, stats.error);
        }));
    }

    @TestFactory
    Stream<DynamicTest> canonicalizeAndReencodeIsExact() throws IOException {
        return corpus("chunks", ".bin").stream().map(p -> DynamicTest.dynamicTest(name(p), () -> {
            byte[] blob = Files.readAllBytes(p);
            assertArrayEquals(Compression.decompressChunk(blob), ChunkDiffs.rebuildRaw(blob, Collections.emptyList()));
        }));
    }

    @TestFactory
    Stream<DynamicTest> nbtRoundTripsAreExact() throws IOException {
        Stream<DynamicTest> chunks = corpus("chunks", ".bin").stream().map(p -> DynamicTest.dynamicTest(name(p), () -> {
            byte[] raw = Compression.decompressChunk(Files.readAllBytes(p));
            Nbt.Root root = Nbt.parse(raw);
            assertArrayEquals(raw, Nbt.write(root.name, root.value));
        }));
        Stream<DynamicTest> files = corpus("files", "").stream().map(p -> DynamicTest.dynamicTest(name(p), () -> {
            byte[] data = Files.readAllBytes(p);
            Compression.Container c = Compression.decompressNbtContainer(data);
            Nbt.Root root = Nbt.parse(c.raw);
            assertArrayEquals(data, Compression.compressNbtContainer(Nbt.write(root.name, root.value), c.container));
        }));
        return Stream.concat(chunks, files);
    }

    @Test
    void realLevelDatVersionsDiffExactly() throws IOException {
        for (Path v : versions()) {
            List<Path> files = glob(v.resolve("files"), "_level.dat");
            for (int i = 0; i + 1 < files.size(); i++) {
                byte[] a = Files.readAllBytes(files.get(i));
                byte[] b = Files.readAllBytes(files.get(i + 1));
                Diff diff = ChunkDiffs.computeFileDiff(a, b, "level.dat:0", new ChunkDiffs.VerifyStats());
                assertNotNull(diff, files.get(i + 1).toString());
                assertArrayEquals(b, ChunkDiffs.applyFileDiff(a, diff));
            }
        }
    }

    @Test
    void typeChangeWithEqualValue() throws IOException {
        expectExact(map("a", 5), map("a", (byte) 5));
        expectExact(map("l", list(1, 2)), map("l", list((byte) 1, (byte) 2)));
    }

    @Test
    void sameTypeValueChangeKeepsType() throws IOException {
        expectExact(map("t", 10L, "f", 1.5f), map("t", 1L << 40, "f", 2.25f));
    }

    @Test
    void negativeZeroAndFloatBits() throws IOException {
        expectExact(map("x", 0.0, "r", list(0.0f)), map("x", -0.0, "r", list(-0.0f)));
    }

    @Test
    void keyOrderChanges() throws IOException {
        expectExact(map("a", 1, "b", 2, "c", 3), map("c", 3, "a", 1, "b", 2));
        expectExact(map("a", 1, "b", 2), map("n", 0, "a", 1, "b", 2));
        expectExact(map("outer", map("a", 1, "b", 2)), map("outer", map("b", 2, "a", 1)));
    }

    @Test
    void emptyListElementTypeChange() throws IOException {
        expectExact(map("l", NbtList.typedEmpty(Nbt.COMPOUND)), map("l", new NbtList()));
        expectExact(map("l", new NbtList()), map("l", NbtList.typedEmpty(Nbt.INT)));
    }

    @Test
    void underscoreKeysAreRealData() throws IOException {
        expectExact(map("_modData", 1), map("_modData", 2));
    }

    @Test
    void emptyKeysInPaths() throws IOException {
        // Minecraft 26.1 stores strings in mixed lists as {"": value}; diffs address that key
        // (written \0 in paths) without confusing it with a key that holds a backslash.
        expectExact(map("p", list(map("", "minecraft:lava"), map("", "minecraft:air"))),
            map("p", list(map("id", "minecraft:lava", "properties", map("level", "2")), map("", "minecraft:stone"))));
        expectExact(map("", 1, "k", map("", "a")), map("", 2, "k", map()));
        expectExact(map("\\0", 1, "0", 1), map("\\0", 2, "0", 3));
    }

    @Test
    void blockStateFormsHashAlike() {
        long lava = Level2.hashBlockState(map("Name", "minecraft:lava", "Properties", map("level", "2")));
        assertEquals(lava, Level2.hashBlockState(map("id", "minecraft:lava", "properties", map("level", "2"))));
        long air = Level2.hashBlockState(map("Name", "minecraft:air"));
        assertEquals(air, Level2.hashBlockState("minecraft:air"));
        assertEquals(air, Level2.hashBlockState(map("", "minecraft:air")));
        assertNotEquals(air, Level2.hashBlockState(map("id", "minecraft:glow_lichen")));
    }

    @Test
    void rawStringsSurviveDiffs() throws IOException {
        expectExact(map("s", "x"), map("s", new RawString(new byte[]{(byte) 0xff, 0})));
    }

    @Test
    void nbtFileContainersAreExact() throws IOException {
        for (String container : new String[]{"gzip:0", "gzip:255", "gziph:1f8b0800d2e0f96a02ff", "zlib", "raw"}) {
            byte[] old = Compression.compressNbtContainer(Nbt.write("Data", map("v", 1)), container);
            byte[] next = Compression.compressNbtContainer(Nbt.write("Data", map("v", 2, "w", (byte) 1)), container);
            Diff diff = ChunkDiffs.computeFileDiff(old, next, "f:0", new ChunkDiffs.VerifyStats());
            assertNotNull(diff, container);
            assertArrayEquals(next, ChunkDiffs.applyFileDiff(old, DiffCodec.deserialize(diff.serialized)), container);
        }
    }

    @Test
    void nbtFilesAreRecognisedByName() {
        for (String name : new String[]{"level.dat", "player.dat_old", "test.nbt", "data/villages.dat"}) {
            assertTrue(ChunkDiffs.isNbtFile(name), name);
        }
        for (String name : new String[]{"test.txt", "region.mca"}) {
            assertTrue(!ChunkDiffs.isNbtFile(name), name);
        }
    }

    @Test
    void nbtFileRootNameChange() throws IOException {
        byte[] old = Compression.compressNbtContainer(Nbt.write("", map("v", 1)), "gzip:0");
        byte[] next = Compression.compressNbtContainer(Nbt.write("Named", map("v", 1)), "gzip:0");
        Diff diff = ChunkDiffs.computeFileDiff(old, next, "f:0", new ChunkDiffs.VerifyStats());
        assertArrayEquals(next, ChunkDiffs.applyFileDiff(old, DiffCodec.deserialize(diff.serialized)));
    }

    /** A gzip stream as other programs write it (level 9, a modification time, OS 255). */
    static byte[] otherGzip(byte[] raw, int mtime) {
        Deflater d = new Deflater(9, true);
        d.setInput(raw);
        d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{0x1f, (byte) 0x8b, 8, 0, (byte) mtime, (byte) (mtime >> 8), (byte) (mtime >> 16), (byte) (mtime >> 24), 2,
            (byte) 0xff}, 0, 10);
        byte[] buf = new byte[4096];
        while (!d.finished()) {
            int n = d.deflate(buf);
            out.write(buf, 0, n);
        }
        CRC32 crc = new CRC32();
        crc.update(raw);
        long c = crc.getValue();
        out.write(new byte[]{(byte) c, (byte) (c >> 8), (byte) (c >> 16), (byte) (c >> 24), (byte) raw.length, (byte) (raw.length >> 8),
            (byte) (raw.length >> 16), (byte) (raw.length >> 24)}, 0, 8);
        return out.toByteArray();
    }

    @Test
    void gzipFilesFromOtherProgramsRebuildExactly() throws IOException {
        byte[] old = otherGzip(Nbt.write("", map("v", 1)), 1700000000);
        byte[] next = otherGzip(Nbt.write("", map("v", 2)), 1700000123);
        Diff diff = ChunkDiffs.computeFileDiff(old, next, "f:0", new ChunkDiffs.VerifyStats());
        assertNotNull(diff);
        assertArrayEquals(next, ChunkDiffs.applyFileDiff(old, DiffCodec.deserialize(diff.serialized)));
    }

    static Map<String, Object> entity(int uuid, double x, String id) {
        return map("id", id, "UUID", new int[]{uuid, 0, 0, 1}, "Pos", list(x, 64.0, 0.0), "Health", 10.0f);
    }

    static Map<String, Object> entity(int uuid, double x) {
        return entity(uuid, x, "minecraft:pig");
    }

    @Test
    void entityInsertionIsAlignedByUuid() throws IOException {
        Map<String, Object> old = map("Entities", list(entity(1, 0), entity(2, 1), entity(3, 2)));
        Map<String, Object> next = map("Entities", list(entity(9, 5, "minecraft:cow"), entity(1, 0), entity(2, 1.5), entity(3, 2)));
        List<Op> ops = DiffEngine.diff(old, next);
        assertEquals(Op.Kind.ALIGN, ops.get(0).kind);
        assertTrue(ops.size() <= 4, "align, the new cow and one changed Pos element: " + ops);
        expectExact(old, next);
    }

    @Test
    void entityRemovalAndReorder() throws IOException {
        NbtList old = new NbtList();
        for (int i = 0; i < 6; i++) {
            old.add(entity(i, i));
        }
        expectExact(map("Entities", old), map("Entities", list(entity(5, 5), entity(0, 0), entity(2, 2.5), entity(4, 4))));
    }

    @Test
    void duplicateIdentitiesFallBackToPositional() throws IOException {
        Map<String, Object> old = map("Items", list(map("Slot", (byte) 0, "id", "a"), map("Slot", (byte) 0, "id", "b")));
        Map<String, Object> next = map("Items", list(map("Slot", (byte) 0, "id", "b")));
        for (Op op : DiffEngine.diff(old, next)) {
            assertNotEquals(Op.Kind.ALIGN, op.kind);
        }
        expectExact(old, next);
    }

    static Map<String, Object> chest(int x, int n) {
        return map("id", "minecraft:chest", "x", x, "y", 64, "z", 0, "Items", list(map("Slot", (byte) 0, "Count", (byte) n)));
    }

    @Test
    void blockEntitiesAlignedByPosition() throws IOException {
        expectExact(map("block_entities", list(chest(1, 1), chest(2, 1), chest(3, 1))), map("block_entities", list(chest(1, 1), chest(3, 5))));
    }

    /** Minecraft's BitStorage packing, written out plainly. */
    static long[] referencePack(int[] indices, int bits, boolean padded) {
        List<Long> longs = new ArrayList<>();
        long current = 0;
        int used = 0;
        int perLong = 64 / bits;
        for (int n = 0; n < indices.length; n++) {
            long value = indices[n];
            if (padded) {
                current |= value << (bits * (n % perLong));
                if (n % perLong == perLong - 1) {
                    longs.add(current);
                    current = 0;
                }
                continue;
            }
            current |= value << used;
            used += bits;
            if (used >= 64) {
                longs.add(current);
                used -= 64;
                current = used == 0 ? 0 : value >>> (bits - used);
            }
        }
        if ((padded && indices.length % perLong != 0) || (!padded && used != 0)) {
            longs.add(current);
        }
        long[] out = new long[longs.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = longs.get(i);
        }
        return out;
    }

    @Test
    void packAndDecodeMatchTheReference() {
        for (boolean padded : new boolean[]{false, true}) {
            for (int bits : new int[]{1, 4, 5, 6, 7, 8, 9, 12, 15}) {
                Random rng = new Random(bits * 2L + (padded ? 1 : 0));
                int[] indices = new int[4096];
                long[] expected = new long[4096];
                for (int i = 0; i < indices.length; i++) {
                    indices[i] = rng.nextInt(1 << bits);
                    expected[i] = indices[i];
                }
                long[] packed = Level2.packIndices(indices, bits, padded);
                assertArrayEquals(referencePack(indices, bits, padded), packed, bits + " bits, padded " + padded);
                assertArrayEquals(expected, Level2.decodeIndices(packed, bits, 4096, padded), bits + " bits, padded " + padded);
            }
        }
    }

    @Test
    void sectionBlockStatesUseTheirDataVersionsPacking() {
        int[][] cases = {{Level2.PADDED_PACKING_DATA_VERSION - 1, 0}, {Level2.PADDED_PACKING_DATA_VERSION, 1}, {2730, 1}};
        for (int[] c : cases) {
            boolean padded = c[1] == 1;
            Random rng = new Random(7);
            NbtList palette = new NbtList();
            for (int i = 0; i < 20; i++) {
                palette.add(map("Name", "minecraft:block_" + i));  // 20 entries: 5 bits
            }
            int[] indices = new int[4096];
            for (int i = 0; i < indices.length; i++) {
                indices[i] = rng.nextInt(20);
            }
            long[] states = Level2.packIndices(indices, 5, padded);
            assertEquals(padded ? 342 : 320, states.length);
            Map<String, Object> chunk = map("DataVersion", c[0], "Level",
                map("Sections", list(map("Y", 0, "Palette", palette, "BlockStates", states.clone()))));
            Map<String, Object> out = Level2.reencode(Level2.canonicalize(chunk));
            @SuppressWarnings("unchecked")
            Map<String, Object> section = (Map<String, Object>) ((NbtList) ((Map<String, Object>) out.get("Level")).get("Sections")).get(0);
            assertArrayEquals(states, (long[]) section.get("BlockStates"), "data version " + c[0]);
        }
    }

    @Test
    void lz4BlockRoundTrips() throws IOException {
        Random rng = new Random(1);
        for (int size : new int[]{0, 1, 1000, 65536, 65537, 300000}) {
            byte[] data = new byte[size];
            byte[] noise = new byte[size / 2];
            rng.nextBytes(noise);
            System.arraycopy(noise, 0, data, 0, noise.length);
            byte[] packed = Lz4Block.compress(data);
            assertArrayEquals(data, Lz4Block.decompress(packed, 0, packed.length), "size " + size);
        }
    }
}
