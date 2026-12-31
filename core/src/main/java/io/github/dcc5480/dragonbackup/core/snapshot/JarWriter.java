package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.zlib.ExactDeflate;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.ByteDiff;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import io.github.dcc5480.dragonbackup.core.store.JarGroups;
import io.github.dcc5480.dragonbackup.core.store.JarLayout;
import io.github.dcc5480.dragonbackup.core.util.SpaceGuard;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stores a backup's changed jars by entries (store format 13; java-engine.md, "Jars"). The
 * backup's workers call {@link #prepare}: an entry whose compressed bytes are stored already
 * is only hashed, never decompressed; a new one is decompressed, checked to rebuild exactly
 * and diffed against the same path in the older version of the jar. The writer thread calls
 * {@link #add} in file order and {@link #finish} at the end, when the groups are written and
 * only then the jars' rows, so a backup cut off leaves no row naming a group not written.
 */
final class JarWriter {
    /** Jars this large are handled by the writer, one at a time, for the memory they take. */
    static final int PARALLEL_LIMIT = 8 << 20;
    /** An entry larger than this uncompressed keeps its compressed bytes. */
    private static final int MAX_CONTENT = 32 << 20;
    /** Older versions are paired when they share this much of the smaller jar's paths. */
    private static final double MIN_OVERLAP = 0.5;
    /** A diff is kept if at most this fraction of the entry. */
    private static final double DIFF_RATIO = 0.9;

    private final BackupStore store;
    private final boolean diffs;
    private final Map<String, Object> prevFiles;
    private volatile EntryIndex stored;
    private volatile Older older;

    // The writer thread's.
    private EntryIndex added;
    private int nextGroup;
    private OpenGroup open;
    private OpenGroup openSkeletons;
    /** Entries kept as in the jar until recompressed: a group that holds about GROUP_SIZE once they are. */
    private OpenGroup openPending;
    private final ExecutorService compressor;
    private final int maxPending;
    private final Deque<Future<Object[]>> pending = new ArrayDeque<>();
    private final List<Object[]> rows = new ArrayList<>();
    private long newBytes;
    private long newAddedBytes;
    private long groupBytes;

    JarWriter(BackupStore store, boolean diffs, Map<String, Object> prevFiles, int threads) {
        this.store = store;
        this.diffs = diffs;
        this.prevFiles = prevFiles;
        // A group takes its entries and what they compress to, twice that where the garbage
        // collector rounds large arrays up: at most a quarter of the heap in all.
        int n = (int) Math.max(1, Math.min(threads, Runtime.getRuntime().maxMemory() / 4 / (4L * JarGroups.GROUP_SIZE)));
        this.compressor = Executors.newFixedThreadPool(n, r -> {
            Thread t = new Thread(r, "DragonBackup-JarGroups");
            t.setDaemon(true);
            return t;
        });
        this.maxPending = n + 1;
    }

    // ------------------------------------------------------------------------------
    // Finding what is stored (hash, then CRC and length)
    // ------------------------------------------------------------------------------

    /** Entries by hash, open addressing, in flat arrays. */
    private static final class EntryIndex {
        private long[] hashes;
        private int[] checks;
        private long[] refs;  // ref + 1; 0: free
        private int size;

        EntryIndex(int expected) {
            int capacity = Integer.highestOneBit(Math.max(16, expected * 3 / 2)) << 1;
            hashes = new long[capacity];
            checks = new int[capacity];
            refs = new long[capacity];
        }

        private static int slot(long hash, int mask) {
            return (int) (hash ^ hash >>> 32) * 0x9E3779B1 >>> 7 & mask;
        }

        long find(long hash, int check) {
            int mask = refs.length - 1;
            for (int i = slot(hash, mask); refs[i] != 0; i = i + 1 & mask) {
                if (hashes[i] == hash && checks[i] == check) {
                    return refs[i] - 1;
                }
            }
            return -1;
        }

        void put(long hash, int check, long ref) {
            if ((size + 1) * 4L > refs.length * 3L) {
                long[] h = hashes;
                int[] c = checks;
                long[] r = refs;
                hashes = new long[r.length * 2];
                checks = new int[r.length * 2];
                refs = new long[r.length * 2];
                size = 0;
                for (int i = 0; i < r.length; i++) {
                    if (r[i] != 0) {
                        put(h[i], c[i], r[i] - 1);
                    }
                }
            }
            int mask = refs.length - 1;
            int i = slot(hash, mask);
            while (refs[i] != 0) {
                if (hashes[i] == hash && checks[i] == check) {
                    return;
                }
                i = i + 1 & mask;
            }
            hashes[i] = hash;
            checks[i] = check;
            refs[i] = ref + 1;
            size++;
        }
    }

    /** Set while a jar is known to be damaged (StoreDamage): entries of damaged groups are not shared. */
    boolean checkGroups;

    private EntryIndex storedIndex(BackupStore reader) throws IOException {
        EntryIndex index = stored;
        if (index == null) {
            synchronized (this) {
                index = stored;
                if (index == null) {
                    index = new EntryIndex(1 << 12);
                    for (int group : reader.jarGroupIds()) {
                        if (checkGroups && !JarGroups.sound(reader, group)) {
                            continue;  // its entries are stored again
                        }
                        JarGroups.Meta m = reader.jarGroupMeta(group);
                        for (int i = 0; i < m.count; i++) {
                            if (m.form(i) != JarGroups.FORM_ERASED) {
                                index.put(m.hash[i], m.check[i], JarGroups.ref(group, i));
                            }
                        }
                    }
                    stored = index;
                }
            }
        }
        return index;
    }

    // ------------------------------------------------------------------------------
    // Older versions of a jar: the previous snapshot's, paired by the paths they hold
    // ------------------------------------------------------------------------------

    /** Name hash to the first jar holding it, in flat arrays: a large pack has most of a million names. */
    private static final class NameIndex {
        private long[] keys = new long[1 << 12];
        private int[] jars = new int[1 << 12];  // jar + 1; 0: free
        private int size;

        private static int slot(long key, int mask) {
            return (int) (key ^ key >>> 32) * 0x9E3779B1 >>> 7 & mask;
        }

        int get(long key) {
            int mask = jars.length - 1;
            for (int i = slot(key, mask); jars[i] != 0; i = i + 1 & mask) {
                if (keys[i] == key) {
                    return jars[i] - 1;
                }
            }
            return -1;
        }

        void putIfAbsent(long key, int jar) {
            if ((size + 1) * 4L > jars.length * 3L) {
                long[] k = keys;
                int[] j = jars;
                keys = new long[j.length * 2];
                jars = new int[j.length * 2];
                size = 0;
                for (int i = 0; i < j.length; i++) {
                    if (j[i] != 0) {
                        putIfAbsent(k[i], j[i] - 1);
                    }
                }
            }
            int mask = jars.length - 1;
            int i = slot(key, mask);
            while (jars[i] != 0) {
                if (keys[i] == key) {
                    return;
                }
                i = i + 1 & mask;
            }
            keys[i] = key;
            jars[i] = jar + 1;
            size++;
        }
    }

    /** The previous snapshot's jars: for each, its entries' name hashes (sorted) and refs. */
    private static final class Older {
        final List<long[]> names = new ArrayList<>();
        final List<long[]> refs = new ArrayList<>();
        final List<Long> skeletons = new ArrayList<>();
        final int[] identifying;
        private final NameIndex byName = new NameIndex();

        Older(BackupStore reader, Map<String, Object> prevFiles) {
            List<Integer> counts = new ArrayList<>();
            for (Map.Entry<String, Object> e : prevFiles.entrySet()) {
                if (!JarLayout.isJarName(e.getKey())) {
                    continue;
                }
                Manifests.Ref ref = Manifests.parseFileRef(e.getValue());
                if (ref == null || ref.version == null || ref.removed || ref.isDiff) {
                    continue;
                }
                try {
                    Object[] row = reader.rawFileRow(reader.storedFileKey(e.getKey(), ref.version), ref.version);
                    if (row == null || (Integer) row[1] != FileEncoding.JAR) {
                        continue;
                    }
                    Long size = reader.getFileSize(e.getKey(), ref.version);
                    JarLayout.Recipe r = JarLayout.readRecipe((byte[]) row[0]);
                    Object[] named = size == null ? null : JarLayout.names(r, reader.jarReader().content(r.skeleton), size);
                    if (named == null) {
                        continue;
                    }
                    long[] hashes = (long[]) named[0];
                    boolean[] says = (boolean[]) named[1];
                    int count = 0;
                    int jar = names.size();
                    long[] sorted = hashes.clone();
                    Arrays.sort(sorted);
                    long[] refs = new long[hashes.length];
                    for (int i = 0; i < hashes.length; i++) {
                        refs[Arrays.binarySearch(sorted, hashes[i])] = r.refs[i];
                        if (says[i]) {
                            count++;
                            byName.putIfAbsent(hashes[i], jar);
                        }
                    }
                    // A name a zip holds twice: every copy of it in the sorted list has a ref.
                    for (int i = 1; i < refs.length; i++) {
                        if (refs[i] == 0 && sorted[i] == sorted[i - 1]) {
                            refs[i] = refs[i - 1];
                        }
                    }
                    for (int i = refs.length - 2; i >= 0; i--) {
                        if (refs[i] == 0 && sorted[i] == sorted[i + 1]) {
                            refs[i] = refs[i + 1];
                        }
                    }
                    names.add(sorted);
                    this.refs.add(refs);
                    skeletons.add(r.skeleton);
                    counts.add(count);
                } catch (IOException | RuntimeException ex) {
                    // A jar that cannot be read is no base: the new one is stored without a diff.
                }
            }
            identifying = new int[counts.size()];
            for (int i = 0; i < identifying.length; i++) {
                identifying[i] = counts.get(i);
            }
        }

        /** The jar sharing most of the smaller one's paths, or -1. */
        int pair(JarLayout jar) {
            Map<Integer, Integer> votes = new HashMap<>();
            int own = 0;
            for (int i = 0; i < jar.count; i++) {
                if (jar.identifying[i]) {
                    own++;
                    int other = byName.get(jar.nameHash[i]);
                    if (other >= 0) {
                        votes.merge(other, 1, Integer::sum);
                    }
                }
            }
            int best = -1;
            double score = 0;
            for (Map.Entry<Integer, Integer> v : votes.entrySet()) {
                double s = (double) v.getValue() / Math.max(1, Math.min(own, identifying[v.getKey()]));
                if (s > score || s == score && v.getKey() < best) {
                    score = s;
                    best = v.getKey();
                }
            }
            return score >= MIN_OVERLAP ? best : -1;
        }

        long refOf(int jar, long nameHash) {
            int at = Arrays.binarySearch(names.get(jar), nameHash);
            return at < 0 ? -1 : refs.get(jar)[at];
        }
    }

    private Older older(BackupStore reader) {
        Older o = older;
        if (o == null) {
            synchronized (this) {
                o = older;
                if (o == null) {
                    o = new Older(reader, prevFiles);
                    older = o;
                }
            }
        }
        return o;
    }

    // ------------------------------------------------------------------------------
    // Workers
    // ------------------------------------------------------------------------------

    /** An entry not stored yet. */
    private static final class NewEntry {
        long hash;
        int check;
        int form;
        int contentSize;
        byte[] held;
        long base = -1;
        int step;
        /** A jar's skeleton: kept in groups of skeletons, read together when jars are paired. */
        boolean skeleton;
        /** For FORM_PENDING: its length decompressed, as the jar says (how full its group gets). */
        int rawSize;
    }

    /** A jar ready for {@link #add}. */
    static final class Prepared {
        final byte[] jar;
        final JarLayout layout;
        final long[] refs;
        final NewEntry[] fresh;
        /** Where the skeleton is stored, or (skeletonRef -1) what is to be. */
        long skeletonRef = -1;
        NewEntry skeleton;

        Prepared(byte[] jar, JarLayout layout) {
            this.jar = jar;
            this.layout = layout;
            this.refs = new long[layout.count];
            this.fresh = new NewEntry[layout.count];
        }
    }

    /** data's entries, or null if it is to be stored as a plain file. */
    Prepared prepare(byte[] data, BackupStore reader) throws IOException {
        JarLayout layout = JarLayout.parse(data);
        if (layout == null) {
            return null;
        }
        EntryIndex index = storedIndex(reader);
        Older pairs = diffs ? older(reader) : null;
        int oldJar = pairs == null ? -1 : pairs.pair(layout);
        Prepared p = new Prepared(data, layout);
        int[] level = {JarGroups.LEVELS[0]};
        for (int i = 0; i < layout.count; i++) {
            long hash = XXHash.xxh3(data, layout.offset[i], layout.length[i]);
            int check = JarGroups.check(layout.crc[i], layout.length[i]);
            long ref = index.find(hash, check);
            if (ref >= 0) {
                p.refs[i] = ref;
            } else {
                p.fresh[i] = fresh(data, layout, i, hash, check, level, pairs, oldJar, reader);
            }
        }
        byte[] skeleton = layout.skeleton(data);
        long hash = XXHash.xxh3(skeleton);
        int check = JarGroups.check(0, skeleton.length);
        p.skeletonRef = index.find(hash, check);
        if (p.skeletonRef < 0) {
            p.skeleton = skeletonEntry(skeleton, hash, check, pairs, oldJar, reader);
        }
        return p;
    }

    /** A jar's skeleton as a new entry: a diff of the older version's, which mostly has the same headers. */
    private NewEntry skeletonEntry(byte[] skeleton, long hash, int check, Older pairs, int oldJar, BackupStore reader) throws IOException {
        NewEntry e = new NewEntry();
        e.hash = hash;
        e.check = check;
        e.form = JarGroups.FORM_STORED;
        e.contentSize = skeleton.length;
        e.held = skeleton;
        e.skeleton = true;
        if (oldJar >= 0) {
            diff(e, skeleton, pairs.skeletons.get(oldJar), reader);
        }
        return e;
    }

    /** A new entry: its form, and what the group is to hold for it. */
    private NewEntry fresh(byte[] data, JarLayout layout, int i, long hash, int check, int[] level, Older pairs, int oldJar,
                           BackupStore reader) throws IOException {
        return fresh(data, layout.offset[i], layout, i, hash, check, level, pairs, oldJar, reader);
    }

    /** As above, with the entry's bytes at off in data. */
    private NewEntry fresh(byte[] data, int off, JarLayout layout, int i, long hash, int check, int[] level, Older pairs,
                           int oldJar, BackupStore reader) throws IOException {
        int len = layout.length[i];
        NewEntry e = new NewEntry();
        e.hash = hash;
        e.check = check;
        byte[] content = null;
        if (layout.method[i] == 0) {
            content = Arrays.copyOfRange(data, off, off + len);
            e.form = JarGroups.FORM_STORED;
        } else if (layout.rawSize[i] <= MAX_CONTENT && !(oldJar >= 0 && pairs.refOf(oldJar, layout.nameHash[i]) >= 0)) {
            // No older version to diff against: kept as the jar has it, nothing compressed now
            // or on a restore; recompressed in the background (JarGroups.recompress).
            e.form = JarGroups.FORM_PENDING;
            e.held = Arrays.copyOfRange(data, off, off + len);
            e.contentSize = len;
            e.rawSize = layout.rawSize[i];
            return e;
        } else if (layout.rawSize[i] <= MAX_CONTENT) {
            content = inflated(data, off, len, layout.rawSize[i]);
            int found = content == null ? -1 : JarGroups.findLevel(content, data, off, len, level[0]);
            if (found > 0) {
                e.form = found;
                level[0] = found;
            } else {
                content = null;
            }
        }
        if (content == null) {
            e.form = JarGroups.FORM_VERBATIM;
            e.held = Arrays.copyOfRange(data, off, off + len);
            e.contentSize = len;
        } else {
            e.contentSize = content.length;
            e.held = content;
            if (oldJar >= 0 && worthDiffing(content)) {
                diff(e, content, pairs.refOf(oldJar, layout.nameHash[i]), reader);
            }
        }
        return e;
    }

    /**
     * The writer thread's way for a large jar: each new entry goes on to its group at once,
     * so only one is in memory beside the jar. Null if it is to be stored as a plain file.
     */
    byte[] addDirect(byte[] data, boolean newFile) throws IOException {
        JarLayout layout = JarLayout.parse(data);
        if (layout == null) {
            return null;
        }
        EntryIndex index = storedIndex(store);
        Older pairs = diffs ? older(store) : null;
        int oldJar = pairs == null ? -1 : pairs.pair(layout);
        startSession();
        long[] refs = new long[layout.count];
        int[] level = {JarGroups.LEVELS[0]};
        for (int i = 0; i < layout.count; i++) {
            long hash = XXHash.xxh3(data, layout.offset[i], layout.length[i]);
            int check = JarGroups.check(layout.crc[i], layout.length[i]);
            long ref = index.find(hash, check);
            if (ref < 0) {
                ref = added.find(hash, check);
            }
            if (ref < 0) {
                ref = store(fresh(data, layout, i, hash, check, level, pairs, oldJar, store), newFile);
            }
            refs[i] = ref;
        }
        byte[] skeleton = layout.skeleton(data);
        long hash = XXHash.xxh3(skeleton);
        int check = JarGroups.check(0, skeleton.length);
        long skeletonRef = index.find(hash, check);
        if (skeletonRef < 0) {
            skeletonRef = added.find(hash, check);
        }
        if (skeletonRef < 0) {
            skeletonRef = store(skeletonEntry(skeleton, hash, check, pairs, oldJar, store), newFile);
        }
        return layout.recipe(refs, skeletonRef);
    }

    /** The most a jar split as it is read holds at once of its skeleton, and of one entry. */
    static final int MAX_STREAMED_PIECE = (int) Math.min(64L << 20, Runtime.getRuntime().maxMemory() / 8);

    /**
     * As {@link #addDirect}, for a jar too large to hold: read once, in order, holding one
     * entry and the skeleton at a time; every byte read also goes to read (for the file's hash,
     * of the bytes stored should it have changed). Null if it is to be stored as a plain file:
     * it cannot be read as a zip, is 2 GiB or more, or an entry or its skeleton is larger than
     * MAX_STREAMED_PIECE.
     */
    byte[] addStreamed(Path path, boolean newFile, OutputStream read) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long size = channel.size();
            JarLayout layout = JarLayout.parse(channel, size);
            if (layout == null) {
                return null;
            }
            long entries = 0;
            for (int i = 0; i < layout.count; i++) {
                if (layout.length[i] > MAX_STREAMED_PIECE) {
                    return null;
                }
                entries += layout.length[i];
            }
            if (size - entries > MAX_STREAMED_PIECE) {
                return null;
            }
            EntryIndex index = storedIndex(store);
            Older pairs = diffs ? older(store) : null;
            int oldJar = pairs == null ? -1 : pairs.pair(layout);
            startSession();
            long[] refs = new long[layout.count];
            int[] level = {JarGroups.LEVELS[0]};
            byte[] skeleton = new byte[(int) (size - entries)];
            int q = 0;
            byte[] entry = new byte[0];
            InputStream in = new java.io.BufferedInputStream(Channels.newInputStream(channel.position(0)), 1 << 16);
            long position = 0;
            for (int i = 0; i < layout.count; i++) {
                int gap = (int) (layout.offset[i] - position);
                readFully(in, skeleton, q, gap, read);
                q += gap;
                int len = layout.length[i];
                if (entry.length < len) {
                    entry = new byte[Math.max(len, Math.min(MAX_STREAMED_PIECE, entry.length * 2))];
                }
                readFully(in, entry, 0, len, read);
                position = layout.offset[i] + (long) len;
                long hash = XXHash.xxh3(entry, 0, len);
                int check = JarGroups.check(layout.crc[i], len);
                long ref = index.find(hash, check);
                if (ref < 0) {
                    ref = added.find(hash, check);
                }
                if (ref < 0) {
                    ref = store(fresh(entry, 0, layout, i, hash, check, level, pairs, oldJar, store), newFile);
                }
                refs[i] = ref;
            }
            readFully(in, skeleton, q, (int) (size - position), read);
            if (in.read() >= 0) {
                throw new IOException("the file grew while it was read");
            }
            entry = null;
            long hash = XXHash.xxh3(skeleton);
            int check = JarGroups.check(0, skeleton.length);
            long skeletonRef = index.find(hash, check);
            if (skeletonRef < 0) {
                skeletonRef = added.find(hash, check);
            }
            if (skeletonRef < 0) {
                skeletonRef = store(skeletonEntry(skeleton, hash, check, pairs, oldJar, store), newFile);
            }
            return layout.recipe(refs, skeletonRef);
        }
    }

    private static void readFully(InputStream in, byte[] b, int off, int len, OutputStream copy) throws IOException {
        int at = off;
        while (at < off + len) {
            int n = in.read(b, at, off + len - at);
            if (n < 0) {
                throw new IOException("the file is shorter than it was");
            }
            at += n;
        }
        copy.write(b, off, len);
    }

    private void startSession() {
        if (added == null) {
            added = new EntryIndex(1 << 12);
            nextGroup = store.nextJarGroup();
        }
    }

    private long store(NewEntry e, boolean newFile) throws IOException {
        int size = e.held.length;
        long ref = append(e);
        added.put(e.hash, e.check, ref);
        newBytes += size;
        if (newFile) {
            newAddedBytes += size;
        }
        return ref;
    }

    private static byte[] inflated(byte[] data, int off, int len, int size) {
        try {
            byte[] raw = Compression.inflateRaw(data, off, len, null, size);
            return raw.length == size ? raw : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Images and sound hardly ever diff, nested jars do. */
    private static boolean worthDiffing(byte[] content) {
        return content.length <= ByteDiff.MAX_INPUT
                && (!FileEncoding.alreadyCompressed(content) || content.length >= 2 && content[0] == 'P' && content[1] == 'K');
    }

    /**
     * Makes e a diff of the older version at ref, if that is smaller: of the version a jump
     * chain gives (diff number n is based on number n - lowbit(n), as chunks and NBT files
     * are), so a restore applies at most log2(n) diffs.
     */
    private void diff(NewEntry e, byte[] content, long ref, BackupStore reader) throws IOException {
        if (ref < 0) {
            return;
        }
        JarGroups.Reader groups = reader.jarReader();
        JarGroups.Meta m = groups.meta(JarGroups.group(ref));
        int index = JarGroups.index(ref);
        if (index >= m.count || m.form(index) == JarGroups.FORM_ERASED
                || JarGroups.keptAsInJar(m.form(index)) && m.contentSize[index] > ByteDiff.MAX_INPUT) {
            return;
        }
        int n = m.step[index] + 1;
        if (n > JarGroups.MAX_STEP) {
            return;  // the chain goes on from a whole version
        }
        int parentStep = n - (n & -n);
        long base = ref;
        while (m.step[index] > parentStep) {
            long next = m.base[index];
            if (next == 0) {
                return;
            }
            base = next - 1;
            m = groups.meta(JarGroups.group(base));
            index = JarGroups.index(base);
            if (index >= m.count) {
                return;
            }
        }
        if (!JarGroups.keptAsInJar(m.form(index)) && m.contentSize[index] > ByteDiff.MAX_INPUT) {
            return;
        }
        // Against its content decompressed, also of an entry kept as in the jar (which stays
        // the same when it is recompressed).
        byte[] old = groups.decompressed(base);
        if (old.length > ByteDiff.MAX_INPUT) {
            return;
        }
        byte[] d = ByteDiff.encode(old, content);
        if (d == null || d.length > content.length * DIFF_RATIO) {
            return;
        }
        if (!Arrays.equals(ByteDiff.apply(old, d, content.length), content)) {
            return;  // never stored: the entry is kept whole
        }
        e.held = d;
        e.base = base;
        e.step = n;
    }

    // ------------------------------------------------------------------------------
    // The writer thread
    // ------------------------------------------------------------------------------

    private static final class OpenGroup {
        final int id;
        final List<NewEntry> entries = new ArrayList<>();
        long size;
        /** Its entries' lengths decompressed, for groups of entries kept as in the jar. */
        long raw;
        boolean pending;

        OpenGroup(int id) {
            this.id = id;
        }
    }

    /** The jar's recipe, its new entries being on their way to the store. */
    byte[] add(Prepared p, boolean newFile) throws IOException {
        startSession();
        for (int i = 0; i < p.layout.count; i++) {
            NewEntry e = p.fresh[i];
            if (e == null) {
                continue;
            }
            long ref = added.find(e.hash, e.check);
            if (ref < 0) {
                ref = store(e, newFile);
            }
            p.refs[i] = ref;
            p.fresh[i] = null;
        }
        if (p.skeleton != null) {
            p.skeletonRef = added.find(p.skeleton.hash, p.skeleton.check);
            if (p.skeletonRef < 0) {
                p.skeletonRef = store(p.skeleton, newFile);
            }
            p.skeleton = null;
        }
        return p.layout.recipe(p.refs, p.skeletonRef);
    }

    private long append(NewEntry e) throws IOException {
        boolean kept = e.form == JarGroups.FORM_PENDING;
        OpenGroup g = e.skeleton ? openSkeletons : kept ? openPending : open;
        if (g != null && (g.size + e.held.length > JarGroups.GROUP_SIZE || g.raw + e.rawSize > JarGroups.GROUP_SIZE
                || g.entries.size() >= JarGroups.MAX_ENTRIES)) {
            seal(g);
            g = null;
        }
        if (g == null) {
            g = new OpenGroup(nextGroup++);
            g.pending = kept;
            if (e.skeleton) {
                openSkeletons = g;
            } else if (kept) {
                openPending = g;
            } else {
                open = g;
            }
        }
        g.entries.add(e);
        g.size += e.held.length;
        g.raw += e.rawSize;
        return JarGroups.ref(g.id, g.entries.size() - 1);
    }

    private void seal(OpenGroup g) throws IOException {
        if (g == null) {
            return;
        }
        if (g == open) {
            open = null;
        } else if (g == openPending) {
            openPending = null;
        } else {
            openSkeletons = null;
        }
        try {
            while (pending.size() >= maxPending) {
                writeOldest();
            }
            pending.add(submit(compress(g)));
        } catch (GroupLost | SpaceGuard.LowSpace e) {
            throw e;
        } catch (Throwable t) {
            // The group is no longer open and not waiting to be stored either.
            throw new GroupLost("Cannot compress a jar group: " + t, t);
        }
    }

    /** Compressed by another thread, or here if none can be started (a host's limit on threads or memory). */
    private Future<Object[]> submit(Callable<Object[]> task) {
        try {
            return compressor.submit(task);
        } catch (OutOfMemoryError e) {
            FutureTask<Object[]> here = new FutureTask<>(task);
            here.run();
            return here;
        }
    }

    private static Callable<Object[]> compress(OpenGroup g) {
        return () -> {
            JarGroups.Meta m = new JarGroups.Meta(g.entries.size());
            byte[][] held = new byte[m.count][];
            for (int i = 0; i < m.count; i++) {
                NewEntry e = g.entries.get(i);
                m.form[i] = (byte) e.form;
                m.contentSize[i] = e.contentSize;
                m.heldSize[i] = e.held.length;
                m.hash[i] = e.hash;
                m.check[i] = e.check;
                m.base[i] = e.base + 1;
                m.step[i] = e.step;
                held[i] = e.held;
                e.held = null;
            }
            // Entries kept as in the jar are deflated already: stored as they are (level 0).
            return new Object[]{g.id, m.encode(), Compression.deflatePieces(held, g.pending ? 0 : JarGroups.LEVEL, JarWriter::memory)};
        };
    }

    static final int MEMORY_RETRIES = 5;
    /** Tests only: how many of the next tries run out of memory. */
    static final AtomicInteger failuresForTests = new AtomicInteger();

    /** An array, tried for again if memory runs out: it can for a moment, as other threads work (and, on Java before 22, hold off the garbage collector). */
    private static byte[] memory(int length) {
        for (int attempt = 0; ; attempt++) {
            try {
                if (failuresForTests.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new OutOfMemoryError("test");
                }
                return new byte[length];
            } catch (OutOfMemoryError e) {
                if (attempt >= MEMORY_RETRIES) {
                    throw e;
                }
                try {
                    Thread.sleep(100L << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * A group could not be stored. Jars of this backup may name its entries already, so the
     * backup fails: storing only the jar at hand whole would leave the others unrestorable.
     */
    static final class GroupLost extends RuntimeException {
        GroupLost(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private void writeOldest() throws IOException {
        try {
            Object[] done = pending.poll().get();
            byte[] meta = (byte[]) done[1];
            byte[] data = (byte[]) done[2];
            store.putJarGroup((Integer) done[0], meta, data);
            groupBytes += meta.length + data.length;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GroupLost("Backup interrupted", e);
        } catch (ExecutionException e) {
            throw new GroupLost("Cannot compress a jar group: " + e.getCause(), e.getCause());
        } catch (SpaceGuard.LowSpace e) {
            throw e;  // which fails the backup too, saying why
        } catch (Throwable e) {  // out of memory too: the group is not waiting any more
            throw new GroupLost("Cannot store a jar group: " + (e instanceof RuntimeException ? e.getMessage() : e), e);
        }
    }

    /** Records a jar's row, written by finish once every group it names is stored. */
    void row(String key, int version, byte[] recipe, byte[] hash, long size) {
        rows.add(new Object[]{key, version, recipe, hash, size});
    }

    /** Writes what is left of the groups, then the jars' rows. {group bytes, those of files new here}. */
    long[] finish() throws IOException {
        seal(open);
        seal(openSkeletons);
        seal(openPending);
        while (!pending.isEmpty()) {
            writeOldest();
        }
        for (Object[] r : rows) {
            store.putFile((String) r[0], (Integer) r[1], (byte[]) r[2], false, (byte[]) r[3], false, FileEncoding.JAR, (Long) r[4]);
        }
        rows.clear();
        long ofNew = newBytes == 0 ? 0 : (long) ((double) groupBytes * newAddedBytes / newBytes);
        return new long[]{groupBytes, ofNew};
    }

    void close() {
        compressor.shutdownNow();
    }
}
