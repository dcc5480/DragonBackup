package com.example.mcbackup.core.diff;

import com.example.mcbackup.core.io.Compression;
import com.example.mcbackup.core.nbt.Nbt;
import com.example.mcbackup.core.nbt.NbtList;
import com.example.mcbackup.core.nbt.RawString;
import com.example.mcbackup.core.nbt.UntypedInt;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stored diff format: msgpack, compressed with zlib or a store dictionary (see
 * {@link DiffDictionaries}), of
 * {@code {"base": ..., "ops": [{"p": path, "o": op, "v": value}, ...], "file": {...}}}.
 *
 * <p>NBT scalars are msgpack extension types carrying their tag type (1-5, payload is the
 * msgpack integer or big-endian float); doubles and untyped values are plain msgpack
 * numbers. Arrays are {@code {"_type": "IntArray", "data": [...]}} maps (ByteArray data is
 * binary), raw strings are extension 8 and typed empty lists extension 9.
 */
public final class DiffCodec {
    static final int EXT_RAW_STRING = 8;
    static final int EXT_EMPTY_LIST = 9;

    private DiffCodec() {
    }

    /** The msgpack bytes (before zlib) of a diff. */
    public static byte[] packMsg(Diff diff) {
        MsgPack.Writer w = new MsgPack.Writer();
        w.mapHeader(diff.hasFileMeta ? 3 : 2);
        w.string("base");
        w.string(diff.base);
        w.string("ops");
        w.arrayHeader(diff.ops.size());
        for (Op op : diff.ops) {
            w.mapHeader(3);
            w.string("p");
            w.string(op.path);
            w.string("o");
            w.string(op.kind.wire);
            w.string("v");
            if (op.kind.hasNbtValue()) {
                writeNbt(w, op.value);
            } else {
                writeStructural(w, op.value);
            }
        }
        if (diff.hasFileMeta) {
            w.string("file");
            w.mapHeader(2);
            w.string("root");
            writeNbtString(w, diff.fileRoot);
            w.string("container");
            w.string(diff.fileContainer);
        }
        return w.toByteArray();
    }

    /** A diff as stored without a dictionary (zlib). */
    public static byte[] serialize(Diff diff) {
        return Compression.zlibCompress(packMsg(diff), 6);
    }

    /** A diff as stored, compressed with the store's current dictionary if it has one. */
    public static byte[] serialize(Diff diff, DiffDictionaries dictionaries) {
        return dictionaries.encode(packMsg(diff));
    }

    private static void writeNbtString(MsgPack.Writer w, Object s) {
        // A root name that is not valid text is packed by Python as its lossy text.
        w.string(s instanceof RawString ? s.toString() : (String) s);
    }

