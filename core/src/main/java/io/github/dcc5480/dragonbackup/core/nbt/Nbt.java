package io.github.dcc5480.dragonbackup.core.nbt;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Byte-exact NBT reading and writing.
 *
 * <p>Parsing then writing returns the original uncompressed bytes. Values are:
 * {@link Byte}, {@link Short}, {@link Integer}, {@link Long}, {@link Float},
 * {@link Double}, {@link String} (canonical modified UTF-8) or {@link RawString}
 * (anything else), {@code byte[]}, {@code int[]}, {@code long[]}, {@link NbtList} and
 * {@link LinkedHashMap} compounds (key order preserved). Diffs may also contain
 * {@link UntypedInt} values, which are written with the smallest integer tag that fits.
 */
public final class Nbt {
    public static final int END = 0, BYTE = 1, SHORT = 2, INT = 3, LONG = 4, FLOAT = 5, DOUBLE = 6,
            BYTE_ARRAY = 7, STRING = 8, LIST = 9, COMPOUND = 10, INT_ARRAY = 11, LONG_ARRAY = 12;

    private Nbt() {
    }

    /** A parsed root tag. */
    public static final class Root {
        /** Root tag name: a String or a RawString. */
        public final Object name;
        public final LinkedHashMap<String, Object> value;
        /**
         * Whether some compound key was not canonical modified UTF-8. Such keys are held
         * as lossy strings, so the tree cannot be written back exactly; callers that need
         * exactness (diffing) must treat the data as unsupported.
         */
        public final boolean lossyKeys;

        Root(Object name, LinkedHashMap<String, Object> value, boolean lossyKeys) {
            this.name = name;
            this.value = value;
            this.lossyKeys = lossyKeys;
        }
    }

    public static class NbtFormatException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public NbtFormatException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------------------------
    // Modified UTF-8
    // ------------------------------------------------------------------------------

