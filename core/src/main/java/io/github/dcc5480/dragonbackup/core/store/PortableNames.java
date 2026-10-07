package io.github.dcc5480.dragonbackup.core.store;

import java.io.File;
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
}
