package io.github.dcc5480.dragonbackup.core.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Store format 12: the extended attributes a snapshot keeps for a file ({name: hex value},
 * Manifests.ATTRS_KEY). Only those named here, each reduced to what it is kept for: most
 * attributes are noise or private (download quarantine flags, "where from" addresses,
 * Windows' mark on a downloaded file), and a store from someone else must not set others
 * (Linux's security.capability, say). Backups record and restores set only these; names a
 * restore does not know are left alone.
 *
 * <p>{@link #FINDER_INFO}: on macOS, a Finder alias is a file of bookmark data whose Finder
 * info marks it as an alias; without the mark Finder shows a plain file. Kept for aliases
 * only, with the file's type and creator codes and that one flag. Only files starting with
 * bookmark data are asked, so a backup reads no other file's attributes. They are read and
 * set with /usr/bin/xattr: Java's attribute view on macOS sees only names under "user.".
 */
public final class FileAttrs {
    private FileAttrs() {
    }

    public static final String FINDER_INFO = "com.apple.FinderInfo";
    /** kIsAlias in the Finder flags (bytes 8-9 of a file's Finder info). */
    private static final int IS_ALIAS = 0x8000;
    private static final int FINDER_INFO_SIZE = 32;
    private static final byte[] BOOKMARK = {'b', 'o', 'o', 'k', 0, 0, 0, 0, 'm', 'a', 'r', 'k'};
    public static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("mac");

    /** Aliases are bookmark data of a few KiB; files larger than this are never asked. */
    public static final long ALIAS_MAX = 1 << 20;

    /** Whether data starts as bookmark data does (a Finder alias's contents). */
    public static boolean isBookmark(byte[] head) {
        return head != null && head.length >= BOOKMARK.length && Arrays.equals(Arrays.copyOf(head, BOOKMARK.length), BOOKMARK);
    }

    /** Whether a file starts as bookmark data does, reading only its first bytes. */
    public static boolean isBookmark(Path path) throws IOException {
        byte[] head = new byte[BOOKMARK.length];
        try (InputStream in = java.nio.file.Files.newInputStream(path)) {
            int n = 0;
            for (int r; n < head.length && (r = in.read(head, n, head.length - n)) > 0; ) {
                n += r;
            }
            return n == head.length && isBookmark(head);
        }
    }

    /** The attributes to record for a file whose first bytes are {@code head}, or null for none. */
    public static Map<String, String> read(Path path, byte[] head) {
        if (!MAC || !isBookmark(head)) {
            return null;
        }
        byte[] info = keptFinderInfo(get(path, FINDER_INFO));
        return info == null ? null : Collections.singletonMap(FINDER_INFO, hex(info));
    }

    /**
     * Sets the recorded attributes this system has and this list allows (each reduced as a
     * backup would have); best effort, as permissions are. False if one could not be set.
     */
    public static boolean apply(Path path, Object attrs) {
        if (!(attrs instanceof Map)) {
            return true;
        }
        Object finderInfo = ((Map<?, ?>) attrs).get(FINDER_INFO);
        if (!MAC || !(finderInfo instanceof String)) {
            return true;
        }
        byte[] info = keptFinderInfo(unhex((String) finderInfo));
        return info == null || set(path, FINDER_INFO, info);
    }

    /** The Finder info kept: type, creator and the alias flag, for an alias; else null. */
    static byte[] keptFinderInfo(byte[] info) {
        if (info == null || info.length != FINDER_INFO_SIZE || ((info[8] & 0xFF) << 8 & IS_ALIAS) == 0) {
            return null;
        }
        byte[] kept = new byte[FINDER_INFO_SIZE];
        System.arraycopy(info, 0, kept, 0, 8);
        kept[8] = (byte) (IS_ALIAS >> 8);
        return kept;
    }

    private static byte[] get(Path path, String name) {
        try {
            String out = xattr(Arrays.asList("/usr/bin/xattr", "-px", name, path.toString()));
            return out == null ? null : unhex(out);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean set(Path path, String name, byte[] value) {
        try {
            return xattr(Arrays.asList("/usr/bin/xattr", "-wx", name, hex(value), path.toString())) != null;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Runs xattr; its output, or null if it failed (as when the file has no such attribute). */
    private static String xattr(List<String> command) throws IOException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
        }
        try {
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return null;
        }
        return p.exitValue() == 0 ? new String(out.toByteArray(), java.nio.charset.StandardCharsets.US_ASCII) : null;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    /** Hex digits, ignoring whitespace (xattr -px prints them in groups); null if not hex. */
    static byte[] unhex(String s) {
        String digits = s.replaceAll("\\s", "");
        if (digits.length() % 2 != 0) {
            return null;
        }
        byte[] out = new byte[digits.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(digits.charAt(2 * i), 16);
            int lo = Character.digit(digits.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) (hi << 4 | lo);
        }
        return out;
    }
}
