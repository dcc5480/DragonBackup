package io.github.dcc5480.dragonbackup.core.snapshot;

import java.util.ArrayList;
import java.util.List;

/**
 * One line of a rule file, as git's documentation describes the lines of .gitignore
 * (git-scm.com/docs/gitignore, "Pattern format"), matched name by name along a path.
 *
 * <p>A pattern is a list of names, each with wildcards of its own, and gaps ("**" between
 * slashes) that stand for any number of folders. It matches a path when it matches the path or
 * one of the folders the path is in, as what is in a matched folder goes with it. A pattern
 * with no slash but at its end starts at any depth, any other at the folder's root.
 */
final class IgnorePattern {
    /** Whether a match leaves the path out; false after "!". */
    final boolean include;
    /** The names in order; null is a gap. */
    private final List<Name> names = new ArrayList<>();
    private final boolean anyDepth;
    /** Matches folders and what is in them, not a file: "name/", and "name/**", which takes the folder too. */
    private final boolean foldersOnly;

    /** The pattern of a line, or null for a comment or an empty line; IllegalArgumentException if it is not a valid one. */
    static IgnorePattern parse(String line) {
        int start = 0;
        int end = line.length();
        while (start < end && line.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && line.charAt(end - 1) <= ' ' && !(line.charAt(end - 1) == ' ' && end - 2 >= start && line.charAt(end - 2) == '\\')) {
            end--;
        }
        String text = line.substring(start, end);
        boolean negated = text.startsWith("!");
        String body = negated ? text.substring(1) : text;
        if (text.startsWith("#") || body.isEmpty() || body.equals("/")) {
            return null;
        }
        return new IgnorePattern(body, !negated);
    }

    private IgnorePattern(String body, boolean include) {
        this.include = include;
        boolean rooted = body.startsWith("/");
        boolean folders = body.endsWith("/");
        String[] parts = body.substring(rooted ? 1 : 0, body.length() - (folders ? 1 : 0)).split("/", -1);
        boolean floating = !rooted && parts.length == 1;
        boolean within = false;
        int first = 0;
        int last = parts.length;
        while (last - first > 1 && parts[first].equals("**")) {
            first++;
            floating = true;
        }
        while (!folders && last - first > 1 && parts[last - 1].equals("**")) {
            last--;
            within = true;
        }
        for (int i = first; i < last; i++) {
            if (!parts[i].equals("**")) {
                names.add(new Name(parts[i]));
            } else if (i == last - 1) {
                names.add(new Name("*"));  // "**" alone is everything, "name/**/" the folders in it
            } else if (names.get(names.size() - 1) != null) {
                names.add(null);
            }
        }
        this.anyDepth = floating;
        this.foldersOnly = folders || within;
    }

    /** A path (relative, '/'-separated; a folder's ends with '/') as the names matches() takes. */
    static String[] split(String path) {
        return (path.endsWith("/") ? path.substring(0, path.length() - 1) : path).split("/", -1);
    }

    boolean matches(String path) {
        return matches(split(path), path.endsWith("/"));
    }

    /** Whether it matches a path of these names, the last one a folder's or not. */
    boolean matches(String[] path, boolean folder) {
        // The numbers of leading names of the path that the pattern's names so far can stand for.
        boolean[] reached = new boolean[path.length + 1];
        for (int i = 0; i <= path.length; i++) {
            reached[i] = i == 0 || anyDepth;
        }
        for (Name name : names) {
            boolean some = false;
            if (name == null) {
                for (int i = 0; i <= path.length; i++) {
                    some |= reached[i];
                    reached[i] = some;
                }
                continue;
            }
            for (int i = path.length; i > 0; i--) {
                reached[i] = reached[i - 1] && name.matches(path[i - 1]);
                some |= reached[i];
            }
            reached[0] = false;
            if (!some) {
                return false;
            }
        }
        for (int i = 1; i < path.length; i++) {
            if (reached[i]) {
                return true;  // a folder the path is in
            }
        }
        return reached[path.length] && (folder || !foldersOnly);
    }

