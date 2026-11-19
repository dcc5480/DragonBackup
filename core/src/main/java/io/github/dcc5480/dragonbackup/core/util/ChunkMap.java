package io.github.dcc5480.dragonbackup.core.util;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * A region's entry in a snapshot manifest, {"x,z": chunk reference, ..., "_file_xxh3": ...},
 * held compactly: a manifest has one value per chunk of the world, and as ordinary maps of
 * strings they took about 150 bytes each, here 10. A chunk key ("x,z", 0 to 31 each, as
 * manifests write them) is a short (x + 32 z), its reference (a version, "D:v:base",
 * "R:v", "RD:v:base" or null in a delta) a long; any other key, or a value with no compact
 * form, is kept as it is. Chunks come first, in chunk index order, then the other keys in the
 * order they were added: the same JSON object, whatever order the chunks were put in.
 */
public final class ChunkMap extends AbstractMap<String, Object> {
    private static final String[] KEYS = new String[1024];

    static {
        for (int i = 0; i < KEYS.length; i++) {
            KEYS[i] = (i & 31) + "," + (i >> 5);
        }
    }

    // A reference's kind, in the top 3 bits of its code. A version: the rest of the code;
    // otherwise the version in bits 30 to 60 and the base in bits 0 to 29.
    static final int LONG = 0;
    static final int D = 1;
    static final int D_BASE = 2;
    static final int R = 3;
    static final int RD = 4;
    static final int RD_BASE = 5;
    static final int NULL = 6;
    static final int ODD = 7;
    private static final int KIND_SHIFT = 61;
    private static final long VERSION_MAX = (1L << 31) - 1;
    private static final long BASE_MAX = (1L << 30) - 1;
    private static final long LONG_MAX = (1L << KIND_SHIFT) - 1;
    /** The code of a value with no compact form (kept in odd). */
    static final long ODD_CODE = (long) ODD << KIND_SHIFT;
    static final long NULL_CODE = (long) NULL << KIND_SHIFT;
    private static final short[] NO_KEYS = new short[0];
    private static final long[] NO_CODES = new long[0];

    private short[] keys = NO_KEYS;
    private long[] codes = NO_CODES;
    private int n;
    /** Keys other than chunks', in the order added. */
    private Map<String, Object> extras;
    /** Chunk values with no compact form, by chunk index. */
    private Map<Integer, Object> odd;

    public ChunkMap() {
    }

    public ChunkMap(Map<String, ?> m) {
        if (m instanceof ChunkMap) {
            ChunkMap c = (ChunkMap) m;
            n = c.n;
            keys = Arrays.copyOf(c.keys, n);
            codes = Arrays.copyOf(c.codes, n);
            extras = c.extras == null || c.extras.isEmpty() ? null : new LinkedHashMap<>(c.extras);
            odd = c.odd == null || c.odd.isEmpty() ? null : new HashMap<>(c.odd);
        } else {
            for (Map.Entry<String, ?> e : m.entrySet()) {
                put(e.getKey(), e.getValue());
            }
        }
    }

    private static final java.util.regex.Pattern COORDS = java.util.regex.Pattern.compile("\\s*-?\\d{1,9}\\s*,\\s*-?\\d{1,9}\\s*");

    /**
     * A key of a region's entry that is neither a chunk's ("x,z") nor a value's ("_" first),
     * as only a damaged or crafted manifest has; null if there is none.
     */
    public static String strayKey(Map<?, ?> entry) {
        Iterable<?> keys = entry instanceof ChunkMap
                ? (((ChunkMap) entry).extras == null ? Collections.emptySet() : ((ChunkMap) entry).extras.keySet()) : entry.keySet();
        for (Object k : keys) {
            String key = String.valueOf(k);
            if (!key.startsWith("_") && !COORDS.matcher(key).matches()) {
                return key;
            }
        }
        return null;
    }

