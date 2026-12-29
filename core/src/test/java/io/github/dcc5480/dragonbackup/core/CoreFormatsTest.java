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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    void excludedFoldersAreNamesNotPatterns(@TempDir Path dir) throws IOException {
        // A world or store whose folder has a pattern's characters in its name.
        ScanPolicy.Compiled c = new ScanPolicy(Collections.<String>emptyList(), Collections.<String>emptyList(),
                Collections.<Path>emptyList(), java.util.Arrays.asList(dir.resolve("[test] a"), dir.resolve("!odd"), dir.resolve("#1"))).compile(dir);
        assertTrue(c.excludes("[test] a/level.dat") && c.excludes("!odd/x") && c.excludes("#1/x"));
        assertTrue(!c.excludes("t a/level.dat") && !c.excludes("odd/x") && !c.excludes("e/x"));
    }

    @Test
    void arraysLongerThanTheirDataAreRefusedAtOnce() {
        for (int tag : new int[] {7, 11, 12}) {
            for (int length : new int[] {Integer.MAX_VALUE, 0x40000001, 0x20000001, -1, 1000}) {
                byte[] data = {10, 0, 0, (byte) tag, 0, 1, 'a', (byte) (length >> 24), (byte) (length >> 16), (byte) (length >> 8), (byte) length, 0};
                assertThrows(Nbt.NbtFormatException.class, () -> Nbt.parse(data), tag + " of " + length);
            }
        }
    }

    @Test
    void privateRules(@TempDir Path dir) throws IOException {
        ScanPolicy.Compiled c = new ScanPolicy(Collections.<String>emptyList(), java.util.Arrays.asList(
                "?logs/", "logs/", "!logs/", "!?logs/public.txt", "?!config/", "\\?odd.txt", "cache/", "?", "!?"),
                Collections.<Path>emptyList(), Collections.<Path>emptyList()).compile(dir);
        assertTrue(c.hasPrivate());
        assertTrue(c.isPrivate("logs/latest.log"));
        assertEquals(Boolean.FALSE, c.decision("logs/latest.log"), "un-ignored by the last rule");
        assertTrue(!c.isPrivate("logs/public.txt"));
        assertTrue(!c.isPrivate("config/a.cfg") && c.decision("config/a.cfg") == null, "?! is no rule");
        assertTrue(c.excludes("?odd.txt") && !c.excludes("xodd.txt"), "\\? is a literal ?");
        assertTrue(c.excludes("cache/x") && !c.isPrivate("cache/x"));
        assertTrue(!c.withoutPrivate().hasPrivate());
        assertEquals(null, c.withoutPrivate().decision("odd/logs.txt"));
        assertEquals(Boolean.FALSE, c.withoutPrivate().decision("logs/latest.log"), "only logs/ and !logs/ are left");
        assertTrue(!c.canPrune(), "rules after cache/ take paths back");
    }

    @Test
    void repeatedDefaultsKeepScansPruning(@TempDir Path dir) throws IOException {
        // The mods' rule files list the defaults again after the built-in ones.
        java.util.List<String> defaults = ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS;
        ScanPolicy.Compiled twice = new ScanPolicy(defaults, defaults, Collections.<Path>emptyList(), Collections.<Path>emptyList())
                .compile(dir);
        assertTrue(twice.canPrune());
        for (String path : new String[]{"logs/latest.log", "dragon_backups/w/private/logs/a.log", "saves/w/level.dat",
                "cache/x.log", "usercache.json", "config/a/usercache.json", "mods/a.jar"}) {
            ScanPolicy.Compiled once = new ScanPolicy(defaults, Collections.<String>emptyList(), Collections.<Path>emptyList(),
                    Collections.<Path>emptyList()).compile(dir);
            assertEquals(once.decision(path), twice.decision(path), path);
            assertEquals(once.isPrivate(path), twice.isPrivate(path), path);
        }
        ScanPolicy.Compiled c = new ScanPolicy(defaults, Collections.<String>emptyList(), Collections.<Path>emptyList(),
                Collections.<Path>emptyList()).compile(dir);
        assertTrue(c.isPrivate("hs_err_pid4242.log") && c.isPrivate("usercache.json") && !c.isPrivate("config/a/usercache.json"));
        assertTrue(c.excludes("dragon_backups/w/private/logs/a.log") && c.excludes("saves/w/level.dat"));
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
    void streamsThatInflateTooFarFailAtOnce() throws IOException {
        byte[] zeros = new byte[2 << 20];
        byte[] zlib = Compression.zlibCompress(zeros, 6);
        assertEquals(zeros.length, Compression.zlibDecompress(zlib, 0, zlib.length, zeros.length).length);
        IOException e = assertThrows(IOException.class, () -> Compression.zlibDecompress(zlib, 0, zlib.length, zeros.length - 1));
        assertTrue(e.getMessage().contains("inflates to more than"), e.getMessage());
        byte[] raw = Compression.deflate(zeros, 6, true);
        assertThrows(IOException.class, () -> Compression.inflateRaw(raw, 0, raw.length, null, 1 << 20));
        assertEquals(100, Compression.inflateRawHead(raw, 0, raw.length, null, 100).length);  // a head is no error
        // gzip: the members' total counts.
        byte[] member = Compression.javaGzip(zeros, 0);
        byte[] two = new byte[member.length * 2];
        System.arraycopy(member, 0, two, 0, member.length);
        System.arraycopy(member, 0, two, member.length, member.length);
        assertEquals(2 * zeros.length, Compression.gunzip(two, 0, two.length, 2 * zeros.length).length);
        assertThrows(IOException.class, () -> Compression.gunzip(two, 0, two.length, 3 * zeros.length / 2));
        // A gzip header cut inside its name field.
        byte[] named = {0x1f, (byte) 0x8b, 8, 8, 0, 0, 0, 0, 0, 0, 'a', 'b'};
        assertThrows(IOException.class, () -> Compression.gunzip(named, 0, named.length));
        // An LZ4Block header claiming a 2 GB block: refused before anything is allocated.
        byte[] lz4 = new byte[21 + 16];
        System.arraycopy("LZ4Block".getBytes(StandardCharsets.US_ASCII), 0, lz4, 0, 8);
        lz4[8] = 0x26;
        lz4[9] = 16;
        lz4[13] = (byte) 0xF0;
        lz4[14] = (byte) 0xFF;
        lz4[15] = (byte) 0xFF;
        lz4[16] = 0x7F;
        e = assertThrows(IOException.class, () -> Lz4Block.decompress(lz4, 0, lz4.length));
        assertTrue(e.getMessage().contains("Corrupt LZ4Block lengths"), e.getMessage());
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

    /** Inputs for lz4BlockMatchesBothLz4JavaCompressors: small alphabets, with copied runs. */
    private static byte[] lz4Sample(Random rng) {
        int size = rng.nextInt(3) == 0 ? 13 + rng.nextInt(200) : rng.nextInt(140000);
        int alphabet = 1 << (1 + rng.nextInt(8));
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) rng.nextInt(alphabet);
        }
        for (int copies = rng.nextInt(20); copies > 0 && size > 64; copies--) {
            int len = 4 + rng.nextInt(Math.min(500, size / 4));
            int from = rng.nextInt(size - len);
            int to = rng.nextInt(size - len);
            System.arraycopy(b, from, b, to, len);
        }
        return b;
    }

    /**
     * Both compressors, against CRC-32s of what lz4-java's LZ4BlockOutputStream wrote for the
     * same inputs (300 samples, then the LZ4 fixture chunks' NBT) with its Java compressor and
     * with its native library: lz4-java 1.8.0 and 1.10.1, on arm64 and x86-64, all gave the
     * same bytes. The two compressors differ on 6 of the inputs, 2 of them fixture chunks.
     */
    @Test
    void lz4BlockMatchesBothLz4JavaCompressors() throws IOException {
        List<byte[]> inputs = new ArrayList<>();
        Random rng = new Random(20261011);
        for (int i = 0; i < 300; i++) {
            inputs.add(lz4Sample(rng));
        }
        List<Path> fixtures = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Paths.get("..", "tests", "fixtures", "lz4"), "*.bin")) {
            ds.forEach(fixtures::add);
        }
        Collections.sort(fixtures);
        for (Path p : fixtures) {
            byte[] blob = Files.readAllBytes(p);
            inputs.add(Compression.decompressChunk(blob));
        }
        java.util.zip.CRC32 javaCrc = new java.util.zip.CRC32();
        java.util.zip.CRC32 nativeCrc = new java.util.zip.CRC32();
        int differ = 0;
        for (byte[] in : inputs) {
            byte[] j = Lz4Block.compress(in, false);
            byte[] n = Lz4Block.compress(in, true);
            javaCrc.update(j);
            nativeCrc.update(n);
            if (!java.util.Arrays.equals(j, n)) {
                differ++;
                byte[] blob = Compression.compressChunk(in, Compression.LZ4_NATIVE);
                assertEquals(4, blob[4]);
                assertEquals(Compression.LZ4_NATIVE, Compression.lz4Compressor(in, blob));
                assertTrue(Compression.reproducesChunk(in, blob));
            }
            assertArrayEquals(in, Lz4Block.decompress(n, 0, n.length));
        }
        assertEquals(312, inputs.size());
        assertEquals(0x68747e36L, javaCrc.getValue(), "lz4-java's Java compressor");
        assertEquals(0x83434185L, nativeCrc.getValue(), "lz4-java's native library");
        assertEquals(6, differ);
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
    void nbtNestedDeeperThanMinecraftAllowsIsRefused() {
        // compound > list "a" (of lists) > list > ... > empty list
        for (int levels : new int[]{Nbt.MAX_DEPTH, Nbt.MAX_DEPTH + 1}) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            out.write(10);
            out.write(0);
            out.write(0);
            out.write(9);
            out.write(0);
            out.write(1);
            out.write('a');
            for (int i = 1; i < levels; i++) {  // "a" and the lists inside it: of lists, one element each
                out.write(9);
                out.write(new byte[]{0, 0, 0, 1}, 0, 4);
            }
            out.write(0);  // the innermost: an empty list (not a level: nothing is inside)
            out.write(new byte[]{0, 0, 0, 0}, 0, 4);
            out.write(0);  // end of the root compound
            byte[] data = out.toByteArray();
            if (levels <= Nbt.MAX_DEPTH) {
                assertEquals(1, Nbt.parse(data).value.size());
            } else {
                Nbt.NbtFormatException e = assertThrows(Nbt.NbtFormatException.class, () -> Nbt.parse(data));
                assertTrue(e.getMessage().contains("nested"), e.getMessage());
            }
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
