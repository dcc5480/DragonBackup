package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.RawString;
import io.github.dcc5480.dragonbackup.core.nbt.UntypedInt;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stored diff formats (see {@link DiffDictionaries} for the compression around them).
 *
 * <p>Store format 4 (what this engine writes, tag 0x02): the compact layout
 * {@code [base, ops]} or {@code [base, ops, file]}, base ":N" as the integer N, each op
 * {@code [shared, code, piece, ..., value]}: the path cut before each '.' and '[' (a
 * backslash escapes the next character), listing only the pieces after the first
 * {@code shared} ones of the previous op's path; a piece [N] (canonical, below 2^31) is the
 * integer N, a later piece .key the string "key", any other piece its text (a string when
 * first, else extension 10); code numbers the operation ({@link Op.Kind} order); an
 * array_patch value becomes {@code [type code, gaps, values]} (values as bytes for
 * ByteArray).
 *
 * <p>Store format 12 chunk diffs made with block palettes in one form (tag 0x03,
 * Diff.namedPalettes): the same layout, {@code [base, ops, form]} with form the integer
 * Level2.FORM_* of the version the diff makes.
 *
 * <p>Store format 3 (tag 0x01) and 2 (zlib): msgpack of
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

    /** A diff as stored: the compact layout, compressed with the current dictionary. */
    public static byte[] serialize(Diff diff) {
        return DiffDictionaries.encodeCompact(packCompact(diff), diff.namedPalettes ? DiffDictionaries.NAMED_TAG : DiffDictionaries.COMPACT_TAG);
    }

    static final int EXT_PATH_PIECE = 10;
    private static final String[] PATCH_TYPES = {"ByteArray", "IntArray", "LongArray"};

    /** A diff path cut before each '.' and '[' (a backslash escapes the next character). */
    public static List<String> pathPieces(String path) {
        List<String> pieces = new ArrayList<>();
        int start = 0;
        int i = 0;
        int n = path.length();
        while (i < n) {
            char c = path.charAt(i);
            if (c == '\\' && i + 1 < n) {
                i += 2;
                continue;
            }
            if ((c == '.' || c == '[') && i > start) {
                pieces.add(path.substring(start, i));
                start = i;
            }
            i++;
        }
        if (start < n) {
            pieces.add(path.substring(start));
        }
        return pieces;
    }

    /** N for a piece [N] written canonically, below 2^31; otherwise -1. */
    private static long pieceIndex(String piece) {
        int n = piece.length();
        if (n < 3 || piece.charAt(0) != '[' || piece.charAt(n - 1) != ']') {
            return -1;
        }
        if (n > 3 && piece.charAt(1) == '0') {
            return -1;
        }
        if (n - 2 > 10) {
            return -1;
        }
        long value = 0;
        for (int i = 1; i < n - 1; i++) {
            char c = piece.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value < (1L << 31) ? value : -1;
    }

    /** The compact (store format 4) msgpack of a diff, before compression. */
    public static byte[] packCompact(Diff diff) {
        MsgPack.Writer w = new MsgPack.Writer();
        if (diff.namedPalettes && diff.hasFileMeta) {
            throw new IllegalArgumentException("Only chunk diffs have block palette forms");
        }
        w.arrayHeader(diff.hasFileMeta || diff.namedPalettes ? 3 : 2);
        String base = diff.base;
        if (base != null && canonicalVersionRef(base)) {
            w.integer(Long.parseLong(base.substring(1)));
        } else if (base == null) {
            w.nil();
        } else {
            w.string(base);
        }
        w.arrayHeader(diff.ops.size());
        List<String> previous = new ArrayList<>();
        for (Op op : diff.ops) {
            List<String> pieces = pathPieces(op.path);
            int shared = 0;
            int limit = Math.min(pieces.size(), previous.size());
            while (shared < limit && pieces.get(shared).equals(previous.get(shared))) {
                shared++;
            }
            w.arrayHeader(3 + pieces.size() - shared);
            w.integer(shared);
            w.integer(op.kind.ordinal());
            for (int i = shared; i < pieces.size(); i++) {
                writePiece(w, pieces.get(i), i);
            }
            if (op.kind == Op.Kind.ARRAY_PATCH && writeCompactPatch(w, op.value)) {
                // written
            } else if (op.kind.hasNbtValue()) {
                writeNbt(w, op.value);
            } else {
                writeStructural(w, op.value);
            }
            previous = pieces;
        }
        if (diff.hasFileMeta) {
            w.mapHeader(2);
            w.string("root");
            writeNbtString(w, diff.fileRoot);
            w.string("container");
            w.string(diff.fileContainer);
        } else if (diff.namedPalettes) {
            w.integer(diff.paletteForm);  // [base, ops, form]
        }
        return w.toByteArray();
    }

    /** ":N" with N a canonical non-negative decimal that fits a long. */
    private static boolean canonicalVersionRef(String base) {
        int n = base.length();
        if (n < 2 || n > 19 || base.charAt(0) != ':' || (n > 2 && base.charAt(1) == '0')) {
            return false;
        }
        for (int i = 1; i < n; i++) {
            char c = base.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static void writePiece(MsgPack.Writer w, String piece, int position) {
        long index = pieceIndex(piece);
        if (index >= 0) {
            w.integer(index);
        } else if (position > 0 && piece.startsWith(".")) {
            w.string(piece.substring(1));
        } else if (position == 0) {
            w.string(piece);
        } else {
            w.ext(EXT_PATH_PIECE, MsgPack.utf8Strict(piece));
        }
    }

    /** Writes [type code, gaps, values] for a well-formed array_patch value; false if not. */
    @SuppressWarnings("unchecked")
    private static boolean writeCompactPatch(MsgPack.Writer w, Object value) {
        if (!(value instanceof Map)) {
            return false;
        }
        Map<String, Object> m = (Map<String, Object>) value;
        if (m.size() != 2 || !(m.get("type") instanceof String) || !(m.get("patches") instanceof List)) {
            return false;
        }
        int code = java.util.Arrays.asList(PATCH_TYPES).indexOf(m.get("type"));
        if (code < 0) {
            return false;
        }
        List<Object> patches = (List<Object>) m.get("patches");
        long[] gaps = new long[patches.size()];
        long[] values = new long[patches.size()];
        long previous = 0;
        for (int i = 0; i < gaps.length; i++) {
            Object p = patches.get(i);
            if (!(p instanceof List) || ((List<Object>) p).size() != 2) {
                return false;
            }
            Object index = ((List<Object>) p).get(0);
            Object item = ((List<Object>) p).get(1);
            if (!(index instanceof Long) || !(item instanceof Long)) {
                return false;
            }
            long v = (Long) item;
            if (code == 0 && (v < -128 || v > 127)) {
                return false;
            }
            gaps[i] = (Long) index - previous;
            values[i] = v;
            previous = (Long) index;
        }
        w.arrayHeader(3);
        w.integer(code);
        w.arrayHeader(gaps.length);
        for (long g : gaps) {
            w.integer(g);
        }
        if (code == 0) {
            byte[] b = new byte[values.length];
            for (int i = 0; i < b.length; i++) {
                b[i] = (byte) values[i];
            }
            w.bin(b);
        } else {
            w.arrayHeader(values.length);
            for (long v : values) {
                w.integer(v);
            }
        }
        return true;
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

    /** A stored diff, in any format. */
    /**
     * The base version a stored diff names ({@link Diff#baseVersion}), inflating only the
     * start of a compact diff when its base is a plain number.
     */
    public static Integer baseVersion(byte[] stored) throws IOException {
        if (DiffDictionaries.isCompact(stored)) {
            byte[] h = DiffDictionaries.decode(stored, 6);
            int top = h.length > 0 ? h[0] & 0xFF : 0;
            if ((top == 0x92 || top == 0x93) && h.length > 1) {  // [base, ops(, file)]
                int b = h[1] & 0xFF;
                if (b <= 0x7f) {
                    return b;
                } else if (b == 0xcc && h.length > 2) {
                    return h[2] & 0xFF;
                } else if (b == 0xcd && h.length > 3) {
                    return (h[2] & 0xFF) << 8 | h[3] & 0xFF;
                } else if (b == 0xce && h.length > 5 && h[2] >= 0) {
                    return (h[2] & 0xFF) << 24 | (h[3] & 0xFF) << 16 | (h[4] & 0xFF) << 8 | h[5] & 0xFF;
                }
            }
        }
        return deserialize(stored).baseVersion();
    }

    public static Diff deserialize(byte[] stored) throws IOException {
        byte[] msg = DiffDictionaries.decode(stored);
        Diff diff = DiffDictionaries.isCompact(stored) ? unpackCompact(msg) : unpackMsg(msg);
        diff.serialized = stored;
        diff.compact = DiffDictionaries.isCompact(stored);
        diff.namedPalettes = DiffDictionaries.isNamed(stored);
        if (diff.namedPalettes && diff.hasFileMeta) {
            throw new IOException("A diff with block palette forms names a file");
        }
        return diff;
    }

    @SuppressWarnings("unchecked")
    public static Diff unpackCompact(byte[] msg) throws IOException {
        Object top = MsgPack.unpack(msg);
        if (!(top instanceof List) || (((List<Object>) top).size() != 2 && ((List<Object>) top).size() != 3)) {
            throw new IOException("Compact diff is not [base, ops(, file)]");
        }
        List<Object> obj = (List<Object>) top;
        Object rawBase = obj.get(0);
        String base = rawBase instanceof Long ? ":" + rawBase : rawBase == null ? null : rawBase.toString();
        if (!(obj.get(1) instanceof List)) {
            throw new IOException("Compact diff has no operations list");
        }
        List<Op> ops = new ArrayList<>();
        List<String> previous = new ArrayList<>();
        Op.Kind[] kinds = Op.Kind.values();
        for (Object item : (List<Object>) obj.get(1)) {
            if (!(item instanceof List) || ((List<Object>) item).size() < 3) {
                throw new IOException("Compact diff op is too short");
            }
            List<Object> entry = (List<Object>) item;
            long shared = (Long) entry.get(0);
            long code = (Long) entry.get(1);
            if (shared < 0 || shared > previous.size()) {
                throw new IOException("Compact diff shares more path than the previous op has");
            }
            if (code < 0 || code >= kinds.length) {
                throw new IOException("Unknown diff operation code " + code);
            }
            List<String> pieces = new ArrayList<>(previous.subList(0, (int) shared));
            StringBuilder path = new StringBuilder();
            for (String p : pieces) {
                path.append(p);
            }
            for (int i = 2; i < entry.size() - 1; i++) {
                String piece = decodePiece(entry.get(i), pieces.size());
                pieces.add(piece);
                path.append(piece);
            }
            Op.Kind kind = kinds[(int) code];
            Object value = entry.get(entry.size() - 1);
            Object decoded;
            if (kind == Op.Kind.ARRAY_PATCH && value instanceof List) {
                decoded = expandPatch((List<Object>) value);
            } else {
                decoded = kind.hasNbtValue() ? toNbt(value) : toStructural(value);
            }
            ops.add(new Op(path.toString(), kind, decoded));
            previous = pieces;
        }
        if (obj.size() == 3 && obj.get(2) instanceof Map) {
            Map<Object, Object> f = (Map<Object, Object>) obj.get(2);
            return new Diff(base, ops, true, f.get("root"), (String) f.get("container"));
        }
        Diff diff = new Diff(base, ops);
        if (obj.size() == 3) {
            if (!(obj.get(2) instanceof Long) || (Long) obj.get(2) < 0 || (Long) obj.get(2) > 255) {
                throw new IOException("Compact diff's third part is neither a file nor a block palette form");
            }
            diff.paletteForm = (int) (long) (Long) obj.get(2);
        }
        return diff;
    }

    private static String decodePiece(Object token, int position) throws IOException {
        if (token instanceof Long) {
            return "[" + token + "]";
        }
        if (token instanceof String) {
            return position == 0 ? (String) token : "." + token;
        }
        if (token instanceof MsgPack.Ext && ((MsgPack.Ext) token).type == EXT_PATH_PIECE) {
            return new String(((MsgPack.Ext) token).data, java.nio.charset.StandardCharsets.UTF_8);
        }
        throw new IOException("Bad path piece in diff");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> expandPatch(List<Object> value) throws IOException {
        if (value.size() != 3 || !(value.get(0) instanceof Long) || !(value.get(1) instanceof List)) {
            throw new IOException("Bad compact array patch");
        }
        long code = (Long) value.get(0);
        if (code < 0 || code >= PATCH_TYPES.length) {
            throw new IOException("Bad compact array patch type");
        }
        List<Object> gaps = (List<Object>) value.get(1);
        long[] items;
        if (code == 0) {
            byte[] b = (byte[]) value.get(2);
            items = new long[b.length];
            for (int i = 0; i < b.length; i++) {
                items[i] = b[i];
            }
        } else {
            List<Object> l = (List<Object>) value.get(2);
            items = new long[l.size()];
            for (int i = 0; i < items.length; i++) {
                items[i] = (Long) l.get(i);
            }
        }
        if (items.length != gaps.size()) {
            throw new IOException("Array patch gaps and values differ in length");
        }
        List<Object> patches = new ArrayList<>(items.length);
        long index = 0;
        for (int i = 0; i < items.length; i++) {
            index += (Long) gaps.get(i);
            List<Object> pair = new ArrayList<>(2);
            pair.add(index);
            pair.add(items[i]);
            patches.add(pair);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", PATCH_TYPES[(int) code]);
        out.put("patches", patches);
        return out;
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
