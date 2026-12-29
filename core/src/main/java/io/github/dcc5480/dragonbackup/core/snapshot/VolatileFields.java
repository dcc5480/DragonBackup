package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.diff.Op;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.nbt.UntypedInt;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Chunk fields that change every time a chunk is saved (store format 5).
 *
 * <p>LastUpdate (the game time of the save) and InhabitedTime (how long players have been
 * near) change whenever Minecraft saves a chunk, even if nothing else in it changed. Such a
 * re-saved chunk keeps referring to its stored version; the two values go into one small
 * row per region and snapshot (table chunk_volatile), and the region's manifest entry maps
 * the chunk to that row: {@code "_vol": {"x,z": snapshot}}. A restore writes the values back
 * into the rebuilt chunk; both are fixed-width longs, so the result is the chunk exactly as
 * it was saved.
 *
 * <p>The fields are read from the chunk's top-level compound, or from its "Level" compound
 * when it has one (chunks before 1.18). Row layout: a format byte (1), the entry count, then
 * per entry (chunk index ascending) the index delta, a flags byte (1: LastUpdate,
 * 2: InhabitedTime), LastUpdate as a signed delta from the previous entry's, and
 * InhabitedTime; all varints (signed ones zigzag-encoded), then the xxh3-64 of everything
 * before.
 */
public final class VolatileFields {
    public static final String LAST_UPDATE = "LastUpdate";
    public static final String INHABITED_TIME = "InhabitedTime";
    private static final String[] FIELDS = {LAST_UPDATE, INHABITED_TIME};
    private static final int ROW_FORMAT = 1;

    private VolatileFields() {
    }

    /** Where the volatile fields are in a chunk's uncompressed NBT. */
    public static final class Located {
        /** "" (1.18+) or "Level." (older chunks): the fields' diff path prefix. */
        public final String prefix;
        /** field -> offset of its 8-byte payload, in field order. */
        public final Map<String, Integer> offsets;
        /** field -> value, in field order. */
        public final Map<String, Long> values;

        Located(String prefix, Map<String, Integer> offsets, Map<String, Long> values) {
            this.prefix = prefix;
            this.offsets = offsets;
            this.values = values;
        }
    }

    private static int fixedSize(int tag) {
        switch (tag) {
            case 1: return 1;
            case 2: return 2;
            case 3: return 4;
            case 4: return 8;
            case 5: return 4;
            case 6: return 8;
            default: return -1;
        }
    }

    private static int u16(byte[] b, int p) {
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }

    private static int i32(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    private static long i64(byte[] b, int p) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (b[p + i] & 0xFF);
        }
        return v;
    }

    /** pos + n items of size bytes; IllegalArgumentException if that is past the end (a length no data backs). */
    private static int past(byte[] b, int pos, int n, int size) {
        long to = pos + (long) Math.max(0, n) * size;
        if (to > b.length) {
            throw new IllegalArgumentException("NBT data ends early");
        }
        return (int) to;
    }

    /** Position after a payload of the given tag type, inside depth compounds and lists. */
    private static int skip(byte[] b, int pos, int tag, int depth) {
        int size = fixedSize(tag);
        if (size >= 0) {
            return pos + size;
        }
        if (depth > io.github.dcc5480.dragonbackup.core.nbt.Nbt.MAX_DEPTH) {
            throw new IllegalArgumentException("NBT nested too deep");
        }
        switch (tag) {
            case 7:
                return past(b, pos + 4, i32(b, pos), 1);
            case 8:
                return pos + 2 + u16(b, pos);
            case 11:
                return past(b, pos + 4, i32(b, pos), 4);
            case 12:
                return past(b, pos + 4, i32(b, pos), 8);
            case 9: {
                int item = b[pos] & 0xFF;
                int count = Math.max(0, i32(b, pos + 1));
                pos += 5;
                int itemSize = fixedSize(item);
                if (itemSize >= 0) {
                    return past(b, pos, count, itemSize);
                }
                for (int i = 0; i < count; i++) {
                    pos = skip(b, pos, item, depth + 1);
                }
                return pos;
            }
            case 10:
                while (true) {
                    int item = b[pos] & 0xFF;
                    if (item == 0) {
                        return pos + 1;
                    }
                    pos += 3 + u16(b, pos + 1);
                    pos = skip(b, pos, item, depth + 1);
                }
            default:
                throw new IllegalArgumentException("Unknown NBT tag type " + tag);
        }
    }

    private static boolean nameIs(byte[] b, int p, int len, byte[] name) {
        if (len != name.length) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (b[p + i] != name[i]) {
                return false;
            }
        }
        return true;
    }

    private static final byte[] LAST_UPDATE_NAME = LAST_UPDATE.getBytes(StandardCharsets.UTF_8);
    private static final byte[] INHABITED_TIME_NAME = INHABITED_TIME.getBytes(StandardCharsets.UTF_8);
    private static final byte[] LEVEL_NAME = "Level".getBytes(StandardCharsets.UTF_8);

    /** Scans one compound's entries; returns the offset of a "Level" compound (or -1). */
    private static int compoundFields(byte[] b, int pos, boolean wantLevel, Map<String, Integer> offsets) {
        int level = -1;
        while (true) {
            int tag = b[pos] & 0xFF;
            if (tag == 0) {
                return level;
            }
            int nameLen = u16(b, pos + 1);
            int name = pos + 3;
            pos += 3 + nameLen;
            if (tag == 4 && nameIs(b, name, nameLen, LAST_UPDATE_NAME)) {
                offsets.putIfAbsent(LAST_UPDATE, pos);
            } else if (tag == 4 && nameIs(b, name, nameLen, INHABITED_TIME_NAME)) {
                offsets.putIfAbsent(INHABITED_TIME, pos);
            } else if (tag == 10 && wantLevel && level < 0 && nameIs(b, name, nameLen, LEVEL_NAME)) {
                level = pos;
            }
            pos = skip(b, pos, tag, 1);
        }
    }

    /** The volatile fields of a chunk's uncompressed NBT; null if it has neither (entity and
     *  POI chunks) or is not a compound. */
    public static Located locate(byte[] raw) {
        if (raw == null || raw.length < 3 || (raw[0] & 0xFF) != 10) {
            return null;
        }
        Map<String, Integer> found = new LinkedHashMap<>();
        String prefix = "";
        try {
            int pos = 3 + u16(raw, 1);
            int level = compoundFields(raw, pos, true, found);
            if (level >= 0) {
                found.clear();
                compoundFields(raw, level, false, found);
                prefix = "Level.";
            }
        } catch (ArrayIndexOutOfBoundsException | IllegalArgumentException e) {
            return null;
        }
        if (found.isEmpty()) {
            return null;
        }
        Map<String, Integer> offsets = new LinkedHashMap<>();
        Map<String, Long> values = new LinkedHashMap<>();
        for (String f : FIELDS) {
            Integer off = found.get(f);
            if (off != null) {
                offsets.put(f, off);
                values.put(f, i64(raw, off));
            }
        }
        return new Located(prefix, offsets, values);
    }

    /** raw with the located fields set to values (which must name exactly those fields). */
    public static byte[] patch(byte[] raw, Located located, Map<String, Long> values) throws IOException {
        if (!values.keySet().equals(located.offsets.keySet())) {
            throw new IOException("volatile fields " + values.keySet() + " do not match the chunk's " + located.offsets.keySet());
        }
        byte[] out = raw.clone();
        for (Map.Entry<String, Long> e : values.entrySet()) {
            int off = located.offsets.get(e.getKey());
            long v = e.getValue();
            for (int i = 7; i >= 0; i--) {
                out[off + i] = (byte) v;
                v >>>= 8;
            }
        }
        return out;
    }

    // ------------------------------------------------------------------------------
    // Rows
    // ------------------------------------------------------------------------------

    private static void varint(ByteArrayOutputStream out, long n) {
        while ((n & ~0x7FL) != 0) {
            out.write((int) ((n & 0x7F) | 0x80));
            n >>>= 7;
        }
        out.write((int) n);
    }

    private static long zigzag(long n) {
        return (n << 1) ^ (n >> 63);
    }

    private static long unzigzag(long n) {
        return (n >>> 1) ^ -(n & 1);
    }

    /** {chunk index (x + 32 z): {field: value}} as a stored row. */
    public static byte[] encodeRow(Map<Integer, Map<String, Long>> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ROW_FORMAT);
        varint(out, entries.size());
        int prevIndex = 0;
        long prevLastUpdate = 0;
        for (Map.Entry<Integer, Map<String, Long>> e : new TreeMap<>(entries).entrySet()) {
            Map<String, Long> values = e.getValue();
            varint(out, e.getKey() - prevIndex);
            prevIndex = e.getKey();
            int flags = (values.containsKey(LAST_UPDATE) ? 1 : 0) | (values.containsKey(INHABITED_TIME) ? 2 : 0);
            out.write(flags);
            if (values.containsKey(LAST_UPDATE)) {
                long lu = values.get(LAST_UPDATE);
                varint(out, zigzag(lu - prevLastUpdate));
                prevLastUpdate = lu;
            }
            if (values.containsKey(INHABITED_TIME)) {
                varint(out, zigzag(values.get(INHABITED_TIME)));
            }
        }
        byte[] body = out.toByteArray();
        byte[] digest = XXHash.xxh3Digest(body);
        byte[] row = Arrays.copyOf(body, body.length + digest.length);
        System.arraycopy(digest, 0, row, body.length, digest.length);
        return row;
    }

    /** A stored row back as {chunk index: {field: value}}; IOException if it is damaged. */
    public static Map<Integer, Map<String, Long>> decodeRow(byte[] data) throws IOException {
        if (data == null || data.length < 10
                || !Arrays.equals(XXHash.xxh3Digest(data, 0, data.length - 8), Arrays.copyOfRange(data, data.length - 8, data.length))) {
            throw new IOException("saved LastUpdate/InhabitedTime row is damaged (checksum mismatch)");
        }
        int end = data.length - 8;
        if ((data[0] & 0xFF) != ROW_FORMAT) {
            throw new IOException("unknown format of a saved LastUpdate/InhabitedTime row: " + (data[0] & 0xFF));
        }
        int[] pos = {1};
        Map<Integer, Map<String, Long>> entries = new LinkedHashMap<>();
        try {
            long count = readVarint(data, pos, end);
            int index = 0;
            long lastUpdate = 0;
            for (long i = 0; i < count; i++) {
                index += (int) readVarint(data, pos, end);
                if (pos[0] >= end) {
                    throw new IOException("saved LastUpdate/InhabitedTime row is truncated");
                }
                int flags = data[pos[0]++] & 0xFF;
                Map<String, Long> values = new LinkedHashMap<>();
                if ((flags & 1) != 0) {
                    lastUpdate += unzigzag(readVarint(data, pos, end));
                    values.put(LAST_UPDATE, lastUpdate);
                }
                if ((flags & 2) != 0) {
                    values.put(INHABITED_TIME, unzigzag(readVarint(data, pos, end)));
                }
                entries.put(index, values);
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new IOException("saved LastUpdate/InhabitedTime row is truncated", e);
        }
        if (pos[0] != end) {
            throw new IOException("saved LastUpdate/InhabitedTime row has trailing bytes");
        }
        return entries;
    }

    private static long readVarint(byte[] b, int[] pos, int end) throws IOException {
        long result = 0;
        int shift = 0;
        while (true) {
            if (shift > 63 || pos[0] >= end) {
                throw new IOException("saved LastUpdate/InhabitedTime row is truncated");
            }
            int x = b[pos[0]++] & 0xFF;
            result |= (long) (x & 0x7F) << shift;
            if (x < 0x80) {
                return result;
            }
            shift += 7;
        }
    }

    public static int chunkIndex(String coord) {
        int comma = coord.indexOf(',');
        int x = Integer.parseInt(coord.substring(0, comma));
        int z = Integer.parseInt(coord.substring(comma + 1));
        return (x & 31) + (z & 31) * 32;
    }

    // ------------------------------------------------------------------------------
    // Values of a stored version
    // ------------------------------------------------------------------------------

    /** Values of a stored version, and its uncompressed NBT if the version is itself full. */
    public static final class Stored {
        public final Map<String, Long> values;
        public final byte[] fullRaw;

        Stored(Map<String, Long> values, byte[] fullRaw) {
            this.values = values;
            this.fullRaw = fullRaw;
        }
    }

    /**
     * The volatile fields of a stored chunk version without rebuilding it: diffs that set
     * them carry the values; otherwise the full version they start from has them. Null when
     * the diffs do not say (they replaced a parent compound).
     */
    public static Stored storedValues(BackupStore store, String region, int x, int z, int version, String prefix)
            throws IOException {
        Map<String, Long> found = new LinkedHashMap<>();
        Set<String> absent = new HashSet<>();
        Set<Integer> visited = new HashSet<>();
        int current = version;
        while (true) {
            if (!visited.add(current)) {
                return null;
            }
            BackupStore.Row row = store.getChunk(region, x, z, current);
            if (row == null) {
                return null;
            }
            if (!row.isDiff) {
                byte[] raw = Compression.decompressChunk(row.data);
                Located located = locate(raw);
                for (String f : FIELDS) {
                    if (!found.containsKey(f) && !absent.contains(f) && located != null
                            && located.prefix.equals(prefix) && located.values.containsKey(f)) {
                        found.put(f, located.values.get(f));
                    }
                }
                return new Stored(ordered(found), current == version ? raw : null);
            }
            Diff diff = DiffCodec.deserialize(row.data);
            List<Op> ops = diff.ops;
            for (String f : FIELDS) {
                if (found.containsKey(f) || absent.contains(f)) {
                    continue;
                }
                String target = prefix + f;
                for (int i = ops.size() - 1; i >= 0; i--) {
                    Op op = ops.get(i);
                    boolean replaces = op.kind == Op.Kind.SET || op.kind == Op.Kind.REPLACE;
                    if (op.path.equals(target) && replaces) {
                        // Integers whose NBT type the diff left implicit decode as UntypedInt.
                        if (op.value instanceof UntypedInt) {
                            found.put(f, ((UntypedInt) op.value).value);
                        } else if (op.value instanceof Number) {
                            found.put(f, ((Number) op.value).longValue());
                        } else {
                            return null;
                        }
                        break;
                    }
                    if (op.path.equals(target) && op.kind == Op.Kind.DELETE) {
                        absent.add(f);
                        break;
                    }
                    if ((replaces || op.kind == Op.Kind.DELETE) && (op.path.isEmpty() || target.startsWith(op.path + "."))) {
                        return null;
                    }
                }
            }
            if (found.size() + absent.size() == FIELDS.length) {
                return new Stored(ordered(found), null);
            }
            Integer base = diff.baseVersion();
            if (base == null) {
                base = store.previousChunkVersion(region, x, z, current);
            }
            if (base == null) {
                return null;
            }
            current = base;
        }
    }

    private static Map<String, Long> ordered(Map<String, Long> found) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String f : FIELDS) {
            if (found.containsKey(f)) {
                out.put(f, found.get(f));
            }
        }
        return out;
    }
}
