package com.example.mcbackup.core.io;

import com.example.mcbackup.core.hash.XXHash;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * lz4-java's LZ4Block stream format, used by Minecraft 1.20.5+ for LZ4 chunks
 * (region compression type 4). Blocks: "LZ4Block", token (method | level), then
 * little-endian compressed length, original length and an XXH32 checksum (seed
 * 0x9747B28C, top 4 bits cleared), then the payload; an empty raw block ends the stream.
 *
 * <p>Compression here is a simple greedy LZ4 encoder: its bytes differ from lz4-java's,
 * but any valid LZ4 decodes to the same NBT, which is what restores must reproduce.
 */
public final class Lz4Block {
    private static final byte[] MAGIC = {'L', 'Z', '4', 'B', 'l', 'o', 'c', 'k'};
    private static final int METHOD_RAW = 0x10, METHOD_LZ4 = 0x20;
    private static final int BLOCK_SIZE = 1 << 16;
    private static final int LEVEL = 6; // log2(64 KiB) - 10
    private static final int SEED = 0x9747B28C;

    private Lz4Block() {
    }

    private static int checksum(byte[] b, int off, int len) {
        return XXHash.xxh32(b, off, len, SEED) & 0x0FFFFFFF;
    }

    public static byte[] decompress(byte[] data, int off, int len) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, len * 4));
        int pos = off;
        int end = off + len;
        while (pos < end) {
            if (pos + 21 > end) {
                throw new IOException("Truncated LZ4Block header");
            }
            for (int i = 0; i < 8; i++) {
                if (data[pos + i] != MAGIC[i]) {
                    throw new IOException("Not an LZ4Block stream");
                }
            }
            int token = data[pos + 8] & 0xFF;
            int compressedLen = le32(data, pos + 9);
            int originalLen = le32(data, pos + 13);
            int check = le32(data, pos + 17);
            pos += 21;
            if (originalLen == 0) {
                break;
            }
            if (compressedLen < 0 || originalLen < 0 || pos + compressedLen > end) {
                throw new IOException("Corrupt LZ4Block lengths");
            }
            byte[] block;
            int method = token & 0xF0;
            if (method == METHOD_RAW) {
                block = Arrays.copyOfRange(data, pos, pos + compressedLen);
            } else if (method == METHOD_LZ4) {
                block = decompressBlock(data, pos, compressedLen, originalLen);
            } else {
                throw new IOException("Unknown LZ4Block method " + method);
            }
            pos += compressedLen;
            if (checksum(block, 0, block.length) != check) {
                throw new IOException("LZ4Block checksum mismatch");
            }
            out.write(block, 0, block.length);
        }
        return out.toByteArray();
    }

    public static byte[] compress(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2 + 64);
        byte[] scratch = new byte[BLOCK_SIZE + BLOCK_SIZE / 255 + 32];
        for (int start = 0; start < data.length; start += BLOCK_SIZE) {
            int n = Math.min(BLOCK_SIZE, data.length - start);
            int packed = compressBlock(data, start, n, scratch);
            int check = checksum(data, start, n);
            if (packed >= n) {
                header(out, METHOD_RAW, n, n, check);
                out.write(data, start, n);
            } else {
                header(out, METHOD_LZ4, packed, n, check);
                out.write(scratch, 0, packed);
            }
        }
        header(out, METHOD_RAW, 0, 0, 0);
        return out.toByteArray();
    }

    private static void header(ByteArrayOutputStream out, int method, int compressedLen, int originalLen, int check) {
        out.write(MAGIC, 0, MAGIC.length);
        out.write(method | LEVEL);
        writeLe32(out, compressedLen);
        writeLe32(out, originalLen);
        writeLe32(out, check);
    }

    private static int le32(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((b[i + 2] & 0xFF) << 16) | ((b[i + 3] & 0xFF) << 24);
    }

    private static void writeLe32(ByteArrayOutputStream out, int v) {
        out.write(v);
        out.write(v >>> 8);
        out.write(v >>> 16);
        out.write(v >>> 24);
    }

    /** Decodes one raw LZ4 block of known output size. */
    static byte[] decompressBlock(byte[] src, int off, int len, int outLen) throws IOException {
        byte[] dst = new byte[outLen];
        int s = off;
        int end = off + len;
        int d = 0;
        try {
            while (s < end) {
                int token = src[s++] & 0xFF;
                int literals = token >>> 4;
                if (literals == 15) {
                    int b;
                    do {
                        b = src[s++] & 0xFF;
                        literals += b;
                    } while (b == 255);
                }
                System.arraycopy(src, s, dst, d, literals);
                s += literals;
                d += literals;
                if (s >= end) {
                    break;
                }
                int offset = (src[s] & 0xFF) | ((src[s + 1] & 0xFF) << 8);
                s += 2;
                if (offset == 0 || offset > d) {
                    throw new IOException("Corrupt LZ4 block");
                }
                int matchLen = token & 0x0F;
                if (matchLen == 15) {
                    int b;
                    do {
                        b = src[s++] & 0xFF;
                        matchLen += b;
                    } while (b == 255);
                }
                matchLen += 4;
                int from = d - offset;
                for (int i = 0; i < matchLen; i++) {
                    dst[d++] = dst[from + i];
                }
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new IOException("Corrupt LZ4 block", e);
        }
        if (d != outLen) {
            throw new IOException("LZ4 block decoded to " + d + " bytes, expected " + outLen);
        }
        return dst;
    }

    /** Greedy LZ4 block encoder; returns the compressed length written to dst. */
    static int compressBlock(byte[] src, int off, int len, byte[] dst) {
        final int minMatch = 4;
        final int lastLiterals = 5;
        final int mfLimit = 12;
        int[] table = new int[1 << 14];
        Arrays.fill(table, -1);
        int anchor = off;
        int s = off;
        int end = off + len;
        int d = 0;
        int matchLimit = end - lastLiterals;
        if (len >= mfLimit + 1) {
            int limit = end - mfLimit;
            while (s < limit) {
                int seq = (src[s] & 0xFF) | ((src[s + 1] & 0xFF) << 8) | ((src[s + 2] & 0xFF) << 16) | ((src[s + 3] & 0xFF) << 24);
                int h = (seq * -1640531535) >>> 18;
                int ref = table[h];
                table[h] = s;
                if (ref < 0 || s - ref > 65535 || ref < off
                        || src[ref] != src[s] || src[ref + 1] != src[s + 1] || src[ref + 2] != src[s + 2] || src[ref + 3] != src[s + 3]) {
                    s++;
                    continue;
                }
                int matchLen = minMatch;
                while (s + matchLen < matchLimit && src[ref + matchLen] == src[s + matchLen]) {
                    matchLen++;
                }
                d = writeSequence(src, anchor, s - anchor, s - ref, matchLen, dst, d);
                s += matchLen;
                anchor = s;
            }
        }
        int literals = end - anchor;
        int token = Math.min(literals, 15) << 4;
        dst[d++] = (byte) token;
        if (literals >= 15) {
            int rest = literals - 15;
            while (rest >= 255) {
                dst[d++] = (byte) 255;
                rest -= 255;
            }
            dst[d++] = (byte) rest;
        }
        System.arraycopy(src, anchor, dst, d, literals);
        return d + literals;
    }

    private static int writeSequence(byte[] src, int litStart, int literals, int offset, int matchLen, byte[] dst, int d) {
        int ml = matchLen - 4;
        int token = (Math.min(literals, 15) << 4) | Math.min(ml, 15);
        dst[d++] = (byte) token;
        if (literals >= 15) {
            int rest = literals - 15;
            while (rest >= 255) {
                dst[d++] = (byte) 255;
                rest -= 255;
            }
            dst[d++] = (byte) rest;
        }
        System.arraycopy(src, litStart, dst, d, literals);
        d += literals;
        dst[d++] = (byte) offset;
        dst[d++] = (byte) (offset >>> 8);
        if (ml >= 15) {
            int rest = ml - 15;
            while (rest >= 255) {
                dst[d++] = (byte) 255;
                rest -= 255;
            }
            dst[d++] = (byte) rest;
        }
        return d;
    }
}
