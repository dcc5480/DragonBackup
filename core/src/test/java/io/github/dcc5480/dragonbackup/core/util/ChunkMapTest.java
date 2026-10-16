package io.github.dcc5480.dragonbackup.core.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ChunkMap holds a region entry compactly and behaves as the map it stands for; payloads stream through Json. */
public class ChunkMapTest {
    /** Every kind of value a region entry holds, and some no backup writes (kept as they are). */
    private static Map<String, Object> sample() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("3,0", 7L);
        m.put("0,1", "D:12:4");
        m.put("31,31", "D:5");
        m.put("1,0", "R:9");
        m.put("2,0", "RD:9:3");
        m.put("4,0", "RD:2");
        m.put("5,0", null);
        m.put("6,0", -3L);
        m.put("7,0", 4);
        m.put("8,0", 2.5);
        m.put("9,0", "D:01");
        m.put("10,0", "R:5:3");
        m.put("11,0", "D:3000000000");
        m.put("12,0", Collections.singletonList(1L));
        m.put("05,1", 1L);
        m.put("32,0", 1L);
        m.put("-1,0", 1L);
        m.put("_file_xxh3", "613fc3dbe8cf7197");
        m.put("_file_size", 212992L);
        m.put("_ts", 0L);
        Map<String, Object> vol = new LinkedHashMap<>();
        vol.put("3,0", 6L);
        m.put("_vol", vol);
        m.put("_ext", Arrays.asList("3,0"));
        return m;
    }

    @Test
    void holdsEveryValueAsItWasPut() {
        Map<String, Object> plain = sample();
        ChunkMap c = new ChunkMap(plain);
        assertEquals(plain.size(), c.size());
        for (Map.Entry<String, Object> e : plain.entrySet()) {
            assertTrue(c.containsKey(e.getKey()), e.getKey());
            assertEquals(e.getValue(), c.get(e.getKey()), e.getKey());
        }
        assertEquals(plain, c);
        assertEquals(c, plain);
        assertEquals(plain.hashCode(), c.hashCode());
        assertTrue(c.containsValue(null));
        assertFalse(c.containsKey("13,0"));
        assertNull(c.get("13,0"));
        // Chunks first, in chunk index order (x + 32 z), then the other keys as added.
        List<String> keys = new ArrayList<>(c.keySet());
        assertEquals(Arrays.asList("1,0", "2,0", "3,0", "4,0", "5,0", "6,0", "7,0", "8,0", "9,0", "10,0", "11,0", "12,0", "0,1",
                "31,31", "05,1", "32,0", "-1,0", "_file_xxh3", "_file_size", "_ts", "_vol", "_ext"), keys);
    }

    @Test
    void putRemoveAndIteratorChangesKeepItRight() {
        ChunkMap c = new ChunkMap(sample());
        assertEquals(7L, c.put("3,0", "D:8:7"));
        assertEquals("D:8:7", c.get("3,0"));
        assertEquals(4, c.put("7,0", 5L));  // an odd value replaced by a compact one
        assertEquals(5L, c.get("7,0"));
        assertEquals("D:12:4", c.put("0,1", 2.0));  // and the other way round
        assertEquals(2.0, c.get("0,1"));
        assertEquals(2.0, c.remove("0,1"));
        assertFalse(c.containsKey("0,1"));
        assertNull(c.remove("0,1"));
        assertEquals(212992L, c.remove("_file_size"));
        Iterator<Map.Entry<String, Object>> it = c.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Object> e = it.next();
            if (e.getKey().equals("1,0") || e.getKey().equals("_ts")) {
                it.remove();
            } else if (e.getKey().equals("2,0")) {
                e.setValue(11L);
            }
        }
        assertFalse(c.containsKey("1,0"));
        assertFalse(c.containsKey("_ts"));
        assertEquals(11L, c.get("2,0"));
        Map<String, Object> expected = sample();
        expected.put("3,0", "D:8:7");
        expected.put("7,0", 5L);
        expected.remove("0,1");
        expected.remove("_file_size");
        expected.remove("1,0");
        expected.remove("_ts");
        expected.put("2,0", 11L);
        assertEquals(expected, c);
        c.clear();
        assertTrue(c.isEmpty());
    }

    @Test
    void anyOrderOfPutsGivesTheSameMap() {
        Random random = new Random(5);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            order.add(i);
        }
        Collections.shuffle(order, random);
        ChunkMap c = new ChunkMap();
        for (int i : order) {
            c.put(ChunkMap.key(i), (long) i);
        }
        assertEquals(1024, c.size());
        int expected = 0;
        for (Map.Entry<String, Object> e : c.entrySet()) {
            assertEquals(ChunkMap.key(expected), e.getKey());
            assertEquals((long) expected++, e.getValue());
        }
    }

    @Test
    void writesTheSameTextAsTheMapItStandsFor() throws IOException {
        Map<String, Object> plain = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : new ChunkMap(sample()).entrySet()) {
            plain.put(e.getKey(), e.getValue());  // the same order
        }
        ChunkMap c = new ChunkMap(sample());
        assertEquals(Json.write(plain, false), Json.write(c, false));
        assertEquals(Json.write(plain, true), Json.write(c, true));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Json.write(out, Collections.singletonMap("x", c));
        assertEquals(Json.write(Collections.singletonMap("x", plain), false), new String(out.toByteArray(), StandardCharsets.UTF_8));
        long length = out.size();
        assertEquals(length, Json.length(Collections.singletonMap("x", c), Long.MAX_VALUE));
        assertEquals(11, Json.length(Collections.singletonMap("x", c), 10));
    }

    /** A random payload: every region entry is a mix of the values backups write. */
    public static Map<String, Object> payload(Random random, int regions) {
        Map<String, Object> r = new LinkedHashMap<>();
        for (int i = 0; i < regions; i++) {
            Map<String, Object> entry = new LinkedHashMap<>();
            for (int k = 0; k < 1024; k++) {
                if (random.nextInt(3) > 0) {
                    continue;
                }
                int v = random.nextInt(400);
                switch (random.nextInt(5)) {
                    case 0:
                        entry.put(ChunkMap.key(k), (long) v);
                        break;
                    case 1:
                        entry.put(ChunkMap.key(k), "D:" + v + ":" + random.nextInt(v + 1));
                        break;
                    case 2:
                        entry.put(ChunkMap.key(k), "R:" + v);
                        break;
                    case 3:
                        entry.put(ChunkMap.key(k), "RD:" + v + ":" + random.nextInt(v + 1));
                        break;
                    default:
                        entry.put(ChunkMap.key(k), "D:" + v);
                }
            }
            entry.put("_file_xxh3", Long.toHexString(random.nextLong()));
            entry.put("_file_size", (long) random.nextInt(1 << 22));
            entry.put("_ts", (long) random.nextInt(50));
            r.put("region/r." + i + "." + (-i) + ".mca", entry);
        }
        Map<String, Object> files = new LinkedHashMap<>();
        files.put("level.dat", 3L);
        files.put("data/é ü.dat", Collections.singletonMap("ref", "D:4:2"));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("regions", r);
        p.put("other_files", files);
        return p;
    }

    /** Hands over one byte per read, so every value crosses a buffer boundary somewhere. */
    private static InputStream trickle(byte[] data) {
        return new ByteArrayInputStream(data) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        };
    }

    @Test
    void payloadsStreamThroughWithEntriesAsChunkMaps() throws IOException {
        Map<String, Object> p = payload(new Random(1), 40);
        byte[] text = Json.write(p, false).getBytes(StandardCharsets.UTF_8);
        assertTrue(text.length > 3 * (1 << 16), "crosses buffer boundaries");
        for (InputStream in : new InputStream[]{new ByteArrayInputStream(text), trickle(text)}) {
            Map<String, Object> read = Json.parsePayload(in, false);
            assertEquals(p, read);
            Map<?, ?> regions = (Map<?, ?>) read.get("regions");
            assertTrue(regions.values().iterator().next() instanceof ChunkMap);
            assertFalse(read.get("other_files") instanceof ChunkMap);
        }
        Map<String, Object> regionsOnly = Json.parsePayload(new ByteArrayInputStream(Json.write(p.get("regions"), false)
                .getBytes(StandardCharsets.UTF_8)), true);
        assertEquals(p.get("regions"), regionsOnly);
        assertTrue(regionsOnly.values().iterator().next() instanceof ChunkMap);
    }

    @Test
    void theStreamParserReadsWhatTheTextParserDid() throws IOException {
        String text = "{\"a\": [1, -2, 3.5, -0.25e3, 12345678901234567890, +4, -Infinity, Infinity, NaN, true, false, null],"
                + " \"s\": \"x\\\"y\\\\z\\/\\b\\f\\n\\r\\t\\u00e9\\ud83d\\ude00 \u00fc\u20ac\ud83d\ude00\", \"o\": {}, \"l\": []}";
        Map<String, Object> m = Json.parseObject(text);
        List<Object> a = (List<Object>) m.get("a");
        assertEquals(Arrays.asList(1L, -2L, 3.5, -250.0, new java.math.BigInteger("12345678901234567890"), 4L,
                Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NaN, true, false, null), a);
        assertEquals("x\"y\\z/\b\f\n\r\t\u00e9\ud83d\ude00 \u00fc\u20ac\ud83d\ude00", m.get("s"));
        assertEquals(m, Json.parsePayload(trickle(text.getBytes(StandardCharsets.UTF_8)), false));
        assertEquals(m, Json.parse(Json.write(m, false)));
        assertThrows(IOException.class, () -> Json.parse("{\"a\": 1} x"));
        assertThrows(IOException.class, () -> Json.parse("{\"a\": 1"));
        assertThrows(IOException.class, () -> Json.parse("[1, 2"));
        assertThrows(IOException.class, () -> Json.parse("\"abc"));
        assertThrows(IOException.class, () -> Json.parse("{\"a\" 1}"));
        assertThrows(IOException.class, () -> Json.parse("\"\\u12\""));
        assertThrows(IOException.class, () -> Json.parse("-"));
    }
}