    /** The chunk index of a key as manifests write it ("x,z", 0 to 31 each), or -1. */
    public static int index(Object key) {
        if (!(key instanceof String)) {
            return -1;
        }
        String s = (String) key;
        int len = s.length();
        if (len < 3 || len > 5) {
            return -1;
        }
        int x = 0;
        int i = 0;
        for (; i < len && s.charAt(i) != ','; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            x = x * 10 + (c - '0');
        }
        if (i == 0 || i > 2 || i >= len - 1) {
            return -1;
        }
        int z = 0;
        for (int j = i + 1; j < len; j++) {
            char c = s.charAt(j);
            if (c < '0' || c > '9') {
                return -1;
            }
            z = z * 10 + (c - '0');
        }
        if (x > 31 || z > 31) {
            return -1;
        }
        int index = x + 32 * z;
        return KEYS[index].equals(s) ? index : -1;  // no leading zeros
    }

    /** "x,z" of a chunk index. */
    public static String key(int index) {
        return KEYS[index];
    }

    /** A value's code, or ODD_CODE if it has no compact form. */
    static long encode(Object v) {
        if (v == null) {
            return NULL_CODE;
        }
        if (v instanceof Long) {
            long l = (Long) v;
            return l >= 0 && l <= LONG_MAX ? l : ODD_CODE;
        }
        if (v instanceof String) {
            String s = (String) v;
            int kind;
            int at;
            if (s.startsWith("D:")) {
                kind = D;
                at = 2;
            } else if (s.startsWith("RD:")) {
                kind = RD;
                at = 3;
            } else if (s.startsWith("R:")) {
                kind = R;
                at = 2;
            } else {
                return ODD_CODE;
            }
            int colon = s.indexOf(':', at);
            long version = digits(s, at, colon < 0 ? s.length() : colon, VERSION_MAX);
            if (version < 0) {
                return ODD_CODE;
            }
            long base = 0;
            if (colon >= 0) {
                if (kind == R) {
                    return ODD_CODE;
                }
                base = digits(s, colon + 1, s.length(), BASE_MAX);
                if (base < 0) {
                    return ODD_CODE;
                }
                kind = kind == D ? D_BASE : RD_BASE;
            }
            return code(kind, version, base);
        }
        return ODD_CODE;
    }

    static long code(int kind, long version, long base) {
        return ((long) kind << KIND_SHIFT) | (version << 30) | base;
    }

