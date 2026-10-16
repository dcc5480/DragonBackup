package io.github.dcc5480.dragonbackup.core.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON reader/writer for manifests. Objects are LinkedHashMap (order kept),
 * arrays ArrayList, integers Long, other numbers Double. A snapshot payload's region
 * entries are read as ChunkMap, and payloads are read from and written to streams: a
 * payload has a value per chunk of the world, and neither its text nor a map per chunk is
 * ever held whole.
 */
public final class Json {
    private Json() {
    }

    // Where an object is in a payload, which decides what it is read as.
    private static final int PLAIN = 0;
    private static final int PAYLOAD = 1;
    private static final int REGIONS = 2;
    private static final int CHUNKS = 3;

    public static Object parse(String text) throws IOException {
        Parser p = new Parser(text.getBytes(StandardCharsets.UTF_8));
        return p.document(PLAIN);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) throws IOException {
        return parseObject(text.getBytes(StandardCharsets.UTF_8));
    }

    /** A JSON object from its UTF-8 text. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(byte[] utf8) throws IOException {
        Object v = new Parser(utf8).document(PLAIN);
        if (!(v instanceof Map)) {
            throw new IOException("JSON value is not an object");
        }
        return (Map<String, Object>) v;
    }

    /**
     * A snapshot payload ({"regions": {region: entry}, ...}), or with regionsAtTop a regions
     * file of an older store ({region: entry}), its region entries as ChunkMap.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parsePayload(InputStream in, boolean regionsAtTop) throws IOException {
        Object v = new Parser(in).document(regionsAtTop ? REGIONS : PAYLOAD);
        if (!(v instanceof Map)) {
            throw new IOException("JSON value is not an object");
        }
        return (Map<String, Object>) v;
    }

    private static final class Parser {
        private final InputStream in;
        private final byte[] buf;
        private int pos;
        private int lim;
        /** Bytes read before buf[0], for error offsets. */
        private long before;
        private final StringBuilder sb = new StringBuilder();

        Parser(byte[] data) {
            in = null;
            buf = data;
            lim = data.length;
        }

        Parser(InputStream in) {
            this.in = in;
            buf = new byte[1 << 16];
        }

        Object document(int context) throws IOException {
            ws();
            Object v = value(context);
            ws();
            if (peek() >= 0) {
                throw error("Trailing data in JSON");
            }
            return v;
        }

        private int peek() throws IOException {
            if (pos >= lim && !fill()) {
                return -1;
            }
            return buf[pos] & 0xFF;
        }

        private int read() throws IOException {
            if (pos >= lim && !fill()) {
                return -1;
            }
            return buf[pos++] & 0xFF;
        }

        private boolean fill() throws IOException {
            if (in == null) {
                return false;
            }
            before += lim;
            pos = 0;
            lim = 0;
            int n = in.read(buf, 0, buf.length);
            if (n > 0) {
                lim = n;
            }
            return n > 0;
        }

        /** Makes at least k bytes readable without refilling, if the input has them. */
        private void ensure(int k) throws IOException {
            if (lim - pos >= k || in == null) {
                return;
            }
            int left = lim - pos;
            System.arraycopy(buf, pos, buf, 0, left);
            before += pos;
            pos = 0;
            lim = left;
            while (lim < k) {
                int n = in.read(buf, lim, buf.length - lim);
                if (n <= 0) {
                    return;
                }
                lim += n;
            }
        }

