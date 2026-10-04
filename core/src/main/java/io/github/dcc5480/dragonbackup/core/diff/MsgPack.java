package io.github.dcc5480.dragonbackup.core.diff;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The subset of MessagePack used by diffs, producing the same bytes as Python's msgpack
 * package (smallest integer encodings, float64 for floats, str/bin distinction).
 *
 * <p>Decoded values: null, Boolean, Long (integers), Double, String, byte[],
 * ArrayList, LinkedHashMap and {@link Ext}.
 */
public final class MsgPack {
    private MsgPack() {
    }

    /** An extension value (type code and payload). */
    public static final class Ext {
        public final int type;
        public final byte[] data;

        public Ext(int type, byte[] data) {
            this.type = type;
            this.data = data;
        }
    }

    // ------------------------------------------------------------------------------
    // Writer
    // ------------------------------------------------------------------------------

    public static final class Writer {
        private byte[] buf = new byte[256];
        private int len;

        public byte[] toByteArray() {
            return Arrays.copyOf(buf, len);
        }

        private void ensure(int n) {
            if (len + n > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
        }

        private void u8(int v) {
            ensure(1);
            buf[len++] = (byte) v;
        }

        private void u16(int v) {
            ensure(2);
            buf[len++] = (byte) (v >>> 8);
            buf[len++] = (byte) v;
        }

        private void u32(long v) {
            ensure(4);
            buf[len++] = (byte) (v >>> 24);
            buf[len++] = (byte) (v >>> 16);
            buf[len++] = (byte) (v >>> 8);
            buf[len++] = (byte) v;
        }

        private void u64(long v) {
            ensure(8);
            for (int s = 56; s >= 0; s -= 8) {
                buf[len++] = (byte) (v >>> s);
            }
        }

        public void raw(byte[] b) {
            ensure(b.length);
            System.arraycopy(b, 0, buf, len, b.length);
            len += b.length;
        }

        public void nil() {
            u8(0xc0);
        }

        public void bool(boolean v) {
            u8(v ? 0xc3 : 0xc2);
        }

        public void integer(long v) {
            if (v >= 0) {
                if (v < 128) {
                    u8((int) v);
                } else if (v < 256) {
                    u8(0xcc);
                    u8((int) v);
                } else if (v < 65536) {
                    u8(0xcd);
                    u16((int) v);
                } else if (v < 4294967296L) {
                    u8(0xce);
                    u32(v);
                } else {
                    u8(0xcf);
                    u64(v);
                }
            } else {
                if (v >= -32) {
                    u8((int) v & 0xFF);
                } else if (v >= -128) {
                    u8(0xd0);
                    u8((int) v);
                } else if (v >= -32768) {
                    u8(0xd1);
                    u16((int) v);
                } else if (v >= Integer.MIN_VALUE) {
                    u8(0xd2);
                    u32(v);
                } else {
                    u8(0xd3);
                    u64(v);
                }
            }
        }

        public void float64(double v) {
            u8(0xcb);
            u64(Double.doubleToRawLongBits(v));
        }

        public void string(String s) {
            byte[] b = utf8Strict(s);
            int n = b.length;
            if (n < 32) {
                u8(0xa0 | n);
            } else if (n < 256) {
                u8(0xd9);
                u8(n);
            } else if (n < 65536) {
                u8(0xda);
                u16(n);
            } else {
                u8(0xdb);
                u32(n);
            }
            raw(b);
        }

        public void bin(byte[] b) {
            int n = b.length;
            if (n < 256) {
                u8(0xc4);
                u8(n);
            } else if (n < 65536) {
                u8(0xc5);
                u16(n);
            } else {
                u8(0xc6);
                u32(n);
            }
            raw(b);
        }

        public void arrayHeader(int n) {
            if (n < 16) {
                u8(0x90 | n);
            } else if (n < 65536) {
                u8(0xdc);
                u16(n);
            } else {
                u8(0xdd);
                u32(n);
            }
        }

        public void mapHeader(int n) {
            if (n < 16) {
                u8(0x80 | n);
            } else if (n < 65536) {
                u8(0xde);
                u16(n);
            } else {
                u8(0xdf);
                u32(n);
            }
        }

        public void ext(int type, byte[] data) {
            int n = data.length;
            switch (n) {
                case 1:
                    u8(0xd4);
                    break;
                case 2:
                    u8(0xd5);
                    break;
                case 4:
                    u8(0xd6);
                    break;
                case 8:
                    u8(0xd7);
                    break;
                case 16:
                    u8(0xd8);
                    break;
                default:
                    if (n < 256) {
                        u8(0xc7);
                        u8(n);
                    } else if (n < 65536) {
                        u8(0xc8);
                        u16(n);
                    } else {
                        u8(0xc9);
                        u32(n);
                    }
            }
            u8(type);
            raw(data);
        }
    }

