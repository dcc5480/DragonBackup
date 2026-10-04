package io.github.dcc5480.dragonbackup.core;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.diff.MsgPack;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.Lz4Block;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.RawString;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreFormatsTest {
    private static String resource(String name) throws IOException {
        try (InputStream in = CoreFormatsTest.class.getResourceAsStream("/" + name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    @Test
    @SuppressWarnings("unchecked")
    void xxhashMatchesPythonVectors() throws IOException {
        List<Object> vectors = (List<Object>) Json.parse(resource("xxhash-vectors.json"));
        assertTrue(vectors.size() > 200);
        for (Object o : vectors) {
            Map<String, Object> v = (Map<String, Object>) o;
            byte[] data = unhex((String) v.get("hex"));
            assertEquals(((Number) v.get("xxh32")).intValue(), XXHash.xxh32(data, 0x9747B28C), "xxh32 len " + data.length);
            assertEquals(Long.toUnsignedString(XXHash.xxh64(data)), v.get("xxh64").toString(), "xxh64 len " + data.length);
            assertEquals(Long.toUnsignedString(XXHash.xxh3(data)), v.get("xxh3").toString(), "xxh3 len " + data.length);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void policyMatchesPathspecVectors() throws IOException {
        List<Object> sets = (List<Object>) Json.parse(resource("pathspec-vectors.json"));
        for (Object o : sets) {
            Map<String, Object> set = (Map<String, Object>) o;
            List<String> patterns = new ArrayList<>();
            for (Object p : (List<Object>) set.get("patterns")) {
                patterns.add((String) p);
            }
            ScanPolicy.Compiled compiled = ScanPolicy.compilePatterns(patterns);
            for (Map.Entry<String, Object> e : ((Map<String, Object>) set.get("results")).entrySet()) {
                assertEquals(e.getValue(), compiled.excludes(e.getKey()), patterns + " on " + e.getKey());
            }
        }
    }

    @Test
    void nbtRoundTripIsExact() {
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("b", (byte) -3);
        root.put("s", (short) 300);
        root.put("i", 70000);
        root.put("l", 1L << 40);
        root.put("f", Float.intBitsToFloat(0x7fc00001));
        root.put("d", -0.0);
        root.put("str", "héllo\u0000😀");
        root.put("raw", new RawString(new byte[]{(byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80}));
        root.put("ba", new byte[]{1, 2, 3});
        root.put("ia", new int[]{1, -1});
        root.put("la", new long[]{Long.MIN_VALUE});
        root.put("empty", NbtList.typedEmpty(Nbt.COMPOUND));
        root.put("plainEmpty", new NbtList());
        NbtList list = new NbtList();
        list.add(1.5f);
        list.add(2.5f);
        root.put("list", list);
        byte[] bytes = Nbt.write("", root);
        Nbt.Root parsed = Nbt.parse(bytes);
        assertArrayEquals(bytes, Nbt.write(parsed.name, parsed.value));
        assertTrue(Nbt.exactEquals(root, parsed.value));
        assertTrue(parsed.value.get("raw") instanceof RawString);
        assertEquals("héllo\u0000😀", parsed.value.get("str"));
    }

    @Test
    void msgpackUsesSmallestEncodings() throws IOException {
        long[] values = {0, 127, 128, 255, 256, 65535, 65536, 4294967295L, 4294967296L, -1, -32, -33, -128, -129, -32768, -32769,
                Integer.MIN_VALUE, Integer.MIN_VALUE - 1L, Long.MIN_VALUE, Long.MAX_VALUE};
        int[] sizes = {1, 1, 2, 2, 3, 3, 5, 5, 9, 1, 1, 2, 2, 3, 3, 5, 5, 9, 9, 9};
        for (int i = 0; i < values.length; i++) {
            byte[] packed = MsgPack.packInt(values[i]);
            assertEquals(sizes[i], packed.length, "size of " + values[i]);
            assertEquals(values[i], MsgPack.unpack(packed));
        }
    }

    @Test
    void lz4BlockRoundTripAndRealChunks() throws IOException {
        Random rnd = new Random(7);
        for (int size : new int[]{0, 1, 1000, 65536, 65537, 300000}) {
            byte[] data = new byte[size];
            byte[] half = new byte[size / 2];
            rnd.nextBytes(half);
            System.arraycopy(half, 0, data, 0, half.length);
            assertArrayEquals(data, Lz4Block.decompress(Lz4Block.compress(data), 0, Lz4Block.compress(data).length));
        }
        Path fixtures = Paths.get("..", "tests", "fixtures", "lz4");
        int pairs = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(fixtures, "*.a.bin")) {
            for (Path a : ds) {
                byte[] old = Files.readAllBytes(a);
                byte[] neu = Files.readAllBytes(a.resolveSibling(a.getFileName().toString().replace(".a.bin", ".b.bin")));
                assertEquals(4, old[4]);
                ChunkDiffs.VerifyStats stats = new ChunkDiffs.VerifyStats();
                ChunkDiffs.ChainState state = ChunkDiffs.replay(old, Collections.emptyList());
                Diff diff = ChunkDiffs.computeChunkDiff(state, old, neu, null, "r:0,0:0", stats);
                assertNotNull(diff, a.toString());
                byte[] rebuilt = ChunkDiffs.rebuildBlob(old, Collections.singletonList(DiffCodec.deserialize(diff.serialized)));
                assertArrayEquals(Compression.decompressChunk(neu), Compression.decompressChunk(rebuilt));
                pairs++;
            }
        }
        assertTrue(pairs > 0);
    }

    @Test
    void javaGzipContainerRoundTrips() throws IOException {
        byte[] raw = "some nbt-ish payload".getBytes(StandardCharsets.UTF_8);
        for (String container : new String[]{"gzip:0", "gzip:255", "zlib", "raw"}) {
            byte[] packed = Compression.compressNbtContainer(raw, container);
            Compression.Container c = Compression.decompressNbtContainer(packed);
            assertArrayEquals(raw, c.raw);
            assertEquals(container, c.container);
        }
    }

    @Test
    void jsonRoundTrip(@TempDir Path dir) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("a", 1L);
        m.put("b", "x\"yé");
        m.put("c", Collections.singletonList(2.5));
        m.put("d", null);
        assertEquals(m, Json.parse(Json.write(m, true)));
        assertEquals(m, Json.parse(Json.write(m, false)));
    }
}
