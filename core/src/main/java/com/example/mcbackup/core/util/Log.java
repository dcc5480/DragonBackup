package com.example.mcbackup.core.util;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * Command log file in {@code <store>/logs/<command>_<timestamp>.log} (same layout as the
 * Python engine). Each record is appended and the file closed again, so it is never held
 * open (open files cannot be moved or deleted on Windows).
 */
public final class Log {
    private static Path file;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private Log() {
    }

    public static synchronized void setup(Path storePath, String command) {
        try {
            Path dir = storePath.resolve("logs");
            Files.createDirectories(dir);
            file = dir.resolve(command + "_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".log");
        } catch (IOException e) {
            file = null;
        }
    }

    public static synchronized Path file() {
        return file;
    }

    private static synchronized void write(String level, String message) {
        if (file == null) {
            return;
        }
        String line = LocalDateTime.now().format(STAMP) + " [" + level + "] " + message + System.lineSeparator();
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
        if (file != null) {
            info("Log file: " + file);
        }
    }
}