    /** UTF-8 that refuses lone surrogates, as Python's str.encode does. */
    static byte[] utf8Strict(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 0x7F) {
                try {
                    java.nio.ByteBuffer bb = StandardCharsets.UTF_8.newEncoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .encode(java.nio.CharBuffer.wrap(s));
                    byte[] out = new byte[bb.remaining()];
                    bb.get(out);
                    return out;
                } catch (CharacterCodingException e) {
                    throw new IllegalArgumentException("String is not encodable as UTF-8 (lone surrogate)", e);
                }
            }
        }
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Python msgpack.packb(int): the smallest encoding of an integer. */
    public static byte[] packInt(long v) {
        Writer w = new Writer();
        w.integer(v);
        return w.toByteArray();
    }

    // ------------------------------------------------------------------------------
    // Reader
    // ------------------------------------------------------------------------------

    public static Object unpack(byte[] data) throws IOException {
        Reader r = new Reader(data);
        Object v = r.read();
        return v;
    }

    private static final class Reader {
        final byte[] d;
        int pos;

        Reader(byte[] d) {
            this.d = d;
        }

        int u8() throws IOException {
            if (pos >= d.length) {
                throw new IOException("Truncated msgpack data");
            }
            return d[pos++] & 0xFF;
        }

        long be(int n) throws IOException {
            if (pos + n > d.length) {
                throw new IOException("Truncated msgpack data");
            }
            long v = 0;
            for (int i = 0; i < n; i++) {
                v = (v << 8) | (d[pos + i] & 0xFF);
            }
            pos += n;
            return v;
        }

        byte[] bytes(long n) throws IOException {
            if (n < 0 || pos + n > d.length) {
                throw new IOException("Truncated msgpack data");
            }
            byte[] out = Arrays.copyOfRange(d, pos, (int) (pos + n));
            pos += (int) n;
            return out;
        }

        String str(long n) throws IOException {
            byte[] b = bytes(n);
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(b)).toString();
            } catch (CharacterCodingException e) {
                throw new IOException("Invalid UTF-8 in msgpack string", e);
            }
        }

        List<Object> array(long n) throws IOException {
            List<Object> out = new ArrayList<>((int) Math.min(n, 1 << 16));
            for (long i = 0; i < n; i++) {
                out.add(read());
            }
            return out;
        }

        Map<Object, Object> map(long n) throws IOException {
            Map<Object, Object> out = new LinkedHashMap<>();
            for (long i = 0; i < n; i++) {
                Object k = read();
                out.put(k, read());
            }
            return out;
        }

        Object read() throws IOException {
            int b = u8();
            if (b <= 0x7f) {
                return (long) b;
            }
            if (b >= 0xe0) {
                return (long) (byte) b;
            }
            if ((b & 0xf0) == 0x80) {
                return map(b & 0x0f);
            }
            if ((b & 0xf0) == 0x90) {
                return array(b & 0x0f);
            }
            if ((b & 0xe0) == 0xa0) {
                return str(b & 0x1f);
            }
            switch (b) {
                case 0xc0:
                    return null;
                case 0xc2:
                    return Boolean.FALSE;
                case 0xc3:
                    return Boolean.TRUE;
                case 0xc4:
                    return bytes(be(1));
                case 0xc5:
                    return bytes(be(2));
                case 0xc6:
                    return bytes(be(4));
                case 0xc7: {
                    long n = be(1);
                    int t = (byte) u8();
                    return new Ext(t, bytes(n));
                }
                case 0xc8: {
                    long n = be(2);
                    int t = (byte) u8();
                    return new Ext(t, bytes(n));
                }
                case 0xc9: {
                    long n = be(4);
                    int t = (byte) u8();
                    return new Ext(t, bytes(n));
                }
                case 0xca:
                    return (double) Float.intBitsToFloat((int) be(4));
                case 0xcb:
                    return Double.longBitsToDouble(be(8));
                case 0xcc:
                    return be(1);
                case 0xcd:
                    return be(2);
                case 0xce:
                    return be(4);
                case 0xcf: {
                    long v = be(8);
                    if (v < 0) {
                        throw new IOException("Unsigned 64-bit integer out of range");
                    }
                    return v;
                }
                case 0xd0:
                    return (long) (byte) be(1);
                case 0xd1:
                    return (long) (short) be(2);
                case 0xd2:
                    return (long) (int) be(4);
                case 0xd3:
                    return be(8);
                case 0xd4:
                case 0xd5:
                case 0xd6:
                case 0xd7:
                case 0xd8: {
                    int t = (byte) u8();
                    return new Ext(t, bytes(1L << (b - 0xd4)));
                }
                case 0xd9:
                    return str(be(1));
                case 0xda:
                    return str(be(2));
                case 0xdb:
                    return str(be(4));
                case 0xdc:
                    return array(be(2));
                case 0xdd:
                    return array(be(4));
                case 0xde:
                    return map(be(2));
                case 0xdf:
                    return map(be(4));
                default:
                    throw new IOException("Unsupported msgpack type 0x" + Integer.toHexString(b));
            }
        }
    }
}