    /** Decodes canonical modified UTF-8 to a String, or returns a RawString. */
    public static Object decodeString(byte[] data, int off, int len) {
        boolean ascii = true;
        for (int i = off, end = off + len; i < end; i++) {
            byte b = data[i];
            if (b <= 0) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            return new String(data, off, len, StandardCharsets.ISO_8859_1);
        }
        char[] out = new char[len];
        int n = 0;
        int i = off;
        int end = off + len;
        while (i < end) {
            int b = data[i] & 0xFF;
            if (b >= 0x01 && b <= 0x7F) {
                out[n++] = (char) b;
                i++;
            } else if ((b & 0xE0) == 0xC0) {
                if (i + 1 >= end) {
                    return raw(data, off, len);
                }
                int b2 = data[i + 1] & 0xFF;
                if ((b2 & 0xC0) != 0x80) {
                    return raw(data, off, len);
                }
                int c = ((b & 0x1F) << 6) | (b2 & 0x3F);
                if (c != 0 && c < 0x80) {
                    return raw(data, off, len);
                }
                out[n++] = (char) c;
                i += 2;
            } else if ((b & 0xF0) == 0xE0) {
                if (i + 2 >= end) {
                    return raw(data, off, len);
                }
                int b2 = data[i + 1] & 0xFF;
                int b3 = data[i + 2] & 0xFF;
                if ((b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) {
                    return raw(data, off, len);
                }
                int c = ((b & 0x0F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
                if (c < 0x800) {
                    return raw(data, off, len);
                }
                out[n++] = (char) c;
                i += 3;
            } else {
                return raw(data, off, len);
            }
        }
        return new String(out, 0, n);
    }

    private static RawString raw(byte[] data, int off, int len) {
        return new RawString(Arrays.copyOfRange(data, off, off + len));
    }

    /** Encodes a String (or RawString) the way Java's DataOutput.writeUTF does. */
    public static byte[] encodeString(Object value) {
        if (value instanceof RawString) {
            return ((RawString) value).raw;
        }
        String s = (String) value;
        int len = s.length();
        boolean ascii = true;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == 0 || c > 0x7F) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            return s.getBytes(StandardCharsets.ISO_8859_1);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(len + 16);
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 0x01 && c <= 0x7F) {
                out.write(c);
            } else if (c <= 0x7FF) {
                out.write(0xC0 | (c >> 6));
                out.write(0x80 | (c & 0x3F));
            } else {
                out.write(0xE0 | (c >> 12));
                out.write(0x80 | ((c >> 6) & 0x3F));
                out.write(0x80 | (c & 0x3F));
            }
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------------------
    // Parsing
    // ------------------------------------------------------------------------------

    public static Root parse(byte[] data) {
        return new Parser(data).root();
    }

    /**
     * The deepest nesting read, as Minecraft allows (NbtAccounter): deeper data, which the game
     * would refuse too, fails as malformed instead of overflowing the stack (a crafted chunk or
     * file in a store from someone else).
     */
    public static final int MAX_DEPTH = 512;

    /** Strings up to this length (bytes) are decoded through SHORT_STRINGS. */
    private static final int SHORT_STRING = 32;
    private static final ThreadLocal<String[]> SHORT_STRINGS = ThreadLocal.withInitial(() -> new String[4096]);

    private static final class Parser {
        final byte[] d;
        int pos;
        boolean lossyKeys;

        Parser(byte[] d) {
            this.d = d;
        }

        /** Room for n items of size bytes (an array's length, which may be more than an int holds in bytes). */
        void need(int n, int size) {
            if (n < 0 || n > (d.length - pos) / size) {
                throw new NbtFormatException("Unexpected end of NBT data");
            }
        }

        void need(int n) {
            if (n < 0 || pos + n > d.length || pos + n < 0) {
                throw new NbtFormatException("Unexpected end of NBT data");
            }
        }

        int u8() {
            need(1);
            return d[pos++] & 0xFF;
        }

        short i16() {
            need(2);
            short v = (short) (((d[pos] & 0xFF) << 8) | (d[pos + 1] & 0xFF));
            pos += 2;
            return v;
        }

        int i32() {
            need(4);
            int v = ((d[pos] & 0xFF) << 24) | ((d[pos + 1] & 0xFF) << 16) | ((d[pos + 2] & 0xFF) << 8) | (d[pos + 3] & 0xFF);
            pos += 4;
            return v;
        }

        long i64() {
            need(8);
            long v = 0;
            for (int i = 0; i < 8; i++) {
                v = (v << 8) | (d[pos + i] & 0xFF);
            }
            pos += 8;
            return v;
        }

        Object string() {
            need(2);
            int len = ((d[pos] & 0xFF) << 8) | (d[pos + 1] & 0xFF);
            pos += 2;
            need(len);
            Object s = len <= SHORT_STRING ? shortString(pos, len) : decodeString(d, pos, len);
            pos += len;
            return s;
        }

        /**
         * A short string (mostly tag names), as one String per distinct text in this thread's
         * cache: a large data file names the same few tags millions of times, and as separate
         * Strings they took more memory than everything else in it.
         */
        private Object shortString(int off, int len) {
            int h = len;
            for (int i = off, end = off + len; i < end; i++) {
                byte b = d[i];
                if (b <= 0) {
                    return decodeString(d, off, len);
                }
                h = h * 31 + b;
            }
            String[] cache = SHORT_STRINGS.get();
            int slot = (h ^ (h >>> 12)) & (cache.length - 1);
            String s = cache[slot];
            if (s != null && s.length() == len) {
                int i = 0;
                while (i < len && s.charAt(i) == d[off + i]) {
                    i++;
                }
                if (i == len) {
                    return s;
                }
            }
            s = new String(d, off, len, StandardCharsets.ISO_8859_1);
            cache[slot] = s;
            return s;
        }

        Root root() {
            if (d.length == 0) {
                throw new NbtFormatException("Unexpected end of NBT data");
            }
            int tag = u8();
            if (tag != COMPOUND) {
                throw new NbtFormatException("Root tag must be COMPOUND, got " + tag);
            }
            Object name = string();
            LinkedHashMap<String, Object> value = compound();
            return new Root(name, value, lossyKeys);
        }

        /** Compounds and lists open around the one being read (see MAX_DEPTH). */
        private int depth;

        private void enter() {
            if (++depth > MAX_DEPTH) {
                throw new NbtFormatException("NBT nested more than " + MAX_DEPTH + " levels deep");
            }
        }

        LinkedHashMap<String, Object> compound() {
            enter();
            LinkedHashMap<String, Object> map = new LinkedHashMap<>();
            while (true) {
                int tag = u8();
                if (tag == END) {
                    depth--;
                    return map;
                }
                Object name = string();
                String key;
                if (name instanceof RawString) {
                    lossyKeys = true;
                    key = name.toString();
                } else {
                    key = (String) name;
                }
                map.put(key, payload(tag));
            }
        }

        Object payload(int tag) {
            switch (tag) {
                case COMPOUND:
                    return compound();
                case STRING:
                    return string();
                case BYTE:
                    need(1);
                    return d[pos++];
                case INT:
                    return i32();
                case LIST:
                    return list();
                case DOUBLE:
                    return Double.longBitsToDouble(i64());
                case LONG:
                    return i64();
                case FLOAT:
                    return Float.intBitsToFloat(i32());
                case SHORT:
                    return i16();
                case BYTE_ARRAY: {
                    int len = i32();
                    need(len);
                    byte[] out = Arrays.copyOfRange(d, pos, pos + len);
                    pos += len;
                    return out;
                }
                case INT_ARRAY: {
                    int len = i32();
                    need(len, 4);
                    int[] out = new int[len];
                    for (int i = 0; i < len; i++) {
                        out[i] = ((d[pos] & 0xFF) << 24) | ((d[pos + 1] & 0xFF) << 16) | ((d[pos + 2] & 0xFF) << 8) | (d[pos + 3] & 0xFF);
                        pos += 4;
                    }
                    return out;
                }
                case LONG_ARRAY: {
                    int len = i32();
                    need(len, 8);
                    long[] out = new long[len];
                    for (int i = 0; i < len; i++) {
                        long v = 0;
                        for (int j = 0; j < 8; j++) {
                            v = (v << 8) | (d[pos + j] & 0xFF);
                        }
                        out[i] = v;
                        pos += 8;
                    }
                    return out;
                }
                default:
                    throw new NbtFormatException("Unknown tag type: " + tag);
            }
        }

        NbtList list() {
            need(5);
            int elem = d[pos] & 0xFF;
            pos++;
            int len = i32();
            if (len <= 0) {
                return NbtList.typedEmpty(elem);
            }
            if (elem == END || elem > LONG_ARRAY) {
                throw new NbtFormatException("Unknown tag type: " + elem);
            }
            // Cap the preallocation; a corrupt length fails on the first missing byte.
            NbtList out = new NbtList(Math.min(len, 1 << 16));
            enter();
            for (int i = 0; i < len; i++) {
                out.add(payload(elem));
            }
            depth--;
            return out;
        }
    }

    // ------------------------------------------------------------------------------
    // Writing
    // ------------------------------------------------------------------------------

    /** Writes a root compound (uncompressed). */
    public static byte[] write(Object name, Map<String, Object> value) {
        Writer w = new Writer(estimateSize(value));
        w.u8(COMPOUND);
        w.string(name);
        w.compound(value);
        return w.toByteArray();
    }

    private static int estimateSize(Map<String, Object> value) {
        return 1 << 14;
    }

    /** NBT tag id for a value; untyped integers use the smallest type that fits. */
    public static int tagOf(Object v) {
        if (v instanceof Map) {
            return COMPOUND;
        }
        if (v instanceof String || v instanceof RawString) {
            return STRING;
        }
        if (v instanceof Integer) {
            return INT;
        }
        if (v instanceof Byte) {
            return BYTE;
        }
        if (v instanceof List) {
            return LIST;
        }
        if (v instanceof Double) {
            return DOUBLE;
        }
        if (v instanceof Long) {
            return LONG;
        }
        if (v instanceof Float) {
            return FLOAT;
        }
        if (v instanceof Short) {
            return SHORT;
        }
        if (v instanceof long[]) {
            return LONG_ARRAY;
        }
        if (v instanceof int[]) {
            return INT_ARRAY;
        }
        if (v instanceof byte[]) {
            return BYTE_ARRAY;
        }
        if (v instanceof UntypedInt) {
            long x = ((UntypedInt) v).value;
            if (x >= -128 && x <= 127) {
                return BYTE;
            }
            if (x >= -32768 && x <= 32767) {
                return SHORT;
            }
            if (x >= Integer.MIN_VALUE && x <= Integer.MAX_VALUE) {
                return INT;
            }
            return LONG;
        }
        if (v instanceof Boolean) {
            return BYTE;
        }
        throw new NbtFormatException("Cannot determine tag type for " + (v == null ? "null" : v.getClass().getName()));
    }

    static int listElemTag(List<?> values) {
        if (values.isEmpty()) {
            return values instanceof NbtList ? ((NbtList) values).emptyType : 0;
        }
        Object first = values.get(0);
        if (first instanceof UntypedInt) {
            int tag = BYTE;
            for (Object value : values) {
                int t = tagOf(value);
                if (t > tag) {
                    tag = t;
                }
            }
            return tag;
        }
        return tagOf(first);
    }

    private static final class Writer {
        byte[] buf;
        int len;

        Writer(int capacity) {
            buf = new byte[capacity];
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buf, len);
        }

        void ensure(int n) {
            if (len + n > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
        }

        void u8(int v) {
            ensure(1);
            buf[len++] = (byte) v;
        }

        void i16(int v) {
            ensure(2);
            buf[len++] = (byte) (v >> 8);
            buf[len++] = (byte) v;
        }

        void i32(int v) {
            ensure(4);
            buf[len++] = (byte) (v >> 24);
            buf[len++] = (byte) (v >> 16);
            buf[len++] = (byte) (v >> 8);
            buf[len++] = (byte) v;
        }

        void i64(long v) {
            ensure(8);
            for (int s = 56; s >= 0; s -= 8) {
                buf[len++] = (byte) (v >> s);
            }
        }

        void bytes(byte[] b) {
            ensure(b.length);
            System.arraycopy(b, 0, buf, len, b.length);
            len += b.length;
        }

        void string(Object s) {
            byte[] b = encodeString(s);
            if (b.length > 0xFFFF) {
                throw new NbtFormatException("String too long for NBT: " + b.length + " bytes");
            }
            i16(b.length);
            bytes(b);
        }

        void compound(Map<String, Object> map) {
            for (Map.Entry<String, Object> e : map.entrySet()) {
                Object v = e.getValue();
                int tag = tagOf(v);
                u8(tag);
                string(e.getKey());
                payload(tag, v);
            }
            u8(END);
        }

        @SuppressWarnings("unchecked")
        void payload(int tag, Object v) {
            switch (tag) {
                case COMPOUND:
                    if (!(v instanceof Map)) {
                        throw new NbtFormatException("Expected compound");
                    }
                    compound((Map<String, Object>) v);
                    break;
                case STRING:
                    if (!(v instanceof String) && !(v instanceof RawString)) {
                        throw new NbtFormatException("Expected string");
                    }
                    string(v);
                    break;
                case BYTE:
                    u8((int) checkRange(v, -128, 127));
                    break;
                case SHORT:
                    i16((int) checkRange(v, -32768, 32767));
                    break;
                case INT:
                    i32((int) checkRange(v, Integer.MIN_VALUE, Integer.MAX_VALUE));
                    break;
                case LONG:
                    i64(intValue(v));
                    break;
                case FLOAT:
                    i32(Float.floatToRawIntBits((float) floatValue(v)));
                    break;
                case DOUBLE:
                    i64(Double.doubleToRawLongBits(floatValue(v)));
                    break;
                case LIST:
                    if (!(v instanceof List)) {
                        throw new NbtFormatException("Expected list");
                    }
                    list((List<Object>) v);
                    break;
                case BYTE_ARRAY: {
                    byte[] b = (byte[]) v;
                    i32(b.length);
                    bytes(b);
                    break;
                }
                case INT_ARRAY: {
                    int[] a = (int[]) v;
                    i32(a.length);
                    ensure(a.length * 4);
                    for (int x : a) {
                        buf[len++] = (byte) (x >> 24);
                        buf[len++] = (byte) (x >> 16);
                        buf[len++] = (byte) (x >> 8);
                        buf[len++] = (byte) x;
                    }
                    break;
                }
                case LONG_ARRAY: {
                    long[] a = (long[]) v;
                    i32(a.length);
                    ensure(a.length * 8);
                    for (long x : a) {
                        for (int s = 56; s >= 0; s -= 8) {
                            buf[len++] = (byte) (x >> s);
                        }
                    }
                    break;
                }
                default:
                    throw new NbtFormatException("Unknown tag type: " + tag);
            }
        }

        void list(List<Object> values) {
            int tag = listElemTag(values);
            u8(tag);
            i32(values.size());
            Iterator<Object> it = values.iterator();
            while (it.hasNext()) {
                payload(tag, it.next());
            }
        }
    }

    /** A numeric NBT value as an integer (Python's int(), as diffs define it; see DiffEngine). */
    static long intValue(Object v) {
        if (v instanceof UntypedInt) {
            return ((UntypedInt) v).value;
        }
        if (v instanceof Float || v instanceof Double) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new NbtFormatException("Cannot convert " + d + " to an integer");
            }
            return (long) d;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? 1 : 0;
        }
        throw new NbtFormatException("Expected a number, got " + (v == null ? "null" : v.getClass().getSimpleName()));
    }

