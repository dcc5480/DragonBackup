package io.github.dcc5480.dragonbackup.core.store;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * File names Windows cannot hold. A store made on Linux or macOS may contain them (a ':' in
 * a name, a name ending in a dot, "aux.txt"); restoring one on Windows would fail or, with
 * a ':', write an NTFS alternate data stream of another file instead. Restores on Windows
 * refuse such files by name and restore the rest.
 */
public final class PortableNames {
    public static final boolean WINDOWS = File.separatorChar == '\\';
    private static final Pattern RESERVED = Pattern.compile("(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?");

    private PortableNames() {
    }

    /** Why Windows cannot hold the store key's path, or null if it can. */
    public static String windowsProblem(String key) {
        for (String part : key.split("[/\\\\]")) {
            if (part.isEmpty()) {
                continue;
            }
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < 32 || "<>:\"|?*".indexOf(c) >= 0) {
                    return "the name \"" + part + "\" contains " + (c < 32 ? "a control character" : "'" + c + "'")
                            + ", which Windows does not allow";
                }
            }
            char last = part.charAt(part.length() - 1);
            if (last == '.' || last == ' ') {
                return "the name \"" + part + "\" ends with " + (last == '.' ? "a dot" : "a space") + ", which Windows does not allow";
            }
            if (RESERVED.matcher(part.toLowerCase(Locale.ROOT)).matches()) {
                return "\"" + part + "\" is a reserved device name on Windows";
            }
        }
        return null;
    }

    /**
     * How a disk that does not tell names apart by case (Windows, macOS by default) sees a
     * store key: two keys with the same form are one file there. Accents in either encoding
     * are one name too (APFS and HFS+ compare names normalized).
     */
    public static String folded(String key) {
        return Normalizer.normalize(key, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    /**
     * Whether the disk holding path (or the nearest folder of it that exists) tells names
     * apart by case, found without writing anything: a folder on the way whose name has
     * letters is looked up with its case swapped. If none has letters, the system's default.
     */
    public static boolean caseSensitive(Path path) {
        for (Path p = path.toAbsolutePath().normalize(); p != null && p.getFileName() != null; p = p.getParent()) {
            if (!Files.isDirectory(p)) {
                continue;
            }
            String name = p.getFileName().toString();
            String swapped = swapCase(name);
            if (swapped.equals(name)) {
                continue;
            }
            Path other = p.resolveSibling(swapped);
            try {
                return !(Files.exists(other) && Files.isSameFile(p, other));
            } catch (IOException e) {
                return true;
            }
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return !(WINDOWS || os.contains("mac"));
    }

    private static String swapCase(String name) {
        StringBuilder b = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            b.append(Character.isUpperCase(c) ? Character.toLowerCase(c) : Character.toUpperCase(c));
        }
        return b.toString();
    }
}
