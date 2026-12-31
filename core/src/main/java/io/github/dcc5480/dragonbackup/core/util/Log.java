package io.github.dcc5480.dragonbackup.core.util;

import io.github.dcc5480.dragonbackup.core.store.PrivateData;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Store log in {@code <store>/private/logs/dragonbackup-<yyyy-MM>.log} (private: it names
 * folders on this machine): one file per month that every command appends to. Earlier months are compressed into
 * {@code dragonbackup-<yyyy-MM>.log.gz}, together with any per-command logs from older versions,
 * so an hourly backup costs a few hundred bytes of log rather than a file (and a disk
 * block) per run. Each record is appended and the file closed again, so it is never held
 * open (open files cannot be moved or deleted on Windows).
 */
public final class Log {
    private static Path file;
    private static String tag = "";
    /** The command as it was given, written to the first log set up (null: written, or none). */
    private static String commandLine;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern MONTHLY = Pattern.compile("dragonbackup-(\\d{4}-\\d{2})\\.log");
    private static final Pattern PER_COMMAND = Pattern.compile(".+_(\\d{4})(\\d{2})\\d{2}_\\d{6}\\.log");

    private Log() {
    }

    /**
     * As setup, but only into a store that already has its logs folder: commands that only
     * read a store (a restore) leave a store that has none, such as one from an older
     * version or on read-only media, unchanged.
     */
    public static synchronized void setupIfPresent(Path storePath, String command) {
        Path dir = PrivateData.logsDir(storePath);
        if (Files.isDirectory(dir) && Files.isWritable(dir)) {
            setup(storePath, command);
        } else {
            file = null;
        }
    }

    private static final String NOT_RECORDED = "(not recorded)";

    /**
     * What this process was asked to do (its arguments, command among them), for the store's log:
     * the first setup writes it. What rewrite looks for and puts there is left out, as it may be
     * what the store is to forget, and so is what follows the "?" of a link (it can hold a key).
     */
    public static synchronized void commandLine(String version, String command, String[] argv) {
        StringBuilder line = new StringBuilder("Command (Dragon Backup ").append(version).append("):");
        boolean after = false;
        for (String arg : argv) {
            String a = arg;
            if (after && command.equals("rewrite") && !a.startsWith("--")) {
                a = NOT_RECORDED;
            } else if (a.matches("(?i)https?://[^?]*\\?.*")) {
                a = a.substring(0, a.indexOf('?') + 1) + NOT_RECORDED;
            }
            after |= arg.equals(command);
            line.append(' ').append(a.isEmpty() || a.matches("(?s).*[\\s\"'].*") ? '"' + a.replace("\"", "\\\"").replace("\n", "\\n") + '"' : a);
        }
        commandLine = line.toString();
    }

    public static synchronized void setup(Path storePath, String command) {
        try {
            Path dir = PrivateData.logsDir(storePath);
            Files.createDirectories(dir);
            String month = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM"));
            file = dir.resolve("dragonbackup-" + month + ".log");
            tag = command + " " + pid();
            try {
                archive(dir, month);
            } catch (IOException | RuntimeException ignored) {
                // an old log that cannot be compressed now is tried again next time
            }
            if (commandLine != null) {
                info(commandLine);
                commandLine = null;
            }
        } catch (IOException e) {
            file = null;
        }
    }

    public static synchronized Path file() {
        return file;
    }

    /** Bytes of everything under {@code <store>/private/logs} (logs and the mods' status files). */
    public static long storeLogsSize(Path storePath) {
        Path dir = PrivateData.logsDir(storePath);
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        long[] total = {0};
        try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
            paths.filter(Files::isRegularFile).forEach(p -> {
                try {
                    total[0] += Files.size(p);
                } catch (IOException ignored) {
                    // removed while counting
                }
            });
        } catch (IOException | java.io.UncheckedIOException ignored) {
            // count what was seen
        }
        return total[0];
    }

    /** Month ({@code yyyy-MM}) of a plain log file in {@code logs/}, or null for other files. */
    static String monthOf(String fileName) {
        Matcher m = MONTHLY.matcher(fileName);
        if (m.matches()) {
            return m.group(1);
        }
        m = PER_COMMAND.matcher(fileName);
        return m.matches() ? m.group(1) + "-" + m.group(2) : null;
    }

    /**
     * Compresses the plain logs of months before {@code currentMonth} into one gzip file per
     * month. The archive is rewritten through a temporary file and renamed into place before
     * the plain logs are deleted, so an interrupted run loses nothing; two processes doing
     * this at once write the same content.
     */
    static void archive(Path dir, String currentMonth) throws IOException {
        Map<String, List<Path>> byMonth = new TreeMap<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, "*.log")) {
            for (Path p : entries) {
                String month = monthOf(p.getFileName().toString());
                if (month != null && month.compareTo(currentMonth) < 0 && Files.isRegularFile(p)) {
                    byMonth.computeIfAbsent(month, k -> new ArrayList<>()).add(p);
                }
            }
        }
        for (Map.Entry<String, List<Path>> e : byMonth.entrySet()) {
            List<Path> sources = e.getValue();
            sources.sort((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
            Path gz = dir.resolve("dragonbackup-" + e.getKey() + ".log.gz");
            Path tmp = dir.resolve(gz.getFileName() + ".tmp" + pid());
            try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(tmp))) {
                if (Files.exists(gz)) {
                    try (InputStream in = new GZIPInputStream(Files.newInputStream(gz))) {
                        copy(in, out);
                    }
                }
                for (Path source : sources) {
                    if (!MONTHLY.matcher(source.getFileName().toString()).matches()) {
                        out.write(("### " + source.getFileName() + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
                    }
                    Files.copy(source, out);
                }
            }
            Files.move(tmp, gz, StandardCopyOption.REPLACE_EXISTING);
            for (Path source : sources) {
                Files.deleteIfExists(source);
            }
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
    }

    private static String pid() {
        String name = ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        return at > 0 ? name.substring(0, at) : name;
    }

    private static synchronized void write(String level, String message) {
        if (file == null) {
            return;
        }
        String line = LocalDateTime.now().format(STAMP) + " [" + level + "] [" + tag + "] " + message + System.lineSeparator();
        try {
            Files.write(file, line.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // logging must never break a backup
        }
    }

    public static void info(String message) {
        write("INFO", message);
    }

    public static void warning(String message) {
        write("WARNING", message);
    }

    public static void error(String message) {
        write("ERROR", message);
    }

    public static void exception(String message, Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        write("ERROR", message + System.lineSeparator() + sw);
    }

    public static void commandStart(String command, Map<String, ?> args) {
        info("=== " + command.toUpperCase(java.util.Locale.ROOT) + " STARTED ===");
        for (Map.Entry<String, ?> e : args.entrySet()) {
            info("  " + e.getKey() + ": " + e.getValue());
        }
    }

    public static void commandEnd(String command, boolean success, Map<String, ?> stats) {
        info("=== " + command.toUpperCase(java.util.Locale.ROOT) + " " + (success ? "SUCCESS" : "FAILED") + " ===");
        for (Map.Entry<String, ?> e : stats.entrySet()) {
            info("  " + e.getKey() + ": " + e.getValue());
        }
    }
}
