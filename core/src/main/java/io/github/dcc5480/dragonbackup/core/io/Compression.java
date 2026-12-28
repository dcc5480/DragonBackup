package io.github.dcc5480.dragonbackup.core.io;

import io.github.dcc5480.dragonbackup.core.io.zlib.ExactDeflate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntFunction;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Chunk blob and NBT file containers, reproducing Minecraft's (Java's) compressed bytes.
 *
 * <p>A chunk blob is a region-file entry: 4-byte big-endian length, 1-byte compression
 * type (1 gzip, 2 zlib, 3 none, 4 LZ4), then the data. NBT file containers are named (as
 * diffs record them) {@code gzip:<os>}, {@code gziph:<header hex>}, {@code gzip},
 * {@code zlib} or {@code raw}.
 *
 * <p>A chunk's compression code (what a restore compresses it with) is its type,
 * {@link #LZ4_NATIVE} for LZ4 as lz4-java's native library writes it, or {@link #ZLIB_JVM}
 * for zlib as this JVM's Deflater writes it where that is not standard zlib.
 */
public final class Compression {
    private Compression() {
    }

    public static final int LZ4 = 4;
    /** LZ4 as lz4-java's native library compresses it (type byte 4). */
    public static final int LZ4_NATIVE = 0x104;
    /**
     * Zlib as the restoring JVM's own Deflater writes it (type byte 2), not standard zlib's
     * bytes: for chunks the engine's port does not reproduce but this JVM's zlib does, as
     * on a JVM with zlib-ng whose game wrote them. Where the JVM's zlib is standard the two
     * are the same.
     */
    public static final int ZLIB_JVM = 0x202;

    // ------------------------------------------------------------------------------
    // zlib / deflate
    // ------------------------------------------------------------------------------

    // Inflaters, deflaters and the inflate output buffer are reused per thread: a backup
    // handles millions of chunks, and allocating zlib's native state for each one cost
    // about a third of the time spent inflating. Reset streams behave exactly like new ones.
    private static final ThreadLocal<Inflater[]> INFLATERS = ThreadLocal.withInitial(() -> new Inflater[2]);
    private static final ThreadLocal<Deflater[]> DEFLATERS = ThreadLocal.withInitial(() -> new Deflater[20]);
    private static final ThreadLocal<byte[][]> INFLATE_BUFFER = ThreadLocal.withInitial(() -> new byte[1][]);
    /** Largest inflate buffer kept between calls. */
    private static final int MAX_KEPT_BUFFER = 8 << 20;

    /**
     * The most any one stream may inflate to where the store records no length: a quarter
     * of the engine's memory (at least 64 MiB, at most what a Java array holds). Anything
     * larger could not be worked with anyway, so a damaged or crafted stream (a few MB
     * that inflate to many GB) fails at once, with a message, instead of when the engine
     * runs out of memory.
     */
    public static final int MAX_INFLATED = (int) Math.max(64L << 20,
            Math.min(Integer.MAX_VALUE - 64L, Runtime.getRuntime().maxMemory() / 4));

    /** The IOException for a stream that inflates to more than max bytes. */
    public static IOException tooLarge(long max) {
        return new IOException("Compressed data inflates to more than " + (max >> 20) + " MB"
                + " (damaged, or made to fill the memory)");
    }

    private static Inflater inflater(boolean nowrap) {
        Inflater[] cache = INFLATERS.get();
        int i = nowrap ? 1 : 0;
        if (cache[i] == null) {
            cache[i] = new Inflater(nowrap);
        } else {
            cache[i].reset();
        }
        return cache[i];
    }

    private static Deflater deflater(int level, boolean nowrap) {
        if (level < 0 || level > 9) {
            return null;
        }
        Deflater[] cache = DEFLATERS.get();
        int i = level * 2 + (nowrap ? 1 : 0);
        if (cache[i] == null) {
            cache[i] = new Deflater(level, nowrap);
            if (TEST_OTHER_ZLIB) {
                cache[i].setStrategy(Deflater.FILTERED);
            }
        } else {
            cache[i].reset();
        }
        return cache[i];
    }

    public static byte[] deflate(byte[] data, int level, boolean nowrap) {
        return deflate(data, level, nowrap, null);
    }

    /** Deflates with an optional preset dictionary. */
    public static byte[] deflate(byte[] data, int level, boolean nowrap, byte[] dictionary) {
        Deflater cached = deflater(level, nowrap);
        Deflater deflater = cached != null ? cached : new Deflater(level, nowrap);
        try {
            if (dictionary != null) {
                deflater.setDictionary(dictionary);
            }
            deflater.setInput(data);
            deflater.finish();
            byte[] buf = new byte[Math.max(64, data.length / 2 + 64)];
            int len = 0;
            while (!deflater.finished()) {
                if (len == buf.length) {
                    buf = Arrays.copyOf(buf, buf.length * 2);
                }
                len += deflater.deflate(buf, len, buf.length - len);
            }
            return Arrays.copyOf(buf, len);
        } finally {
            if (cached == null) {
                deflater.end();
            }
        }
    }

    /** What {@link #deflatePieces} writes into at a time: small enough that no garbage collector gives it regions of its own. */
    private static final int SEGMENT = 1 << 16;

    /**
     * A raw deflate stream of the pieces one after another, each let go (set to null) once
     * read: beside the pieces it holds only what it has written so far, in small segments, and
     * at the end the result. Each call into zlib is short, as Java before 22 collects no
     * garbage during one. memory gives every array it takes.
     */
    public static byte[] deflatePieces(byte[][] pieces, int level, IntFunction<byte[]> memory) {
        Deflater deflater = deflater(level, true);
        List<byte[]> full = new ArrayList<>();
        byte[] out = memory.apply(SEGMENT);
        int n = 0;
        for (int i = 0; i < pieces.length; i++) {
            boolean last = i == pieces.length - 1;
            deflater.setInput(pieces[i]);
            pieces[i] = null;
            if (last) {
                deflater.finish();
            }
            while (last ? !deflater.finished() : !deflater.needsInput()) {
                if (n == out.length) {
                    full.add(out);
                    out = memory.apply(SEGMENT);
                    n = 0;
                }
                n += deflater.deflate(out, n, out.length - n);
            }
        }
        byte[] whole = memory.apply(full.size() * SEGMENT + n);
        for (int i = 0; i < full.size(); i++) {
            System.arraycopy(full.get(i), 0, whole, i * SEGMENT, SEGMENT);
        }
        System.arraycopy(out, 0, whole, full.size() * SEGMENT, n);
        return whole;
    }

    public static byte[] zlibCompress(byte[] data, int level) {
        return deflate(data, level, false);
    }

    /**
     * Tests: dragonbackup.zlib=other stands in for a JVM whose zlib writes other bytes
     * (its Deflater uses another strategy); =port uses the port where Java's zlib is standard.
     */
    private static final boolean TEST_OTHER_ZLIB = "other".equals(System.getProperty("dragonbackup.zlib"));
    private static final boolean TEST_PORT = "port".equals(System.getProperty("dragonbackup.zlib"));
    private static volatile Boolean standard;

    /**
     * Whether this JVM's Deflater writes standard zlib's bytes, found out when first needed.
     * Not in a class's initializer: one that runs out of memory leaves its class unusable for
     * good, where here the next call tries again.
     */
    private static boolean jvmIsStandard() {
        Boolean known = standard;
        if (known == null) {
            synchronized (Compression.class) {
                known = standard;
                if (known == null) {
                    known = !TEST_OTHER_ZLIB && !TEST_PORT && ExactDeflate.jvmIsStandard();
                    standard = known;
                }
            }
        }
        return known;
    }

    /**
     * Whether restored chunks and NBT files are compressed by the engine's own port of zlib:
     * only on a JVM whose Deflater writes other bytes than standard zlib (zlib-ng), so that a
     * restore gives the same bytes on every machine. The port takes about 1.2 times as long.
     */
    public static boolean usesPortedDeflate() {
        return !jvmIsStandard();
    }

    /** A raw deflate stream as standard zlib writes it, whatever zlib this JVM has. */
    private static byte[] deflateStandard(byte[] data, int level) {
        return jvmIsStandard() ? deflate(data, level, true) : ExactDeflate.deflate(data, level);
    }

    /** A zlib stream as standard zlib writes it, whatever zlib this JVM has. */
    private static byte[] zlibStandard(byte[] data, int level) {
        if (jvmIsStandard()) {
            return zlibCompress(data, level);
        }
        byte[] body = ExactDeflate.deflate(data, level);
        int flags = level < 2 ? 0 : level < 6 ? 1 : level == 6 ? 2 : 3;
        int header = 0x7800 | flags << 6;
        header += 31 - header % 31;
        java.util.zip.Adler32 adler = new java.util.zip.Adler32();
        adler.update(data, 0, data.length);
        long sum = adler.getValue();
        byte[] out = new byte[body.length + 6];
        out[0] = (byte) (header >>> 8);
        out[1] = (byte) header;
        System.arraycopy(body, 0, out, 2, body.length);
        for (int i = 0; i < 4; i++) {
            out[out.length - 1 - i] = (byte) (sum >>> (8 * i));
        }
        return out;
    }

    /** Inflates a zlib (nowrap=false) or raw deflate stream; returns [data, bytes consumed]. */
    private static byte[] inflate(byte[] data, int off, int len, boolean nowrap, int[] consumed, int max) throws IOException {
        return inflate(data, off, len, nowrap, consumed, null, Integer.MAX_VALUE, max);
    }

    /** Inflates a raw deflate stream made with a preset dictionary. */
    public static byte[] inflateRaw(byte[] data, int off, int len, byte[] dictionary) throws IOException {
        return inflateRaw(data, off, len, dictionary, MAX_INFLATED);
    }

    /** As inflateRaw, failing if the stream inflates to more than max bytes. */
    public static byte[] inflateRaw(byte[] data, int off, int len, byte[] dictionary, int max) throws IOException {
        return inflate(data, off, len, true, null, dictionary, Integer.MAX_VALUE, max);
    }

    /** As inflateRaw, but only the first limit bytes (fewer if the stream is shorter). */
    public static byte[] inflateRawHead(byte[] data, int off, int len, byte[] dictionary, int limit) throws IOException {
        byte[] head = inflate(data, off, len, true, null, dictionary, limit, MAX_INFLATED);
        return head.length > limit ? Arrays.copyOf(head, limit) : head;
    }

    /**
     * Inflates until the stream ends or limit bytes are out (a head: no error); more than
     * max bytes is an error (tooLarge).
     */
    private static byte[] inflate(byte[] data, int off, int len, boolean nowrap, int[] consumed, byte[] dictionary, int limit,
                                  int max) throws IOException {
        Inflater inflater = inflater(nowrap);
        if (dictionary != null) {
            inflater.setDictionary(dictionary);
        }
        byte[][] kept = INFLATE_BUFFER.get();
        byte[] buf = kept[0];
        int first = (int) Math.min(Math.max(256L, len * 4L), (long) max + 1);
        if (buf == null || buf.length < first) {
            buf = new byte[first];
        }
        boolean padded = false;
        try {
            inflater.setInput(data, off, len);
            int n = 0;
            while (!inflater.finished() && n < limit) {
                if (n == buf.length) {
                    if (n > max) {
                        throw tooLarge(max);
                    }
                    buf = Arrays.copyOf(buf, (int) Math.min(buf.length * 2L, (long) max + 1));
                }
                int got = inflater.inflate(buf, n, buf.length - n);
                n += got;
                if (got == 0 && !inflater.finished()) {
                    if (inflater.needsInput()) {
                        if (nowrap && inflater.getRemaining() == 0 && !padded) {
                            // Raw deflate needs one extra byte to signal the end on some JDKs.
                            inflater.setInput(new byte[1]);
                            padded = true;
                            continue;
                        }
                        throw new IOException("Incomplete or truncated compressed stream");
                    }
                    if (inflater.needsDictionary()) {
                        throw new IOException("Compressed stream needs a dictionary");
                    }
                }
            }
            if (n > max) {
                throw tooLarge(max);
            }
            if (consumed != null) {
                consumed[0] = padded ? len : len - inflater.getRemaining();  // padded: all of data was read
            }
            return Arrays.copyOf(buf, n);
        } catch (DataFormatException e) {
            throw new IOException("Invalid compressed data: " + e.getMessage(), e);
        } finally {
            if (buf.length <= MAX_KEPT_BUFFER && (kept[0] == null || buf.length > kept[0].length)) {
                kept[0] = buf;
            }
        }
    }

    public static byte[] zlibDecompress(byte[] data, int off, int len) throws IOException {
        return zlibDecompress(data, off, len, MAX_INFLATED);
    }

    /** As zlibDecompress, failing if the stream inflates to more than max bytes. */
    public static byte[] zlibDecompress(byte[] data, int off, int len, int max) throws IOException {
        return inflate(data, off, len, false, null, max);
    }

    // ------------------------------------------------------------------------------
    // gzip
    // ------------------------------------------------------------------------------

    /** gzip as java.util.zip.GZIPOutputStream writes it: level 6, no flags, zero mtime. */
    public static byte[] javaGzip(byte[] data, int osByte) {
        byte[] header = {0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, (byte) osByte};
        return gzipWithHeader(data, header, 6);
    }

    private static byte[] gzipWithHeader(byte[] data, byte[] header, int level) {
        byte[] body = deflateStandard(data, level);
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        byte[] out = new byte[header.length + body.length + 8];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(body, 0, out, header.length, body.length);
        int p = header.length + body.length;
        long c = crc.getValue();
        for (int i = 0; i < 4; i++) {
            out[p + i] = (byte) (c >>> (8 * i));
        }
        int size = data.length;
        for (int i = 0; i < 4; i++) {
            out[p + 4 + i] = (byte) (size >>> (8 * i));
        }
        return out;
    }

    /** Decompresses a (possibly multi-member) gzip stream. */
    public static byte[] gunzip(byte[] data, int off, int len) throws IOException {
        return gunzip(data, off, len, MAX_INFLATED);
    }

    /** As gunzip, failing if the members inflate to more than max bytes in all. */
    public static byte[] gunzip(byte[] data, int off, int len, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, len * 4));
        int pos = off;
        int end = off + len;
        boolean first = true;
        while (pos < end) {
            if (end - pos < 10 || (data[pos] & 0xFF) != 0x1f || (data[pos + 1] & 0xFF) != 0x8b) {
                if (first) {
                    throw new IOException("Not a gzipped file");
                }
                // Trailing zero padding after the last member is tolerated, as Python's gzip module does.
                for (int i = pos; i < end; i++) {
                    if (data[i] != 0) {
                        throw new IOException("Not a gzipped file (trailing garbage)");
                    }
                }
                break;
            }
            if (data[pos + 2] != 8) {
                throw new IOException("Unknown gzip compression method");
            }
            int flags = data[pos + 3] & 0xFF;
            int p = pos + 10;
            if ((flags & 4) != 0 && p + 2 <= end) {
                int xlen = (data[p] & 0xFF) | ((data[p + 1] & 0xFF) << 8);
                p += 2 + xlen;
            }
            for (int field : new int[]{8, 16}) {  // a name, a comment: zero-terminated
                if ((flags & field) != 0) {
                    while (p < end && data[p] != 0) {
                        p++;
                    }
                    p++;
                }
            }
            if ((flags & 2) != 0) {
                p += 2;
            }
            if (p >= end) {
                throw new IOException("Truncated gzip header");
            }
            int[] consumed = new int[1];
            byte[] member = inflate(data, p, end - p, true, consumed, max - out.size());
            p += consumed[0];
            if (p + 8 > end) {
                throw new IOException("Truncated gzip trailer");
            }
            CRC32 crc = new CRC32();
            crc.update(member, 0, member.length);
            long expected = (data[p] & 0xFFL) | ((data[p + 1] & 0xFFL) << 8) | ((data[p + 2] & 0xFFL) << 16) | ((data[p + 3] & 0xFFL) << 24);
            if (crc.getValue() != expected) {
                throw new IOException("gzip CRC mismatch");
            }
            out.write(member, 0, member.length);
            pos = p + 8;
            first = false;
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------------------
    // Chunk blobs
    // ------------------------------------------------------------------------------

    public static int blobLength(byte[] blob) {
        return ((blob[0] & 0xFF) << 24) | ((blob[1] & 0xFF) << 16) | ((blob[2] & 0xFF) << 8) | (blob[3] & 0xFF);
    }

    /** Uncompressed NBT of a chunk blob, or null if it cannot be decompressed. */
    public static byte[] decompressChunk(byte[] blob) {
        if (blob == null || blob.length < 5) {
            return null;
        }
        long length = blobLength(blob) & 0xFFFFFFFFL;
        int type = blob[4] & 0xFF;
        int dataLen = (int) Math.max(0, Math.min(blob.length - 5L, length - 1));
        try {
            switch (type) {
                case 1:
                    return gunzip(blob, 5, dataLen);
                case 2:
                    return zlibDecompress(blob, 5, dataLen);
                case 3:
                    return Arrays.copyOfRange(blob, 5, 5 + dataLen);
                case 4:
                    return Lz4Block.decompress(blob, 5, dataLen);
                default:
                    return null;
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Whether compressing raw again gives blob's bytes: what a restore that rebuilds the chunk
     * (from a diff, or with re-saved LastUpdate/InhabitedTime) writes. Not when the chunk was
     * written by another deflate library than standard zlib (zlib-ng, libdeflate), which gives
     * other, equally valid bytes.
     */
    public static boolean reproducesChunk(byte[] raw, byte[] blob) {
        if (blob.length < 5) {
            return false;
        }
        int type = blob[4] & 0x7F;
        if (type == LZ4) {
            return lz4Compressor(raw, blob) >= 0;
        }
        byte[] rebuilt = compressChunk(raw, type);
        return rebuilt != null && Arrays.equals(rebuilt, blob);
    }

    /**
     * The compression code that rebuilds a zlib chunk blob (type 2) exactly: 2 (standard zlib,
     * which the port writes where Java's zlib is not standard), {@link #ZLIB_JVM} (this JVM's
     * zlib, tried only where it is not standard), or -1 for neither. Where Java's zlib is not
     * standard, {@code first} (2 or ZLIB_JVM) is tried first and the other only if it misses.
     */
    public static int zlibCompressor(byte[] raw, byte[] blob, int first) {
        if (jvmIsStandard()) {
            return Arrays.equals(compressChunk(raw, 2), blob) ? 2 : -1;
        }
        int second = first == ZLIB_JVM ? 2 : ZLIB_JVM;
        return Arrays.equals(compressChunk(raw, first), blob) ? first : Arrays.equals(compressChunk(raw, second), blob) ? second : -1;
    }

    /**
     * Which of lz4-java's compressors wrote an LZ4 chunk blob: LZ4 (its Java one, as servers
     * use), LZ4_NATIVE (its native library, as a client may load), or -1 for neither.
     */
    public static int lz4Compressor(byte[] raw, byte[] blob) {
        if (Arrays.equals(compressChunk(raw, LZ4), blob)) {
            return LZ4;
        }
        return Arrays.equals(compressChunk(raw, LZ4_NATIVE), blob) ? LZ4_NATIVE : -1;
    }

    /**
     * Builds a chunk blob (length + type + data) the way Minecraft writes it, or null. type
     * is a compression code (see the class comment).
     */
    public static byte[] compressChunk(byte[] raw, int type) {
        byte[] body;
        switch (type) {
            case 1:
                body = javaGzip(raw, 0);
                break;
            case 2:
                body = zlibStandard(raw, 6);
                break;
            case 3:
                body = raw;
                break;
            case LZ4:
                body = Lz4Block.compress(raw);
                break;
            case LZ4_NATIVE:
                body = Lz4Block.compress(raw, true);
                break;
            case ZLIB_JVM:
                body = zlibCompress(raw, 6);
                break;
            default:
                return null;
        }
        byte[] out = new byte[body.length + 5];
        int length = body.length + 1;
        out[0] = (byte) (length >>> 24);
        out[1] = (byte) (length >>> 16);
        out[2] = (byte) (length >>> 8);
        out[3] = (byte) length;
        out[4] = (byte) type;  // LZ4_NATIVE's low byte is 4, ZLIB_JVM's 2
        System.arraycopy(body, 0, out, 5, body.length);
        return out;
    }

    // ------------------------------------------------------------------------------
    // NBT file containers
    // ------------------------------------------------------------------------------

    /** Result of {@link #decompressNbtContainer}. */
    public static final class Container {
        public final byte[] raw;
        public final String container;

        Container(byte[] raw, String container) {
            this.raw = raw;
            this.container = container;
        }
    }

    public static Container decompressNbtContainer(byte[] data) throws IOException {
        if (data.length >= 2 && (data[0] & 0xFF) == 0x1f && (data[1] & 0xFF) == 0x8b) {
            byte[] raw = gunzip(data, 0, data.length);
            if (data.length >= 10) {
                boolean zeroes = true;
                for (int i = 3; i < 9; i++) {
                    if (data[i] != 0) {
                        zeroes = false;
                        break;
                    }
                }
                if (zeroes) {
                    return new Container(raw, "gzip:" + (data[9] & 0xFF));
                }
                if (data[3] == 0) {
                    StringBuilder hex = new StringBuilder("gziph:");
                    for (int i = 0; i < 10; i++) {
                        hex.append(String.format("%02x", data[i] & 0xFF));
                    }
                    return new Container(raw, hex.toString());
                }
            }
            return new Container(raw, "gzip");
        }
        if (data.length >= 1 && (data[0] & 0xFF) == 0x78) {
            try {
                return new Container(zlibDecompress(data, 0, data.length), "zlib");
            } catch (IOException e) {
                // not zlib after all
            }
        }
        return new Container(data, "raw");
    }

    public static byte[] compressNbtContainer(byte[] raw, String container) {
        if (container.startsWith("gzip:")) {
            return javaGzip(raw, Integer.parseInt(container.substring(5)));
        }
        if (container.startsWith("gziph:")) {
            String hex = container.substring(6);
            byte[] header = new byte[hex.length() / 2];
            for (int i = 0; i < header.length; i++) {
                header[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            }
            int xfl = header.length > 8 ? header[8] & 0xFF : 0;
            int level = xfl == 2 ? 9 : xfl == 4 ? 1 : 6;
            return gzipWithHeader(raw, header, level);
        }
        if (container.equals("gzip")) {
            // CPython 3.12+ gzip.compress(data, mtime=0): zlib's gzip wrapper at level 9.
            byte[] header = {0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 2, 3};
            return gzipWithHeader(raw, header, 9);
        }
        if (container.equals("zlib")) {
            return zlibStandard(raw, 6);
        }
        return raw;
    }
}
