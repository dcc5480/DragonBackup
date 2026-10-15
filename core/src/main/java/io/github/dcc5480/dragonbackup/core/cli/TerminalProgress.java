package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.PrintStream;
import java.util.function.LongConsumer;

/**
 * A one-line progress meter on standard error while a command runs in a terminal: the
 * share of the work done and, once the rate has settled, the time left. Work is counted as
 * {@link ProgressReporter} counts it (bytes plus a cost for each file). Not shown with -q,
 * or when standard error is not a terminal (a script or a log reads it).
 */
final class TerminalProgress {
    private static final long REDRAW_NANOS = 250_000_000L;
    /** No estimate before this long, nor before {@link #MIN_SHARE} of the work: the first files say little. */
    private static final long SETTLE_NANOS = 3_000_000_000L;
    private static final double MIN_SHARE = 0.01;

    private final PrintStream err;
    private final String label;
    private final long start = System.nanoTime();
    private final RateEstimate estimate = new RateEstimate();
    private long totalWork;
    private long totalBytes;
    private long doneWork;
    private long doneBytes;
    private long lastDraw;
    private int lastWidth;

    private TerminalProgress(PrintStream err, String label) {
        this.err = err;
        this.label = label;
    }

    /** A meter, or null when none should be shown. */
    static TerminalProgress start(PrintStream err, boolean quiet, String label) {
        return quiet || err != System.err || !isTerminal() ? null : new TerminalProgress(err, label);
    }

    /** Whether the command runs in a terminal (Java 22 and later have a console even when redirected, and say). */
    private static boolean isTerminal() {
        java.io.Console console = System.console();
        if (console == null) {
            return false;
        }
        try {
            return (Boolean) java.io.Console.class.getMethod("isTerminal").invoke(console);
        } catch (NoSuchMethodException e) {
            return true;  // before Java 22, a console means a terminal
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    synchronized void addTotal(long items, long bytes) {
        totalWork += ProgressReporter.work(items, bytes);
        totalBytes += bytes;
    }

    /** A callback for each file done, told its length. */
    LongConsumer item() {
        return this::advance;
    }

    synchronized void advance(long bytes) {
        doneWork += ProgressReporter.work(1, bytes);
        doneBytes += Math.max(0, bytes);
        redraw();
    }

    /** For a meter counting bytes alone: the bytes done so far (no cost per file). */
    synchronized void bytesDone(long bytes) {
        doneWork = Math.max(doneWork, bytes);
        doneBytes = Math.max(doneBytes, bytes);
        redraw();
    }

    /** n more items done, without bytes. */
    synchronized void items(long n) {
        doneWork += ProgressReporter.work(n, 0);
        redraw();
    }

    private void redraw() {
        long now = System.nanoTime();
        if (now - lastDraw >= REDRAW_NANOS) {
            lastDraw = now;
            estimate.sample(now, doneWork);
            draw(now);
        }
    }

    /**
     * An EditProgress drawing one meter per stage (each stage's label is its name), or
     * EditProgress.NONE when no meter is shown. finish() clears the last one.
     */
    static Stages stages(PrintStream err, boolean quiet) {
        return start(err, quiet, "") == null ? null : new Stages(err);
    }

    static final class Stages implements io.github.dcc5480.dragonbackup.core.edit.EditProgress {
        private final PrintStream err;
        private TerminalProgress meter;

        private Stages(PrintStream err) {
            this.err = err;
        }

        @Override
        public synchronized void stage(String name, long items, long bytes) {
            finish();
            meter = new TerminalProgress(err, name);
            meter.addTotal(items, bytes);
        }

        @Override
        public void items(long n) {
            TerminalProgress m = meter;
            if (m != null) {
                m.items(n);
            }
        }

        @Override
        public void bytesDone(long bytes) {
            TerminalProgress m = meter;
            if (m != null) {
                m.bytesDone(bytes);
            }
        }

        synchronized void finish() {
            if (meter != null) {
                meter.finish();
                meter = null;
            }
        }
    }

    private void draw(long now) {
        double share = totalWork > 0 ? Math.min(1.0, doneWork / (double) totalWork) : 0;
        StringBuilder line = new StringBuilder(label).append(' ').append((int) Math.floor(share * 100)).append('%');
        if (totalBytes > 0) {
            line.append("  ").append(FileOps.formatBytes(Math.min(doneBytes, totalBytes))).append(" of ")
                    .append(FileOps.formatBytes(totalBytes));
        }
        double rate = estimate.rate();
        if (now - start >= SETTLE_NANOS && share >= MIN_SHARE && rate > 0) {
            line.append("  ").append(describeLeft(Math.max(0, totalWork - doneWork) / rate));
        }
        String text = line.toString();
        StringBuilder padded = new StringBuilder("\r").append(text);
        for (int i = text.length(); i < lastWidth; i++) {
            padded.append(' ');
        }
        lastWidth = text.length();
        err.print(padded);
        err.flush();
    }

    /** Clears the line, so that what the command prints next starts at its beginning. */
    synchronized void finish() {
        if (lastWidth > 0) {
            StringBuilder blank = new StringBuilder("\r");
            for (int i = 0; i < lastWidth; i++) {
                blank.append(' ');
            }
            err.print(blank.append('\r'));
            err.flush();
            lastWidth = 0;
        }
    }

    /** "about 3 min left", rounded the way people say it. */
    static String describeLeft(double seconds) {
        if (seconds < 10) {
            return "a few seconds left";
        }
        if (seconds < 50) {
            return "about " + Math.round(seconds / 5) * 5 + " s left";
        }
        long minutes = Math.round(seconds / 60);
        if (minutes < 60) {
            return "about " + minutes + " min left";
        }
        long hours = minutes / 60;
        long rest = minutes % 60 / 5 * 5;
        return "about " + hours + " h" + (rest > 0 ? " " + rest + " min" : "") + " left";
    }

    /**
     * The rate work gets done at: the work done in the last stretch of time over its length,
     * smoothed, so that one large file or a run of skipped ones moves the estimate only a
     * little.
     */
    static final class RateEstimate {
        private static final double SMOOTHING = 0.2;
        private long lastTime = -1;
        private long lastWork;
        private double rate;

        void sample(long nanos, long work) {
            if (lastTime < 0) {
                lastTime = nanos;
                lastWork = work;
                return;
            }
            double seconds = (nanos - lastTime) / 1e9;
            if (seconds < 0.2) {
                return;
            }
            double current = (work - lastWork) / seconds;
            rate = rate == 0 ? current : rate + SMOOTHING * (current - rate);
            lastTime = nanos;
            lastWork = work;
        }

        double rate() {
            return rate;
        }
    }
}