    static double floatValue(Object v) {
        if (v instanceof UntypedInt) {
            return ((UntypedInt) v).value;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? 1 : 0;
        }
        throw new NbtFormatException("Expected a number, got " + (v == null ? "null" : v.getClass().getSimpleName()));
    }

    private static long checkRange(Object v, long min, long max) {
        long x = intValue(v);
        if (x < min || x > max) {
            throw new NbtFormatException("Value out of range: " + x);
        }
        return x;
    }

    // ------------------------------------------------------------------------------
    // Type identity and exact equality (the diff semantics; see DiffEngine)
    // ------------------------------------------------------------------------------

    public static final int T_NONE = 0, T_BYTE = 1, T_SHORT = 2, T_INT = 3, T_LONG = 4, T_FLOAT = 5,
            T_DOUBLE = 6, T_BYTES = 7, T_STR = 8, T_LIST = 9, T_DICT = 10, T_INTS = 11, T_LONGS = 12,
            T_RAWSTR = 13, T_EMPTYLIST = 14, T_PLAININT = 15, T_BOOL = 16, T_OTHER = 17;

    /** A value's type as diffs see it (Python's type()): two values diff as the same type iff these are equal. */
    public static int pyType(Object v) {
        if (v == null) {
            return T_NONE;
        }
        if (v instanceof Map) {
            return T_DICT;
        }
        if (v instanceof NbtList) {
            return ((NbtList) v).isTypedEmpty() ? T_EMPTYLIST : T_LIST;
        }
        if (v instanceof List) {
            return T_LIST;
        }
        if (v instanceof String) {
            return T_STR;
        }
        if (v instanceof Integer) {
            return T_INT;
        }
        if (v instanceof Byte) {
            return T_BYTE;
        }
        if (v instanceof Short) {
            return T_SHORT;
        }
        if (v instanceof Long) {
            return T_LONG;
        }
        if (v instanceof Float) {
            return T_FLOAT;
        }
        if (v instanceof Double) {
            return T_DOUBLE;
        }
        if (v instanceof long[]) {
            return T_LONGS;
        }
        if (v instanceof int[]) {
            return T_INTS;
        }
        if (v instanceof byte[]) {
            return T_BYTES;
        }
        if (v instanceof RawString) {
            return T_RAWSTR;
        }
        if (v instanceof UntypedInt) {
            return T_PLAININT;
        }
        if (v instanceof Boolean) {
            return T_BOOL;
        }
        return T_OTHER;
    }

