package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.RawString;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the rewrite command replaces: a player's UUID in each form StoreSearch finds it (as
 * text with or without dashes, in any case, keeping the form it was written in; as an int
 * array of four; as xMost/xLeast longs; as a long array of two), or a text as it is.
 */
final class Replacement {
    static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");

    final UUID fromUuid;
    final UUID toUuid;
    private final String fromText;
    private final String toText;
    private final Pattern pattern;

    private Replacement(UUID fromUuid, UUID toUuid, String fromText, String toText) {
        this.fromUuid = fromUuid;
        this.toUuid = toUuid;
        this.fromText = fromText;
        this.toText = toText;
        if (fromUuid != null) {
            String dashed = fromUuid.toString();
            this.pattern = Pattern.compile("(?i)" + Pattern.quote(dashed) + "|" + Pattern.quote(dashed.replace("-", "")));
        } else {
            this.pattern = Pattern.compile(Pattern.quote(fromText));
        }
    }

    /**
     * From what the user gave: a UUID and another (or "random"), or a text and its
     * replacement. Throws IllegalArgumentException when they do not fit.
     */
    static Replacement of(String from, String to) {
        if (from.isEmpty()) {
            throw new IllegalArgumentException("nothing to replace");
        }
        if (UUID_TEXT.matcher(from).matches()) {
            UUID target;
            if (to.equals("random")) {
                target = UUID.randomUUID();
            } else if (UUID_TEXT.matcher(to).matches()) {
                target = parseUuid(to);
            } else {
                throw new IllegalArgumentException("a UUID is replaced by another UUID or \"random\", not " + to);
            }
            UUID source = parseUuid(from);
            if (source.equals(target)) {
                throw new IllegalArgumentException("the UUIDs are the same");
            }
            return new Replacement(source, target, null, null);
        }
        if (from.equals(to)) {
            throw new IllegalArgumentException("the texts are the same");
        }
        return new Replacement(null, null, from, to);
    }

    static UUID parseUuid(String text) {
        String hex = text.replace("-", "");
        return new UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16), Long.parseUnsignedLong(hex.substring(16), 16));
    }

    /** What find is asked for, to find the versions that hold it. */
    String query() {
        return fromUuid != null ? fromUuid.toString() : fromText;
    }

    String target() {
        return fromUuid != null ? toUuid.toString() : toText;
    }

    // -- text and bytes --------------------------------------------------------------------

    String text(String s) {
        Matcher m = pattern.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuffer out = new StringBuffer();
        do {
            m.appendReplacement(out, Matcher.quoteReplacement(replacementFor(m.group())));
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    private String replacementFor(String found) {
        if (fromUuid == null) {
            return toText;
        }
        String out = found.length() == 36 ? toUuid.toString() : toUuid.toString().replace("-", "");
        boolean upper = !found.equals(found.toLowerCase(Locale.ROOT));
        return upper ? out.toUpperCase(Locale.ROOT) : out;
    }

    /** The bytes with every occurrence replaced (as UTF-8 text), or the same array if none. */
    byte[] bytes(byte[] data) {
        String s = new String(data, StandardCharsets.ISO_8859_1);
        String r = latin1Text(s);
        return r == s ? data : r.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** text() over bytes held one per char (ISO-8859-1), the target as UTF-8 bytes. */
    String latin1Text(String s) {
        Pattern p = fromUuid != null ? pattern
                : Pattern.compile(Pattern.quote(new String(fromText.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)));
        Matcher m = p.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuffer out = new StringBuffer();
        do {
            String rep = new String(replacementFor(m.group()).getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
            m.appendReplacement(out, Matcher.quoteReplacement(rep));
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    /**
     * Replaces in s (bytes held one per char) the matches that start before safeEnd, appending
     * the result to out up to the end of the last one or safeEnd, whichever is later; returns
     * that position. The rest of s may hold the start of a match: it comes again with what
     * follows.
     */
    int replaceLatin1(String s, int safeEnd, StringBuilder out) {
        Pattern p = fromUuid != null ? pattern
                : Pattern.compile(Pattern.quote(new String(fromText.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)));
        Matcher m = p.matcher(s);
        int pos = 0;
        while (m.find() && m.start() < safeEnd) {
            out.append(s, pos, m.start());
            out.append(new String(replacementFor(m.group()).getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1));
            pos = m.end();
        }
        int end = Math.max(pos, safeEnd);
        out.append(s, pos, end);
        return end;
    }

    /** The longest match, less one: how many bytes a streamed replacement holds back. */
    int overlap() {
        return (fromUuid != null ? 36 : fromText.getBytes(StandardCharsets.UTF_8).length) - 1;
    }

    // -- NBT ------------------------------------------------------------------------------

    private int[] ints(UUID u) {
        return new int[]{(int) (u.getMostSignificantBits() >>> 32), (int) u.getMostSignificantBits(),
            (int) (u.getLeastSignificantBits() >>> 32), (int) u.getLeastSignificantBits()};
    }

    /** The value with every occurrence replaced: compounds and lists in place, others anew. */
    @SuppressWarnings("unchecked")
    Object nbt(Object value) {
        if (value instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) value;
            boolean renamed = false;
            for (String k : m.keySet()) {
                if (!text(k).equals(k)) {
                    renamed = true;
                    break;
                }
            }
            if (renamed) {
                Map<String, Object> copy = new LinkedHashMap<>(m);
                m.clear();
                for (Map.Entry<String, Object> e : copy.entrySet()) {
                    String k = text(e.getKey());
                    // A key the compound already has keeps its old name rather than replace that entry.
                    m.put(!k.equals(e.getKey()) && copy.containsKey(k) ? e.getKey() : k, e.getValue());
                }
            }
            for (Map.Entry<String, Object> e : m.entrySet()) {
                e.setValue(nbt(e.getValue()));
            }
            if (fromUuid != null) {
                List<String> keys = new ArrayList<>(m.keySet());
                for (String k : keys) {
                    if (!k.endsWith("Most")) {
                        continue;
                    }
                    String least = k.substring(0, k.length() - 4) + "Least";
                    if (m.get(k) instanceof Long && m.get(least) instanceof Long
                            && (Long) m.get(k) == fromUuid.getMostSignificantBits() && (Long) m.get(least) == fromUuid.getLeastSignificantBits()) {
                        m.put(k, toUuid.getMostSignificantBits());
                        m.put(least, toUuid.getLeastSignificantBits());
                    }
                }
            }
            return m;
        }
        if (value instanceof NbtList) {
            NbtList l = (NbtList) value;
            for (int i = 0; i < l.size(); i++) {
                l.set(i, nbt(l.get(i)));
            }
            return l;
        }
        if (value instanceof String) {
            return text((String) value);
        }
        if (value instanceof RawString) {
            byte[] raw = ((RawString) value).raw;
            byte[] replaced = bytes(raw);
            return replaced == raw ? value : new RawString(replaced);
        }
        if (fromUuid != null && value instanceof int[] && java.util.Arrays.equals((int[]) value, ints(fromUuid))) {
            return ints(toUuid);
        }
        if (fromUuid != null && value instanceof long[]) {
            long[] a = (long[]) value;
            if (a.length == 2 && a[0] == fromUuid.getMostSignificantBits() && a[1] == fromUuid.getLeastSignificantBits()) {
                return new long[]{toUuid.getMostSignificantBits(), toUuid.getLeastSignificantBits()};
            }
        }
        return value;
    }
}