    @SuppressWarnings("unchecked")
    static void writeNbt(MsgPack.Writer w, Object v) {
        if (v == null) {
            w.nil();
        } else if (v instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) v;
            w.mapHeader(m.size());
            for (Map.Entry<String, Object> e : m.entrySet()) {
                w.string(e.getKey());
                writeNbt(w, e.getValue());
            }
        } else if (v instanceof NbtList && ((NbtList) v).isTypedEmpty()) {
            w.ext(EXT_EMPTY_LIST, new byte[]{(byte) ((NbtList) v).emptyType});
        } else if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            w.arrayHeader(l.size());
            for (Object item : l) {
                writeNbt(w, item);
            }
        } else if (v instanceof String) {
            w.string((String) v);
        } else if (v instanceof Byte) {
            w.ext(Nbt.BYTE, MsgPack.packInt((Byte) v));
        } else if (v instanceof Short) {
            w.ext(Nbt.SHORT, MsgPack.packInt((Short) v));
        } else if (v instanceof Integer) {
            w.ext(Nbt.INT, MsgPack.packInt((Integer) v));
        } else if (v instanceof Long) {
            w.ext(Nbt.LONG, MsgPack.packInt((Long) v));
        } else if (v instanceof Float) {
            int bits = Float.floatToRawIntBits((Float) v);
            w.ext(Nbt.FLOAT, new byte[]{(byte) (bits >>> 24), (byte) (bits >>> 16), (byte) (bits >>> 8), (byte) bits});
        } else if (v instanceof Double) {
            w.float64((Double) v);
        } else if (v instanceof UntypedInt) {
            w.integer(((UntypedInt) v).value);
        } else if (v instanceof Boolean) {
            w.bool((Boolean) v);
        } else if (v instanceof RawString) {
            w.ext(EXT_RAW_STRING, ((RawString) v).raw);
        } else if (v instanceof byte[]) {
            w.mapHeader(2);
            w.string("_type");
            w.string("ByteArray");
            w.string("data");
            w.bin((byte[]) v);
        } else if (v instanceof int[]) {
            int[] a = (int[]) v;
            w.mapHeader(2);
            w.string("_type");
            w.string("IntArray");
            w.string("data");
            w.arrayHeader(a.length);
            for (int x : a) {
                w.integer(x);
            }
        } else if (v instanceof long[]) {
            long[] a = (long[]) v;
            w.mapHeader(2);
            w.string("_type");
            w.string("LongArray");
            w.string("data");
            w.arrayHeader(a.length);
            for (long x : a) {
                w.integer(x);
            }
        } else if (v instanceof MsgPack.Ext) {
            MsgPack.Ext e = (MsgPack.Ext) v;
            w.ext(e.type, e.data);
        } else {
            throw new IllegalArgumentException("Cannot serialize " + v.getClass().getName());
        }
    }

    @SuppressWarnings("unchecked")
    static void writeStructural(MsgPack.Writer w, Object v) {
        if (v == null) {
            w.nil();
        } else if (v instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) v;
            w.mapHeader(m.size());
            for (Map.Entry<String, Object> e : m.entrySet()) {
                w.string(e.getKey());
                writeStructural(w, e.getValue());
            }
        } else if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            w.arrayHeader(l.size());
            for (Object item : l) {
                writeStructural(w, item);
            }
        } else if (v instanceof long[]) {
            long[] a = (long[]) v;
            w.arrayHeader(a.length);
            for (long x : a) {
                w.integer(x);
            }
        } else if (v instanceof Long || v instanceof Integer) {
            w.integer(((Number) v).longValue());
        } else if (v instanceof String) {
            w.string((String) v);
        } else {
            throw new IllegalArgumentException("Cannot serialize structural value " + v.getClass().getName());
        }
    }

    // ------------------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------------------

    /** A stored diff that uses no dictionary. */
    public static Diff deserialize(byte[] stored) throws IOException {
        return deserialize(stored, NO_DICTIONARIES);
    }

    private static final DiffDictionaries NO_DICTIONARIES = new DiffDictionaries();

    public static Diff deserialize(byte[] stored, DiffDictionaries dictionaries) throws IOException {
        byte[] msg = dictionaries.decode(stored);
        Diff diff = unpackMsg(msg);
        diff.serialized = stored;
        return diff;
    }

    @SuppressWarnings("unchecked")
    public static Diff unpackMsg(byte[] msg) throws IOException {
        Object top = MsgPack.unpack(msg);
        if (!(top instanceof Map)) {
            throw new IOException("Diff is not a map");
        }
        Map<Object, Object> obj = (Map<Object, Object>) top;
        Object base = obj.get("base");
        Object rawOps = obj.get("ops");
        if (!(rawOps instanceof List)) {
            throw new IOException("Diff has no operations list");
        }
        List<Op> ops = new ArrayList<>();
        for (Object item : (List<Object>) rawOps) {
            Map<Object, Object> m = (Map<Object, Object>) item;
            String path = (String) m.get("p");
            Op.Kind kind = Op.Kind.fromWire((String) m.get("o"));
            Object value = m.get("v");
            ops.add(new Op(path, kind, kind.hasNbtValue() ? toNbt(value) : toStructural(value)));
        }
        Object file = obj.get("file");
        if (file instanceof Map) {
            Map<Object, Object> f = (Map<Object, Object>) file;
            return new Diff(base == null ? null : base.toString(), ops, true, f.get("root"), (String) f.get("container"));
        }
        return new Diff(base == null ? null : base.toString(), ops);
    }

    /** Structural values keep msgpack's decoded form, with map keys as Strings. */
    @SuppressWarnings("unchecked")
    static Object toStructural(Object v) {
        if (v instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<Object, Object> e : ((Map<Object, Object>) v).entrySet()) {
                out.put(String.valueOf(e.getKey()), toStructural(e.getValue()));
            }
            return out;
        }
        if (v instanceof List) {
            List<Object> out = new ArrayList<>();
            for (Object item : (List<Object>) v) {
                out.add(toStructural(item));
            }
            return out;
        }
        return v;
    }

    /** Converts decoded msgpack to NBT values (_deserialize_value plus the ext hook). */
    @SuppressWarnings("unchecked")
    static Object toNbt(Object v) throws IOException {
        if (v instanceof Map) {
            Map<Object, Object> m = (Map<Object, Object>) v;
            if (m.containsKey("_type")) {
                Object type = m.get("_type");
                if ("IntArray".equals(type) || "LongArray".equals(type) || "ByteArray".equals(type) || "bytes".equals(type)) {
                    if (!m.containsKey("data")) {
                        throw new IOException("Array value without data");
                    }
                    Object data = m.get("data");
                    if ("IntArray".equals(type)) {
                        List<Object> l = (List<Object>) data;
                        int[] out = new int[l.size()];
                        for (int i = 0; i < out.length; i++) {
                            long x = (Long) l.get(i);
                            if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE) {
                                throw new IOException("IntArray value out of range");
                            }
                            out[i] = (int) x;
                        }
                        return out;
                    }
                    if ("LongArray".equals(type)) {
                        List<Object> l = (List<Object>) data;
                        long[] out = new long[l.size()];
                        for (int i = 0; i < out.length; i++) {
                            out[i] = (Long) l.get(i);
                        }
                        return out;
                    }
                    if (data instanceof byte[]) {
                        return data;
                    }
                    List<Object> l = (List<Object>) data;
                    byte[] out = new byte[l.size()];
                    for (int i = 0; i < out.length; i++) {
                        out[i] = (byte) (long) (Long) l.get(i);
                    }
                    return out;
                }
            }
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<Object, Object> e : m.entrySet()) {
                if (!(e.getKey() instanceof String)) {
                    throw new IOException("Non-string compound key in diff");
                }
                out.put((String) e.getKey(), toNbt(e.getValue()));
            }
            return out;
        }
        if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            NbtList out = new NbtList(l.size());
            for (Object item : l) {
                out.add(toNbt(item));
            }
            return out;
        }
        if (v instanceof Long) {
            return new UntypedInt((Long) v);
        }
        if (v instanceof MsgPack.Ext) {
            MsgPack.Ext e = (MsgPack.Ext) v;
            switch (e.type) {
                case EXT_RAW_STRING:
                    return new RawString(e.data);
                case EXT_EMPTY_LIST:
                    return NbtList.typedEmpty(e.data[0] & 0xFF);
                case Nbt.BYTE:
                case Nbt.SHORT:
                case Nbt.INT:
                case Nbt.LONG: {
                    Object n = MsgPack.unpack(e.data);
                    if (!(n instanceof Long)) {
                        throw new IOException("Bad typed integer in diff");
                    }
                    long x = (Long) n;
                    switch (e.type) {
                        case Nbt.BYTE:
                            if (x < -128 || x > 127) {
                                throw new IOException("Byte out of range");
                            }
                            return (byte) x;
                        case Nbt.SHORT:
                            if (x < -32768 || x > 32767) {
                                throw new IOException("Short out of range");
                            }
                            return (short) x;
                        case Nbt.INT:
                            if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE) {
                                throw new IOException("Int out of range");
                            }
                            return (int) x;
                        default:
                            return x;
                    }
                }
                case Nbt.FLOAT: {
                    byte[] b = e.data;
                    int bits = ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
                    return Float.intBitsToFloat(bits);
                }
                case Nbt.DOUBLE: {
                    long bits = 0;
                    for (int i = 0; i < 8; i++) {
                        bits = (bits << 8) | (e.data[i] & 0xFF);
                    }
                    return Double.longBitsToDouble(bits);
                }
                default:
                    return e;
            }
        }
        return v;
    }
}
