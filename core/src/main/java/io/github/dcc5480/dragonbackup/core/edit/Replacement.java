package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.RawString;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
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
 * array of four; as xMost/xLeast longs; as a long array of two); or a text, or a regular
 * expression, in any case if asked. A text or expression is replaced by a text (for an
 * expression, $1 and so on name its groups), or with random: each distinct match by a
 * random string of its shape (letters by letters of the same case, digits by digits, the
 * rest kept), the same everywhere, so a path or a name made anonymous stays one. Random
 * replacements are drawn from a seed (HMAC-SHA256 of each match under it), so a rewrite cut
 * short and finished later (UnfinishedEdit records the seed) makes the same ones, whatever
 * order it meets the matches in.
 *
 * <p>In files, text that is valid UTF-8 is matched as text, anything else byte for byte
 * (an expression's non-ASCII characters then match only as bytes).
 */
final class Replacement {
    static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");
    /** The longest match of an expression in a streamed (large) file. */
    static final int MAX_STREAMED_MATCH = 4096;

    final UUID fromUuid;
    final UUID toUuid;
    /** What is matched in text (Unicode). */
    final Pattern pattern;
    /** What is matched in bytes held one per char (ISO-8859-1). */
    private final Pattern bytePattern;
    private final String to;
    private final boolean regex;
    private final boolean random;
    private final int longest;
    private final Map<String, String> randomized = new HashMap<>();
    /** What random replacements are drawn from (null without random). */
    final byte[] seed;

    private Replacement(UUID fromUuid, UUID toUuid, Pattern pattern, Pattern bytePattern, String to, boolean regex, boolean random,
                        int longest, byte[] seed) {
        this.fromUuid = fromUuid;
        this.toUuid = toUuid;
        this.pattern = pattern;
        this.bytePattern = bytePattern;
        this.to = to;
        this.regex = regex;
        this.random = random;
        this.longest = longest;
        this.seed = seed;
    }

    /**
     * From what the user gave: a UUID and another (or "random"), or a text (or with regex an
     * expression) and its replacement (or random). Throws IllegalArgumentException when
     * they do not fit.
     */
    static Replacement of(String from, String to, boolean regex, boolean ignoreCase, boolean random) {
        return of(from, to, regex, ignoreCase, random, null);
    }

    /** As above, random replacements drawn from seed (a new one if null). */
    static Replacement of(String from, String to, boolean regex, boolean ignoreCase, boolean random, byte[] seed) {
        if (from.isEmpty()) {
            throw new IllegalArgumentException("nothing to replace");
        }
        random |= "random".equals(to);
        if (random && seed == null) {
            seed = new byte[32];
            new SecureRandom().nextBytes(seed);
        }
        if (!random) {
            seed = null;
        }
        if (!regex && UUID_TEXT.matcher(from).matches()) {
            UUID target;
            if (random) {
                target = randomUuid(seed);
            } else if (to != null && UUID_TEXT.matcher(to).matches()) {
                target = parseUuid(to);
            } else {
                throw new IllegalArgumentException("a UUID is replaced by another UUID or random, not " + to);
            }
            UUID source = parseUuid(from);
            if (source.equals(target)) {
                throw new IllegalArgumentException("the UUIDs are the same");
            }
            String dashed = source.toString();
            Pattern p = Pattern.compile("(?i)" + Pattern.quote(dashed) + "|" + Pattern.quote(dashed.replace("-", "")));
            return new Replacement(source, target, p, p, null, false, false, 36, seed);
        }
        if (to == null && !random) {
            throw new IllegalArgumentException("what to put in its place is missing (a text, or --random)");
        }
        if (!regex && !random && from.equals(to)) {
            throw new IllegalArgumentException("the texts are the same");
        }
        int flags = ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
        Pattern text;
        Pattern bytes;
        try {
            text = Pattern.compile(regex ? from : Pattern.quote(from), flags);
            bytes = regex ? text : Pattern.compile(Pattern.quote(new String(from.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)),
                    ignoreCase ? Pattern.CASE_INSENSITIVE : 0);
        } catch (java.util.regex.PatternSyntaxException e) {
            throw new IllegalArgumentException("not a regular expression: " + e.getDescription());
        }
        if (text.matcher("").find()) {
            throw new IllegalArgumentException("the expression matches empty text");
        }
        return new Replacement(null, null, text, bytes, random ? null : to, regex, random,
                regex ? MAX_STREAMED_MATCH : from.getBytes(StandardCharsets.UTF_8).length, seed);
    }

    static UUID parseUuid(String text) {
        String hex = text.replace("-", "");
        return new UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16), Long.parseUnsignedLong(hex.substring(16), 16));
    }

    /** The search that finds every version holding it. */
    StoreSearch search(io.github.dcc5480.dragonbackup.core.store.BackupStore store, int threads) {
        return fromUuid != null ? new StoreSearch(store, fromUuid.toString(), false, threads) : new StoreSearch(store, pattern, threads);
    }

    /** What it is replaced by, for people: the UUID (chosen for random), the text, or "random". */
    String target() {
        return fromUuid != null ? toUuid.toString() : random ? "random" : to;
    }

    // -- text and bytes --------------------------------------------------------------------

    String text(String s) {
        return replaceIn(s, pattern, false);
    }

    private String replaceIn(String s, Pattern p, boolean latin1) {
        Matcher m = p.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuffer out = new StringBuffer();
        do {
            if (regex && !random && !latin1) {
                m.appendReplacement(out, to);
            } else {
                m.appendReplacement(out, Matcher.quoteReplacement(replacementFor(m, latin1)));
            }
        } while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    /** The replacement of a match (in the bytes view: its UTF-8 bytes, one per char). */
    private String replacementFor(Matcher m, boolean latin1) {
        String found = latin1 ? new String(m.group().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8) : m.group();
        String out;
        if (fromUuid != null) {
            out = found.length() == 36 ? toUuid.toString() : toUuid.toString().replace("-", "");
            if (!found.equals(found.toLowerCase(Locale.ROOT))) {
                out = out.toUpperCase(Locale.ROOT);
            }
        } else if (random) {
            out = randomized.computeIfAbsent(found, this::randomLike);
        } else if (regex) {
            // The expression's groups, in the bytes view: expanded on the match as text.
            Matcher again = pattern.matcher(found);
            out = again.matches() ? again.replaceFirst(to) : to;
        } else {
            out = to;
        }
        return latin1 ? new String(out.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1) : out;
    }

    /**
     * A random string of text's shape: letters by letters of the same case, digits by digits;
     * drawn from the seed and text alone, so the same text always gets the same one.
     */
    private String randomLike(String text) {
        Draws rng = new Draws(seed, "text\0" + text);
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 'a' && c <= 'z') {
                sb.append((char) ('a' + rng.below(26)));
            } else if (c >= 'A' && c <= 'Z') {
                sb.append((char) ('A' + rng.below(26)));
            } else if (c >= '0' && c <= '9') {
                sb.append((char) ('0' + rng.below(10)));
            } else if (Character.isLetter(c)) {
                sb.append(Character.isUpperCase(c) ? (char) ('A' + rng.below(26)) : (char) ('a' + rng.below(26)));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** A random (version 4) UUID drawn from the seed. */
    private static UUID randomUuid(byte[] seed) {
        byte[] b = new Draws(seed, "uuid").next(16);
        b[6] = (byte) ((b[6] & 0x0f) | 0x40);
        b[8] = (byte) ((b[8] & 0x3f) | 0x80);
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(b);
        return new UUID(buf.getLong(), buf.getLong());
    }

    /** Random bytes from a seed and a label: HMAC-SHA256(seed, label, block number), block after block. */
    private static final class Draws {
        private final javax.crypto.Mac mac;
        private final byte[] label;
        private byte[] block = new byte[0];
        private int used;
        private int blocks;

        Draws(byte[] seed, String label) {
            try {
                mac = javax.crypto.Mac.getInstance("HmacSHA256");
                mac.init(new javax.crypto.spec.SecretKeySpec(seed, "HmacSHA256"));
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException("HmacSHA256 is missing from this Java", e);
            }
            this.label = label.getBytes(StandardCharsets.UTF_8);
        }

        int nextByte() {
            if (used == block.length) {
                mac.update(label);
                mac.update(new byte[]{0, (byte) (blocks >>> 24), (byte) (blocks >>> 16), (byte) (blocks >>> 8), (byte) blocks});
                block = mac.doFinal();
                blocks++;
                used = 0;
            }
            return block[used++] & 0xff;
        }

        byte[] next(int n) {
            byte[] out = new byte[n];
            for (int i = 0; i < n; i++) {
                out[i] = (byte) nextByte();
            }
            return out;
        }

        /** Uniform in [0, n) for n up to 256 (bytes past the last whole multiple of n are drawn again). */
        int below(int n) {
            int limit = 256 - 256 % n;
            while (true) {
                int b = nextByte();
                if (b < limit) {
                    return b % n;
                }
            }
        }
    }

    /**
     * The bytes with every occurrence replaced, or the same array if none: as text when they
     * are valid UTF-8, else byte for byte.
     */
    byte[] bytes(byte[] data) {
        String text = strictUtf8(data);
        if (text != null) {
            String r = replaceIn(text, pattern, false);
            return r == text ? data : r.getBytes(StandardCharsets.UTF_8);
        }
        String s = new String(data, StandardCharsets.ISO_8859_1);
        String r = replaceIn(s, bytePattern, true);
        return r == s ? data : r.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** data as text if it is valid UTF-8, else null. */
    static String strictUtf8(byte[] data) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(data)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return null;
        }
    }

    /**
     * Replaces in s (bytes held one per char) the matches that start before safeEnd, appending
     * the result to out up to the end of the last one or safeEnd, whichever is later; returns
     * that position. The rest of s may hold the start of a match: it comes again with what
     * follows.
     */
    int replaceLatin1(String s, int safeEnd, StringBuilder out) {
        Matcher m = bytePattern.matcher(s);
        int pos = 0;
        while (m.find() && m.start() < safeEnd) {
            out.append(s, pos, m.start());
            out.append(replacementFor(m, true));
            pos = m.end();
        }
        int end = Math.max(pos, safeEnd);
        out.append(s, pos, end);
        return end;
    }

    /** The longest match, less one: how many bytes a streamed replacement holds back. */
    int overlap() {
        return longest - 1;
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
