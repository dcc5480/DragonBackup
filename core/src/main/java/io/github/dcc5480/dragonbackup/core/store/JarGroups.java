package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.zlib.ExactDeflate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * Jar entries in the store (format 13). A jar's row in files holds a recipe (JarLayout); the
 * entries it names are in table jar_groups, each stored once, in groups of about
 * {@link #GROUP_SIZE} bytes deflated together. An entry is named by its group and its index
 * there ({@link #ref}).
 *
 * <p>A group's meta column is a raw deflate stream of: LEB128 entry count, then by column:
 * form (1 byte each: {@link #FORM_STORED}, a deflate level 1-9, {@link #FORM_VERBATIM},
 * {@link #FORM_PENDING} or {@link #FORM_ERASED}), the length of its content, the length of what the group holds for it
 * (the content, or a ByteDiff), the XXH3-64 of the entry's bytes in the jar, its check (CRC and
 * length of those bytes mixed), the ref + 1 of its diff's base (0: none) and its place in its
 * jump chain. Its data column is a raw deflate stream of what it holds, in order.
 */
public final class JarGroups {
    public static final int GROUP_SIZE = 4 << 20;
    /** Deflate level of group data: 6 took 0.26% more space than 9 for about a third less CPU (java-engine.md). */
    public static final int LEVEL = 6;
    /** Entries in one group at most (an index is 16 bits). */
    public static final int MAX_ENTRIES = 1 << 16;
    /** Stored uncompressed in the jar. */
    public static final int FORM_STORED = 0;
    /** Its deflated bytes kept as they are: no level of standard zlib writes them. */
    public static final int FORM_VERBATIM = 255;
    /**
     * Its deflated bytes kept as they are, not checked yet: an entry the store had no older
     * version of, which a backup keeps as the jar has it (no compressing on the backup or a
     * restore); {@link #recompress} later stores its content instead, or makes it verbatim.
     */
    public static final int FORM_PENDING = 253;
    /** Deflate levels in the order they are tried. */
    public static final int[] LEVELS = {6, 9, 1, 2, 3, 4, 5, 7, 8};

    /** The level of standard zlib that writes these bytes from content (first tried first), or -1. */
    public static int findLevel(byte[] content, byte[] data, int off, int len, int first) {
        if (ExactDeflate.matches(content, data, off, len, first)) {
            return first;
        }
        for (int level : LEVELS) {
            if (level != first && ExactDeflate.matches(content, data, off, len, level)) {
                return level;
            }
        }
        return -1;
    }

    /** Whether a form keeps the entry's bytes as they are in the jar (deflated). */
    public static boolean keptAsInJar(int form) {
        return form == FORM_VERBATIM || form == FORM_PENDING;
    }

    /** No longer named by any jar, its bytes overwritten with zeros (see {@link #collect}). */
    public static final int FORM_ERASED = 254;
    /** The most an entry kept as in the jar may decompress to, as a diff's base or when recompressed. */
    static final int MAX_DECOMPRESSED = 64 << 20;
    /** A jump chain's last diff number: the next version is stored whole (at most 10 diffs to apply). */
    public static final int MAX_STEP = 1023;
    /** More steps than a chain can have: a stored loop, or damage. */
    static final int MAX_CHAIN = 64;

    private JarGroups() {
    }

    public static long ref(int group, int index) {
        return (long) group << 16 | index;
    }

    public static int group(long ref) {
        return (int) (ref >>> 16);
    }

    public static int index(long ref) {
        return (int) (ref & 0xFFFF);
    }

    /** What identifies an entry's bytes with their hash: their CRC and length, mixed. */
    public static int check(int crc, int length) {
        return crc ^ length * 0x9E3779B1;
    }

    /** A group's entries. */
    public static final class Meta {
        public int count;
        public byte[] form;
        public int[] contentSize;
        public int[] heldSize;
        public int[] heldOffset;
        public long[] hash;
        public int[] check;
        /** The base's ref + 1, or 0. */
        public long[] base;
        public int[] step;
        public long heldTotal;

        public Meta(int count) {
            this.count = count;
            form = new byte[count];
            contentSize = new int[count];
            heldSize = new int[count];
            heldOffset = new int[count];
            hash = new long[count];
            check = new int[count];
            base = new long[count];
            step = new int[count];
        }

        public int form(int i) {
            return form[i] & 0xFF;
        }

        public byte[] encode() {
            ByteArrayOutputStream out = new ByteArrayOutputStream(count * 24 + 16);
            JarLayout.write(out, count);
            out.write(form, 0, count);
            for (int v : contentSize) {
                JarLayout.write(out, v);
            }
            for (int v : heldSize) {
                JarLayout.write(out, v);
            }
            ByteBuffer ints = ByteBuffer.allocate(count * 12);
            for (long v : hash) {
                ints.putLong(v);
            }
            for (int v : check) {
                ints.putInt(v);
            }
            out.write(ints.array(), 0, ints.position());
            for (long v : base) {
                JarLayout.write(out, v);
            }
            for (int v : step) {
                JarLayout.write(out, v);
            }
            return Compression.deflate(out.toByteArray(), 9, true);
        }

        public static Meta decode(byte[] stored) throws IOException {
            byte[] d = Compression.inflateRaw(stored, 0, stored.length, null);
            int[] at = {0};
            long count = JarLayout.read(d, at);
            if (count < 0 || count > MAX_ENTRIES || at[0] + count * 15 > d.length) {
                throw new IOException("A stored jar group's list of entries is damaged");
            }
            Meta m = new Meta((int) count);
            System.arraycopy(d, at[0], m.form, 0, m.count);
            at[0] += m.count;
            long total = 0;
            for (int i = 0; i < m.count; i++) {
                m.contentSize[i] = size(JarLayout.read(d, at));
            }
            for (int i = 0; i < m.count; i++) {
                m.heldSize[i] = size(JarLayout.read(d, at));
                m.heldOffset[i] = (int) total;
                total += m.heldSize[i];
                if (total > Integer.MAX_VALUE - 16) {
                    throw new IOException("A stored jar group's list of entries is damaged");
                }
            }
            m.heldTotal = total;
            if (at[0] + m.count * 12L > d.length) {
                throw new IOException("A stored jar group's list of entries is damaged");
            }
            ByteBuffer ints = ByteBuffer.wrap(d, at[0], m.count * 12);
            for (int i = 0; i < m.count; i++) {
                m.hash[i] = ints.getLong();
            }
            for (int i = 0; i < m.count; i++) {
                m.check[i] = ints.getInt();
            }
            at[0] += m.count * 12;
            for (int i = 0; i < m.count; i++) {
                m.base[i] = JarLayout.read(d, at);
            }
            for (int i = 0; i < m.count; i++) {
                m.step[i] = size(JarLayout.read(d, at));
            }
            return m;
        }

        private static int size(long v) throws IOException {
            if (v < 0 || v > Integer.MAX_VALUE - 16) {
                throw new IOException("A stored jar group's list of entries is damaged");
            }
            return (int) v;
        }
    }

    /** A row of jar_groups (data null if it was not asked for). */
    public static final class GroupRow {
        public final byte[] meta;
        public final byte[] data;
        public final long hash;

        GroupRow(byte[] meta, byte[] data, long hash) {
            this.meta = meta;
            this.data = data;
            this.hash = hash;
        }
    }

    /** The hash a group row records of its two stored columns, checked before a mirror copies it. */
    public static boolean sound(BackupStore store, int group) {
        try {
            GroupRow row = store.jarGroupRow(group, true);
            return row != null && rowHash(row.meta, row.data) == row.hash;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static long rowHash(byte[] meta, byte[] data) {
        return XXHash.xxh3(meta) * 31 + XXHash.xxh3(data);
    }

    /**
     * Groups recently read, for all of a process's connections, in at most an eighth of the
     * heap (and 64 MiB). An entry is valid while the row's recorded hash is the same.
     */
    private static final class Cache {
        private static final long LIMIT = Math.min(64L << 20, Runtime.getRuntime().maxMemory() / 8);
        private static final Map<String, Object[]> GROUPS = new LinkedHashMap<String, Object[]>(64, 0.75f, true);
        private static long held;

        /** {Meta, held bytes or null, row hash}, if it is there with the data asked for. */
        static synchronized Object[] get(String key, long hash, boolean withData) {
            Object[] g = GROUPS.get(key);
            return g != null && (Long) g[2] == hash && (g[1] != null || !withData) ? g : null;
        }

        static synchronized void put(String key, Object[] g) {
            Object[] old = GROUPS.put(key, g);
            held += size(g) - (old == null ? 0 : size(old));
            Iterator<Map.Entry<String, Object[]>> it = GROUPS.entrySet().iterator();
            while (held > LIMIT && it.hasNext()) {
                Map.Entry<String, Object[]> oldest = it.next();
                if (oldest.getValue() != g) {
                    held -= size(oldest.getValue());
                    it.remove();
                }
            }
        }

        static synchronized void clear() {
            GROUPS.clear();
            held = 0;
        }

        private static long size(Object[] g) {
            return g[1] == null ? 0 : ((byte[]) g[1]).length;
        }
    }

    /**
     * Reads a store's entries through its own connection (not shared between threads). It
     * keeps only the group it is reading itself; others stay in the process's {@link Cache}.
     */
    public static final class Reader {
        private final BackupStore store;
        private final String cachePrefix;
        private int currentGroup = -1;
        private Object[] current;

        Reader(BackupStore store) {
            this.store = store;
            this.cachePrefix = store.root.toAbsolutePath() + "#";
        }

        /** {Meta, its held bytes (null until needed), row hash}. */
        private Object[] load(int group, boolean withData) throws IOException {
            if (group == currentGroup && (current[1] != null || !withData)) {
                return current;
            }
            Long hash = store.jarGroupHash(group);
            if (hash == null) {
                throw new IOException("A jar group (" + group + ") is missing from the store");
            }
            String key = cachePrefix + group;
            Object[] g = Cache.get(key, hash, withData);
            if (g == null) {
                GroupRow row = store.jarGroupRow(group, withData);
                if (row == null) {
                    throw new IOException("A jar group (" + group + ") is missing from the store");
                }
                Meta meta = Meta.decode(row.meta);
                byte[] held = null;
                if (withData) {
                    if (rowHash(row.meta, row.data) != row.hash) {
                        throw new IOException("A jar group (" + group + ") does not match its recorded hash (damaged)");
                    }
                    held = inflateHeld(group, row, meta);
                }
                g = new Object[]{meta, held, row.hash};
                Cache.put(key, g);
            }
            currentGroup = group;
            current = g;
            return g;
        }

        /** Lets go of the group being read, for a connection that stays open idle. */
        private void release() {
            currentGroup = -1;
            current = null;
        }

        public Meta meta(int group) throws IOException {
            return (Meta) load(group, false)[0];
        }

        /** An entry's content (uncompressed, or its bytes if kept as in the jar), through its diff chain. */
        public byte[] content(long ref) throws IOException {
            return content(ref, 0, false);
        }

        /** An entry's content uncompressed, whatever its form (what diffs are made against). */
        public byte[] decompressed(long ref) throws IOException {
            return content(ref, 0, true);
        }

        private byte[] content(long ref, int depth, boolean decompress) throws IOException {
            if (depth > MAX_CHAIN) {
                throw new IOException("A jar entry's diff chain is broken (damaged)");
            }
            int group = group(ref);
            int index = index(ref);
            Object[] g = load(group, true);
            Meta m = (Meta) g[0];
            byte[] held = (byte[]) g[1];
            if (index >= m.count || m.form(index) == FORM_ERASED) {
                throw new IOException("A jar entry is missing from its group (damaged)");
            }
            int off = m.heldOffset[index];
            int len = m.heldSize[index];
            if (m.base[index] == 0) {
                if (len != m.contentSize[index]) {
                    throw new IOException("A jar entry's length is wrong (damaged)");
                }
                if (decompress && keptAsInJar(m.form(index))) {
                    return Compression.inflateRaw(held, off, len, null, MAX_DECOMPRESSED);
                }
                return Arrays.copyOfRange(held, off, off + len);
            }
            // The diff, copied: loading its base may push this group out of the cache, which is fine.
            byte[] diff = Arrays.copyOfRange(held, off, off + len);
            int size = m.contentSize[index];
            byte[] base = content(m.base[index] - 1, depth + 1, true);
            return ByteDiff.apply(base, diff, size);
        }

        private byte[] jarBytesRetrying(long ref) throws IOException {
            for (int attempt = 0; ; attempt++) {
                try {
                    return jarBytes(ref);
                } catch (OutOfMemoryError | BackupStore.StoreException e) {
                    if (attempt >= MEMORY_RETRIES || !outOfMemory(e)) {
                        throw e;
                    }
                    release();
                    Cache.clear();
                    waitForMemory(attempt);
                }
            }
        }

        /** An entry's bytes as they are in the jar, by the engine's own deflate on any machine. */
        private byte[] jarBytes(long ref) throws IOException {
            // Meta and bytes from one read of the row (recompression may replace it meanwhile).
            Meta m = (Meta) load(group(ref), true)[0];
            if (index(ref) >= m.count) {
                throw new IOException("A jar entry is missing from its group (damaged)");
            }
            int form = m.form(index(ref));
            byte[] content = content(ref);
            if (form == FORM_STORED || keptAsInJar(form)) {
                return content;
            }
            if (form < 1 || form > 9) {
                throw new IOException("A jar entry's form is damaged");
            }
            return ExactDeflate.deflate(content, form);
        }

        /**
         * Whether a stored jar is these bytes, without compressing anything: its skeleton is the
         * same, and each entry has the compressed bytes it was stored from (their hash, CRC and
         * length) and decompresses to its stored content. A backup checked that those compressed
         * bytes are what the entry's form writes when it stored it. For validating a backup;
         * false is not final (a full rebuild decides).
         */
        public boolean sameJar(byte[] stored, byte[] data) throws IOException {
            try {
                JarLayout l = JarLayout.parse(data);
                if (l == null) {
                    return false;
                }
                JarLayout.Recipe r = JarLayout.readRecipe(stored);
                if (r.count != l.count || !Arrays.equals(content(r.skeleton), l.skeleton(data))) {
                    return false;
                }
                int position = 0;
                for (int i = 0; i < l.count; i++) {
                    if (r.gap[i] != l.offset[i] - position || r.central[i] != l.central[i]) {
                        return false;
                    }
                    position = l.offset[i] + l.length[i];
                    long ref = r.refs[i];
                    Meta m = (Meta) load(group(ref), true)[0];
                    int at = index(ref);
                    if (at >= m.count || m.hash[at] != XXHash.xxh3(data, l.offset[i], l.length[i])
                            || m.check[at] != check(l.crc[i], l.length[i])) {
                        return false;
                    }
                    int form = m.form(at);
                    byte[] content = content(ref);
                    if (form == FORM_STORED || keptAsInJar(form)) {
                        if (!sameBytes(content, data, l.offset[i], l.length[i])) {
                            return false;
                        }
                    } else if (form < 1 || form > 9 || content.length != l.rawSize[i]) {
                        return false;
                    } else {
                        byte[] inflated = Compression.inflateRaw(data, l.offset[i], l.length[i], null, content.length);
                        if (!Arrays.equals(inflated, content)) {
                            return false;
                        }
                    }
                }
                return true;
            } finally {
                release();
            }
        }

        private static boolean sameBytes(byte[] a, byte[] b, int off, int len) {
            if (a.length != len) {
                return false;
            }
            for (int i = 0; i < len; i++) {
                if (a[i] != b[off + i]) {
                    return false;
                }
            }
            return true;
        }

        /**
         * The jar a recipe makes, of size bytes, checked against its recorded hash. Rebuilt
         * again if memory ran out: on Java before 22, a large array can fail while other threads
         * are inflating (they hold off the garbage collector), with plenty of memory free.
         */
        public byte[] rebuild(byte[] stored, long size, byte[] hash) throws IOException {
            for (int attempt = 0; ; attempt++) {
                try {
                    byte[] out = rebuildOnce(stored, size);
                    if (hash != null && !Arrays.equals(XXHash.xxh3Digest(out), hash)) {
                        throw new IOException("A rebuilt jar does not match its recorded hash (damaged)");
                    }
                    return out;
                } catch (OutOfMemoryError | BackupStore.StoreException e) {
                    if (attempt >= MEMORY_RETRIES || !outOfMemory(e)) {
                        throw e;
                    }
                    release();
                    Cache.clear();
                    waitForMemory(attempt);
                } finally {
                    release();
                }
            }
        }

        private byte[] rebuildOnce(byte[] stored, long size) throws IOException {
            if (size < 0 || size > Integer.MAX_VALUE - 16) {
                throw new IOException("A stored jar's length is wrong (damaged)");
            }
            JarLayout.Recipe r = JarLayout.readRecipe(stored);
            byte[] skeleton = content(r.skeleton);
            byte[] out = new byte[(int) size];
            int q = 0;
            int s = 0;
            for (int i = 0; i < r.count; i++) {
                int gap = r.gap[i];
                if (gap > skeleton.length - s || gap > out.length - q) {
                    throw new IOException("A stored jar's recipe is damaged");
                }
                System.arraycopy(skeleton, s, out, q, gap);
                s += gap;
                q += gap;
                byte[] bytes = jarBytes(r.refs[i]);
                if (bytes.length > out.length - q) {
                    throw new IOException("A stored jar's entries are longer than the jar (damaged)");
                }
                System.arraycopy(bytes, 0, out, q, bytes.length);
                q += bytes.length;
            }
            int tail = skeleton.length - s;
            if (tail != out.length - q) {
                throw new IOException("A stored jar's recipe does not add up to its length (damaged)");
            }
            System.arraycopy(skeleton, s, out, q, tail);
            return out;
        }

        /**
         * A large jar's bytes, rebuilt as they are read, holding one entry at a time. Its
         * recorded hash is a large file's, which the reader checks (LargeFiles.VersionStream).
         */
        public InputStream open(byte[] stored, long size) throws IOException {
            JarLayout.Recipe r = JarLayout.readRecipe(stored);
            byte[] skeleton = content(r.skeleton);
            return new InputStream() {
                private int next;
                private int s;
                private long total;
                private boolean tailDone;
                private byte[] piece = new byte[0];
                private int off;
                private int end;

                private boolean load() throws IOException {
                    while (off >= end) {
                        if (next < r.count * 2) {
                            if ((next & 1) == 0) {
                                int gap = r.gap[next / 2];
                                if (gap > skeleton.length - s) {
                                    throw new IOException("A stored jar's recipe is damaged");
                                }
                                piece = skeleton;
                                off = s;
                                end = s + gap;
                                s += gap;
                            } else {
                                piece = jarBytesRetrying(r.refs[next / 2]);
                                off = 0;
                                end = piece.length;
                            }
                            next++;
                        } else if (!tailDone) {
                            tailDone = true;
                            piece = skeleton;
                            off = s;
                            end = skeleton.length;
                        } else {
                            release();
                            if (total != size) {
                                throw new IOException("A stored jar's recipe does not add up to its length (damaged)");
                            }
                            return false;
                        }
                        total += end - off;
                        if (total > size) {
                            throw new IOException("A stored jar's entries are longer than the jar (damaged)");
                        }
                    }
                    return true;
                }

                @Override
                public int read() throws IOException {
                    return load() ? piece[off++] & 0xFF : -1;
                }

                @Override
                public int read(byte[] b, int at, int len) throws IOException {
                    if (len == 0) {
                        return 0;
                    }
                    if (!load()) {
                        return -1;
                    }
                    int n = Math.min(len, end - off);
                    System.arraycopy(piece, off, b, at, n);
                    off += n;
                    return n;
                }
            };
        }
    }

    private static final int MEMORY_RETRIES = 5;

    /** Whether a failure is memory running out, also as the database driver reports it. */
    private static boolean outOfMemory(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof OutOfMemoryError || t.getMessage() != null && t.getMessage().toLowerCase(java.util.Locale.ROOT).contains("out of memory")) {
                return true;
            }
        }
        return false;
    }

    private static void waitForMemory(int attempt) throws IOException {
        try {
            Thread.sleep(100L << attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    /**
     * Rebuilt jars held in memory at once, by all threads: at most a third of the heap, so that
     * threads restoring or checking several large jars wait for each other, not run out.
     */
    private static final int BUDGET_KIB = (int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 3 / 1024);
    private static final Semaphore BUDGET = new Semaphore(BUDGET_KIB, true);
    private static final long BUDGET_FROM = 1 << 20;
    /** Jars of BUDGET_FROM or more rebuilt at once: one per 256 MB of heap, from two to 64. */
    private static final Semaphore BUILDERS = new Semaphore((int) Math.max(2, Math.min(64, Runtime.getRuntime().maxMemory() >> 28)), true);

    /** Holds a rebuilt jar's share of the budget until closed. */
    public static final class Hold implements AutoCloseable {
        private final int permits;

        Hold(int permits) {
            this.permits = permits;
        }

        @Override
        public void close() {
            if (permits > 0) {
                BUDGET.release(permits);
                BUILDERS.release();
            }
        }
    }

    private static final Hold NONE = new Hold(0);

    /** For the time a file version's bytes are in memory: waits if it is a jar too many. */
    public static Hold hold(BackupStore store, String path, int version) throws IOException {
        return holdBytes(store.jarRebuildSize(path, version));
    }

    /** As hold, for a jar of size bytes held whole. */
    public static Hold holdBytes(long size) throws IOException {
        if (size < BUDGET_FROM) {
            return NONE;
        }
        int permits = (int) Math.min(BUDGET_KIB, (size >> 10) + 1);
        try {
            BUILDERS.acquire();
            try {
                BUDGET.acquire(permits);
            } catch (InterruptedException e) {
                BUILDERS.release();
                throw e;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
        return new Hold(permits);
    }

    /** The groups a jar's recipe needs, with those their entries are stored as changes to. */
    static java.util.Set<Integer> needed(BackupStore store, byte[] recipe) throws IOException {
        Reader reader = new Reader(store);
        JarLayout.Recipe r = JarLayout.readRecipe(recipe);
        java.util.Set<Long> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<Long> todo = new java.util.ArrayDeque<>();
        todo.add(r.skeleton);
        for (int i = 0; i < r.count; i++) {
            todo.add(r.refs[i]);
        }
        java.util.Set<Integer> out = new java.util.TreeSet<>();
        while (!todo.isEmpty()) {
            long ref = todo.poll();
            if (!seen.add(ref)) {
                continue;
            }
            out.add(group(ref));
            Meta m = reader.meta(group(ref));
            if (index(ref) >= m.count) {
                throw new IOException("A stored jar names an entry its group does not hold (damaged)");
            }
            if (m.base[index(ref)] != 0) {
                todo.add(m.base[index(ref)] - 1);
            }
        }
        return out;
    }

    /**
     * After files were deleted or replaced: groups no jar needs any more are deleted, and in
     * groups some of whose entries none needs, those bytes are overwritten with zeros (so what
     * was deleted is gone from the store) keeping every other entry's place. Returns how many
     * groups changed.
     */
    public static int collect(BackupStore store) throws IOException {
        if (!store.hasJarGroups()) {
            return 0;
        }
        Reader reader = new Reader(store);
        Map<Integer, BitSet> live = new HashMap<>();
        java.util.ArrayDeque<Long> todo = new java.util.ArrayDeque<>();
        for (byte[] recipe : store.jarRecipes()) {
            JarLayout.Recipe r = JarLayout.readRecipe(recipe);
            for (int i = -1; i < r.count; i++) {
                long ref = i < 0 ? r.skeleton : r.refs[i];
                if (!live.computeIfAbsent(group(ref), k -> new BitSet()).get(index(ref))) {
                    live.get(group(ref)).set(index(ref));
                    todo.add(ref);
                }
            }
        }
        while (!todo.isEmpty()) {
            long ref = todo.poll();
            Meta m = reader.meta(group(ref));
            if (index(ref) >= m.count) {
                throw new IOException("A stored jar names an entry its group does not hold (damaged): nothing was removed");
            }
            long base = m.base[index(ref)];
            if (base != 0 && !live.computeIfAbsent(group(base - 1), k -> new BitSet()).get(index(base - 1))) {
                live.get(group(base - 1)).set(index(base - 1));
                todo.add(base - 1);
            }
        }
        int changed = 0;
        for (int group : store.jarGroupIds()) {
            BitSet used = live.get(group);
            if (used == null || used.isEmpty()) {
                store.deleteJarGroup(group);
                changed++;
                continue;
            }
            Meta m = reader.meta(group);
            boolean stale = false;
            for (int i = 0; i < m.count && !stale; i++) {
                stale = !used.get(i) && m.form(i) != FORM_ERASED;
            }
            if (!stale) {
                continue;
            }
            byte[] held = heldBytes(store, group, m);
            for (int i = 0; i < m.count; i++) {
                if (!used.get(i) && m.form(i) != FORM_ERASED) {
                    Arrays.fill(held, m.heldOffset[i], m.heldOffset[i] + m.heldSize[i], (byte) 0);
                    m.form[i] = (byte) FORM_ERASED;
                    m.hash[i] = 0;
                    m.check[i] = 0;
                    m.base[i] = 0;
                    m.step[i] = 0;
                }
            }
            byte[] meta = m.encode();
            byte[] data = Compression.deflate(held, JarGroups.LEVEL, true);
            store.replaceJarGroup(group, meta, data);
            reader.release();
            changed++;
        }
        return changed;
    }

    /** What {@link #recompress} did. */
    public static final class Recompressed {
        /**
         * Groups rewritten, entries now held decompressed (with undo: kept as in the jar again),
         * entries kept verbatim (no level writes them).
         */
        public int groups;
        public int entries;
        public int verbatim;
        /** Bytes of the groups' data before and after. */
        public long before;
        public long after;
        /** Groups with entries still waiting (stopped early, or the store was busy). */
        public int left;
        /** Why it stopped before the end: null when it went through every group. */
        public String stoppedBy;
    }

    /**
     * Stores the content of entries a backup kept as they are in the jar (FORM_PENDING), a
     * group at a time: each entry decompressed and checked, as a backup would, to be held
     * decompressed with the level that writes its bytes again (or kept as it is,
     * FORM_VERBATIM, if none does); the group compressed again and put in place of the old
     * one in one transaction. An entry keeps its group and index, hash and check, so no jar's
     * recipe changes, and a diff against it stays valid (diffs are against content).
     *
     * <p>Safe to stop at any time, by power loss too: a group is replaced whole or not at
     * all, and the next run goes on with the groups still waiting. It takes the store's write
     * lock only to put a group in place, after checking that the row is still the one it read;
     * if a backup or an edit holds the lock, it stops (stoppedBy "busy"), to go on another
     * time. stop is asked between groups.
     */
    public static Recompressed recompress(BackupStore store, java.util.function.BooleanSupplier stop) throws IOException {
        return rewrite(store, stop, false);
    }

    /**
     * The reverse of {@link #recompress}: entries held whole and decompressed (a level 1-9,
     * not a diff) are compressed again at their level, which writes their bytes in the jar
     * exactly, and kept as the jar has them (FORM_PENDING), so restores need not compress
     * them; diffs stay as they are. Groups of nothing but such bytes are stored without
     * compressing them again (level 0), like a backup's. Takes more space (about 15% for a
     * large pack's game folder); recompress (or the mods' background step, unless turned
     * off) stores their content again. Safe to stop, as recompress.
     */
    public static Recompressed keepAsInJar(BackupStore store, java.util.function.BooleanSupplier stop) throws IOException {
        return rewrite(store, stop, true);
    }

    private static Recompressed rewrite(BackupStore store, java.util.function.BooleanSupplier stop, boolean undo) throws IOException {
        Recompressed done = new Recompressed();
        if (!store.hasJarGroups()) {
            return done;
        }
        store.readAfresh();
        List<Integer> ids = store.jarGroupIds();
        for (int group : ids) {
            if (done.stoppedBy == null && stop.getAsBoolean()) {
                done.stoppedBy = "stopped";
            }
            if (done.stoppedBy != null) {
                if (waiting(store, group, undo)) {
                    done.left++;
                }
                continue;
            }
            store.readAfresh();
            GroupRow row = store.jarGroupRow(group, true);
            if (row == null) {
                continue;  // deleted meanwhile
            }
            Meta m = Meta.decode(row.meta);
            if (!waiting(m, undo)) {
                continue;
            }
            byte[] held;
            try {
                if (rowHash(row.meta, row.data) != row.hash) {
                    throw new IOException("A jar group (" + group + ") does not match its recorded hash (damaged)");
                }
                held = inflateHeld(group, row, m);
            } catch (IOException e) {
                io.github.dcc5480.dragonbackup.core.util.Log.warning(e.getMessage() + ": left as it is (verify --deep names the jars it is in)");
                done.left++;
                continue;  // the groups after it are not
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(undo ? held.length : held.length * 3);
            int level = LEVELS[0];
            int entries = 0;
            int verbatim = 0;
            boolean allKept = true;
            for (int i = 0; i < m.count; i++) {
                int off = m.heldOffset[i];
                int len = m.heldSize[i];
                if (undo) {
                    int form = m.form(i);
                    if (form >= 1 && form <= 9 && m.base[i] == 0) {
                        byte[] bytes = ExactDeflate.deflate(held, off, len, form);
                        m.form[i] = (byte) FORM_PENDING;
                        m.contentSize[i] = bytes.length;
                        m.heldSize[i] = bytes.length;
                        out.write(bytes, 0, bytes.length);
                        entries++;
                        continue;
                    }
                    allKept &= keptAsInJar(form) || form == FORM_ERASED;
                } else if (m.form(i) == FORM_PENDING) {
                    byte[] content = null;
                    try {
                        // Bounded for the group as a whole: the jar's own lengths decided how
                        // full it got, and a jar may say less than its entries hold.
                        content = Compression.inflateRaw(held, off, len, null, MAX_DECOMPRESSED - out.size());
                    } catch (IOException e) {
                        // not a deflate stream that ends: kept as it is
                    }
                    int found = content == null ? -1 : findLevel(content, held, off, len, level);
                    if (found > 0) {
                        level = found;
                        m.form[i] = (byte) found;
                        m.contentSize[i] = content.length;
                        m.heldSize[i] = content.length;
                        out.write(content, 0, content.length);
                        entries++;
                        continue;
                    }
                    m.form[i] = (byte) FORM_VERBATIM;
                    verbatim++;
                }
                out.write(held, off, len);
            }
            byte[] meta = m.encode();
            // Bytes kept as in the jar are deflated already (as a backup's groups of them).
            byte[] data = Compression.deflate(out.toByteArray(), undo && allKept ? 0 : LEVEL, true);
            try (java.io.Closeable lock = store.writeLock(false)) {
                if (lock == null) {
                    done.stoppedBy = "busy";
                    done.left++;
                    continue;
                }
                store.readAfresh();
                Long now = store.jarGroupHash(group);
                if (now == null || now != row.hash) {
                    done.left += now == null ? 0 : 1;  // changed meanwhile (an edit): read again next time
                    continue;
                }
                store.replaceJarGroup(group, meta, data);
                store.flush();
            }
            done.groups++;
            done.entries += entries;
            done.verbatim += verbatim;
            done.before += row.data.length;
            done.after += data.length;
        }
        if (done.groups > 0) {
            // The space the old groups took back to the disk (stores made with incremental auto_vacuum).
            try (java.io.Closeable lock = store.writeLock(false)) {
                if (lock != null) {
                    store.finishErasure();
                }
            }
        }
        return done;
    }

    /** Whether a group has entries to recompress (pending), or with undo to keep as in the jar (whole, a level). */
    private static boolean waiting(Meta m, boolean undo) {
        for (int i = 0; i < m.count; i++) {
            int form = m.form(i);
            if (undo ? form >= 1 && form <= 9 && m.base[i] == 0 : form == FORM_PENDING) {
                return true;
            }
        }
        return false;
    }

    private static boolean waiting(BackupStore store, int group, boolean undo) throws IOException {
        GroupRow row = store.jarGroupRow(group, false);
        return row != null && waiting(Meta.decode(row.meta), undo);
    }

    private static byte[] heldBytes(BackupStore store, int group, Meta m) throws IOException {
        GroupRow row = store.jarGroupRow(group, true);
        if (row == null || rowHash(row.meta, row.data) != row.hash) {
            throw new IOException("A jar group (" + group + ") cannot be read (damaged): nothing was removed from it");
        }
        return inflateHeld(group, row, m);
    }

    private static byte[] inflateHeld(int group, GroupRow row, Meta m) throws IOException {
        if (m.heldTotal > Compression.MAX_INFLATED) {
            throw new IOException("A jar group (" + group + ") is too large (damaged)");
        }
        byte[] held = Compression.inflateRaw(row.data, 0, row.data.length, null, (int) m.heldTotal);
        if (held.length != m.heldTotal) {
            throw new IOException("A jar group (" + group + ") is shorter than its entries (damaged)");
        }
        return held;
    }
}