        private void ws() throws IOException {
            while (true) {
                int c = peek();
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    pos++;
                } else {
                    return;
                }
            }
        }

        IOException error(String msg) {
            return new IOException(msg + " at offset " + (before + pos));
        }

        Object value(int context) throws IOException {
            int c = peek();
            switch (c) {
                case -1:
                    throw error("Unexpected end of JSON");
                case '{':
                    return context == CHUNKS ? chunks() : object(context);
                case '[':
                    return array();
                case '"':
                    pos++;
                    return string();
                case 't':
                    expect("true");
                    return Boolean.TRUE;
                case 'f':
                    expect("false");
                    return Boolean.FALSE;
                case 'n':
                    expect("null");
                    return null;
                case 'N':
                    expect("NaN");
                    return Double.NaN;
                case 'I':
                    expect("Infinity");
                    return Double.POSITIVE_INFINITY;
                default:
                    return number();
            }
        }

        void expect(String word) throws IOException {
            for (int i = 0; i < word.length(); i++) {
                if (read() != word.charAt(i)) {
                    throw error("Invalid JSON literal");
                }
            }
        }

        private void expectChar(char c, String what) throws IOException {
            ws();
            if (peek() != c) {
                throw error("Expected " + what);
            }
            pos++;
        }

        /** After a member: true at '}' (consumed), false at ',' (consumed). */
        private boolean endOfObject() throws IOException {
            ws();
            int c = read();
            if (c == '}') {
                return true;
            }
            if (c != ',') {
                throw error(c < 0 ? "Unterminated object" : "Expected ',' or '}'");
            }
            return false;
        }

        Map<String, Object> object(int context) throws IOException {
            Map<String, Object> out = new LinkedHashMap<>();
            pos++;
            ws();
            if (peek() == '}') {
                pos++;
                return out;
            }
            do {
                expectChar('"', "object key");
                String key = string();
                expectChar(':', "':'");
                ws();
                int child = context == REGIONS ? CHUNKS : context == PAYLOAD && key.equals("regions") ? REGIONS : PLAIN;
                out.put(key, value(child));
            } while (!endOfObject());
            return out;
        }

        /** A region entry; values in it that are objects (re-saved chunks' rows) too. */
        ChunkMap chunks() throws IOException {
            ChunkMap out = new ChunkMap();
            pos++;
            ws();
            if (peek() == '}') {
                pos++;
                return out;
            }
            do {
                expectChar('"', "object key");
                int index = chunkKey();
                String key = index >= 0 ? null : string();
                expectChar(':', "':'");
                ws();
                long code = ChunkMap.ODD_CODE;
                if (index >= 0) {
                    int c = peek();
                    if (c >= '0' && c <= '9') {
                        code = plainLong();
                    } else if (c == '"') {
                        code = reference();
                    } else if (c == 'n') {
                        expect("null");
                        code = ChunkMap.NULL_CODE;
                    }
                }
                if (code != ChunkMap.ODD_CODE) {
                    out.putCode(index, code);
                } else {
                    out.put(index >= 0 ? ChunkMap.key(index) : key, value(CHUNKS));
                }
            } while (!endOfObject());
            return out.trim();
        }

        /** After a key's opening quote: its chunk index if it is "x,z" (consumed), else -1. */
        private int chunkKey() throws IOException {
            ensure(8);
            int x = coordinate(pos, ',');
            if (x < 0) {
                return -1;
            }
            int afterX = pos + (x >= 10 ? 3 : 2);
            int z = coordinate(afterX, '"');
            if (z < 0) {
                return -1;
            }
            pos = afterX + (z >= 10 ? 3 : 2);
            return x + 32 * z;
        }

        /** 0 to 31 written at p without leading zeros and followed by end, else -1. */
        private int coordinate(int p, char end) {
            if (p >= lim || buf[p] < '0' || buf[p] > '9') {
                return -1;
            }
            int v = buf[p] - '0';
            if (p + 1 < lim && buf[p + 1] >= '0' && buf[p + 1] <= '9') {
                if (v == 0) {
                    return -1;
                }
                v = v * 10 + (buf[p + 1] - '0');
                p++;
            }
            return v <= 31 && p + 1 < lim && buf[p + 1] == end ? v : -1;
        }

        /** A non-negative integer as manifests write it (consumed), else ODD_CODE (nothing consumed). */
        private long plainLong() throws IOException {
            ensure(24);
            int p = pos;
            long v = 0;
            while (p < lim && buf[p] >= '0' && buf[p] <= '9' && p - pos < 18) {
                v = v * 10 + (buf[p++] - '0');
            }
            int len = p - pos;
            if (len > 1 && buf[pos] == '0') {
                return ChunkMap.ODD_CODE;
            }
            if (p < lim) {
                byte b = buf[p];
                if ((b >= '0' && b <= '9') || b == '.' || b == 'e' || b == 'E' || b == '+' || b == '-') {
                    return ChunkMap.ODD_CODE;
                }
            }
            long code = ChunkMap.encode(v);
            if (code != ChunkMap.ODD_CODE) {
                pos = p;
            }
            return code;
        }

        /** A chunk reference string ("D:v", "D:v:base", "R:v", "RD:v", "RD:v:base"; consumed), else ODD_CODE. */
        private long reference() throws IOException {
            ensure(32);
            int p = pos + 1;
            int kind;
            if (p + 1 < lim && buf[p] == 'D' && buf[p + 1] == ':') {
                kind = ChunkMap.D;
                p += 2;
            } else if (p + 2 < lim && buf[p] == 'R' && buf[p + 1] == 'D' && buf[p + 2] == ':') {
                kind = ChunkMap.RD;
                p += 3;
            } else if (p + 1 < lim && buf[p] == 'R' && buf[p + 1] == ':') {
                kind = ChunkMap.R;
                p += 2;
            } else {
                return ChunkMap.ODD_CODE;
            }
            p = digits(p, (1L << 31) - 1);
            if (p < 0) {
                return ChunkMap.ODD_CODE;
            }
            long version = digitsValue;
            long base = 0;
            if (p < lim && buf[p] == ':') {
                if (kind == ChunkMap.R) {
                    return ChunkMap.ODD_CODE;
                }
                p = digits(p + 1, (1L << 30) - 1);
                if (p < 0) {
                    return ChunkMap.ODD_CODE;
                }
                base = digitsValue;
                kind = kind == ChunkMap.D ? ChunkMap.D_BASE : ChunkMap.RD_BASE;
            }
            if (p >= lim || buf[p] != '"') {
                return ChunkMap.ODD_CODE;
            }
            pos = p + 1;
            return ChunkMap.code(kind, version, base);
        }

        private long digitsValue;

        /** Digits from p, without leading zeros, at most max, into digitsValue: the position after, or -1. */
        private int digits(int p, long max) {
            int start = p;
            long v = 0;
            while (p < lim && buf[p] >= '0' && buf[p] <= '9' && p - start < 11) {
                v = v * 10 + (buf[p++] - '0');
            }
            int len = p - start;
            if (len == 0 || len > 10 || (len > 1 && buf[start] == '0') || v > max) {
                return -1;
            }
            digitsValue = v;
            return p;
        }

        List<Object> array() throws IOException {
            List<Object> out = new ArrayList<>();
            pos++;
            ws();
            if (peek() == ']') {
                pos++;
                return out;
            }
            while (true) {
                ws();
                out.add(value(PLAIN));
                ws();
                int c = read();
                if (c == ']') {
                    return out;
                }
                if (c != ',') {
                    throw error(c < 0 ? "Unterminated array" : "Expected ',' or ']'");
                }
            }
        }

        /** After the opening quote. */
        String string() throws IOException {
            // Most strings: ASCII without escapes, within the buffer.
            for (int p = pos; p < lim; p++) {
                byte b = buf[p];
                if (b == '"') {
                    String out = new String(buf, pos, p - pos, StandardCharsets.ISO_8859_1);
                    pos = p + 1;
                    return out;
                }
                if (b == '\\' || b < 0) {
                    break;
                }
            }
            sb.setLength(0);
            while (true) {
                int c = read();
                if (c < 0) {
                    throw error("Unterminated string");
                }
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    escape();
                } else if (c < 0x80) {
                    sb.append((char) c);
                } else {
                    utf8(c);
                }
            }
        }

        private void escape() throws IOException {
            int e = read();
            switch (e) {
                case '"':
                    sb.append('"');
                    break;
                case '\\':
                    sb.append('\\');
                    break;
                case '/':
                    sb.append('/');
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case 'n':
                    sb.append('\n');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'u':
                    int v = 0;
                    for (int i = 0; i < 4; i++) {
                        int d = Character.digit(read(), 16);
                        if (d < 0) {
                            throw error("Invalid \\u escape");
                        }
                        v = v * 16 + d;
                    }
                    sb.append((char) v);
                    break;
                default:
                    throw error(e < 0 ? "Unterminated string" : "Invalid escape");
            }
        }

        /** A UTF-8 sequence starting with lead; a malformed one reads as U+FFFD. */
        private void utf8(int lead) throws IOException {
            int need;
            int cp;
            if ((lead & 0xE0) == 0xC0) {
                need = 1;
                cp = lead & 0x1F;
            } else if ((lead & 0xF0) == 0xE0) {
                need = 2;
                cp = lead & 0x0F;
            } else if ((lead & 0xF8) == 0xF0) {
                need = 3;
                cp = lead & 0x07;
            } else {
                sb.append('�');
                return;
            }
            for (int i = 0; i < need; i++) {
                int c = peek();
                if (c < 0 || (c & 0xC0) != 0x80) {
                    sb.append('�');
                    return;
                }
                pos++;
                cp = (cp << 6) | (c & 0x3F);
            }
            if (Character.isValidCodePoint(cp)) {
                sb.appendCodePoint(cp);
            } else {
                sb.append('�');
            }
        }

        Object number() throws IOException {
            // Most numbers: an integer of up to 18 digits.
            ensure(24);
            int p = pos;
            boolean negative = p < lim && buf[p] == '-';
            if (negative) {
                p++;
            }
            int start = p;
            long v = 0;
            while (p < lim && buf[p] >= '0' && buf[p] <= '9' && p - start < 18) {
                v = v * 10 + (buf[p++] - '0');
            }
            boolean ends = p >= lim || "0123456789.eE+-".indexOf(buf[p]) < 0;
            if (p > start && ends) {
                pos = p;
                return negative ? -v : v;
            }
            sb.setLength(0);
            int c = peek();
            if (c == '-' || c == '+') {
                sb.append((char) read());
                if (peek() == 'I') {
                    expect("Infinity");
                    return sb.charAt(0) == '-' ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
                }
            }
            boolean isFloat = false;
            while (true) {
                c = peek();
                if (c >= '0' && c <= '9') {
                    sb.append((char) read());
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    isFloat = true;
                    sb.append((char) read());
                } else {
                    break;
                }
            }
            String text = sb.toString();
            if (text.isEmpty() || text.equals("-")) {
                throw error("Invalid JSON value");
            }
            try {
                if (!isFloat) {
                    try {
                        return Long.parseLong(text);
                    } catch (NumberFormatException e) {
                        return new java.math.BigInteger(text);
                    }
                }
                return Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw error("Invalid number " + text);
            }
        }
    }

    // ------------------------------------------------------------------------------
    // Writing
    // ------------------------------------------------------------------------------

    /** Where JSON text goes: a string, a stream, or a count of its length. */
    private abstract static class Out {
        abstract void c(char c) throws IOException;

        abstract void s(String s) throws IOException;

        void l(long v) throws IOException {
            s(Long.toString(v));
        }
    }

    private static final class TextOut extends Out {
        final StringBuilder sb = new StringBuilder();

        @Override
        void c(char c) {
            sb.append(c);
        }

        @Override
        void s(String s) {
            sb.append(s);
        }

        @Override
        void l(long v) {
            sb.append(v);
        }
    }

    /** UTF-8 (the writer writes ASCII only), buffered. */
    private static final class StreamOut extends Out {
        final OutputStream out;
        final byte[] buf = new byte[1 << 16];
        int n;

        StreamOut(OutputStream out) {
            this.out = out;
        }

        @Override
        void c(char c) throws IOException {
            if (c >= 0x80) {
                s(String.valueOf(c));
                return;
            }
            if (n == buf.length) {
                flush();
            }
            buf[n++] = (byte) c;
        }

        @Override
        void s(String s) throws IOException {
            int len = s.length();
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c >= 0x80) {
                    byte[] b = s.substring(i).getBytes(StandardCharsets.UTF_8);
                    flush();
                    out.write(b);
                    return;
                }
                if (n == buf.length) {
                    flush();
                }
                buf[n++] = (byte) c;
            }
        }

        @Override
        void l(long v) throws IOException {
            if (v < 0 || buf.length - n < 20) {
                super.l(v);
                return;
            }
            int digits = 1;
            for (long t = v; t >= 10; t /= 10) {
                digits++;
            }
            for (int i = n + digits - 1; i >= n; i--) {
                buf[i] = (byte) ('0' + v % 10);
                v /= 10;
            }
            n += digits;
        }

        void flush() throws IOException {
            out.write(buf, 0, n);
            n = 0;
        }
    }

    private static final class TooLong extends RuntimeException {
        TooLong() {
            super(null, null, false, false);
        }
    }

    private static final class CountOut extends Out {
        final long limit;
        long count;

        CountOut(long limit) {
            this.limit = limit;
        }

        private void add(long k) {
            count += k;
            if (count > limit) {
                throw new TooLong();
            }
        }

        @Override
        void c(char c) {
            add(c < 0x80 ? 1 : String.valueOf(c).getBytes(StandardCharsets.UTF_8).length);
        }

        @Override
        void s(String s) {
            long k = s.length();
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) >= 0x80) {
                    k = s.getBytes(StandardCharsets.UTF_8).length;
                    break;
                }
            }
            add(k);
        }

        @Override
        void l(long v) {
            int digits = v < 0 ? 2 : 1;
            for (long t = Math.abs(v); t >= 10; t /= 10) {
                digits++;
            }
            add(v == Long.MIN_VALUE ? 20 : digits);
        }
    }

    public static String write(Object v, boolean indent) {
        TextOut out = new TextOut();
        try {
            write(out, v, indent ? 0 : -1);
        } catch (IOException e) {
            throw new IllegalStateException(e);  // a StringBuilder does not fail
        }
        return out.sb.toString();
    }

    /** Writes v compactly as UTF-8 to out (not closed). */
    public static void write(OutputStream out, Object v) throws IOException {
        StreamOut s = new StreamOut(out);
        write(s, v, -1);
        s.flush();
    }

    /** The length in bytes of v written compactly, or limit + 1 if it is longer than limit. */
    public static long length(Object v, long limit) {
        CountOut out = new CountOut(limit);
        try {
            write(out, v, -1);
        } catch (TooLong e) {
            return limit + 1;
        } catch (IOException e) {
            throw new IllegalStateException(e);  // counting does not fail
        }
        return out.count;
    }

    @SuppressWarnings("unchecked")
    private static void write(Out out, Object v, int level) throws IOException {
        if (v == null) {
            out.s("null");
        } else if (v instanceof String) {
            quote(out, (String) v);
        } else if (v instanceof Boolean) {
            out.s(v.toString());
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d)) {
                out.s("NaN");
            } else if (Double.isInfinite(d)) {
                out.s(d > 0 ? "Infinity" : "-Infinity");
            } else {
                out.s(Double.toString(d));
            }
        } else if (v instanceof java.math.BigInteger) {
            out.s(v.toString());
        } else if (v instanceof Number) {
            out.l(((Number) v).longValue());
        } else if (v instanceof ChunkMap && level < 0) {
            writeChunks(out, (ChunkMap) v);
        } else if (v instanceof Map) {
            Map<Object, Object> m = (Map<Object, Object>) v;
            if (m.isEmpty()) {
                out.s("{}");
                return;
            }
            out.c('{');
            boolean first = true;
            for (Map.Entry<Object, Object> e : m.entrySet()) {
                if (!first) {
                    out.c(',');
                }
                first = false;
                newline(out, level >= 0 ? level + 1 : -1);
                quote(out, String.valueOf(e.getKey()));
                out.s(level >= 0 ? ": " : ":");
                write(out, e.getValue(), level >= 0 ? level + 1 : -1);
            }
            newline(out, level);
            out.c('}');
        } else if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            if (l.isEmpty()) {
                out.s("[]");
                return;
            }
            out.c('[');
            boolean first = true;
            for (Object item : l) {
                if (!first) {
                    out.c(',');
                }
                first = false;
                newline(out, level >= 0 ? level + 1 : -1);
                write(out, item, level >= 0 ? level + 1 : -1);
            }
            newline(out, level);
            out.c(']');
        } else {
            quote(out, v.toString());
        }
    }

    /** A region entry, compactly: the same text as writing it as a map, without a value object per chunk. */
    private static void writeChunks(Out out, ChunkMap m) throws IOException {
        if (m.isEmpty()) {
            out.s("{}");
            return;
        }
        out.c('{');
        boolean first = true;
        for (int i = 0; i < m.chunkCount(); i++) {
            if (!first) {
                out.c(',');
            }
            first = false;
            out.c('"');
            out.s(ChunkMap.key(m.chunkIndexAt(i)));
            out.s("\":");
            long code = m.codeAt(i);
            switch (ChunkMap.kind(code)) {
                case ChunkMap.LONG:
                    out.l(ChunkMap.version(code));
                    break;
                case ChunkMap.D:
                case ChunkMap.D_BASE:
                case ChunkMap.R:
                case ChunkMap.RD:
                case ChunkMap.RD_BASE:
                    int kind = ChunkMap.kind(code);
                    out.s(kind == ChunkMap.D || kind == ChunkMap.D_BASE ? "\"D:" : kind == ChunkMap.R ? "\"R:" : "\"RD:");
                    out.l(ChunkMap.version(code));
                    if (kind == ChunkMap.D_BASE || kind == ChunkMap.RD_BASE) {
                        out.c(':');
                        out.l(ChunkMap.base(code));
                    }
                    out.c('"');
                    break;
                case ChunkMap.NULL:
                    out.s("null");
                    break;
                default:
                    write(out, m.valueAt(i), -1);
            }
        }
        for (Map.Entry<String, Object> e : m.extras().entrySet()) {
            if (!first) {
                out.c(',');
            }
            first = false;
            quote(out, e.getKey());
            out.c(':');
            write(out, e.getValue(), -1);
        }
        out.c('}');
    }

    private static void newline(Out out, int level) throws IOException {
        if (level < 0) {
            return;
        }
        out.c('\n');
        for (int i = 0; i < level; i++) {
            out.s("  ");
        }
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static void quote(Out out, String s) throws IOException {
        out.c('"');
        int len = s.length();
        int plain = 0;
        while (plain < len) {
            char c = s.charAt(plain);
            if (c < 0x20 || c > 0x7e || c == '"' || c == '\\') {
                break;
            }
            plain++;
        }
        if (plain == len) {
            out.s(s);
            out.c('"');
            return;
        }
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    out.s("\\\"");
                    break;
                case '\\':
                    out.s("\\\\");
                    break;
                case '\n':
                    out.s("\\n");
                    break;
                case '\r':
                    out.s("\\r");
                    break;
                case '\t':
                    out.s("\\t");
                    break;
                default:
                    if (c < 0x20 || c > 0x7e) {
                        out.s("\\u");
                        out.c(HEX[(c >> 12) & 15]);
                        out.c(HEX[(c >> 8) & 15]);
                        out.c(HEX[(c >> 4) & 15]);
                        out.c(HEX[c & 15]);
                    } else {
                        out.c(c);
                    }
            }
        }
        out.c('"');
    }
}
