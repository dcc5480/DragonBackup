package io.github.dcc5480.dragonbackup.core.hash;

/**
 * XXH32, XXH64 and XXH3 (64-bit), matching the reference implementation (and Python's
 * xxhash package) bit for bit. Pure Java, so it needs no native code or Unsafe.
 *
 * Follows xxHash (https://github.com/Cyan4973/xxHash), under the BSD 2-Clause License:
 *
 * Copyright (c) 2012-2023, Yann Collet. All rights reserved.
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
public final class XXHash {
    private XXHash() {
    }

    private static final int P32_1 = 0x9E3779B1, P32_2 = 0x85EBCA77, P32_3 = 0xC2B2AE3D, P32_4 = 0x27D4EB2F, P32_5 = 0x165667B1;
    private static final long P64_1 = 0x9E3779B185EBCA87L, P64_2 = 0xC2B2AE3D27D4EB4FL, P64_3 = 0x165667B19E3779F9L,
            P64_4 = 0x85EBCA77C2B2AE63L, P64_5 = 0x27D4EB2F165667C5L;
    private static final long PRIME_MX1 = 0x165667919E3779F9L, PRIME_MX2 = 0x9FB21C651E98DF25L;

    static int le32(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((b[i + 2] & 0xFF) << 16) | ((b[i + 3] & 0xFF) << 24);
    }

    static long le64(byte[] b, int i) {
        return (b[i] & 0xFFL) | ((b[i + 1] & 0xFFL) << 8) | ((b[i + 2] & 0xFFL) << 16) | ((b[i + 3] & 0xFFL) << 24)
                | ((b[i + 4] & 0xFFL) << 32) | ((b[i + 5] & 0xFFL) << 40) | ((b[i + 6] & 0xFFL) << 48) | ((b[i + 7] & 0xFFL) << 56);
    }

    // ------------------------------------------------------------------------------
    // XXH32
    // ------------------------------------------------------------------------------

    public static int xxh32(byte[] data, int seed) {
        return xxh32(data, 0, data.length, seed);
    }

    public static int xxh32(byte[] b, int off, int len, int seed) {
        int end = off + len;
        int i = off;
        int h;
        if (len >= 16) {
            int v1 = seed + P32_1 + P32_2, v2 = seed + P32_2, v3 = seed, v4 = seed - P32_1;
            int limit = end - 16;
            do {
                v1 = Integer.rotateLeft(v1 + le32(b, i) * P32_2, 13) * P32_1;
                v2 = Integer.rotateLeft(v2 + le32(b, i + 4) * P32_2, 13) * P32_1;
                v3 = Integer.rotateLeft(v3 + le32(b, i + 8) * P32_2, 13) * P32_1;
                v4 = Integer.rotateLeft(v4 + le32(b, i + 12) * P32_2, 13) * P32_1;
                i += 16;
            } while (i <= limit);
            h = Integer.rotateLeft(v1, 1) + Integer.rotateLeft(v2, 7) + Integer.rotateLeft(v3, 12) + Integer.rotateLeft(v4, 18);
        } else {
            h = seed + P32_5;
        }
        h += len;
        while (i + 4 <= end) {
            h = Integer.rotateLeft(h + le32(b, i) * P32_3, 17) * P32_4;
            i += 4;
        }
        while (i < end) {
            h = Integer.rotateLeft(h + (b[i] & 0xFF) * P32_5, 11) * P32_1;
            i++;
        }
        h ^= h >>> 15;
        h *= P32_2;
        h ^= h >>> 13;
        h *= P32_3;
        h ^= h >>> 16;
        return h;
    }

    // ------------------------------------------------------------------------------
    // XXH64
    // ------------------------------------------------------------------------------

    public static long xxh64(byte[] data) {
        return xxh64(data, 0, data.length, 0);
    }

    private static long round64(long acc, long input) {
        acc += input * P64_2;
        acc = Long.rotateLeft(acc, 31);
        return acc * P64_1;
    }

    private static long merge64(long acc, long val) {
        val = round64(0, val);
        acc ^= val;
        return acc * P64_1 + P64_4;
    }

    public static long xxh64(byte[] b, int off, int len, long seed) {
        int end = off + len;
        int i = off;
        long h;
        if (len >= 32) {
            long v1 = seed + P64_1 + P64_2, v2 = seed + P64_2, v3 = seed, v4 = seed - P64_1;
            int limit = end - 32;
            do {
                v1 = round64(v1, le64(b, i));
                v2 = round64(v2, le64(b, i + 8));
                v3 = round64(v3, le64(b, i + 16));
                v4 = round64(v4, le64(b, i + 24));
                i += 32;
            } while (i <= limit);
            h = Long.rotateLeft(v1, 1) + Long.rotateLeft(v2, 7) + Long.rotateLeft(v3, 12) + Long.rotateLeft(v4, 18);
            h = merge64(h, v1);
            h = merge64(h, v2);
            h = merge64(h, v3);
            h = merge64(h, v4);
        } else {
            h = seed + P64_5;
        }
        h += len;
        while (i + 8 <= end) {
            h ^= round64(0, le64(b, i));
            h = Long.rotateLeft(h, 27) * P64_1 + P64_4;
            i += 8;
        }
        if (i + 4 <= end) {
            h ^= (le32(b, i) & 0xFFFFFFFFL) * P64_1;
            h = Long.rotateLeft(h, 23) * P64_2 + P64_3;
            i += 4;
        }
        while (i < end) {
            h ^= (b[i] & 0xFFL) * P64_5;
            h = Long.rotateLeft(h, 11) * P64_1;
            i++;
        }
        return avalanche64(h);
    }

    private static long avalanche64(long h) {
        h ^= h >>> 33;
        h *= P64_2;
        h ^= h >>> 29;
        h *= P64_3;
        h ^= h >>> 32;
        return h;
    }

    // ------------------------------------------------------------------------------
    // XXH3 64-bit, seed 0, default secret
    // ------------------------------------------------------------------------------

    private static final byte[] SECRET = hex(
            "b8fe6c3923a44bbe7c01812cf721ad1cded46de9839097db7240a4a4b7b3671f"
            + "cb79e64eccc0e578825ad07dccff7221b8084674f743248ee03590e6813a264c"
            + "3c2852bb91c300cb88d0658b1b532ea371644897a20df94e3819ef46a9deacd8"
            + "a8fa763fe39c343ff9dcbbc7c70b4f1d8a51e04bcdb45931c89f7ec9d9787364"
            + "eac5ac8334d3ebc3c581a0fffa1363eb170ddd51b7f0da49d316552629d4689e"
            + "2b16be587d47a1fc8ff8b8d17ad031ce45cb3a8f95160428afd7fbcabb4b407e");

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static long xxh3Avalanche(long h) {
        h ^= h >>> 37;
        h *= PRIME_MX1;
        h ^= h >>> 32;
        return h;
    }

    private static long rrmxmx(long h, long len) {
        h ^= Long.rotateLeft(h, 49) ^ Long.rotateLeft(h, 24);
        h *= PRIME_MX2;
        h ^= (h >>> 35) + len;
        h *= PRIME_MX2;
        h ^= h >>> 28;
        return h;
    }

    /** High 64 bits of the unsigned 128-bit product (Math.multiplyHigh needs Java 9). */
    static long unsignedMultiplyHigh(long a, long b) {
        long aLo = a & 0xFFFFFFFFL, aHi = a >>> 32;
        long bLo = b & 0xFFFFFFFFL, bHi = b >>> 32;
        long loLo = aLo * bLo;
        long hiLo = aHi * bLo;
        long loHi = aLo * bHi;
        long hiHi = aHi * bHi;
        long cross = (loLo >>> 32) + (hiLo & 0xFFFFFFFFL) + loHi;
        return (hiLo >>> 32) + (cross >>> 32) + hiHi;
    }

    private static long mul128Fold64(long a, long b) {
        return (a * b) ^ unsignedMultiplyHigh(a, b);
    }

    private static long mix16B(byte[] in, int i, int s) {
        return mul128Fold64(le64(in, i) ^ le64(SECRET, s), le64(in, i + 8) ^ le64(SECRET, s + 8));
    }

    public static long xxh3(byte[] data) {
        return xxh3(data, 0, data.length);
    }

    public static long xxh3(byte[] b, int off, int len) {
        if (len <= 16) {
            if (len > 8) {
                long bitflip1 = le64(SECRET, 24) ^ le64(SECRET, 32);
                long bitflip2 = le64(SECRET, 40) ^ le64(SECRET, 48);
                long lo = le64(b, off) ^ bitflip1;
                long hi = le64(b, off + len - 8) ^ bitflip2;
                long acc = len + Long.reverseBytes(lo) + hi + mul128Fold64(lo, hi);
                return xxh3Avalanche(acc);
            }
            if (len >= 4) {
                long in1 = le32(b, off) & 0xFFFFFFFFL;
                long in2 = le32(b, off + len - 4) & 0xFFFFFFFFL;
                long bitflip = le64(SECRET, 8) ^ le64(SECRET, 16);
                long in64 = in2 + (in1 << 32);
                return rrmxmx(in64 ^ bitflip, len);
            }
            if (len > 0) {
                int c1 = b[off] & 0xFF;
                int c2 = b[off + (len >> 1)] & 0xFF;
                int c3 = b[off + len - 1] & 0xFF;
                int combined = (c1 << 16) | (c2 << 24) | c3 | (len << 8);
                long bitflip = (le32(SECRET, 0) ^ le32(SECRET, 4)) & 0xFFFFFFFFL;
                return avalanche64((combined & 0xFFFFFFFFL) ^ bitflip);
            }
            return avalanche64(le64(SECRET, 56) ^ le64(SECRET, 64));
        }
        if (len <= 128) {
            long acc = len * P64_1;
            if (len > 32) {
                if (len > 64) {
                    if (len > 96) {
                        acc += mix16B(b, off + 48, 96);
                        acc += mix16B(b, off + len - 64, 112);
                    }
                    acc += mix16B(b, off + 32, 64);
                    acc += mix16B(b, off + len - 48, 80);
                }
                acc += mix16B(b, off + 16, 32);
                acc += mix16B(b, off + len - 32, 48);
            }
            acc += mix16B(b, off, 0);
            acc += mix16B(b, off + len - 16, 16);
            return xxh3Avalanche(acc);
        }
        if (len <= 240) {
            long acc = len * P64_1;
            int rounds = len / 16;
            for (int r = 0; r < 8; r++) {
                acc += mix16B(b, off + 16 * r, 16 * r);
            }
            acc = xxh3Avalanche(acc);
            for (int r = 8; r < rounds; r++) {
                acc += mix16B(b, off + 16 * r, 16 * (r - 8) + 3);
            }
            acc += mix16B(b, off + len - 16, 136 - 17);
            return xxh3Avalanche(acc);
        }
        return hashLong(b, off, len);
    }

    private static final int STRIPE_LEN = 64;
    private static final int SECRET_SIZE = 192;
    private static final int STRIPES_PER_BLOCK = (SECRET_SIZE - STRIPE_LEN) / 8;
    private static final int BLOCK_LEN = STRIPE_LEN * STRIPES_PER_BLOCK;

    private static final long[] SECRET64 = new long[SECRET_SIZE / 8];

    static {
        for (int k = 0; k < SECRET64.length; k++) {
            SECRET64[k] = le64(SECRET, 8 * k);
        }
    }

    private static final long M32 = 0xFFFFFFFFL;

    private static long hashLong(byte[] b, int off, int len) {
        // The accumulators live in locals and the input is read through a little-endian
        // ByteBuffer view (a single load per long on Java 9+): about 3x faster than
        // byte-by-byte reads into an array.
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        long a0 = P32_3 & M32, a1 = P64_1, a2 = P64_2, a3 = P64_3, a4 = P64_4, a5 = P32_2 & M32, a6 = P64_5, a7 = P32_1 & M32;
        int blocks = (len - 1) / BLOCK_LEN;
        for (int n = 0; n <= blocks; n++) {
            int stripes = n < blocks ? STRIPES_PER_BLOCK : ((len - 1) - BLOCK_LEN * blocks) / STRIPE_LEN;
            int base = off + n * BLOCK_LEN;
            for (int s = 0; s < stripes; s++) {
                int p = base + s * STRIPE_LEN;
                long d0 = bb.getLong(p), d1 = bb.getLong(p + 8), d2 = bb.getLong(p + 16), d3 = bb.getLong(p + 24);
                long d4 = bb.getLong(p + 32), d5 = bb.getLong(p + 40), d6 = bb.getLong(p + 48), d7 = bb.getLong(p + 56);
                long k0 = d0 ^ SECRET64[s], k1 = d1 ^ SECRET64[s + 1], k2 = d2 ^ SECRET64[s + 2], k3 = d3 ^ SECRET64[s + 3];
                long k4 = d4 ^ SECRET64[s + 4], k5 = d5 ^ SECRET64[s + 5], k6 = d6 ^ SECRET64[s + 6], k7 = d7 ^ SECRET64[s + 7];
                a0 += d1 + (k0 & M32) * (k0 >>> 32);
                a1 += d0 + (k1 & M32) * (k1 >>> 32);
                a2 += d3 + (k2 & M32) * (k2 >>> 32);
                a3 += d2 + (k3 & M32) * (k3 >>> 32);
                a4 += d5 + (k4 & M32) * (k4 >>> 32);
                a5 += d4 + (k5 & M32) * (k5 >>> 32);
                a6 += d7 + (k6 & M32) * (k6 >>> 32);
                a7 += d6 + (k7 & M32) * (k7 >>> 32);
            }
            if (n < blocks) {
                int k = (SECRET_SIZE - STRIPE_LEN) / 8;
                a0 = scramble1(a0, SECRET64[k]);
                a1 = scramble1(a1, SECRET64[k + 1]);
                a2 = scramble1(a2, SECRET64[k + 2]);
                a3 = scramble1(a3, SECRET64[k + 3]);
                a4 = scramble1(a4, SECRET64[k + 4]);
                a5 = scramble1(a5, SECRET64[k + 5]);
                a6 = scramble1(a6, SECRET64[k + 6]);
                a7 = scramble1(a7, SECRET64[k + 7]);
            }
        }
        long[] acc = {a0, a1, a2, a3, a4, a5, a6, a7};
        accumulate512(acc, b, off + len - STRIPE_LEN, SECRET_SIZE - STRIPE_LEN - 7);
        long result = len * P64_1;
        for (int i = 0; i < 4; i++) {
            result += mul128Fold64(acc[2 * i] ^ le64(SECRET, 11 + 16 * i), acc[2 * i + 1] ^ le64(SECRET, 11 + 16 * i + 8));
        }
        return xxh3Avalanche(result);
    }

    private static long scramble1(long a, long secret) {
        a ^= a >>> 47;
        a ^= secret;
        return a * (P32_1 & M32);
    }

    private static void accumulate512(long[] acc, byte[] b, int off, int secretOff) {
        for (int i = 0; i < 8; i++) {
            long dataVal = le64(b, off + 8 * i);
            long dataKey = dataVal ^ le64(SECRET, secretOff + 8 * i);
            acc[i ^ 1] += dataVal;
            acc[i] += (dataKey & 0xFFFFFFFFL) * (dataKey >>> 32);
        }
    }

    /** The 8-byte big-endian digest of XXH3-64 (Python's xxh3_64().digest()). */
    public static byte[] xxh3Digest(byte[] data) {
        return xxh3Digest(data, 0, data.length);
    }

    public static byte[] xxh3Digest(byte[] data, int off, int len) {
        long h = xxh3(data, off, len);
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) {
            out[i] = (byte) (h >>> (56 - 8 * i));
        }
        return out;
    }
}
