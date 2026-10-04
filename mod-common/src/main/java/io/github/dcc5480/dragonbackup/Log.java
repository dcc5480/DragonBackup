package io.github.dcc5480.dragonbackup;

/**
 * Logging for the shared mod code. Messages use log4j-style {@code {}} placeholders; a
 * trailing Throwable argument is logged with its stack trace. Each platform installs a
 * {@link Sink} (log4j on modern loaders, java.util.logging on old Forge and Bukkit).
 */
public final class Log {
    /** Where log lines go. */
    public interface Sink {
        void log(Level level, String message, Throwable error);
    }

    public enum Level { INFO, WARN, ERROR }

    private static volatile Sink sink = (level, message, error) -> {
        System.err.println("[DragonBackup] " + level + " " + message);
        if (error != null) {
            error.printStackTrace();
        }
    };

    private Log() {
    }

    public static void setSink(Sink newSink) {
        sink = newSink;
    }

    public static void info(String format, Object... args) {
        emit(Level.INFO, format, args);
    }

    public static void warn(String format, Object... args) {
        emit(Level.WARN, format, args);
    }

    public static void error(String format, Object... args) {
        emit(Level.ERROR, format, args);
    }

    private static void emit(Level level, String format, Object[] args) {
        Throwable error = null;
        int count = args.length;
        if (count > 0 && args[count - 1] instanceof Throwable && placeholders(format) < count) {
            error = (Throwable) args[count - 1];
            count--;
        }
        StringBuilder out = new StringBuilder();
        int argIndex = 0;
        int i = 0;
        while (i < format.length()) {
            int brace = format.indexOf("{}", i);
            if (brace < 0 || argIndex >= count) {
                out.append(format, i, format.length());
                break;
            }
            out.append(format, i, brace).append(args[argIndex++]);
            i = brace + 2;
        }
        sink.log(level, out.toString(), error);
    }

    private static int placeholders(String format) {
        int n = 0;
        for (int i = format.indexOf("{}"); i >= 0; i = format.indexOf("{}", i + 2)) {
            n++;
        }
        return n;
    }
}