    /** Whether a value is a Python int (typed or untyped integer, or bool). */
    public static boolean isPyInt(Object v) {
        return v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long
                || v instanceof UntypedInt || v instanceof Boolean;
    }

    /** Type-, order- and float-bit-strict equality. */
    public static boolean exactEquals(Object a, Object b) {
        int ta = pyType(a);
        if (ta != pyType(b)) {
            return false;
        }
        switch (ta) {
            case T_DICT: {
                Map<?, ?> ma = (Map<?, ?>) a;
                Map<?, ?> mb = (Map<?, ?>) b;
                if (ma.size() != mb.size()) {
                    return false;
                }
                Iterator<? extends Map.Entry<?, ?>> ia = ma.entrySet().iterator();
                Iterator<? extends Map.Entry<?, ?>> ib = mb.entrySet().iterator();
                while (ia.hasNext()) {
                    Map.Entry<?, ?> ea = ia.next();
                    Map.Entry<?, ?> eb = ib.next();
                    if (!ea.getKey().equals(eb.getKey())) {
                        return false;
                    }
                }
                for (Map.Entry<?, ?> e : ma.entrySet()) {
                    if (!exactEquals(e.getValue(), mb.get(e.getKey()))) {
                        return false;
                    }
                }
                return true;
            }
            case T_LIST:
            case T_EMPTYLIST: {
                List<?> la = (List<?>) a;
                List<?> lb = (List<?>) b;
                if (la.size() != lb.size()) {
                    return false;
                }
                if (ta == T_EMPTYLIST && ((NbtList) a).emptyType != ((NbtList) b).emptyType) {
                    return false;
                }
                for (int i = 0; i < la.size(); i++) {
                    if (!exactEquals(la.get(i), lb.get(i))) {
                        return false;
                    }
                }
                return true;
            }
            case T_FLOAT:
            case T_DOUBLE:
                return Double.doubleToRawLongBits(((Number) a).doubleValue()) == Double.doubleToRawLongBits(((Number) b).doubleValue());
            case T_BYTES:
                return Arrays.equals((byte[]) a, (byte[]) b);
            case T_INTS:
                return Arrays.equals((int[]) a, (int[]) b);
            case T_LONGS:
                return Arrays.equals((long[]) a, (long[]) b);
            case T_NONE:
                return true;
            default:
                return a.equals(b);
        }
    }
}
