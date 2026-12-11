package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.io.Compression;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * How versions of files other than region files are stored (store format 8).
 *
 * <p>A full version's row says how its data is kept (files.encoding): {@link #RAW}, the
 * file's bytes; {@link #DEFLATE}, a raw deflate stream (level 6) of them, for a file not in
 * an already compressed format ({@link #alreadyCompressed}) when that keeps at most 90% of
 * its size; {@link #SAME_AS}, the same content as another stored full version of 4 KiB or
 * more: LEB128 version, then that version's UTF-8 path (never itself a SAME_AS one).
 * {@link #JAR}, a jar's recipe, its entries being stored once each in jar_groups.
 * files.size is the file's length, where the writer gave it (null otherwise).
 *
 * <p>A file that only grew since its previous version (a log) is stored as a diff of
 * {@link #APPEND_TAG}, the base version (LEB128) and a raw deflate stream of the appended
 * bytes. A file of {@link #MIN_OTHER_APPEND_SIZE} or more that is another file's version
 * from the previous snapshot, in the same folder, with bytes added (a log renamed on a
 * restart) is stored as a diff of {@link #APPEND_OTHER_TAG}, the base version (LEB128), the
 * length of the base's UTF-8 path (LEB128), that path and a raw deflate stream of the
 * appended bytes. NBT diffs start with other bytes.
 */
public final class FileEncoding {
    public static final int RAW = 0;
    public static final int DEFLATE = 1;
    public static final int SAME_AS = 2;
    /** A jar stored by entries (format 13): data is its recipe (JarLayout), its entries in jar_groups (JarGroups). */
    public static final int JAR = 3;
    public static final int APPEND_TAG = 0x03;
    public static final int APPEND_OTHER_TAG = 0x04;
    public static final int MIN_OTHER_APPEND_SIZE = 1 << 20;
    public static final int MIN_COMPRESS_SIZE = 64;
    public static final double COMPRESS_RATIO = 0.9;
    public static final int MIN_DEDUP_SIZE = 4096;

    private static final byte[][] MAGIC = {
        {0x1f, (byte) 0x8b},                                    // gzip (NBT files, .gz logs)
        {'P', 'K', 3, 4}, {'P', 'K', 5, 6}, {'P', 'K', 7, 8},     // zip, jar
        {(byte) 0x89, 'P', 'N', 'G'}, {(byte) 0xff, (byte) 0xd8, (byte) 0xff}, {'G', 'I', 'F', '8'},
        {'O', 'g', 'g', 'S'}, {'f', 'L', 'a', 'C'}, {'I', 'D', '3'},
        {(byte) 0xfd, '7', 'z', 'X', 'Z', 0}, {'7', 'z', (byte) 0xbc, (byte) 0xaf, 0x27, 0x1c}, {'B', 'Z', 'h'},
        {0x28, (byte) 0xb5, 0x2f, (byte) 0xfd}, {0x04, 0x22, 0x4d, 0x18}, {'R', 'a', 'r', '!'},
        {'w', 'O', 'F', '2'}, {'w', 'O', 'F', 'F'},
    };

    private FileEncoding() {
    }

    /** Whether data is in a format that is compressed already. */
    public static boolean alreadyCompressed(byte[] data) {
        for (byte[] magic : MAGIC) {
            if (startsWith(data, 0, magic)) {
                return true;
            }
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0x78) {
            int second = data[1] & 0xFF;
            if (second == 0x01 || second == 0x5E || second == 0x9C || second == 0xDA) {
                return true;  // zlib (NBT files)
            }
        }
        if (data.length >= 12 && startsWith(data, 0, new byte[]{'R', 'I', 'F', 'F'}) && startsWith(data, 8, new byte[]{'W', 'E', 'B', 'P'})) {
            return true;
        }
        return data.length >= 12 && startsWith(data, 4, new byte[]{'f', 't', 'y', 'p'});  // mp4, m4a
    }

    private static boolean startsWith(byte[] data, int offset, byte[] prefix) {
        if (data.length < offset + prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[offset + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /** A full version as stored: its encoding (RAW or DEFLATE) and bytes. */
    public static final class Encoded {
        public final int encoding;
        public final byte[] data;

        Encoded(int encoding, byte[] data) {
            this.encoding = encoding;
            this.data = data;
        }
    }

    /** A large file's part (of a file not in an already compressed format) as stored. */
    public static Encoded compressPart(byte[] part) {
        byte[] compressed = Compression.deflate(part, 6, true);
        return compressed.length <= part.length * COMPRESS_RATIO ? new Encoded(DEFLATE, compressed) : new Encoded(RAW, part);
    }

    public static Encoded encodeFull(byte[] data) {
        if (data.length < MIN_COMPRESS_SIZE || alreadyCompressed(data)) {
            return new Encoded(RAW, data);
        }
        byte[] compressed = Compression.deflate(data, 6, true);
        return compressed.length <= data.length * COMPRESS_RATIO ? new Encoded(DEFLATE, compressed) : new Encoded(RAW, data);
    }

    public static byte[] inflate(byte[] data, int offset) throws IOException {
        return Compression.inflateRaw(data, offset, data.length - offset, null);
    }

    /** As inflate, failing if the data inflates to more than max bytes. */
    public static byte[] inflate(byte[] data, int offset, int max) throws IOException {
        return Compression.inflateRaw(data, offset, data.length - offset, null, max);
    }

    public static byte[] encodeSameAs(String path, int version) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeLeb128(out, version);
        byte[] name = path.getBytes(StandardCharsets.UTF_8);
        out.write(name, 0, name.length);
        return out.toByteArray();
    }

    /** The version a SAME_AS row has the content of. */
    public static final class SameAs {
        public final String path;
        public final int version;

        public SameAs(String path, int version) {
            this.path = path;
            this.version = version;
        }
    }

    public static SameAs decodeSameAs(byte[] data) throws IOException {
        long[] read = readLeb128(data, 0);
        return new SameAs(new String(data, (int) read[1], data.length - (int) read[1], StandardCharsets.UTF_8), (int) read[0]);
    }

    /** Whether a diff is an append diff (of the same file or another). */
    public static boolean isAppend(byte[] diff) {
        return diff != null && diff.length > 0 && ((diff[0] & 0xFF) == APPEND_TAG || (diff[0] & 0xFF) == APPEND_OTHER_TAG);
    }

    public static byte[] encodeAppend(int baseVersion, byte[] data, int from) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(APPEND_TAG);
        writeLeb128(out, baseVersion);
        byte[] compressed = Compression.deflate(Arrays.copyOfRange(data, from, data.length), 6, true);
        out.write(compressed, 0, compressed.length);
        return out.toByteArray();
    }

    public static byte[] encodeAppendOther(String basePath, int baseVersion, byte[] data, int from) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(APPEND_OTHER_TAG);
        writeLeb128(out, baseVersion);
        byte[] name = basePath.getBytes(StandardCharsets.UTF_8);
        writeLeb128(out, name.length);
        out.write(name, 0, name.length);
        byte[] compressed = Compression.deflate(Arrays.copyOfRange(data, from, data.length), 6, true);
        out.write(compressed, 0, compressed.length);
        return out.toByteArray();
    }

    /** An append diff's base version. */
    public static int appendBase(byte[] diff) throws IOException {
        return (int) readLeb128(diff, 1)[0];
    }

    /** The file an append diff of the file at path is based on a version of. */
    public static String appendBasePath(byte[] diff, String path) throws IOException {
        if ((diff[0] & 0xFF) != APPEND_OTHER_TAG) {
            return path;
        }
        long[] length = readLeb128(diff, (int) readLeb128(diff, 1)[1]);
        int pos = (int) length[1];
        if (pos + length[0] > diff.length) {
            throw new IOException("Truncated stored file reference");
        }
        return new String(diff, pos, (int) length[0], StandardCharsets.UTF_8);
    }

    /** An append diff of another file with that file renamed (newPath). */
    public static byte[] withAppendBasePath(byte[] diff, String newPath) throws IOException {
        if ((diff[0] & 0xFF) != APPEND_OTHER_TAG) {
            return diff;
        }
        int afterVersion = (int) readLeb128(diff, 1)[1];
        long[] length = readLeb128(diff, afterVersion);
        int rest = (int) (length[1] + length[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream(diff.length + 64);
        out.write(diff, 0, afterVersion);
        byte[] name = newPath.getBytes(StandardCharsets.UTF_8);
        writeLeb128(out, name.length);
        out.write(name, 0, name.length);
        out.write(diff, rest, diff.length - rest);
        return out.toByteArray();
    }

    /** An append diff's appended bytes. */
    public static byte[] appended(byte[] diff) throws IOException {
        int pos = (int) readLeb128(diff, 1)[1];
        if ((diff[0] & 0xFF) == APPEND_OTHER_TAG) {
            long[] length = readLeb128(diff, pos);
            pos = (int) (length[1] + length[0]);
        }
        return inflate(diff, pos);
    }

    private static void writeLeb128(ByteArrayOutputStream out, long value) {
        while (true) {
            int b = (int) (value & 0x7F);
            value >>>= 7;
            if (value != 0) {
                out.write(b | 0x80);
            } else {
                out.write(b);
                return;
            }
        }
    }

    /** {value, position after it}. */
    private static long[] readLeb128(byte[] data, int pos) throws IOException {
        long value = 0;
        int shift = 0;
        while (true) {
            if (pos >= data.length || shift > 63) {
                throw new IOException("Truncated stored file reference");
            }
            int b = data[pos++] & 0xFF;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new long[]{value, pos};
            }
            shift += 7;
        }
    }
}
