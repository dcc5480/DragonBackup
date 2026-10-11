package io.github.dcc5480.dragonbackup.core.io;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * lz4-java's LZ4Block stream format, used by Minecraft 1.20.5+ for LZ4 chunks
 * (region compression type 4). Blocks: "LZ4Block", token (method | level), then
 * little-endian compressed length, original length and an XXH32 checksum (seed
 * 0x9747B28C, top 4 bits cleared), then the payload; an empty raw block ends the stream.
 *
 * <p>Compression reproduces both of lz4-java's fast compressors byte for byte: its Java one,
 * which Minecraft servers use, and its native library's (the LZ4 C library), which a client
 * may load. They differ only in where a block's last match may start.
 *
 * The compressor is a port of lz4-java's LZ4JavaSafeCompressor.compress64k
 * (https://github.com/lz4/lz4-java), Copyright 2020 Adrien Grand and the lz4-java
 * contributors, Apache License 2.0 (https://www.apache.org/licenses/LICENSE-2.0); changed:
 * written as one method over byte arrays. It is itself a port of LZ4's
 * (https://github.com/lz4/lz4), under the BSD 2-Clause License:
 *
 * Copyright (c) 2011-2023, Yann Collet. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * * Redistributions of source code must retain the above copyright notice, this
 *   list of conditions and the following disclaimer.
 *
 * * Redistributions in binary form must reproduce the above copyright notice, this
 *   list of conditions and the following disclaimer in the documentation and/or
 *   other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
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

    /** Compresses as lz4-java's Java compressor does. */
    public static byte[] compress(byte[] data) {
        return compress(data, false);
    }

    /** Compresses as lz4-java's native library (nativeLibrary) or its Java compressor does. */
    public static byte[] compress(byte[] data, boolean nativeLibrary) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length / 2 + 64);
        byte[] scratch = new byte[BLOCK_SIZE + BLOCK_SIZE / 255 + 32];
        for (int start = 0; start < data.length; start += BLOCK_SIZE) {
            int n = Math.min(BLOCK_SIZE, data.length - start);
            int packed = compressBlock(data, start, n, scratch, nativeLibrary);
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

    // lz4-java's pure-Java "fast" compressor (LZ4JavaSafeCompressor.compress64k, Apache
    // License 2.0), which Minecraft servers use: its libraries load outside the system
    // class loader, so LZ4Factory.fastestInstance() picks the Java implementation. Reading
    // ints little-endian matches lz4-java on every little-endian machine. lz4-java's native
    // library (LZ4 C 1.9 and 1.10, LZ4_compress_default; the same on arm64 and x86-64) gives
    // the same bytes except that its search for a match may also try the position 12 bytes
    // before a block's end, where the Java one stops at 13.
    private static final int MIN_MATCH = 4;
    private static final int LAST_LITERALS = 5;
    private static final int MF_LIMIT = 12;
    private static final int SKIP_STRENGTH = 6;
    private static final int ML_BITS = 4;
    private static final int ML_MASK = 15;
    private static final int RUN_MASK = 15;
    private static final int HASH_LOG_64K = 13;

    private static int hash64k(byte[] b, int i) {
        return (le32(b, i) * -1640531535) >>> (32 - HASH_LOG_64K);
    }

    private static boolean intEquals(byte[] b, int i, int j) {
        return b[i] == b[j] && b[i + 1] == b[j + 1] && b[i + 2] == b[j + 2] && b[i + 3] == b[j + 3];
    }

    /** Compresses one block of at most 64 KiB; returns the compressed length written to dst. */
    static int compressBlock(byte[] src, int srcOff, int srcLen, byte[] dst, boolean nativeLibrary) {
        final int srcEnd = srcOff + srcLen;
        final int srcLimit = srcEnd - LAST_LITERALS;
        final int mflimit = srcEnd - MF_LIMIT;
        final int searchLimit = nativeLibrary ? mflimit + 1 : mflimit;
        int sOff = srcOff;
        int dOff = 0;
        int anchor = sOff;
        if (srcLen >= MF_LIMIT + 1) {
            final short[] hashTable = new short[1 << HASH_LOG_64K];
            ++sOff;
            main:
            while (true) {
                // find a match
                int forwardOff = sOff;
                int ref;
                int step = 1;
                int searchMatchNb = 1 << SKIP_STRENGTH;
                do {
                    sOff = forwardOff;
                    forwardOff += step;
                    step = searchMatchNb++ >>> SKIP_STRENGTH;
                    if (forwardOff > searchLimit) {
                        break main;
                    }
                    int h = hash64k(src, sOff);
                    ref = srcOff + (hashTable[h] & 0xFFFF);
                    hashTable[h] = (short) (sOff - srcOff);
                } while (!intEquals(src, ref, sOff));

                // catch up
                while (ref > srcOff && sOff > anchor && src[ref - 1] == src[sOff - 1]) {
                    sOff--;
                    ref--;
                }
                int runLen = sOff - anchor;
                int tokenOff = dOff++;
                if (runLen >= RUN_MASK) {
                    dst[tokenOff] = (byte) (RUN_MASK << ML_BITS);
                    dOff = writeLen(runLen - RUN_MASK, dst, dOff);
                } else {
                    dst[tokenOff] = (byte) (runLen << ML_BITS);
                }
                System.arraycopy(src, anchor, dst, dOff, runLen);
                dOff += runLen;

                while (true) {
                    // offset
                    int back = sOff - ref;
                    dst[dOff++] = (byte) back;
                    dst[dOff++] = (byte) (back >>> 8);
                    // match length
                    sOff += MIN_MATCH;
                    ref += MIN_MATCH;
                    int matchLen = 0;
                    while (sOff + matchLen < srcLimit && src[ref + matchLen] == src[sOff + matchLen]) {
                        matchLen++;
                    }
                    sOff += matchLen;
                    if (matchLen >= ML_MASK) {
                        dst[tokenOff] |= ML_MASK;
                        dOff = writeLen(matchLen - ML_MASK, dst, dOff);
                    } else {
                        dst[tokenOff] |= matchLen;
                    }
                    if (sOff > mflimit) {
                        anchor = sOff;
                        break main;
                    }
                    // fill table
                    hashTable[hash64k(src, sOff - 2)] = (short) (sOff - 2 - srcOff);
                    // test next position
                    int h = hash64k(src, sOff);
                    ref = srcOff + (hashTable[h] & 0xFFFF);
                    hashTable[h] = (short) (sOff - srcOff);
                    if (!intEquals(src, sOff, ref)) {
                        break;
                    }
                    tokenOff = dOff++;
                    dst[tokenOff] = 0;
                }
                anchor = sOff++;
            }
        }
        // last literals
        int runLen = srcEnd - anchor;
        if (runLen >= RUN_MASK) {
            dst[dOff++] = (byte) (RUN_MASK << ML_BITS);
            dOff = writeLen(runLen - RUN_MASK, dst, dOff);
        } else {
            dst[dOff++] = (byte) (runLen << ML_BITS);
        }
        System.arraycopy(src, anchor, dst, dOff, runLen);
        return dOff + runLen;
    }

    private static int writeLen(int len, byte[] dst, int dOff) {
        while (len >= 0xFF) {
            dst[dOff++] = (byte) 0xFF;
            len -= 0xFF;
        }
        dst[dOff++] = (byte) len;
        return dOff;
    }
}
