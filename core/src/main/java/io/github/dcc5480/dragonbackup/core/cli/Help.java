package io.github.dcc5480.dragonbackup.core.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The command-line tool's help pages (resource dragonbackup/cli-help.txt). */
final class Help {
    /** The commands the mods and the plugin run; they share one page. */
    static final List<String> MOD_COMMANDS = Arrays.asList("mod-backup", "mod-backup-game-folder", "mod-mirror", "snapshot-counts",
            "restore-preserve-ignored", "complete-restore-swap", "prune", "advance-tempcopy-queue", "estimate-size");
    private static final String OVERVIEW = "";
    private static Map<String, String> pages;

    private Help() {
    }

    /** Whether a command is one the mods run themselves, whose options its page does not list. */
    static boolean forMods(String command) {
        return MOD_COMMANDS.contains(command);
    }

    /** The help page of a command ("" for the overview), or null if there is none. */
    static String page(String command) {
        String key = MOD_COMMANDS.contains(command) ? "mod-commands" : command.equals("move-main") ? "move-private" : command;
        String text = pages().get(key);
        return text == null ? null : text.replace("PROG", program());
    }

    static String overview() {
        return page(OVERVIEW);
    }

    /** A command's usage lines: its page up to the first blank line. */
    static String usage(String command) {
        String text = page(command);
        if (text == null) {
            return null;
        }
        int end = text.indexOf("\n\n");
        return end < 0 ? text : text.substring(0, end + 1);
    }

    /** How the tool was started: "java -jar <jar>" when run from a jar (any mod jar is one). */
    static String program() {
        try {
            Path location = Paths.get(Help.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            String name = location.getFileName() == null ? "" : location.getFileName().toString();
            if (name.endsWith(".jar")) {
                return "java -jar " + (name.contains(" ") ? "\"" + name + "\"" : name);
            }
        } catch (Exception | Error ignored) {
            // no code source (or not a file): fall back to the tool's name
        }
        return "dragonbackup";
    }

    private static synchronized Map<String, String> pages() {
        if (pages != null) {
            return pages;
        }
        Map<String, String> result = new LinkedHashMap<>();
        try (InputStream in = Help.class.getResourceAsStream("/dragonbackup/cli-help.txt")) {
            if (in == null) {
                throw new IOException("help text missing from the jar");
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String name = null;
            StringBuilder text = new StringBuilder();
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("@@")) {
                    if (name != null) {
                        result.put(name, text.toString().trim() + "\n");
                    }
                    name = line.substring(2).trim();
                    text.setLength(0);
                } else {
                    text.append(line).append('\n');
                }
            }
            if (name != null) {
                result.put(name, text.toString().trim() + "\n");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        pages = result;
        return pages;
    }
}