    /** The number s[from, to) as written without leading zeros, if at most max; else -1. */
    private static long digits(String s, int from, int to, long max) {
        if (to <= from || to - from > 10 || (s.charAt(from) == '0' && to - from > 1)) {
            return -1;
        }
        long v = 0;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            v = v * 10 + (c - '0');
        }
        return v <= max ? v : -1;
    }

    static int kind(long code) {
        return (int) (code >>> KIND_SHIFT);
    }

    static long version(long code) {
        return kind(code) == LONG ? code & LONG_MAX : (code >>> 30) & VERSION_MAX;
    }

    static long base(long code) {
        return code & BASE_MAX;
    }

    private Object decode(int pos) {
        long code = codes[pos];
        switch (kind(code)) {
            case LONG:
                return code;
            case D:
                return "D:" + version(code);
            case D_BASE:
                return "D:" + version(code) + ":" + base(code);
            case R:
                return "R:" + version(code);
            case RD:
                return "RD:" + version(code);
            case RD_BASE:
                return "RD:" + version(code) + ":" + base(code);
            case NULL:
                return null;
            default:
                return odd.get((int) keys[pos]);
        }
    }

    private int find(int index) {
        if (n > 0 && keys[n - 1] < index) {
            return -(n + 1);
        }
        return Arrays.binarySearch(keys, 0, n, (short) index);
    }

    // ------------------------------------------------------------------------------
    // Map
    // ------------------------------------------------------------------------------

    @Override
    public int size() {
        return n + (extras == null ? 0 : extras.size());
    }

    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    @Override
    public boolean containsKey(Object key) {
        int index = index(key);
        if (index >= 0) {
            return find(index) >= 0;
        }
        return extras != null && extras.containsKey(key);
    }

    @Override
    public Object get(Object key) {
        int index = index(key);
        if (index >= 0) {
            int pos = find(index);
            return pos >= 0 ? decode(pos) : null;
        }
        return extras == null ? null : extras.get(key);
    }

    @Override
    public boolean containsValue(Object value) {
        if (value == null) {
            for (int i = 0; i < n; i++) {
                if (kind(codes[i]) == NULL) {
                    return true;
                }
            }
            return extras != null && extras.containsValue(null);
        }
        return super.containsValue(value);
    }

    @Override
    public Object put(String key, Object value) {
        int index = index(key);
        if (index < 0) {
            if (extras == null) {
                extras = new LinkedHashMap<>();
            }
            return extras.put(key, value);
        }
        long code = encode(value);
        int pos = find(index);
        Object old = pos >= 0 ? decode(pos) : null;
        if (code == ODD_CODE) {
            if (odd == null) {
                odd = new HashMap<>();
            }
            odd.put(index, value);
        } else if (pos >= 0 && kind(codes[pos]) == ODD) {
            odd.remove(index);
        }
        set(pos, index, code);
        return old;
    }

    /** Sets a chunk's code at pos (from find: negative where it would go). */
    private void set(int pos, int index, long code) {
        if (pos >= 0) {
            codes[pos] = code;
            return;
        }
        int at = -pos - 1;
        if (n == keys.length) {
            int capacity = Math.min(1024, Math.max(8, n * 2));
            keys = Arrays.copyOf(keys, capacity);
            codes = Arrays.copyOf(codes, capacity);
        }
        if (at < n) {
            System.arraycopy(keys, at, keys, at + 1, n - at);
            System.arraycopy(codes, at, codes, at + 1, n - at);
        }
        keys[at] = (short) index;
        codes[at] = code;
        n++;
    }

    @Override
    public Object remove(Object key) {
        int index = index(key);
        if (index < 0) {
            return extras == null ? null : extras.remove(key);
        }
        int pos = find(index);
        if (pos < 0) {
            return null;
        }
        Object old = decode(pos);
        removeAt(pos);
        return old;
    }

    private void removeAt(int pos) {
        if (kind(codes[pos]) == ODD) {
            odd.remove((int) keys[pos]);
        }
        System.arraycopy(keys, pos + 1, keys, pos, n - pos - 1);
        System.arraycopy(codes, pos + 1, codes, pos, n - pos - 1);
        n--;
    }

    @Override
    public void clear() {
        n = 0;
        keys = NO_KEYS;
        codes = NO_CODES;
        extras = null;
        odd = null;
    }

    /** Drops spare room (once filled). */
    public ChunkMap trim() {
        if (keys.length > n) {
            keys = Arrays.copyOf(keys, n);
            codes = Arrays.copyOf(codes, n);
        }
        return this;
    }

    @Override
    public Set<Map.Entry<String, Object>> entrySet() {
        return new AbstractSet<Map.Entry<String, Object>>() {
            @Override
            public int size() {
                return ChunkMap.this.size();
            }

            @Override
            public Iterator<Map.Entry<String, Object>> iterator() {
                return new Entries();
            }
        };
    }

    private final class Entries implements Iterator<Map.Entry<String, Object>> {
        private int next;
        private boolean inChunks = true;
        private Iterator<Map.Entry<String, Object>> rest;
        private boolean removable;

        @Override
        public boolean hasNext() {
            if (inChunks && next < n) {
                return true;
            }
            if (inChunks) {
                inChunks = false;
                rest = extras == null ? Collections.<Map.Entry<String, Object>>emptyIterator() : extras.entrySet().iterator();
            }
            return rest.hasNext();
        }

        @Override
        public Map.Entry<String, Object> next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            removable = true;
            if (inChunks) {
                final String key = KEYS[keys[next]];
                final Object value = decode(next++);
                return new AbstractMap.SimpleEntry<String, Object>(key, value) {
                    @Override
                    public Object setValue(Object v) {
                        put(key, v);
                        return super.setValue(v);
                    }
                };
            }
            return rest.next();
        }

        @Override
        public void remove() {
            if (!removable) {
                throw new IllegalStateException();
            }
            removable = false;
            if (inChunks) {
                removeAt(--next);
            } else {
                rest.remove();
            }
        }
    }

    // ------------------------------------------------------------------------------
    // Whole-entry operations (manifest deltas), without a value object per chunk
    // ------------------------------------------------------------------------------

    /** The keys other than chunks', and their values (not to be changed). */
    public Map<String, Object> extras() {
        return extras == null ? Collections.<String, Object>emptyMap() : Collections.unmodifiableMap(extras);
    }

    /** Whether the chunks are the same as other's (equal: chunk values with no compact form). */
    public boolean chunksEqual(ChunkMap other, BiPredicate<Object, Object> equal) {
        if (n != other.n) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            if (keys[i] != other.keys[i] || codes[i] != other.codes[i]) {
                return false;
            }
            if (kind(codes[i]) == ODD && !equal.test(odd.get((int) keys[i]), other.odd.get((int) keys[i]))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Adds to this map the chunks of next that base lacks or holds differently, and null for
     * those base has and next lacks: the chunk part of a delta from base to next.
     */
    public void putChunkChanges(ChunkMap base, ChunkMap next, BiPredicate<Object, Object> equal) {
        int i = 0;
        int j = 0;
        while (i < base.n || j < next.n) {
            int bi = i < base.n ? base.keys[i] : Integer.MAX_VALUE;
            int nj = j < next.n ? next.keys[j] : Integer.MAX_VALUE;
            if (bi == nj) {
                long code = next.codes[j];
                boolean same = code == base.codes[i]
                        && (kind(code) != ODD || equal.test(base.odd.get(bi), next.odd.get(nj)));
                if (!same) {
                    copyChunk(next, j);
                }
                i++;
                j++;
            } else if (nj < bi) {
                copyChunk(next, j++);
            } else {
                set(find(bi), bi, NULL_CODE);
                i++;
            }
        }
    }

    private void copyChunk(ChunkMap from, int pos) {
        int index = from.keys[pos];
        long code = from.codes[pos];
        if (kind(code) == ODD) {
            if (odd == null) {
                odd = new HashMap<>();
            }
            odd.put(index, from.odd.get(index));
        }
        set(find(index), index, code);
    }

    /** Applies the chunk part of a delta: its values replace this map's, null removing one. */
    public void applyChunkChanges(ChunkMap delta) {
        for (int j = 0; j < delta.n; j++) {
            int index = delta.keys[j];
            int pos = find(index);
            if (kind(delta.codes[j]) == NULL) {
                if (pos >= 0) {
                    removeAt(pos);
                }
            } else {
                if (pos >= 0 && kind(codes[pos]) == ODD) {
                    odd.remove(index);
                }
                copyChunk(delta, j);
            }
        }
    }

    // ------------------------------------------------------------------------------
    // For Json: writing without a value object per chunk
    // ------------------------------------------------------------------------------

    /** The number of chunk keys ("x,z"). */
    public int chunkCount() {
        return n;
    }

    int chunkIndexAt(int pos) {
        return keys[pos];
    }

    long codeAt(int pos) {
        return codes[pos];
    }

    Object valueAt(int pos) {
        return decode(pos);
    }

    /** Adds a chunk from the parser, which reads chunks in index order (or close to it). */
    void putCode(int index, long code) {
        int pos = find(index);
        if (pos >= 0 && kind(codes[pos]) == ODD) {
            odd.remove(index);
        }
        set(pos, index, code);
    }
}