    /** One name of a pattern: characters, "?", "*" and sets ("[a-z]", "[!a-z]"). */
    private static final class Name {
        private static final int STAR = -1;
        private static final int ANY = -2;
        /** Below this, a set: sets.get(SET - code). */
        private static final int SET = -3;

        /** The name itself when it has no wildcard, else null. */
        private final String plain;
        private final int[] codes;
        private final List<int[]> sets = new ArrayList<>();

        Name(String text) {
            int[] in = text.codePoints().toArray();
            int[] out = new int[in.length];
            int n = 0;
            boolean wild = false;
            for (int i = 0; i < in.length; i++) {
                int c = in[i];
                int close = c == '[' ? closing(in, i) : -1;
                if (c == '\\') {
                    if (++i == in.length) {
                        throw new IllegalArgumentException("a \"\\\" stands before nothing: " + text);
                    }
                    out[n++] = in[i];
                } else if (c == '*') {
                    wild = true;
                    if (n == 0 || out[n - 1] != STAR) {
                        out[n++] = STAR;
                    }
                } else if (c == '?') {
                    wild = true;
                    out[n++] = ANY;
                } else if (close > 0) {
                    wild = true;
                    out[n++] = SET - sets.size();
                    sets.add(set(in, i + 1, close, text));
                    i = close;
                } else {
                    out[n++] = c;
                }
            }
            codes = java.util.Arrays.copyOf(out, n);
            plain = wild ? null : new String(codes, 0, n);
        }

        /** Where the set that opens at i closes ("]" as its first character or after "\\" is one of the set), or -1: then "[" is itself. */
        private static int closing(int[] in, int i) {
            int at = i + 1;
            if (at < in.length && (in[at] == '!' || in[at] == '^')) {
                at++;
            }
            for (int first = at; at < in.length; at++) {
                if (in[at] == '\\') {
                    at++;
                } else if (in[at] == ']' && at > first) {
                    return at;
                }
            }
            return -1;
        }

        /** {1 if it is what is not in the set, first, last, first, last, ...}. */
        private static int[] set(int[] in, int from, int to, String text) {
            boolean not = in[from] == '!' || in[from] == '^';
            int[] out = new int[1 + 2 * (to - from)];
            int n = 0;
            out[n++] = not ? 1 : 0;
            for (int i = not ? from + 1 : from; i < to; i++) {
                if (in[i] == '\\') {
                    i++;
                }
                int first = in[i];
                if (i + 2 < to && in[i + 1] == '-') {
                    i += in[i + 2] == '\\' ? 3 : 2;
                }
                if (in[i] < first) {
                    throw new IllegalArgumentException("a range in [] runs backwards: " + text);
                }
                out[n++] = first;
                out[n++] = in[i];
            }
            return java.util.Arrays.copyOf(out, n);
        }

        private boolean one(int code, int c) {
            if (code > SET) {
                return code == ANY || code == c;
            }
            int[] set = sets.get(SET - code);
            for (int i = 1; i < set.length; i += 2) {
                if (c >= set[i] && c <= set[i + 1]) {
                    return set[0] == 0;
                }
            }
            return set[0] == 1;
        }

        boolean matches(String name) {
            if (plain != null) {
                return plain.equals(name);
            }
            if (name.isEmpty()) {
                return false;  // the root is no name, even for "*"
            }
            int code = 0;
            int at = 0;
            int star = -1;   // the last "*" passed, and where what comes after it was tried
            int tried = 0;
            while (at < name.length()) {
                if (code < codes.length && codes[code] == STAR) {
                    star = code++;
                    tried = at;
                    continue;
                }
                int c = name.codePointAt(at);
                if (code < codes.length && one(codes[code], c)) {
                    code++;
                    at += Character.charCount(c);
                } else if (star >= 0) {  // one more character for the "*"
                    code = star + 1;
                    tried += Character.charCount(name.codePointAt(tried));
                    at = tried;
                } else {
                    return false;
                }
            }
            while (code < codes.length && codes[code] == STAR) {
                code++;
            }
            return code == codes.length;
        }
    }
}
