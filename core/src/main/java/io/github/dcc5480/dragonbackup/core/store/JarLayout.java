package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Where a jar's entries are (store format 13), read from its central directory, and a stored
 * jar's recipe. Only entries' bytes are taken out: everything else (headers, the central
 * directory, comments, signing blocks, entries in a form not understood) stays in the
 * "skeleton", as it was, so any jar is rebuilt byte for byte. A jar this cannot read is simply
 * not split. The skeleton is itself stored as an entry, so that a jar's new version holds only
 * a diff of its headers.
 *
 * <p>A recipe is {@link #RECIPE_VERSION} and a raw deflate stream of: LEB128 entry count; the
 * skeleton's group and index; for each entry in file order, the skeleton bytes before it, its
 * record's place in the central directory (zigzag from the one before plus 1), its group
 * (zigzag from the one before) and its index in the group (zigzag from the one before plus 1).
 */
public final class JarLayout {
    public static final int RECIPE_VERSION = 1;
    private static final int EOCD = 0x06054b50;
    private static final int CENTRAL = 0x02014b50;
    private static final int LOCAL = 0x04034b50;
    private static final int ZIP64_LOCATOR = 0x07064b50;

    /** Entries in file order: their bytes' offset and length, method (0 or 8), CRC, length uncompressed. */
    public final int count;
    public final int[] offset;
    public final int[] length;
    public final int[] method;
    public final int[] crc;
    public final int[] rawSize;
    /** The entry's record in the central directory. */
    public final int[] central;
    /** XXH3-64 of the entry's name. */
    public final long[] nameHash;
    /** Whether the name says something about which mod this is (not META-INF, package-info). */
    public final boolean[] identifying;

    private JarLayout(int count) {
        this.count = count;
        offset = new int[count];
        length = new int[count];
        method = new int[count];
        crc = new int[count];
        rawSize = new int[count];
        central = new int[count];
        nameHash = new long[count];
        identifying = new boolean[count];
    }

    /** Whether a file is stored by entries, by its name: a mod's or a library's jar. */
    public static boolean isJarName(String key) {
        return key.toLowerCase(Locale.ROOT).endsWith(".jar");
    }

    private static int u16(byte[] b, int p) {
        return (b[p] & 0xFF) | (b[p + 1] & 0xFF) << 8;
    }

    private static int i32(byte[] b, int p) {
        return u16(b, p) | u16(b, p + 2) << 16;
    }

    private static long u32(byte[] b, int p) {
        return i32(b, p) & 0xFFFFFFFFL;
    }

    /** Where the end-of-central-directory record is: the last one that ends exactly at the end. */
    private static int findEnd(byte[] z, int length) {
        for (int i = length - 22; i >= 0 && i >= length - 22 - 0xFFFF; i--) {
            if (i32(z, i) == EOCD && i + 22 + u16(z, i + 20) == length) {
                return i;
            }
        }
        return -1;
    }

    /** The jar's entries, or null if it should be stored whole. */
    public static JarLayout parse(byte[] z) {
        if (z.length < 22) {
            return null;
        }
        int end = findEnd(z, z.length);
        if (end < 0 || end >= 20 && i32(z, end - 20) == ZIP64_LOCATOR) {
            return null;
        }
        int records = u16(z, end + 10);
        long cdSize = u32(z, end + 12);
        long cdOffset = u32(z, end + 16);
        if (u16(z, end + 4) != 0 || u16(z, end + 6) != 0 || records != u16(z, end + 8) || records == 0xFFFF
                || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL || cdOffset + cdSize > end) {
            return null;
        }
        List<long[]> found = new ArrayList<>();  // data offset, length, method, crc, raw size, record, name offset, name length
        int c = (int) cdOffset;
        for (int r = 0; r < records; r++) {
            if (c > end - 46 || i32(z, c) != CENTRAL) {
                return null;
            }
            int flags = u16(z, c + 8);
            int method = u16(z, c + 10);
            long cs = u32(z, c + 20);
            long us = u32(z, c + 24);
            int nameLength = u16(z, c + 28);
            int extra = u16(z, c + 30);
            int comment = u16(z, c + 32);
            long local = u32(z, c + 42);
            long next = (long) c + 46 + nameLength + extra + comment;
            if (next > end) {
                return null;
            }
            boolean directory = nameLength > 0 && z[c + 46 + nameLength - 1] == '/';
            if (!directory && cs > 0 && (flags & 1) == 0 && (method == 8 || method == 0 && cs == us)
                    && cs < 0xFFFFFFFFL && us < 0xFFFFFFFFL && us <= Integer.MAX_VALUE - 16 && local + 30 <= cdOffset && i32(z, (int) local) == LOCAL) {
                long data = local + 30 + u16(z, (int) local + 26) + u16(z, (int) local + 28);
                if (data + cs <= cdOffset) {
                    found.add(new long[]{data, cs, method, u32(z, c + 16), us, r, c + 46L, nameLength});
                }
            }
            c = (int) next;
        }
        found.sort((a, b) -> Long.compare(a[0], b[0]));
        // Entries that overlap another stay in the skeleton.
        List<long[]> kept = new ArrayList<>(found.size());
        long position = 0;
        for (long[] e : found) {
            if (e[0] >= position) {
                kept.add(e);
                position = e[0] + e[1];
            }
        }
        if (kept.isEmpty()) {
            return null;
        }
        JarLayout l = new JarLayout(kept.size());
        for (int i = 0; i < l.count; i++) {
            long[] e = kept.get(i);
            l.offset[i] = (int) e[0];
            l.length[i] = (int) e[1];
            l.method[i] = (int) e[2];
            l.crc[i] = (int) e[3];
            l.rawSize[i] = (int) e[4];
            l.central[i] = (int) e[5];
            l.nameHash[i] = XXHash.xxh3(z, (int) e[6], (int) e[7]);
            l.identifying[i] = identifying(z, (int) e[6], (int) e[7]);
        }
        return l;
    }

    private static final byte[] META_INF = "META-INF/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] PACKAGE_INFO = "package-info.class".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private static boolean identifying(byte[] z, int off, int len) {
        if (len >= META_INF.length && regionEquals(z, off, META_INF)) {
            return false;
        }
        return !(len >= PACKAGE_INFO.length && regionEquals(z, off + len - PACKAGE_INFO.length, PACKAGE_INFO));
    }

    private static boolean regionEquals(byte[] z, int off, byte[] what) {
        for (int i = 0; i < what.length; i++) {
            if (z[off + i] != what[i]) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------------------
    // Recipes
    // ------------------------------------------------------------------------------

    /** What is left of the jar without its entries' bytes. */
    public byte[] skeleton(byte[] jar) {
        long entries = 0;
        for (int l : length) {
            entries += l;
        }
        byte[] out = new byte[(int) (jar.length - entries)];
        int position = 0;
        int q = 0;
        for (int i = 0; i < count; i++) {
            System.arraycopy(jar, position, out, q, offset[i] - position);
            q += offset[i] - position;
            position = offset[i] + length[i];
        }
        System.arraycopy(jar, position, out, q, jar.length - position);
        return out;
    }

    /** The recipe of a jar whose entries are stored under refs and skeleton under skeletonRef (JarGroups.ref). */
    public byte[] recipe(long[] refs, long skeletonRef) {
        ByteArrayOutputStream table = new ByteArrayOutputStream(count * 6 + 16);
        write(table, count);
        write(table, JarGroups.group(skeletonRef));
        write(table, JarGroups.index(skeletonRef));
        int position = 0;
        int lastCentral = -1;
        int lastGroup = 0;
        int lastIndex = -1;
        for (int i = 0; i < count; i++) {
            write(table, offset[i] - position);
            writeSigned(table, central[i] - lastCentral - 1);
            lastCentral = central[i];
            int group = JarGroups.group(refs[i]);
            int index = JarGroups.index(refs[i]);
            writeSigned(table, group - lastGroup);
            writeSigned(table, index - lastIndex - 1);
            lastGroup = group;
            lastIndex = index;
            position = offset[i] + length[i];
        }
        byte[] body = Compression.deflate(table.toByteArray(), 9, true);
        byte[] out = new byte[body.length + 1];
        out[0] = RECIPE_VERSION;
        System.arraycopy(body, 0, out, 1, body.length);
        return out;
    }

    /** A stored jar's recipe, read. */
    public static final class Recipe {
        public int count;
        /** Skeleton bytes before each entry. */
        public int[] gap;
        public int[] central;
        public long[] refs;
        /** Where the skeleton is stored. */
        public long skeleton;
    }

    public static Recipe readRecipe(byte[] stored) throws IOException {
        if (stored == null || stored.length < 2 || stored[0] != RECIPE_VERSION) {
            throw new IOException("A stored jar's recipe is damaged");
        }
        Recipe r = new Recipe();
        byte[] payload = Compression.inflateRaw(stored, 1, stored.length - 1, null);
        int[] at = {0};
        long count = read(payload, at);
        long skeletonGroup = read(payload, at);
        long skeletonIndex = read(payload, at);
        // An entry takes at least four bytes of the table.
        if (count > payload.length / 4 || skeletonGroup > Integer.MAX_VALUE || skeletonIndex >= JarGroups.MAX_ENTRIES) {
            throw new IOException("A stored jar's recipe is damaged");
        }
        r.skeleton = JarGroups.ref((int) skeletonGroup, (int) skeletonIndex);
        r.count = (int) count;
        r.gap = new int[r.count];
        r.central = new int[r.count];
        r.refs = new long[r.count];
        long lastCentral = -1;
        long lastGroup = 0;
        long lastIndex = -1;
        for (int i = 0; i < r.count; i++) {
            long gap = read(payload, at);
            lastCentral += readSigned(payload, at) + 1;
            lastGroup += readSigned(payload, at);
            lastIndex += readSigned(payload, at) + 1;
            if (gap > Integer.MAX_VALUE || lastCentral < 0 || lastCentral > 0xFFFF || lastGroup < 0 || lastGroup > Integer.MAX_VALUE
                    || lastIndex < 0 || lastIndex >= JarGroups.MAX_ENTRIES) {
                throw new IOException("A stored jar's recipe is damaged");
            }
            r.gap[i] = (int) gap;
            r.central[i] = (int) lastCentral;
            r.refs[i] = JarGroups.ref((int) lastGroup, (int) lastIndex);
        }
        return r;
    }

    /**
     * The XXH3-64 of each recipe entry's name, and whether it says which mod this is, read from
     * the skeleton's central directory (the jar being size bytes long). Null if it cannot be
     * read: the jar is then no base for diffs, and nothing else depends on this.
     */
    public static Object[] names(Recipe r, byte[] skeleton, long size) {
        int length = skeleton.length;
        if (length < 22) {
            return null;
        }
        int end = findEnd(skeleton, length);
        if (end < 0) {
            return null;
        }
        int records = u16(skeleton, end + 10);
        long cdOffset = u32(skeleton, end + 16);
        long fromEnd = size - cdOffset;
        if (fromEnd < 22 || fromEnd > length) {
            return null;
        }
        int c = (int) (length - fromEnd);
        long[] nameOf = new long[records];
        boolean[] says = new boolean[records];
        for (int i = 0; i < records; i++) {
            if (c > end - 46 || i32(skeleton, c) != CENTRAL) {
                return null;
            }
            int nameLength = u16(skeleton, c + 28);
            long next = (long) c + 46 + nameLength + u16(skeleton, c + 30) + u16(skeleton, c + 32);
            if (next > end) {
                return null;
            }
            nameOf[i] = XXHash.xxh3(skeleton, c + 46, nameLength);
            says[i] = identifying(skeleton, c + 46, nameLength);
            c = (int) next;
        }
        long[] hashes = new long[r.count];
        boolean[] identifying = new boolean[r.count];
        for (int i = 0; i < r.count; i++) {
            if (r.central[i] >= records) {
                return null;
            }
            hashes[i] = nameOf[r.central[i]];
            identifying[i] = says[r.central[i]];
        }
        return new Object[]{hashes, identifying};
    }

    static void write(ByteArrayOutputStream out, long value) {
        while (value >= 0x80 || value < 0) {
            out.write((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }

    static void writeSigned(ByteArrayOutputStream out, long value) {
        write(out, value << 1 ^ value >> 63);
    }

    static long read(byte[] data, int[] at) throws IOException {
        long value = 0;
        int shift = 0;
        int p = at[0];
        while (true) {
            if (p >= data.length || shift > 63) {
                throw new IOException("A stored jar's recipe or group is damaged");
            }
            int b = data[p++] & 0xFF;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                at[0] = p;
                return value;
            }
            shift += 7;
        }
    }

    static long readSigned(byte[] data, int[] at) throws IOException {
        long v = read(data, at);
        return v >>> 1 ^ -(v & 1);
    }
}
